from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class Config:
    server_url: str = "http://127.0.0.1:8080"
    public_server_url: str = ""         # the address phones use, if different from server_url (put in pairing links)
    gateway_token: str = ""            # one-time token from `switchboard-server init`; exchanged on first run
    gateway_name: str = "gateway"
    state_dir: str = "~/.switchboard-gateway"
    mcp_host: str = "127.0.0.1"
    mcp_port: int = 8765
    mcp_tokens: list[str] = field(default_factory=list)
    stt_engine: str = "parakeet"       # parakeet | mock
    stt_model_dir: str = ""
    stt_language: str = "en"
    stt_device: str = "auto"           # auto | cuda | cpu
    tts_engine: str = "kokoro"         # kokoro | mock
    tts_model_dir: str = ""
    tts_voice: str = "af_heart"
    silence_ms: int = 900              # S2
    barge_in_ms: int = 250             # S5
    hold_timeout_minutes: int = 60     # C3
    ice_extra_urls: list[str] = field(default_factory=list)


def load_config(path: str | None) -> Config:
    c = Config()
    data: dict = {}
    if path and Path(path).exists():
        with open(path, "rb") as f:
            data = tomllib.load(f)
    srv, mcp, stt, tts, call = (data.get(k, {}) for k in ("server", "mcp", "stt", "tts", "call"))
    c.server_url = srv.get("url", c.server_url)
    c.public_server_url = srv.get("public_url", c.public_server_url)
    c.gateway_token = srv.get("gateway_token", c.gateway_token)
    c.gateway_name = srv.get("name", c.gateway_name)
    c.state_dir = data.get("state_dir", c.state_dir)
    listen = mcp.get("listen", f"{c.mcp_host}:{c.mcp_port}")
    c.mcp_host, _, port = listen.rpartition(":")
    c.mcp_port = int(port)
    c.mcp_tokens = list(mcp.get("tokens", []))
    c.stt_engine = stt.get("engine", c.stt_engine)
    c.stt_model_dir = stt.get("model_dir", c.stt_model_dir)
    c.stt_language = stt.get("language", c.stt_language)
    c.stt_device = stt.get("device", c.stt_device)
    c.tts_engine = tts.get("engine", c.tts_engine)
    c.tts_model_dir = tts.get("model_dir", c.tts_model_dir)
    c.tts_voice = tts.get("voice", c.tts_voice)
    c.silence_ms = int(call.get("silence_ms", c.silence_ms))
    c.barge_in_ms = int(call.get("barge_in_ms", c.barge_in_ms))
    c.hold_timeout_minutes = int(call.get("hold_timeout_minutes", c.hold_timeout_minutes))
    # secrets and common settings can come from the environment
    c.server_url = os.environ.get("SB_SERVER_URL", c.server_url)
    c.gateway_token = os.environ.get("SB_GATEWAY_TOKEN", c.gateway_token)
    c.public_server_url = os.environ.get("SB_PUBLIC_SERVER_URL", c.public_server_url)
    if os.environ.get("SB_MCP_TOKENS"):
        c.mcp_tokens = [t for t in os.environ["SB_MCP_TOKENS"].split(",") if t]
    c.stt_engine = os.environ.get("SB_STT_ENGINE", c.stt_engine)
    c.tts_engine = os.environ.get("SB_TTS_ENGINE", c.tts_engine)
    c.state_dir = os.path.expanduser(os.environ.get("SB_STATE_DIR", c.state_dir))
    return c
