"""A headless Switchboard phone for CI: pairs, wakes on (fake) pushes, rings, answers and talks over real WebRTC.
It uses the same crypto module as the gateway, so it exercises the real wire format, but it is test
tooling and is not part of the shipped gateway behavior."""
from __future__ import annotations

import asyncio
import json
import time
from dataclasses import dataclass, field
from fractions import Fraction
from urllib.parse import parse_qs, urlparse

import aiohttp
import av
import numpy as np
from aiortc import MediaStreamTrack, RTCConfiguration, RTCIceServer, RTCPeerConnection, RTCSessionDescription
from aiortc.mediastreams import MediaStreamError

from ..crypto import CryptoFailure, Identity, open_json, seal, seal_json


class SyntheticMic:
    """The phone's microphone: faint noise normally, speech-like bursts while `speak()` is active. Each peer
    connection gets its own track (`new_track`) so the call can move to a new peer and keep the same mic."""

    def __init__(self) -> None:
        self._left_ms = 0
        self.muted = False
        self._rng = np.random.default_rng(1)
        self._phase = 0

    def speak(self, ms: int) -> None:
        self._left_ms = ms

    def play(self, pcm48: np.ndarray) -> None:
        """Send real recorded or synthesised speech (int16, 48 kHz) as the microphone signal."""
        self._clip = np.asarray(pcm48, dtype=np.int16)
        self._clip_pos = 0

    @property
    def playing(self) -> bool:
        return getattr(self, "_clip", None) is not None and self._clip_pos < len(self._clip)

    @property
    def speaking(self) -> bool:
        return self._left_ms > 0

    def stop(self) -> None:
        self.dead = True

    dead = False

    def new_track(self) -> MediaStreamTrack:
        return _MicTrack(self)

    def frame(self) -> np.ndarray:
        if self.playing and not self.muted and not self.dead:
            out = self._clip[self._clip_pos : self._clip_pos + 960]
            self._clip_pos += 960
            return np.pad(out, (0, 960 - len(out)))
        n = np.arange(960) + self._phase
        self._phase += 960
        if self._left_ms > 0 and not self.muted and not self.dead:
            self._left_ms -= 20
            env = 0.6 + 0.4 * np.sin(2 * np.pi * 4 * n / 48000)          # syllable-like envelope
            x = 0.18 * env * (np.sin(2 * np.pi * 220 * n / 48000) + 0.6 * np.sin(2 * np.pi * 660 * n / 48000))
            x = x + 0.01 * self._rng.standard_normal(960)
        else:
            x = 0.001 * self._rng.standard_normal(960)
        return (x * 32767).astype(np.int16)


class _MicTrack(MediaStreamTrack):
    kind = "audio"

    def __init__(self, mic: SyntheticMic) -> None:
        super().__init__()
        self._mic = mic
        self._ts = 0
        self._start: float | None = None

    async def recv(self):
        if self.readyState != "live":
            raise MediaStreamError
        if self._start is None:
            self._start = time.time()
        else:
            self._ts += 960
            await asyncio.sleep(max(0.0, self._start + self._ts / 48000 - time.time()))
        f = av.AudioFrame.from_ndarray(self._mic.frame().reshape(1, -1), format="s16", layout="mono")
        f.sample_rate, f.pts, f.time_base = 48000, self._ts, Fraction(1, 48000)
        return f


@dataclass
class Ring:
    call_id: str
    details: dict
    others: int


