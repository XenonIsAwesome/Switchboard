"""Gateway core: pairing, device registry, call setup and the bookkeeping behind every MCP tool."""
from __future__ import annotations

import asyncio
import logging
import secrets
import time
from collections import deque
from dataclasses import dataclass, field
from typing import Awaitable, Callable

from . import pairing
from .config import Config
from .crypto import CryptoFailure, open_json, open_self_signed, open_sealed, seal_json
from .serverlink import ServerError, ServerLink
from .session import CallSession
from .state import State

log = logging.getLogger("switchboard.gateway")

import os

MIN_RING_S = int(os.environ.get("SB_MIN_RING_SECONDS", "10"))   # 10 per the spec; CI lowers it
LEAVE_WINDOW_S = 10 * 60        # D4
MAX_MESSAGES_PER_HOUR = 10      # D9
MAX_MESSAGE_CHARS = 1000        # D4
PAIRING_RATE_S = 60             # P7
PROGRESS_EVERY_S = 10           # MCP progress notifications


class ToolFailure(Exception):
    """A request the agent got wrong (unknown call id and the like); surfaces as an MCP tool error."""


@dataclass
class Pending:
    call_id: str
    owner: str
    model: str
    harness: str
    session_name: str
    device_ids: list[str]
    events: asyncio.Queue = field(default_factory=asyncio.Queue)
    session: CallSession | None = None
    device_id: str | None = None
    done: bool = False


ProgressFn = Callable[[float, float | None, str], Awaitable[None]]


