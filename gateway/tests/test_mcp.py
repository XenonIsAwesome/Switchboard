"""The agent interface over real MCP streamable HTTP: auth, tool contracts, progress, session close."""
from __future__ import annotations

import asyncio
import json

import httpx
import pytest
import pytest_asyncio
from mcp import ClientSession
from mcp.client.streamable_http import streamablehttp_client

from conftest import free_port, wait_for
from switchboard_gateway import manager as manager_mod
from switchboard_gateway.mcp_server import serve_mcp

pytestmark = pytest.mark.asyncio
TOKEN = "test-bearer-token"


@pytest_asyncio.fixture
async def mcp_url(world):
    port = free_port()
    task = asyncio.create_task(serve_mcp(world.gw, "127.0.0.1", port, [TOKEN]))
    url = f"http://127.0.0.1:{port}/mcp"
    for _ in range(100):
        try:
            async with httpx.AsyncClient() as c:
                await c.post(url, json={})
            break
        except httpx.HTTPError:
            await asyncio.sleep(0.05)
    yield url
    task.cancel()


def data(result) -> dict:
    assert not result.isError, result
    if result.structuredContent is not None:
        sc = result.structuredContent
        return sc.get("result", sc) if set(sc) == {"result"} else sc
    return json.loads(result.content[0].text)


class Agent:
    def __init__(self, url):
        self.url = url

    async def __aenter__(self):
        self._cm = streamablehttp_client(self.url, headers={"Authorization": f"Bearer {TOKEN}"})
        r, w, self.get_id = await self._cm.__aenter__()
        self.s = ClientSession(r, w)
        await self.s.__aenter__()
        await self.s.initialize()
        return self

    async def __aexit__(self, *a):
        await self.s.__aexit__(*a)
        await self._cm.__aexit__(*a)

    async def call(self, name, args=None, **kw):
        return data(await self.s.call_tool(name, args or {}, **kw))


