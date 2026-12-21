"""The agent interface: MCP over streamable HTTP at /mcp. Tools block until the human acts (no polling)."""
from __future__ import annotations

import hmac
import logging

import uvicorn
from mcp.server.fastmcp import Context, FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.server.transport_security import TransportSecuritySettings
from starlette.responses import JSONResponse

from .manager import Gateway, ToolFailure

log = logging.getLogger("switchboard.mcp")

INSTRUCTIONS = """Switchboard lets you phone the user's own phone when you need a quick human decision.
call_user rings the phone and blocks until the user answers, declines or replies with a text message (this can take
up to a minute or more: your MCP client's tool timeout must be at least 180 seconds). If the user answers, hold the
conversation with say; keep spoken text short and conversational, because it is read aloud. End with hangup."""


def _owner(ctx: Context) -> str:
    try:
        return ctx.request_context.request.headers.get("mcp-session-id", "") or "anonymous"
    except Exception:
        return "anonymous"


def _progress(ctx: Context):
    async def report(elapsed: float, total: float | None, message: str) -> None:
        try:
            await ctx.report_progress(elapsed, total, message)   # no-op unless the client sent a progress token
        except Exception:
            pass
    return report


def build_mcp(gw: Gateway, host: str = "127.0.0.1", port: int = 8765) -> FastMCP:
    loopback = host in ("127.0.0.1", "localhost", "::1")
    sec = TransportSecuritySettings(enable_dns_rebinding_protection=loopback,
                                    allowed_hosts=["127.0.0.1:*", "localhost:*", "[::1]:*"] if loopback else [],
                                    allowed_origins=["http://127.0.0.1:*", "http://localhost:*"] if loopback else [])
    mcp = FastMCP("switchboard", instructions=INSTRUCTIONS, host=host, port=port, streamable_http_path="/mcp",
                  transport_security=sec, log_level="WARNING")

    @mcp.tool()
    async def list_devices() -> dict:
        """List the user's phones paired with this gateway: [{id, name, reachable}]."""
        ds = await gw.devices()
        return {"devices": [{"id": d["id"], "name": d["name"], "reachable": d["reachable"]} for d in ds if d["paired"]]}

    @mcp.tool()
    async def get_availability() -> dict:
        """Say whether the user can be called right now, without calling: {available_now, now, next_available_at, available_for_minutes}."""
        return await gw.availability()

    @mcp.tool()
    async def call_user(model: str, harness: str, session: str, ctx: Context, topic: str | None = None,
                        device: str = "all", ring_timeout_seconds: int = 30) -> dict:
        """Phone the user and wait until they act. Fill `model` with your own model name (for example "Claude Opus 5"),
        `harness` with the ID of the tool you run in ("claude-code" or "opencode") and `session` with the current
        session's name; the phone shows these as the caller. `topic` is an optional one-line reason. `device` is "all"
        (default; the first phone to answer wins), a device name or a device ID. Rings for ring_timeout_seconds (10 to 60).
        Returns status: answered (with call_id, device), declined (message "User declined call", can_leave_message),
        replied_with_message (message, can_leave_message), unavailable (reason, next_available_at, available_for_minutes),
        no_answer, unreachable or error. After answered, use say. Keep spoken text short and conversational."""
        return await gw.call_user(owner=_owner(ctx), model=model, harness=harness, session=session, topic=topic, device=device,
                                  ring_timeout_seconds=ring_timeout_seconds, progress=_progress(ctx))

    @mcp.tool()
    async def say(call_id: str, text: str, ctx: Context, listen: bool = True, listen_timeout_seconds: int = 30) -> dict:
        """Speak `text` to the user on an answered call and (by default) wait for their reply. Keep it short and
        conversational. Returns status: reply (text, interrupted, spoken_text: what the user said, whether they cut you
        off, and the part of your text they actually heard), silence (the user said nothing for listen_timeout_seconds),
        spoken (when listen is false), dropped (this say was discarded because the user interrupted an earlier one) or
        ended (reason: user_hung_up, agent_hung_up, connection_lost, hold_timeout, agent_disconnected)."""
        try:
            return await gw.say(call_id, text, listen, listen_timeout_seconds, progress=_progress(ctx))
        except ToolFailure as e:
            raise ToolError(str(e))

    @mcp.tool()
    async def hangup(call_id: str) -> dict:
        """End the call. Returns {status: "ended", reason}."""
        try:
            return await gw.hangup(call_id)
        except ToolFailure as e:
            raise ToolError(str(e))

    @mcp.tool()
    async def leave_message(call_id: str, text: str) -> dict:
        """After call_user returned declined or replied_with_message (can_leave_message true), leave one text message
        (up to 1000 plain characters) within 10 minutes. Returns status: sent, not_allowed, already_left, expired,
        rate_limited (at most 10 messages an hour) or error."""
        return await gw.leave_message(call_id, text)

    @mcp.tool()
    async def start_pairing() -> dict:
        """Start pairing a new phone. Returns pairing_link {link, app_link, text_code, expires_at}: show the link to the
        user (it opens Switchboard on their phone) or the text code to type in. Returns rate_limited if called again
        within a minute."""
        try:
            r = await gw.new_pairing(enforce_rate=True)
        except Exception as e:
            return {"status": "error", "message": f"could not start pairing: {e}"}
        if r.get("status") == "rate_limited":
            return r
        return {"pairing_link": {"link": r["link"], "app_link": r["app_link"], "text_code": r["text_code"], "expires_at": r["expires_at"]}}

    return mcp


class BearerAuth:
    """Pure ASGI middleware: reject requests without a configured bearer token (X5) and turn a closing MCP
    session (DELETE /mcp) into agent_disconnected for that session's calls."""

    def __init__(self, app, tokens: list[str], gw: Gateway):
        self.app, self.tokens, self.gw = app, [t.encode() for t in tokens], gw

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        headers = {k.decode().lower(): v.decode() for k, v in scope["headers"]}
        tok = headers.get("authorization", "")
        tok = tok[7:] if tok.startswith("Bearer ") else ""
        if not any(hmac.compare_digest(tok.encode(), t) for t in self.tokens):
            return await JSONResponse({"error": "unauthorized"}, status_code=401, headers={"WWW-Authenticate": "Bearer"})(scope, receive, send)
        if scope["method"] == "DELETE" and headers.get("mcp-session-id"):
            await self.gw.release_owner(headers["mcp-session-id"])
        return await self.app(scope, receive, send)


async def serve_mcp(gw: Gateway, host: str, port: int, tokens: list[str]) -> None:
    if not tokens:
        raise SystemExit("mcp.tokens is empty: set at least one bearer token in gateway.toml (or SB_MCP_TOKENS)")
    mcp = build_mcp(gw, host, port)
    app = BearerAuth(mcp.streamable_http_app(), tokens, gw)
    server = uvicorn.Server(uvicorn.Config(app, host=host, port=port, log_level="warning", lifespan="on"))
    await server.serve()