class Gateway:
    def __init__(self, cfg: Config, state: State, tts, stt):
        self.cfg, self.state, self.tts, self.stt = cfg, state, tts, stt
        self.link = ServerLink(cfg.server_url, lambda: state.gateway_token, self._on_server)
        self.calls: dict[str, Pending] = {}
        self.ended: dict[str, tuple[str, float]] = {}
        self.declined: dict[str, dict] = {}
        self.sent_times: deque[float] = deque()
        self._last_pairing = 0.0
        self._stored: dict[str, asyncio.Future] = {}

    # ---- startup ------------------------------------------------------------------------------
    async def start(self) -> None:
        await self.ensure_enrolled()
        await self.link.start()

    async def stop(self) -> None:
        for p in list(self.calls.values()):
            if p.session:
                await p.session.end("agent_disconnected")
        await self.link.stop()

    async def ensure_enrolled(self) -> None:
        """P1/P2: exchange the one-time token printed by `switchboard-server init` for a long-lived credential."""
        if self.state.gateway_token:
            return
        if not self.cfg.gateway_token:
            raise SystemExit("no gateway token: run `switchboard-server init` and put the token in gateway.toml")
        r = await self.link.request("POST", "/v1/enroll", {
            "kind": "gateway", "token": self.cfg.gateway_token, "gateway_id": self.state.gateway_id,
            "name": self.cfg.gateway_name, "pubkey": self.state.identity.public}, token="")
        self.state.gateway_token = r["gateway_token"]
        log.info("registered with the server as %s", self.state.gateway_id)

    # ---- pairing --------------------------------------------------------------------------------
    async def new_pairing(self, enforce_rate: bool = False) -> dict:
        now = time.time()
        if enforce_rate and now - self._last_pairing < PAIRING_RATE_S:
            return {"status": "rate_limited", "retry_after_seconds": int(PAIRING_RATE_S - (now - self._last_pairing)) + 1}
        await self.ensure_enrolled()
        r = await self.link.request("POST", "/v1/enroll-tokens", {})
        self._last_pairing = now
        secret = self.state.new_pairing_secret()
        p = pairing.build(self.cfg.public_server_url or self.cfg.server_url, r["token"], self.state.gateway_id, self.state.identity.public, secret, self.cfg.gateway_name)
        return {**p, "expires_at": r["expires_at"]}

    async def _on_device_enrolled(self, m: dict) -> None:
        dev = m["device_id"]
        try:
            pub, obj = open_self_signed(self.state.identity, f"pair:{self.state.gateway_id}", m["blob"])
            if self.state.device_key(dev) == pub:
                # The server re-delivers an event until it is acknowledged. If our earlier ack was lost this is a replay of a pairing that
                # already succeeded: acknowledge it, do not treat the spent secret as a forgery and remove the phone.
                await self.link.send({"type": "event.ack", "event_id": m["event_id"]})
                return
            if not self.state.consume_pairing_secret(str(obj.get("secret", ""))):
                raise CryptoFailure("pairing secret unknown, used or expired")
        except CryptoFailure as e:
            log.warning("rejected pairing of %s: %s", dev, e)
            try:
                await self.link.request("DELETE", f"/v1/devices/{dev}")
            except Exception:
                pass
        else:
            self.state.pin_device(dev, obj.get("name") or m.get("name", "phone"), pub)
            log.info("paired device %s (%s)", obj.get("name"), dev)
        await self.link.send({"type": "event.ack", "event_id": m["event_id"]})

    async def remove_device(self, device_id: str) -> None:
        await self.link.request("DELETE", f"/v1/devices/{device_id}")
        self.state.drop_device(device_id)

    async def rename_device(self, device_id: str, name: str) -> None:
        await self.link.request("PUT", f"/v1/devices/{device_id}", {"name": name})
        info = self.state.pinned().get(device_id)
        if info:
            self.state.pin_device(device_id, name, info["pubkey"])

    async def devices(self) -> list[dict]:
        r = await self.link.request("GET", "/v1/devices")
        pinned = self.state.pinned()
        return [{"id": d["id"], "name": d["name"], "reachable": bool(d["reachable"]), "paired": d["id"] in pinned}
                for d in r["devices"]]

    # ---- server events -----------------------------------------------------------------------------
    async def _on_server(self, m: dict) -> None:
        t = m.get("type")
        if t == "device.enrolled":
            await self._on_device_enrolled(m)
        elif t == "device.removed":
            self.state.drop_device(m["device_id"])
            await self.link.send({"type": "event.ack", "event_id": m["event_id"]})
        elif t == "message.stored":
            f = self._stored.pop(m.get("msg_id", ""), None)
            if f and not f.done():
                f.set_result(m.get("stored", 0))
        elif t == "signal":
            await self._on_signal(m)
        elif t in ("call.result", "call.accepted", "call.declined", "call.message", "call.ended"):
            p = self.calls.get(m.get("call_id", ""))
            if p is None:
                return
            if t == "call.accepted" and p.session is None:
                self._make_session(p, m["device_id"])
            if t == "call.ended" and p.session:
                # the phone dropped the call over signaling: before the media was up that is a failed connection
                await p.session.end("user_hung_up" if p.session.channel_open.is_set() else "connection_lost")
                return
            p.events.put_nowait(m)

    async def _on_signal(self, m: dict) -> None:
        p = self.calls.get(m.get("call_id", ""))
        if p is None or p.session is None:
            return
        pk = self.state.device_key(m["device_id"])
        try:
            payload = open_json(self.state.identity, pk or "", f"sig:{p.call_id}", m["blob"])
            if payload.get("call_id") != p.call_id:
                raise CryptoFailure("call id mismatch")
        except CryptoFailure as e:
            # X2: a swapped key or tampered signaling must kill the call, not just be ignored
            log.error("call %s: rejected signaling (%s); ending the call", p.call_id, e)
            p.session.security_failure = str(e)
            await p.session.end("connection_lost")
            return
        await p.session.handle_signal(payload)

    # ---- calls ---------------------------------------------------------------------------------------
    def _make_session(self, p: Pending, device_id: str) -> None:
        pk = self.state.device_key(device_id)

        async def send_signal(payload: dict) -> None:
            blob = seal_json(pk, self.state.identity, f"sig:{p.call_id}", {**payload, "call_id": p.call_id})
            await self.link.send({"type": "signal", "call_id": p.call_id, "device_id": device_id, "blob": blob})

        def on_end(reason: str) -> None:
            self.ended[p.call_id] = (reason, time.time())
            self.calls.pop(p.call_id, None)
            asyncio.get_running_loop().create_task(self._notify_end(p.call_id))

        p.device_id = device_id
        p.session = CallSession(call_id=p.call_id, ice_servers=getattr(self, "_ice", []), tts=self.tts, stt=self.stt,
                                silence_ms=self.cfg.silence_ms, barge_ms=self.cfg.barge_in_ms,
                                hold_timeout_s=self.cfg.hold_timeout_minutes * 60, send_signal=send_signal, on_end=on_end)
        p.session.security_failure = None

    async def _notify_end(self, call_id: str) -> None:
        try:
            await self.link.send({"type": "call.end", "call_id": call_id})
        except ConnectionError:
            pass

    async def _ice_servers(self) -> list[dict]:
        try:
            t = await self.link.request("GET", "/v1/turn")
        except Exception as e:
            log.warning("no TURN credentials: %s", e)
            return []
        urls = t.get("urls") or []
        if not urls:
            return []
        stun = [u for u in urls if u.startswith("stun:")]
        turn = [u for u in urls if u.startswith("turn")]
        out = []
        if stun:
            out.append({"urls": stun})
        if turn:
            out.append({"urls": turn, "username": t["username"], "credential": t["credential"]})
        return out

    async def _resolve(self, selector: str) -> list[dict] | str:
        devs = [d for d in await self.devices() if d["paired"]]
        if not devs:
            return "no phone is paired with this gateway"
        if selector in ("", "all"):
            return devs
        sel = [d for d in devs if d["id"] == selector or d["name"].lower() == selector.lower()]
        return sel or f"no paired device named {selector!r}"

    async def call_user(self, *, owner: str, model: str, harness: str, session: str, topic: str | None = None,
                        device: str = "all", ring_timeout_seconds: int = 30, progress: ProgressFn | None = None) -> dict:
        ring_timeout = max(MIN_RING_S, min(60, int(ring_timeout_seconds)))
        try:
            targets = await self._resolve(device)
        except (ServerError, ConnectionError, OSError) as e:
            return {"status": "error", "message": f"server unreachable: {e}"}
        if isinstance(targets, str):
            return {"status": "unreachable", "message": targets} if "paired with" in targets else {"status": "error", "message": targets}
        call_id = "c_" + secrets.token_hex(8)
        p = Pending(call_id, owner, model[:80], harness[:40], session[:120], [d["id"] for d in targets])
        self.calls[call_id] = p
        details = {"call_id": call_id, "model": p.model, "harness": p.harness, "session": p.session_name,
                   "topic": (topic or "")[:200], "ring_timeout": ring_timeout, "ts": int(time.time())}
        items = [{"device_id": d["id"], "blob": seal_json(self.state.device_key(d["id"]), self.state.identity, f"ring:{call_id}", details)}
                 for d in targets]
        log.info("ringing call %s on %d device(s)", call_id, len(targets))
        try:
            await self.link.send({"type": "call.request", "call_id": call_id, "ring_timeout": ring_timeout, "targets": items})
        except ConnectionError as e:
            self.calls.pop(call_id, None)
            return {"status": "error", "message": str(e)}
        try:
            return await self._await_outcome(p, ring_timeout, progress)
        except asyncio.CancelledError:
            await self._abort(p)
            raise

    async def _abort(self, p: Pending) -> None:
        if p.session and not p.session.ended:
            await p.session.end("agent_disconnected")
        elif p.session is None:
            self.calls.pop(p.call_id, None)
            try:
                await self.link.send({"type": "call.cancel", "call_id": p.call_id})
                await self.link.send({"type": "call.end", "call_id": p.call_id})
            except ConnectionError:
                pass

    async def _await_outcome(self, p: Pending, ring_timeout: int, progress: ProgressFn | None) -> dict:
        start = time.time()
        deadline = start + ring_timeout + 20   # the server times out first; this only guards a dead link
        while True:
            try:
                ev = await asyncio.wait_for(p.events.get(), PROGRESS_EVERY_S)
            except asyncio.TimeoutError:
                if progress:
                    await progress(time.time() - start, ring_timeout, "ringing")
                if time.time() > deadline:
                    await self._abort(p)
                    return {"status": "error", "message": "no answer from the server"}
                continue
            t = ev["type"]
            if t == "call.result":
                self.calls.pop(p.call_id, None)
                st = ev["status"]
                if st == "unavailable":
                    return {"status": "unavailable", "reason": ev.get("reason"), "next_available_at": ev.get("next_available_at"),
                            "available_for_minutes": ev.get("available_for_minutes"), "now": ev.get("now")}
                if st in ("no_answer", "unreachable"):
                    return {"status": st}
                return {"status": "error", "message": ev.get("reason", "call failed")}
            if t == "call.declined":
                self._remember_declined(p)
                return {"status": "declined", "message": "User declined call", "can_leave_message": True, "call_id": p.call_id}
            if t == "call.message":
                self._remember_declined(p)
                try:
                    text = open_sealed(self.state.identity, self.state.device_key(ev["device_id"]) or "", f"reply:{p.call_id}", ev["blob"]).decode()
                except CryptoFailure:
                    return {"status": "error", "message": "reply could not be verified"}
                return {"status": "replied_with_message", "message": text, "can_leave_message": True, "call_id": p.call_id}
            if t == "call.accepted":
                return await self._connect(p)

    def _remember_declined(self, p: Pending) -> None:
        self.calls.pop(p.call_id, None)
        self.declined[p.call_id] = {"at": time.time(), "model": p.model, "harness": p.harness, "session": p.session_name, "left": False}
        for k in [k for k, v in self.declined.items() if time.time() - v["at"] > 3600]:
            del self.declined[k]

    async def _connect(self, p: Pending) -> dict:
        self._ice = await self._ice_servers()
        sess = p.session
        sess._ice = self._ice
        try:
            await sess.connect()
        except ConnectionError as e:
            msg = sess.security_failure or str(e)
            self.calls.pop(p.call_id, None)
            await self._notify_end(p.call_id)
            return {"status": "error", "message": msg}
        return {"status": "answered", "call_id": p.call_id, "device": self.state.pinned().get(p.device_id, {}).get("name", p.device_id)}

    def _call(self, call_id: str) -> Pending:
        p = self.calls.get(call_id)
        if p is None or p.session is None:
            raise ToolFailure("unknown call_id")
        return p

    async def say(self, call_id: str, text: str, listen: bool = True, listen_timeout_seconds: float = 30,
                  progress: ProgressFn | None = None) -> dict:
        if call_id in self.ended:
            return {"status": "ended", "reason": self.ended[call_id][0]}
        p = self._call(call_id)
        fut = asyncio.ensure_future(p.session.say(text, listen, float(listen_timeout_seconds)))
        start = time.time()
        try:
            while True:
                done, _ = await asyncio.wait({fut}, timeout=PROGRESS_EVERY_S)
                if done:
                    return fut.result()
                if progress:
                    await progress(time.time() - start, None, "waiting for the user")
        except asyncio.CancelledError:
            fut.cancel()
            raise

    async def hangup(self, call_id: str) -> dict:
        if call_id in self.ended:
            return {"status": "ended", "reason": self.ended[call_id][0]}
        return await self._call(call_id).session.hangup("agent_hung_up")

    async def release_owner(self, owner: str) -> None:
        """The agent's MCP session closed: stop ringing and end any active call (agent_disconnected)."""
        for p in [p for p in self.calls.values() if p.owner == owner]:
            await self._abort(p)

    # ---- messages left after a decline (D4 - D9) -----------------------------------------------------------
    async def leave_message(self, call_id: str, text: str) -> dict:
        rec = self.declined.get(call_id)
        if rec is None:
            return {"status": "not_allowed"}
        if rec["left"]:
            return {"status": "already_left"}
        if time.time() - rec["at"] > LEAVE_WINDOW_S:
            return {"status": "expired"}
        if not text.strip() or len(text) > MAX_MESSAGE_CHARS or any(ord(c) < 32 and c not in "\n\t" for c in text):
            return {"status": "error", "message": f"text must be 1 to {MAX_MESSAGE_CHARS} plain characters"}
        now = time.time()
        while self.sent_times and now - self.sent_times[0] > 3600:
            self.sent_times.popleft()
        if len(self.sent_times) >= MAX_MESSAGES_PER_HOUR:
            return {"status": "rate_limited"}
        devs = [d for d in self.state.pinned().items()]
        if not devs:
            return {"status": "error", "message": "no paired devices"}
        payload = {"call_id": call_id, "model": rec["model"], "harness": rec["harness"], "session": rec["session"], "text": text, "ts": int(now)}
        msg_id = "lm_" + secrets.token_hex(6)
        items = [{"device_id": did, "blob": seal_json(info["pubkey"], self.state.identity, "msg", payload)} for did, info in devs]
        fut = asyncio.get_running_loop().create_future()
        self._stored[msg_id] = fut
        try:
            await self.link.send({"type": "call.leave_message", "msg_id": msg_id, "items": items})
            stored = await asyncio.wait_for(fut, 10)
        except (ConnectionError, asyncio.TimeoutError):
            self._stored.pop(msg_id, None)
            return {"status": "error", "message": "server did not confirm the message"}
        if not stored:
            return {"status": "error", "message": "no device accepted the message"}
        rec["left"] = True
        self.sent_times.append(now)
        return {"status": "sent"}

    async def availability(self) -> dict:
        r = await self.link.request("GET", "/v1/availability")
        return r["status"]
