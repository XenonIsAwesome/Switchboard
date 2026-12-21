#!/usr/bin/env python3
"""Plays the agent side of a call through the gateway's MCP tools (used for the full emulator session).

    python scripts/agent_session.py --url http://127.0.0.1:8765/mcp --token TOKEN [--scenario call|decline-message|reply]
Prints each tool result as JSON on one line, so a log shows exactly what an agent would see."""
import argparse
import asyncio
import json

from mcp import ClientSession
from mcp.client.streamable_http import streamablehttp_client


async def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://127.0.0.1:8765/mcp")
    ap.add_argument("--token", required=True)
    ap.add_argument("--model", default="Claude Sonnet 5.5")
    ap.add_argument("--harness", default="claude-code")
    ap.add_argument("--session", default="release-pipeline-cleanup")
    ap.add_argument("--topic", default="Deploy finished. Want me to roll out to production?")
    ap.add_argument("--scenario", default="call", choices=["call", "leave-message"])
    ap.add_argument("--hold-seconds", type=float, default=60, help="how long to keep the call open after the last turn")
    a = ap.parse_args()

    async def call(s, name, args):
        r = await s.call_tool(name, args)
        out = r.structuredContent or json.loads(r.content[0].text)
        out = out.get("result", out) if set(out) == {"result"} else out
        print(json.dumps({"tool": name, "args": args, "result": out}), flush=True)
        return out

    async with streamablehttp_client(a.url, headers={"Authorization": f"Bearer {a.token}"}) as (r, w, _):
        async with ClientSession(r, w) as s:
            await s.initialize()
            res = await call(s, "call_user", {"model": a.model, "harness": a.harness, "session": a.session, "topic": a.topic, "ring_timeout_seconds": 60})
            if a.scenario == "leave-message" and res["status"] in ("declined", "replied_with_message"):
                await call(s, "leave_message", {"call_id": res["call_id"], "text": "The build passed and staging looks healthy. I will wait for your go-ahead before rolling out to production."})
                await call(s, "leave_message", {"call_id": res["call_id"], "text": "second message is refused"})
                return
            if res["status"] != "answered":
                return
            cid = res["call_id"]
            await call(s, "say", {"call_id": cid, "text": "The build passed and staging looks healthy. Want me to roll out to production?", "listen_timeout_seconds": 8})
            await call(s, "say", {"call_id": cid, "text": "Understood. I'll schedule it for the eight o'clock window.", "listen": False})
            await asyncio.sleep(a.hold_seconds)
            await call(s, "hangup", {"call_id": cid})


asyncio.run(main())
