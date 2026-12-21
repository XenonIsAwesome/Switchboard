"""Optional: the real speech engines (Parakeet speech-to-text, Kokoro text-to-speech) on CPU or GPU.
Run with SB_MODELS_DIR pointing at the output of scripts/fetch-models.sh; skipped otherwise (CI mocks the engines)."""
import os
import time
import wave
from pathlib import Path

import numpy as np
import pytest

MODELS = os.environ.get("SB_MODELS_DIR")
pytestmark = pytest.mark.skipif(not MODELS or not (Path(MODELS) / "parakeet").exists(), reason="SB_MODELS_DIR with the speech models is not set")


@pytest.fixture(scope="module")
def engines():
    from switchboard_gateway.engines.kokoro import KokoroTTS
    from switchboard_gateway.engines.parakeet import ParakeetSTT
    dev = os.environ.get("SB_DEVICE", "auto")
    return ParakeetSTT(f"{MODELS}/parakeet", dev), KokoroTTS(f"{MODELS}/kokoro", "af_heart", dev)


def test_parakeet_transcribes_a_recording(engines):
    stt, _ = engines
    w = wave.open(f"{MODELS}/parakeet/test_wavs/0.wav")
    pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    text = stt.transcribe(pcm).lower()
    assert "phebe" in text and "portrait" in text


def test_kokoro_speech_survives_a_round_trip_through_parakeet(engines):
    import scipy.signal as sg
    stt, tts = engines
    t0 = time.time()
    audio = tts.synthesize("The build passed and staging looks healthy. Want me to roll out to production?")
    assert len(audio) / tts.sample_rate > 3 and time.time() - t0 < 30
    pcm16 = (sg.resample_poly(audio, 16000, tts.sample_rate) * 32767).astype(np.int16)
    text = stt.transcribe(pcm16).lower()
    assert "build passed" in text and "production" in text, text
