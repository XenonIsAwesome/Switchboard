"""Audio plumbing: voice activity and turn detection, sentence splitting, and the outgoing audio track."""
from __future__ import annotations

import asyncio
import re
import time
from collections import deque
from fractions import Fraction

import av
import numpy as np
from aiortc import MediaStreamTrack
from aiortc.mediastreams import MediaStreamError

IN_RATE = 16000       # what VAD and speech-to-text see
OUT_RATE = 48000      # what WebRTC/Opus carries
FRAME_MS = 20
IN_FRAME = IN_RATE * FRAME_MS // 1000      # 320 samples
OUT_FRAME = OUT_RATE * FRAME_MS // 1000    # 960 samples


def to_out_rate(pcm: np.ndarray, rate: int) -> np.ndarray:
    """Resample mono audio (int16 or float) at `rate` to int16 at 48 kHz (linear interpolation is
    plenty for speech)."""
    x = pcm.astype(np.float32)
    if pcm.dtype == np.int16:
        x = x / 32768.0
    if rate != OUT_RATE and len(x):
        n = int(round(len(x) * OUT_RATE / rate))
        x = np.interp(np.linspace(0, len(x) - 1, n), np.arange(len(x)), x)
    return np.clip(x * 32767.0, -32768, 32767).astype(np.int16)


_SENT = re.compile(r"(?<=[.!?…])\s+|\n+")


def split_sentences(text: str, max_len: int = 220) -> list[str]:
    """Split text into speakable sentences so playback can start after the first one (S1)."""
    out: list[str] = []
    for part in _SENT.split(text.strip()):
        part = part.strip()
        while len(part) > max_len:
            cut = max(part.rfind(", ", 0, max_len), part.rfind(" ", 0, max_len))
            cut = cut if cut > 40 else max_len
            out.append(part[:cut].strip(" ,"))
            part = part[cut:].strip()
        if part:
            out.append(part)
    return out


class Vad:
    """Energy voice activity detector with an adaptive noise floor and a short hangover.
    Echo is removed on the phone (S6), so energy is a reliable cue here."""

    def __init__(self, min_threshold: float = 0.008, hangover_frames: int = 3):
        self.floor = 0.002
        self.min_threshold = min_threshold
        self.hang = hangover_frames
        self._left = 0
        self.raw = False

    def reset(self) -> None:
        self._left = 0

    def is_speech(self, frame: np.ndarray) -> bool:
        rms = float(np.sqrt(np.mean((frame.astype(np.float32) / 32768.0) ** 2))) if len(frame) else 0.0
        thr = max(self.min_threshold, self.floor * 4)
        self.raw = rms > thr            # this very frame is loud (no hangover)
        if self.raw:
            self._left = self.hang
            return True
        if self._left > 0:
            self._left -= 1
            return True
        self.floor = 0.98 * self.floor + 0.02 * min(rms, 0.05)
        return False


