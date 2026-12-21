"""The gateway's connection to the Switchboard server: REST for registry calls, one WebSocket for live events."""
from __future__ import annotations

import asyncio
import json
import logging
from typing import Awaitable, Callable

import aiohttp

log = logging.getLogger("switchboard.link")


class ServerError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(f"server returned {status}: {message}")
        self.status = status


class ServerLink:
    def __init__(self, base_url: str, token_getter: Callable[[], str], on_message: Callable[[dict], Awaitable[None]]):
        self.base = base_url.rstrip("/")
        self._token = token_getter
        self._on_message = on_message
        self._http: aiohttp.ClientSession | None = None
        self._ws: aiohttp.ClientWebSocketResponse | None = None
        self.connected = asyncio.Event()
        self._task: asyncio.Task | None = None

    @property
    def http(self) -> aiohttp.ClientSession:
        if self._http is None or self._http.closed:
            self._http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=20))
        return self._http

    async def request(self, method: str, path: str, body: dict | None = None, token: str | None = None) -> dict:
        tok = token if token is not None else self._token()
        headers = {"Authorization": f"Bearer {tok}"} if tok else {}
        async with self.http.request(method, self.base + path, json=body, headers=headers) as r:
            try:
                data = await r.json()
            except Exception:
                data = {}
            if r.status >= 400:
                raise ServerError(r.status, data.get("error", "") if isinstance(data, dict) else "")
            return data

    async def send(self, obj: dict) -> None:
        ws = self._ws
        if ws is None or ws.closed:
            raise ConnectionError("not connected to the Switchboard server")
        await ws.send_str(json.dumps(obj, separators=(",", ":")))

    async def start(self) -> None:
        self._task = asyncio.create_task(self._run())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
        if self._ws and not self._ws.closed:
            await self._ws.close()
        if self._http and not self._http.closed:
            await self._http.close()

    async def _run(self) -> None:
        url = "ws" + self.base[4:] + "/v1/gateway"      # http->ws, https->wss
        delay = 1.0
        while True:
            try:
                async with self.http.ws_connect(url, headers={"Authorization": f"Bearer {self._token()}"},
                                                heartbeat=25, max_msg_size=512 * 1024, timeout=aiohttp.ClientWSTimeout(ws_close=5)) as ws:
                    self._ws = ws
                    self.connected.set()
                    delay = 1.0
                    log.info("connected to server")
                    async for msg in ws:
                        if msg.type == aiohttp.WSMsgType.TEXT:
                            try:
                                await self._on_message(json.loads(msg.data))
                            except Exception:
                                log.exception("error handling server message")
                        elif msg.type in (aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                            break
            except asyncio.CancelledError:
                raise
            except Exception as e:
                log.warning("server connection: %s", e)
            self._ws = None
            self.connected.clear()
            await asyncio.sleep(delay)
            delay = min(delay * 2, 15.0)