async def test_bearer_token_required(mcp_url):
    async with httpx.AsyncClient() as c:
        r = await c.post(mcp_url, json={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
        assert r.status_code == 401
        r = await c.post(mcp_url, json={}, headers={"Authorization": "Bearer wrong"})
        assert r.status_code == 401


async def test_tools_are_listed_with_required_instructions(mcp_url):
    async with Agent(mcp_url) as a:
        tools = {t.name: t for t in (await a.s.list_tools()).tools}
        assert set(tools) == {"list_devices", "get_availability", "call_user", "say", "hangup", "leave_message", "start_pairing"}
        d = tools["call_user"].description
        for needle in ("model", "harness", "claude-code", "opencode", "session", "short and conversational"):
            assert needle in d
        assert set(tools["call_user"].inputSchema["properties"]) == {"model", "harness", "session", "topic", "device", "ring_timeout_seconds"}


async def test_every_call_user_status_over_mcp(world, mcp_url):
    phone = await world.add_phone("Pixel")
    async with Agent(mcp_url) as a:
        devs = (await a.call("list_devices"))["devices"]
        assert devs == [{"id": phone.device_id, "name": "Pixel", "reachable": True}]
        av = await a.call("get_availability")
        assert av["available_now"] is True and av["now"]

        args = {"model": "Claude Opus 5", "harness": "opencode", "session": "refactor", "ring_timeout_seconds": 10}
        # declined
        t = asyncio.create_task(a.call("call_user", args))
        await phone.decline(await phone.wait_ring())
        r = await t
        assert r["status"] == "declined" and r["message"] == "User declined call" and r["can_leave_message"] is True
        assert (await a.call("leave_message", {"call_id": r["call_id"], "text": "Please review PR 12."})) == {"status": "sent"}
        assert (await a.call("leave_message", {"call_id": r["call_id"], "text": "again"})) == {"status": "already_left"}
        # replied_with_message
        t = asyncio.create_task(a.call("call_user", args))
        await phone.reply(await phone.wait_ring(), "In a meeting")
        r = await t
        assert r["status"] == "replied_with_message" and r["message"] == "In a meeting"
        # no_answer (SB_MIN_RING_SECONDS=1 in tests, so a 1 s ring)
        r = await a.call("call_user", {**args, "ring_timeout_seconds": 1})
        assert r == {"status": "no_answer"}
        await phone.wait_ring()                                   # the phone did ring; drop that stale ring
        # answered -> say -> reply -> ended
        t = asyncio.create_task(a.call("call_user", args))
        await phone.answer(await phone.wait_ring())
        r = await t
        assert r["status"] == "answered"
        phone.script("go ahead")
        s = asyncio.create_task(a.call("say", {"call_id": r["call_id"], "text": "Ready?", "listen_timeout_seconds": 20}))
        await wait_for(lambda: any(m.get("type") == "speaking" and m["state"] == "stop" for m in phone.messages), 10)
        await phone.speak(1000)
        assert (await s)["text"] == "go ahead"
        assert (await a.call("hangup", {"call_id": r["call_id"]})) == {"status": "ended", "reason": "agent_hung_up"}
        # say after the end reports ended
        assert (await a.call("say", {"call_id": r["call_id"], "text": "hello?"})) == {"status": "ended", "reason": "agent_hung_up"}
        # unknown call id is a tool error, not a status
        res = await a.s.call_tool("say", {"call_id": "c_nope", "text": "x"})
        assert res.isError


async def test_unavailable_unreachable_and_error_over_mcp(world, mcp_url):
    async with Agent(mcp_url) as a:
        args = {"model": "m", "harness": "claude-code", "session": "s"}
        assert (await a.call("call_user", args))["status"] == "unreachable"            # nobody paired
        phone = await world.add_phone("Pixel")
        assert (await a.call("call_user", {**args, "device": "Nope"}))["status"] == "error"
        await phone.api("PUT", "/v1/devices/me", {"fcm_token": ""})
        assert (await a.call("call_user", args)) == {"status": "unreachable"}           # offline, push disabled
        await phone.api("PUT", "/v1/availability", {"enabled": True, "timezone": "UTC", "windows": []})
        r = await a.call("call_user", args)
        assert r["status"] == "unavailable" and r["next_available_at"] is None
        assert (await a.call("get_availability"))["available_now"] is False


async def test_progress_notifications_every_interval_while_ringing(world, mcp_url, monkeypatch):
    monkeypatch.setattr(manager_mod, "PROGRESS_EVERY_S", 0.4)
    phone = await world.add_phone("Pixel")
    got = []

    async def on_progress(progress, total, message):
        got.append((progress, message))

    async with Agent(mcp_url) as a:
        t = asyncio.create_task(a.call("call_user", {"model": "m", "harness": "claude-code", "session": "s", "ring_timeout_seconds": 2}, progress_callback=on_progress))
        r = await t
        assert r["status"] == "no_answer"
    assert len(got) >= 2 and all(m == "ringing" for _, m in got)


async def test_start_pairing_returns_link_and_is_rate_limited(world, mcp_url):
    async with Agent(mcp_url) as a:
        r = await a.call("start_pairing")
        pl = r["pairing_link"]
        assert pl["link"].startswith("switchboard://pair?") and pl["text_code"].startswith("SBP1-") and pl["expires_at"]
        assert pl["app_link"].startswith(world.server.url + "/pair?")
        assert "server=" in pl["link"] and "token=" in pl["link"] and f"gateway={world.gw.state.gateway_id}" in pl["link"] and "key=" in pl["link"]
        assert (await a.call("start_pairing"))["status"] == "rate_limited"
        # the link really pairs a phone
        from switchboard_gateway.testing.fakephone import FakePhone
        p = FakePhone(world.server.url, name="Via link")
        await p.pair(pl["link"])
        await wait_for(lambda: p.device_id in world.gw.state.pinned(), 5, what="pinned")
        world.phones.append(p)
    assert "token=" not in world.server.log()                              # P7: pairing links never reach the server log


async def test_closing_mcp_session_ends_active_call_agent_disconnected(world, mcp_url):
    phone = await world.add_phone("Pixel")
    async with Agent(mcp_url) as a:
        t = asyncio.create_task(a.call("call_user", {"model": "m", "harness": "claude-code", "session": "s"}))
        await phone.answer(await phone.wait_ring())
        r = await t
        call_id = r["call_id"]
        sid = a.get_id()
    # leaving the `async with` closed the session with DELETE /mcp
    await wait_for(lambda: call_id in world.gw.ended, 5, what="call ended")
    assert world.gw.ended[call_id][0] == "agent_disconnected"
    await asyncio.wait_for(phone.ended.wait(), 5)
