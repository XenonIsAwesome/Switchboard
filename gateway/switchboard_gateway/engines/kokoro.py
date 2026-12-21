"""Kokoro text-to-speech through sherpa-onnx (S4). GPU when available, CPU otherwise."""
from __future__ import annotations

import os

import numpy as np

# speaker ids of the kokoro-multi-lang-v1_0 model (English voices); a plain number in tts.voice is used as the id directly
VOICES = {n: i for i, n in enumerate(
    "af_alloy af_aoede af_bella af_heart af_jessica af_kore af_nicole af_nova af_river af_sarah af_sky am_adam am_echo am_eric am_fenrir am_liam "
    "am_michael am_onyx am_puck am_santa bf_alice bf_emma bf_isabella bf_lily bm_daniel bm_fable bm_george bm_lewis".split())}


class KokoroTTS:
    def __init__(self, model_dir: str, voice: str = "af_heart", device: str = "auto", threads: int = 4):
        import sherpa_onnx  # optional dependency: pip install 'switchboard-gateway[speech]'
        from .parakeet import _provider

        p = lambda n: os.path.join(model_dir, n)
        for f in ("model.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt"):
            if not os.path.exists(p(f)):
                raise FileNotFoundError(f"{p(f)} not found; run scripts/fetch-models.sh")
        cfg = sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
            kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=p("model.onnx"), voices=p("voices.bin"),
                                                           tokens=p("tokens.txt"), data_dir=p("espeak-ng-data"),
                                                           dict_dir=p("dict"), lexicon=p("lexicon-us-en.txt"), lang="en-us"),
            provider=_provider(device), num_threads=threads))
        self._tts = sherpa_onnx.OfflineTts(cfg)
        self.sample_rate = self._tts.sample_rate
        self._sid = int(voice) if voice.isdigit() else VOICES.get(voice, VOICES["af_heart"])

    def synthesize(self, text: str) -> np.ndarray:
        a = self._tts.generate(text, sid=self._sid, speed=1.0)
        return np.asarray(a.samples, dtype=np.float32)