class TurnDetector:
    """Feeds on 20 ms frames of 16 kHz mono int16 and emits events. Time is counted in frames, so the
    same logic runs on recorded fixtures and on live audio.

    events: "speech_start" - speech has begun (60 ms confirmed)
            "barge"        - continuous speech reached barge_ms (S5)
            "turn_end"     - silence_ms of silence after a turn with at least min_speech_ms of speech (S2)
    """

    def __init__(self, silence_ms=900, barge_ms=250, min_speech_ms=200, preroll_ms=200):
        self.silence_frames = silence_ms // FRAME_MS
        self.barge_frames = -(-barge_ms // FRAME_MS)   # round up: never barge in on less than barge_ms
        self.min_speech_frames = min_speech_ms // FRAME_MS
        self.vad = Vad()
        self._preroll: deque[np.ndarray] = deque(maxlen=preroll_ms // FRAME_MS + 3)
        self.reset()

    def reset(self) -> None:
        self.vad.reset()
        self._preroll.clear()
        self._buf: list[np.ndarray] = []
        self.in_speech = False
        self._run = 0          # consecutive speech frames, hangover included
        self._raw = 0          # loud frames in that run: what barge-in and "is this a turn" count
        self._silence = 0
        self._speech = 0
        self._barged = False

    def take(self) -> np.ndarray:
        audio = np.concatenate(self._buf) if self._buf else np.zeros(0, np.int16)
        self.reset()
        return audio

    def feed(self, frame: np.ndarray) -> list[str]:
        ev: list[str] = []
        if self.vad.is_speech(frame):
            self._run += 1
            self._raw += 1 if self.vad.raw else 0
            self._silence = 0
            if not self.in_speech:
                self._preroll.append(frame)
                if self._run >= 3:
                    self.in_speech = True
                    self._buf = list(self._preroll)
                    self._speech = self._raw
                    ev.append("speech_start")
            else:
                self._buf.append(frame)
                self._speech += 1 if self.vad.raw else 0
            if self.in_speech and not self._barged and self._raw >= self.barge_frames:
                self._barged = True
                ev.append("barge")
        else:
            self._run = self._raw = 0
            if self.in_speech:
                self._buf.append(frame)
                self._silence += 1
                if self._silence == self.silence_frames:      # exactly once per turn
                    if self._speech >= self.min_speech_frames:
                        ev.append("turn_end")
                    else:  # a click or cough, not a turn
                        self.reset()
            else:
                self._preroll.append(frame)
        return ev


class _Segment:
    __slots__ = ("text", "pcm", "pos")

    def __init__(self, text: str, pcm: np.ndarray):
        self.text, self.pcm, self.pos = text, pcm, 0


class AgentAudioTrack:
    """The outgoing speech buffer. Plays queued speech in real time and silence otherwise. Tracks what was
    actually played so a barge-in can report spoken_text (S5), and supports pause (hold) and an instant flush.
    Each WebRTC peer gets its own thin MediaStreamTrack (`new_sender_track`), because closing a peer connection
    ends its track and the call must be able to move to a fresh peer (C6)."""

    def __init__(self) -> None:
        self._segs: deque[_Segment] = deque()
        self._done: list[str] = []
        self._paused = False

    # --- control ----------------------------------------------------------------------
    def begin_utterance(self) -> None:
        self._done.clear()

    def enqueue(self, text: str, pcm48: np.ndarray) -> None:
        self._segs.append(_Segment(text, pcm48))

    def flush(self) -> None:
        """Drop everything queued; the partly played sentence is reported by spoken_text()."""
        if self._segs:
            cur = self._segs[0]
            self._partial = (cur.text, cur.pos / max(1, len(cur.pcm)))
        self._segs.clear()

    def pause(self) -> None:
        self._paused = True

    def resume(self) -> None:
        self._paused = False

    @property
    def paused(self) -> bool:
        return self._paused

    def is_drained(self) -> bool:
        return not self._segs

    def queued_ms(self) -> int:
        return int(sum(len(s.pcm) - s.pos for s in self._segs) * 1000 / OUT_RATE)

    def spoken_text(self) -> str:
        parts = list(self._done)
        partial = getattr(self, "_partial", None)
        if partial:
            text, frac = partial
            words = text.split()
            k = int(len(words) * frac)
            if k:
                parts.append(" ".join(words[:k]))
            self._partial = None
        elif self._segs:
            cur = self._segs[0]
            words = cur.text.split()
            k = int(len(words) * cur.pos / max(1, len(cur.pcm)))
            if k:
                parts.append(" ".join(words[:k]))
        return " ".join(parts)

    def new_sender_track(self) -> "MediaStreamTrack":
        return _SenderTrack(self)

    def _pull(self) -> np.ndarray:
        out = np.zeros(OUT_FRAME, np.int16)
        if self._paused:
            return out
        filled = 0
        while filled < OUT_FRAME and self._segs:
            s = self._segs[0]
            n = min(OUT_FRAME - filled, len(s.pcm) - s.pos)
            out[filled : filled + n] = s.pcm[s.pos : s.pos + n]
            s.pos += n
            filled += n
            if s.pos >= len(s.pcm):
                self._done.append(s.text)
                self._segs.popleft()
        return out


class _SenderTrack(MediaStreamTrack):
    kind = "audio"

    def __init__(self, src: AgentAudioTrack) -> None:
        super().__init__()
        self._src = src
        self._timestamp = 0
        self._start: float | None = None

    async def recv(self) -> av.AudioFrame:
        if self.readyState != "live":
            raise MediaStreamError
        if self._start is None:
            self._start = time.time()
        else:
            self._timestamp += OUT_FRAME
            wait = self._start + self._timestamp / OUT_RATE - time.time()
            await asyncio.sleep(max(0.0, wait))
        frame = av.AudioFrame.from_ndarray(self._src._pull().reshape(1, -1), format="s16", layout="mono")
        frame.sample_rate = OUT_RATE
        frame.pts = self._timestamp
        frame.time_base = Fraction(1, OUT_RATE)
        return frame