@dataclass
class FakePhone:
    server: str
    name: str = "Fake Pixel"
    barge_in: bool = True
    identity: Identity = field(default_factory=Identity.generate)
    device_id: str = ""
    token: str = ""
    gateway_id: str = ""
    gateway_key: str = ""
    fcm_token: str = ""

    def __post_init__(self) -> None:
        self.http: aiohttp.ClientSession | None = None
        self.ws: aiohttp.ClientWebSocketResponse | None = None
        self.rings: asyncio.Queue[Ring] = asyncio.Queue()
        self.events: list[dict] = []                 # every server message
        self.messages: list[dict] = []               # every data channel message from the gateway
        self.cancelled: dict[str, str] = {}
        self.mic = SyntheticMic()
        self.pc: RTCPeerConnection | None = None
        self.channel = None
        self.call_id: str | None = None
        self.rx_voice_ms = 0
        self.last_voice_at = 0.0
        self.rx_frames = 0
        self.lost_race = asyncio.Event()
        self.accepted = asyncio.Event()
        self.ended = asyncio.Event()
        self.rejected_signal: str | None = None
        self.sign_with: Identity | None = None       # test hook: sign outgoing signals with the wrong key
        self.pushes_seen = 0
        self._tasks: list[asyncio.Task] = []
        self._offer_seen = asyncio.Event()
        self._last_push = 0

    # ---- pairing (P3) --------------------------------------------------------------------------------
    async def pair(self, link: str) -> None:
        q = {k: v[0] for k, v in parse_qs(urlparse(link).query).items()}
        self.http = self.http or aiohttp.ClientSession()
        self.gateway_id, self.gateway_key = q["gateway"], q["key"]
        self.fcm_token = "fake-fcm-" + self.identity.public[:12]
        blob = seal_json(self.gateway_key, self.identity, f"pair:{self.gateway_id}",
                         {"v": 1, "name": self.name, "pubkey": self.identity.public, "secret": q["s"]})
        async with self.http.post(self.server + "/v1/enroll", json={
                "kind": "device", "token": q["token"], "name": self.name, "pubkey": self.identity.public,
                "fcm_token": self.fcm_token, "pair_blob": blob}) as r:
            data = await r.json()
            if r.status != 200:
                raise RuntimeError(f"enroll failed: {r.status} {data}")
        self.device_id, self.token = data["device_id"], data["device_token"]

    def _h(self) -> dict:
        return {"Authorization": f"Bearer {self.token}"}

    async def api(self, method: str, path: str, body=None) -> dict:
        async with self.http.request(method, self.server + path, json=body, headers=self._h()) as r:
            return await r.json()

    # ---- connectivity ----------------------------------------------------------------------------------
    async def start(self, persistent: bool = False) -> None:
        """Emulate FCM by polling the server's fake-push log; connect the WebSocket when a ring push arrives
        (or at once in Persistent mode)."""
        self._tasks.append(asyncio.create_task(self._push_loop()))
        if persistent:
            await self._ensure_ws()

    async def stop(self) -> None:
        for t in self._tasks:
            t.cancel()
        if self.pc:
            try:
                await asyncio.wait_for(self.pc.close(), 3)
            except Exception:
                pass
        if self.ws and not self.ws.closed:
            await self.ws.close()
        if self.http:
            await self.http.close()

    async def _push_loop(self) -> None:
        while True:
            try:
                r = await self.api("GET", f"/v1/debug/pushes?after={self._last_push}")
                for p in r.get("pushes", []):
                    self._last_push = max(self._last_push, p["at"])
                    self.pushes_seen += 1
                    self.events.append({"push": p["data"]})
                    if p["data"].get("type") == "ring":
                        await self._ensure_ws()
            except asyncio.CancelledError:
                raise
            except Exception:
                pass
            await asyncio.sleep(0.1)

    async def _ensure_ws(self) -> None:
        if self.ws is not None and not self.ws.closed:
            return
        url = "ws" + self.server[4:] + "/v1/device"
        self.ws = await self.http.ws_connect(url, headers=self._h(), heartbeat=25)
        self._tasks.append(asyncio.create_task(self._ws_loop(self.ws)))

    async def _ws_loop(self, ws) -> None:
        async for msg in ws:
            if msg.type != aiohttp.WSMsgType.TEXT:
                continue
            m = json.loads(msg.data)
            self.events.append(m)
            t = m.get("type")
            if t == "ring":
                try:
                    d = open_json(self.identity, self.gateway_key, f"ring:{m['call_id']}", m["blob"])
                except CryptoFailure as e:
                    self.rejected_signal = f"ring: {e}"
                    continue
                self.rings.put_nowait(Ring(m["call_id"], d, m.get("others", 0)))
            elif t == "cancel":
                self.cancelled[m["call_id"]] = m.get("reason", "")
            elif t == "accept.ok":
                self.accepted.set()
            elif t == "accept.lost":
                self.lost_race.set()
            elif t == "signal":
                await self._on_signal(m)

    async def _send(self, obj: dict) -> None:
        await self.ws.send_str(json.dumps(obj))

    # ---- call actions ---------------------------------------------------------------------------------------
    async def wait_ring(self, timeout: float = 10) -> Ring:
        return await asyncio.wait_for(self.rings.get(), timeout)

    async def answer(self, ring: Ring) -> None:
        self.call_id = ring.call_id
        self.accepted.clear()
        self.ended.clear()
        await self._send({"type": "call.accept", "call_id": ring.call_id})

    async def decline(self, ring: Ring) -> None:
        await self._send({"type": "call.decline", "call_id": ring.call_id})

    async def reply(self, ring: Ring, text: str) -> None:
        blob = seal(self.gateway_key, self.identity, f"reply:{ring.call_id}", text.encode())
        await self._send({"type": "call.message", "call_id": ring.call_id, "blob": blob})

    # ---- WebRTC answerer -------------------------------------------------------------------------------------
    async def _signal(self, payload: dict) -> None:
        blob = seal_json(self.gateway_key, self.sign_with or self.identity, f"sig:{self.call_id}", {**payload, "call_id": self.call_id})
        await self._send({"type": "signal", "call_id": self.call_id, "blob": blob})

    async def _on_signal(self, m: dict) -> None:
        try:
            p = open_json(self.identity, self.gateway_key, f"sig:{m['call_id']}", m["blob"])
        except CryptoFailure as e:
            # X2: unauthenticated signaling (a swapped key or fingerprint) ends the call at once
            self.rejected_signal = str(e)
            await self._send({"type": "call.end", "call_id": m["call_id"]})
            if self.pc:
                await self.pc.close()
            self.ended.set()
            return
        if p.get("kind") == "offer":
            await self._answer_offer(p["sdp"])

    async def _answer_offer(self, sdp: str) -> None:
        turn = await self.api("GET", "/v1/turn")
        servers = []
        if turn.get("urls"):
            servers = [RTCIceServer(urls=[u for u in turn["urls"] if u.startswith("stun")])] if any(u.startswith("stun") for u in turn["urls"]) else []
            servers.append(RTCIceServer(urls=[u for u in turn["urls"] if u.startswith("turn")], username=turn["username"], credential=turn["credential"]))
        old = self.pc
        pc = RTCPeerConnection(RTCConfiguration(servers))
        self.pc = pc
        pc.addTrack(self.mic.new_track())

        @pc.on("datachannel")
        def _dc(ch):
            self.channel = ch

            @ch.on("message")
            def _m(raw):
                m = json.loads(raw)
                self.messages.append(m)
                t = m.get("type")
                if t == "ping":
                    ch.send(json.dumps({"type": "pong", "t": m.get("t")}))
                elif t == "bye":
                    self.ended.set()

            def _hello():
                ch.send(json.dumps({"type": "hello", "version": 1, "barge_in": self.barge_in}))

            if ch.readyState == "open":
                _hello()
            else:
                ch.on("open", _hello)

        @pc.on("track")
        def _track(t):
            asyncio.create_task(self._rx(t))

        await pc.setRemoteDescription(RTCSessionDescription(sdp=sdp, type="offer"))
        ans = await pc.createAnswer()
        await pc.setLocalDescription(ans)
        await self._signal({"kind": "answer", "sdp": pc.localDescription.sdp})
        if old:
            try:
                await asyncio.wait_for(old.close(), 3)
            except Exception:
                pass

    async def _rx(self, track) -> None:
        while True:
            try:
                f = await track.recv()
            except MediaStreamError:
                return
            self.rx_frames += 1
            x = f.to_ndarray().astype(np.float32) / 32768.0
            if float(np.sqrt(np.mean(x * x))) > 0.02:
                self.rx_voice_ms += 20
                self.last_voice_at = time.time()

    # ---- in-call controls (what the in-call screen does) ----------------------------------------------------
    def _dc(self, obj: dict) -> None:
        self.channel.send(json.dumps(obj))

    def script(self, *texts: str) -> None:
        """CI only: tell the mock speech-to-text what the 'user' is about to say."""
        self._dc({"type": "test.script", "texts": list(texts)})

    async def speak(self, ms: int = 1200) -> None:
        self.mic.speak(ms)
        while self.mic.speaking:
            await asyncio.sleep(0.02)

    async def say_audio(self, pcm48: np.ndarray) -> None:
        """Play real speech into the call and wait until it has been sent."""
        self.mic.play(pcm48)
        while self.mic.playing:
            await asyncio.sleep(0.02)

    def hold(self, on: bool) -> None:
        self._dc({"type": "hold" if on else "resume"})
        self.mic.muted = on

    def mute(self, on: bool) -> None:
        self._dc({"type": "mute", "on": on})
        self.mic.muted = on

    async def hangup(self) -> None:
        self._dc({"type": "bye", "reason": "user_hung_up"})
        await asyncio.sleep(0.05)
        await self._send({"type": "call.end", "call_id": self.call_id})
        if self.pc:
            await self.pc.close()

    async def request_reconnect(self) -> None:
        """A network switch: ask the gateway to move the call to a fresh peer connection (C6)."""
        await self._signal({"kind": "reconnect"})

    def kill_network(self) -> None:
        """Simulate losing the connection without a goodbye."""
        self.mic.stop()
        if self.pc:
            asyncio.create_task(self.pc.close())

    def agent_text(self) -> list[str]:
        return [m["text"] for m in self.messages if m.get("type") == "transcript" and m.get("role") == "agent"]
