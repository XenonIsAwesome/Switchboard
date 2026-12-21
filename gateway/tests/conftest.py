"""Fixtures: the real Go server (FCM_MODE=fake), a gateway with mock speech engines, and fake phones."""
from __future__ import annotations

import os

os.environ.setdefault("SB_MIN_RING_SECONDS", "1")   # before the gateway modules are imported

import asyncio
import shutil
import socket
import subprocess
import time
from pathlib import Path

import aiohttp
import pytest
import pytest_asyncio

from switchboard_gateway.config import Config
from switchboard_gateway.engines.mock import MockSTT, MockTTS
from switchboard_gateway.manager import Gateway
from switchboard_gateway.state import State
from switchboard_gateway.testing.fakephone import FakePhone

REPO = Path(__file__).resolve().parents[2]


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture(scope="session")
def server_bin(tmp_path_factory) -> str:
    if os.environ.get("SB_SERVER_BIN"):
        return os.environ["SB_SERVER_BIN"]
    if not shutil.which("go"):
        pytest.skip("go is not installed and SB_SERVER_BIN is not set")
    out = tmp_path_factory.mktemp("bin") / "switchboard-server"
    subprocess.run(["go", "build", "-o", str(out), "."], cwd=REPO / "server", check=True)
    return str(out)


class Server:
    def __init__(self, binary: str, tmp: Path):
        self.port = free_port()
        self.url = f"http://127.0.0.1:{self.port}"
        self.data = tmp / "server-data"
        self.logfile = tmp / "server.log"
        env = {**os.environ, "SB_LISTEN": f"127.0.0.1:{self.port}", "SB_DATA_DIR": str(self.data), "FCM_MODE": "fake",
               "SB_MIN_RING_SECONDS": "1", "SB_COTURN_HOST": "", "SB_PUBLIC_URL": self.url}
        out = subprocess.run([binary, "init", "-config", "/nonexistent"], env=env, capture_output=True, text=True, check=True).stdout
        self.bootstrap = out.strip().splitlines()[-1]
        self.proc = subprocess.Popen([binary, "run", "-config", "/nonexistent"], env=env, stdout=open(self.logfile, "w"), stderr=subprocess.STDOUT)
        deadline = time.time() + 10
        while time.time() < deadline:
            try:
                with socket.create_connection(("127.0.0.1", self.port), 0.2):
                    break
            except OSError:
                time.sleep(0.05)
        else:
            raise RuntimeError("server did not start")

    def log(self) -> str:
        return self.logfile.read_text()

    def db_bytes(self) -> bytes:
        return b"".join(p.read_bytes() for p in self.data.glob("switchboard.db*"))

    def stop(self) -> None:
        self.proc.terminate()
        self.proc.wait(5)


class ExternalServer:
    """A server that is already running, for the docker compose end-to-end job (scripts/e2e.sh):
    SB_E2E_URL is its address; the three commands run `switchboard-server gateway-token`, print its log and dump its database."""

    def __init__(self, url: str):
        self.url = url
        self.bootstrap = subprocess.run(os.environ["SB_E2E_INIT_CMD"], shell=True, capture_output=True, text=True, check=True).stdout.strip().splitlines()[-1]
        self._log_before = len(self.log())

    def log(self) -> str:
        return subprocess.run(os.environ["SB_E2E_LOG_CMD"], shell=True, capture_output=True, text=True).stdout

    def db_bytes(self) -> bytes:
        return subprocess.run(os.environ["SB_E2E_DB_CMD"], shell=True, capture_output=True).stdout

    def stop(self) -> None:
        pass


@pytest.fixture
def server(tmp_path, request):
    if os.environ.get("SB_E2E_URL"):
        yield ExternalServer(os.environ["SB_E2E_URL"])
        return
    s = Server(request.getfixturevalue("server_bin"), tmp_path)
    yield s
    s.stop()


class World:
    def __init__(self, server: Server, gw: Gateway, tts: MockTTS, stt: MockSTT, tmp: Path):
        self.server, self.gw, self.tts, self.stt, self.tmp = server, gw, tts, stt, tmp
        self.phones: list[FakePhone] = []

    async def add_phone(self, name="Fake Pixel", barge_in=True, persistent=False) -> FakePhone:
        p = FakePhone(self.server.url, name=name, barge_in=barge_in)
        pairing = await self.gw.new_pairing()
        await p.pair(pairing["link"])
        for _ in range(100):                      # the server relays the sealed key to the gateway
            if p.device_id in self.gw.state.pinned():
                break
            await asyncio.sleep(0.05)
        else:
            raise AssertionError("gateway never pinned the phone")
        # a shared server (the compose job) keeps its database between tests, so start each test with hours not enforced
        await p.api("PUT", "/v1/availability", {"enabled": False, "timezone": "UTC", "windows": []})
        await p.start(persistent=persistent)
        self.phones.append(p)
        return p

    async def call(self, *, ring: int = 30, **kw):
        args = dict(owner="t", model="Claude Opus 5", harness="claude-code", session="fix-login-bug", topic="Deploy to prod?", ring_timeout_seconds=ring)
        args.update(kw)
        return await self.gw.call_user(**args)


@pytest_asyncio.fixture
async def world(server, tmp_path):
    cfg = Config(server_url=server.url, gateway_token=server.bootstrap, gateway_name="test-gw", state_dir=str(tmp_path / "gw"),
                 stt_engine="mock", tts_engine="mock", silence_ms=900, barge_in_ms=250)
    tts, stt = MockTTS(), MockSTT()
    gw = Gateway(cfg, State(cfg.state_dir), tts, stt)
    await gw.start()
    await asyncio.wait_for(gw.link.connected.wait(), 5)
    w = World(server, gw, tts, stt, tmp_path)
    yield w
    for p in w.phones:
        await p.stop()
    await gw.stop()


@pytest_asyncio.fixture
async def answered(world):
    """A phone and an answered call, ready for say()."""
    phone = await world.add_phone()
    task = asyncio.create_task(world.call())
    ring = await phone.wait_ring()
    await phone.answer(ring)
    res = await asyncio.wait_for(task, 20)
    assert res["status"] == "answered", res
    return world, phone, res["call_id"]


async def wait_for(cond, timeout=10.0, step=0.02, what="condition"):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return
        await asyncio.sleep(step)
    raise AssertionError(f"timed out waiting for {what}")
