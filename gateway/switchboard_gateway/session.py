"""One live call: the gateway end of the WebRTC link, the turn-taking and the say/listen engine."""
from __future__ import annotations

import asyncio
import json
import logging
import time
from dataclasses import dataclass, field
from typing import Awaitable, Callable

import av
import numpy as np
from aiortc import RTCConfiguration, RTCIceServer, RTCPeerConnection, RTCSessionDescription
from aiortc.mediastreams import MediaStreamError
from aiortc.sdp import candidate_from_sdp

from .audio import (FRAME_MS, IN_FRAME, IN_RATE, AgentAudioTrack, TurnDetector, split_sentences, to_out_rate)

log = logging.getLogger("switchboard.session")

END_REASONS = ("user_hung_up", "agent_hung_up", "connection_lost", "hold_timeout", "agent_disconnected")
PING_EVERY = 3.0
import os

PEER_SILENCE_LIMIT = float(os.environ.get("SB_PEER_SILENCE_LIMIT", "10"))   # C6 (an emulator without hardware acceleration needs more)


@dataclass
class SayJob:
    text: str
    listen: bool
    timeout: float
    fut: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())


class CallSession:
    def __init__(self, *, call_id: str, ice_servers: list[dict], tts, stt, silence_ms: int, barge_ms: int,
                 hold_timeout_s: float, send_signal: Callable[[dict], Awaitable[None]],
                 on_end: Callable[[str], None]):
        self.call_id = call_id
        self.tts, self.stt = tts, stt
        self._ice = ice_servers
        self._send_signal = send_signal
        self._on_end = on_end
        self.hold_timeout_s = hold_timeout_s
        self.detector = TurnDetector(silence_ms=silence_ms, barge_ms=barge_ms)
        self.track = AgentAudioTrack()
        self.pc: RTCPeerConnection | None = None
        self.channel = None
        self.channel_open = asyncio.Event()
        self.audio_in = asyncio.Event()
        self.ended: str | None = None
        self.held = False
        self.muted = False
        self.barge_in = True              # the phone's setting, from its hello
        self.started = time.time()
        self._last_peer = time.time()
        self._mode = "idle"               # idle | speaking | listening
        self._barged = asyncio.Event()
        self._turn: asyncio.Future | None = None
        self._jobs: asyncio.Queue[SayJob] = asyncio.Queue()
        self._tasks: set[asyncio.Task] = set()
        self._mic_q: asyncio.Queue = asyncio.Queue()
        self._pending_ice: list[dict] = []
        self._answered = asyncio.Event()
        self._lost_timer: asyncio.TimerHandle | None = None
        self._hold_task: asyncio.Task | None = None
        self._current: SayJob | None = None
        self.pcs_created = 0
        self._ended_evt = asyncio.Event()
        self._connected_once = False

    # ---- lifecycle ----------------------------------------------------------------------
    def _spawn(self, coro) -> asyncio.Task:
        t = asyncio.create_task(coro)
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)
        return t

    async def connect(self, timeout: float = 45.0) -> None:
        """Make the offer and wait until audio and the data channel are up (C1)."""
        await self._new_peer()
        self._spawn(self._pump())
        self._spawn(self._say_worker())
        self._spawn(self._watchdog())
        ready = asyncio.ensure_future(asyncio.gather(self.channel_open.wait(), self.audio_in.wait()))
        gone = asyncio.ensure_future(self._ended_evt.wait())
        try:
            await asyncio.wait({ready, gone}, timeout=timeout, return_when=asyncio.FIRST_COMPLETED)
        finally:
            ready.cancel(); gone.cancel()
        if self.ended:                       # the phone refused the call (for example unverifiable signaling), or the agent left
            raise ConnectionError(getattr(self, "security_failure", None) or f"the call ended before it connected ({self.ended})")
        if not (self.channel_open.is_set() and self.audio_in.is_set()):
            await self.end("connection_lost")
            raise ConnectionError("WebRTC connection was not established in time")

    async def _new_peer(self) -> None:
        old = self.pc
        pc = RTCPeerConnection(RTCConfiguration([RTCIceServer(**s) for s in self._ice]))
        self.pc = pc
        self.pcs_created += 1
        self._answered.clear()
        self._pending_ice.clear()
        pc.addTrack(self.track.new_sender_track())
        ch = pc.createDataChannel("sb", ordered=True)
        self.channel = ch
        self.channel_open.clear()

        @ch.on("open")
        def _open():
            self._last_peer = time.time()          # the silence clock starts when the channel does, not when the call was offered
            self._connected_once = True
            self.channel_open.set()
            self._send({"type": "hello", "version": 1, "caps": ["transcript", "barge_in", "hold"]})

        @ch.on("message")
        def _msg(m):
            self._on_channel(m)

        @pc.on("track")
        def _track(t):
            if t.kind == "audio":
                self._spawn(self._consume(t, pc))

        @pc.on("connectionstatechange")
        async def _state():
            if pc is not self.pc:
                return
            st = pc.connectionState
            log.info("call %s connection %s", self.call_id, st)
            if st == "failed":
                self._arm_lost()
            elif st == "connected" and self._lost_timer:
                self._lost_timer.cancel()
                self._lost_timer = None

        offer = await pc.createOffer()
        await pc.setLocalDescription(offer)
        await self._send_signal({"kind": "offer", "sdp": pc.localDescription.sdp})
        if old is not None:
            await self._close_quietly(old)

    @staticmethod
    async def _close_quietly(pc: RTCPeerConnection) -> None:
        try:
            await asyncio.wait_for(pc.close(), 3)     # aiortc can wait forever on a sender that never started
        except Exception:
            log.debug("closing old peer connection: ignored", exc_info=True)

    def _arm_lost(self) -> None:
        if self._lost_timer or self.ended:
            return
        loop = asyncio.get_running_loop()
        self._lost_timer = loop.call_later(10.0, lambda: self._spawn(self.end("connection_lost")))

    async def handle_signal(self, p: dict) -> None:
        kind = p.get("kind")
        if self.ended or self.pc is None:
            return
        if kind == "answer":
            await self.pc.setRemoteDescription(RTCSessionDescription(sdp=p["sdp"], type="answer"))
            self._answered.set()
            for c in self._pending_ice:
                await self._add_ice(c)
            self._pending_ice.clear()
        elif kind == "ice":
            if not self._answered.is_set():
                self._pending_ice.append(p)
            else:
                await self._add_ice(p)
        elif kind == "reconnect":
            # A network switch on the phone. aiortc cannot answer an ICE-restart offer, so the call is moved
            # to a fresh peer connection that the gateway offers; media and the call state carry over (C6).
            log.info("call %s: phone asked to reconnect", self.call_id)
            await self._new_peer()

    async def _add_ice(self, p: dict) -> None:
        c = p.get("candidate") or ""
        if not c:
            return
        cand = candidate_from_sdp(c.split(":", 1)[1] if c.startswith("candidate:") else c)
        cand.sdpMid = p.get("sdpMid")
        cand.sdpMLineIndex = p.get("sdpMLineIndex")
        await self.pc.addIceCandidate(cand)

    # ---- data channel -----------------------------------------------------------------------
    def _send(self, obj: dict) -> None:
        ch = self.channel
        if ch is not None and ch.readyState == "open":
            ch.send(json.dumps(obj, separators=(",", ":")))

    def _on_channel(self, raw) -> None:
        self._last_peer = time.time()
        try:
            m = json.loads(raw)
        except (TypeError, ValueError):
            return
        t = m.get("type")
        log.debug("call %s: phone message %s", self.call_id, t)
        if t == "hello":
            log.info("call %s: phone hello (barge_in=%s)", self.call_id, m.get("barge_in"))
            self.barge_in = bool(m.get("barge_in", True))
        elif t == "hold":
            self._hold(True)
        elif t == "resume":
            self._hold(False)
        elif t == "mute":
            self.muted = bool(m.get("on", True))      # informational (C4)
        elif t == "bye":
            self._spawn(self.end("user_hung_up"))
        elif t == "test.script" and hasattr(self.stt, "script"):   # CI hook, mock STT only
            self.stt.script.extend(m.get("texts", []))

    def _hold(self, on: bool) -> None:
        """C3: stop listening and pause speech; the agent is not told, its say stays pending."""
        self.held = on
        if on:
            self.track.pause()
            self.detector.reset()
            self._hold_task = self._spawn(self._hold_timer())
        else:
            self.track.resume()
            if self._hold_task:
                self._hold_task.cancel()

    async def _hold_timer(self) -> None:
        await asyncio.sleep(self.hold_timeout_s)
        if self.held:
            await self.end("hold_timeout")

    async def _watchdog(self) -> None:
        while not self.ended:
            await asyncio.sleep(PING_EVERY)
            self._send({"type": "ping", "t": time.time()})
            # Once the call has connected the silence clock keeps running even while the channel is closed for a reconnect,
            # so a phone that never answers a new offer ends the call with connection_lost instead of leaving it open.
            if self._connected_once and time.time() - self._last_peer > PEER_SILENCE_LIMIT and not self._lost_timer:
                log.warning("call %s: phone silent for %.0fs", self.call_id, time.time() - self._last_peer)
                await self.end("connection_lost")

    # ---- microphone ---------------------------------------------------------------------------
    async def _consume(self, track, pc) -> None:
        rs = av.AudioResampler(format="s16", layout="mono", rate=IN_RATE)
        carry = np.zeros(0, np.int16)
        while not self.ended and pc is self.pc:
            try:
                frame = await track.recv()
            except MediaStreamError:
                return
            self.audio_in.set()
            for f in rs.resample(frame):
                carry = np.concatenate([carry, f.to_ndarray().reshape(-1)])
            while len(carry) >= IN_FRAME:
                self._mic_q.put_nowait(carry[:IN_FRAME])
                carry = carry[IN_FRAME:]

    async def _pump(self) -> None:
        while not self.ended:
            frame = await self._mic_q.get()
            mode = self._mode
            if self.held or mode == "idle":
                continue
            if mode == "speaking" and not self.barge_in:
                continue                      # S5: with barge-in off the microphone is ignored
            for ev in self.detector.feed(frame):
                if mode == "speaking":
                    if ev == "barge":
                        self._barged.set()
                        self._mode = mode = "listening"
                    elif ev == "turn_end":
                        self.detector.reset()
                elif ev == "turn_end" and self._turn is not None and not self._turn.done():
                    self._turn.set_result(self.detector.take())

    # ---- say / listen ------------------------------------------------------------------------
    async def say(self, text: str, listen: bool = True, timeout: float = 30.0) -> dict:
        if self.ended:
            return {"status": "ended", "reason": self.ended}
        job = SayJob(text, listen, timeout)
        await self._jobs.put(job)
        try:
            return await job.fut
        except asyncio.CancelledError:
            job.fut.cancel()
            raise

    async def _say_worker(self) -> None:
        while not self.ended:
            job = await self._jobs.get()
            if job.fut.done():
                continue
            try:
                res = await self._run_job(job)
            except asyncio.CancelledError:
                raise
            except Exception as e:  # never wedge the call on an engine error
                log.exception("say failed")
                res = {"status": "ended", "reason": self.ended} if self.ended else {"status": "error", "message": str(e)}
            if not job.fut.done():
                job.fut.set_result(res)

    async def _run_job(self, job: SayJob) -> dict:
        self._current = job
        self._barged.clear()
        self.track.begin_utterance()
        self._mode = "speaking"
        self.detector.reset()
        completed = await self._speak(job)
        if self.ended:
            return {"status": "ended", "reason": self.ended}
        spoken = " ".join(split_sentences(job.text)) if completed else self.track.spoken_text()
        interrupted = not completed
        if interrupted:
            self._drop_queued()
        elif not job.listen:
            self._mode = "idle"
            return {"status": "spoken", "spoken_text": spoken}
        text = await self._listen(job.timeout, carry=interrupted)
        self._mode = "idle"
        if self.ended:
            return {"status": "ended", "reason": self.ended}
        if not job.listen:        # interrupted a say(listen=false): report what the user said, too
            return {"status": "spoken", "interrupted": True, "spoken_text": spoken, "text": text or ""}
        if text is None:
            return {"status": "silence", "text": "", "spoken_text": spoken}
        return {"status": "reply", "text": text, "interrupted": interrupted, "spoken_text": spoken}

    def _drop_queued(self) -> None:
        while not self._jobs.empty():
            j = self._jobs.get_nowait()
            if not j.fut.done():
                j.fut.set_result({"status": "dropped", "reason": "interrupted"})

    async def _speak(self, job: SayJob) -> bool:
        """Play the text; returns False if the user barged in. Speech starts after the first sentence (S1)."""
        sentences = split_sentences(job.text)
        if not sentences:
            return True
        producer = self._spawn(self._produce(sentences))
        announced = False
        try:
            while not self.ended:
                if self._barged.is_set():
                    self.track.flush()
                    self._send({"type": "tts.flush"})
                    self._send({"type": "speaking", "state": "stop"})
                    return False
                if job.fut.cancelled():
                    self.track.flush()
                    return True
                if not announced and not self.track.is_drained():
                    announced = True
                    self._send({"type": "speaking", "state": "start"})
                if producer.done() and self.track.is_drained():
                    break
                await asyncio.sleep(FRAME_MS / 1000)
        finally:
            producer.cancel()
        if announced:
            self._send({"type": "speaking", "state": "stop"})
        return True

    async def _produce(self, sentences: list[str]) -> None:
        for s in sentences:
            while self.held and not self.ended:
                await asyncio.sleep(0.05)
            pcm = await asyncio.to_thread(self.tts.synthesize, s)
            if self._barged.is_set() or self.ended:
                return
            self.track.enqueue(s, to_out_rate(np.asarray(pcm), self.tts.sample_rate))
            self._send({"type": "transcript", "role": "agent", "text": s, "final": True})

    async def _listen(self, timeout: float, carry: bool) -> str | None:
        """Wait for the user's turn: end of turn after silence_ms (S2); `None` after `timeout` of quiet (S3)."""
        if not carry:
            self.detector.reset()
        loop = asyncio.get_running_loop()
        self._turn = loop.create_future()
        self._mode = "listening"
        waited = 0.0
        step = 0.05
        while not self.ended:
            try:
                audio = await asyncio.wait_for(asyncio.shield(self._turn), step)
            except asyncio.TimeoutError:
                if not self.held and not self.detector.in_speech:
                    waited += step
                if waited >= timeout:
                    return None
                continue
            text = (await asyncio.to_thread(self.stt.transcribe, audio)).strip()
            if text:
                self._send({"type": "transcript", "role": "user", "text": text, "final": True})
                return text
            self._turn = loop.create_future()      # noise: keep listening
        return None

    # ---- ending ------------------------------------------------------------------------------
    async def hangup(self, reason: str = "agent_hung_up") -> dict:
        self._send({"type": "bye", "reason": reason})
        await asyncio.sleep(0.05)
        await self.end(reason)
        return {"status": "ended", "reason": reason}

    async def end(self, reason: str) -> None:
        if self.ended:
            return
        self.ended = reason
        self._ended_evt.set()
        log.info("call %s ended: %s", self.call_id, reason)
        self._on_end(reason)                      # record the end before any waiting say() is released
        if reason in ("connection_lost", "hold_timeout", "agent_disconnected"):
            self._send({"type": "bye", "reason": reason})
        if self._lost_timer:
            self._lost_timer.cancel()
        res = {"status": "ended", "reason": reason}
        if self._current is not None and not self._current.fut.done():
            self._current.fut.set_result(res)
        while not self._jobs.empty():
            j = self._jobs.get_nowait()
            if not j.fut.done():
                j.fut.set_result(res)
        if self._turn and not self._turn.done():
            self._turn.cancel()
        for t in list(self._tasks):
            if t is not asyncio.current_task():
                t.cancel()
        if self.pc is not None:
            await self._close_quietly(self.pc)
