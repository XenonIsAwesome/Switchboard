"""Optional end to end with the REAL speech engines: the gateway speaks with Kokoro, the fake phone answers with Kokoro-made speech
through its microphone, and the gateway transcribes it with Parakeet. Needs SB_MODELS_DIR (see scripts/fetch-models.sh)."""
import asyncio
import os
from pathlib import Path

import numpy as np
import pytest
import pytest_asyncio

from conftest import World, wait_for
from switchboard_gateway.audio import to_out_rate
from switchboard_gateway.config import Config
from switchboard_gateway.manager import Gateway
from switchboard_gateway.state import State

MODELS = os.environ.get("SB_MODELS_DIR")
pytestmark = [pytest.mark.asyncio, pytest.mark.skipif(not MODELS or not (Path(MODELS) / "parakeet").exists(), reason="SB_MODELS_DIR not set")]


@pytest_asyncio.fixture
async def real_world(server, tmp_path):
    from switchboard_gateway.engines import make_stt, make_tts
    cfg = Config(server_url=server.url, gateway_token=server.bootstrap, state_dir=str(tmp_path / "gw"), stt_engine="parakeet", stt_model_dir=f"{MODELS}/parakeet",
                 tts_engine="kokoro", tts_model_dir=f"{MODELS}/kokoro", tts_voice="af_heart", stt_device=os.environ.get("SB_DEVICE", "auto"))
    tts, stt = make_tts(cfg), make_stt(cfg)
    gw = Gateway(cfg, State(cfg.state_dir), tts, stt)
    await gw.start()
    await asyncio.wait_for(gw.link.connected.wait(), 5)
    w = World(server, gw, tts, stt, tmp_path)
    yield w
    for p in w.phones:
        await p.stop()
    await gw.stop()


async def test_a_spoken_turn_with_real_speech_engines(real_world):
    w = real_world
    phone = await w.add_phone()
    task = asyncio.create_task(w.call())
    await phone.answer(await phone.wait_ring())
    call_id = (await asyncio.wait_for(task, 30))["call_id"]
    say = asyncio.create_task(w.gw.say(call_id, "The build passed and staging looks healthy. Do you want me to roll out to production?", listen_timeout_seconds=20))
    await wait_for(lambda: any(m.get("type") == "speaking" and m["state"] == "stop" for m in phone.messages), 30, what="agent finished speaking")
    assert phone.rx_voice_ms > 2000                                     # real synthesized speech reached the phone
    answer = w.tts.synthesize("Yes, go ahead and deploy it to production.")
    await phone.say_audio(to_out_rate(np.asarray(answer), w.tts.sample_rate))
    r = await asyncio.wait_for(say, 30)
    assert r["status"] == "reply" and not r["interrupted"], r
    text = r["text"].lower()
    assert "go ahead" in text and "production" in text, text
