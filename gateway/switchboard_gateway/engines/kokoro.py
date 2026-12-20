"""Kokoro text-to-speech through sherpa-onnx (S4). GPU when available, CPU otherwise."""
from __future__ import annotations

import os

import numpy as np

# speaker ids of the kokoro-en-v0_19 model; a plain number in tts.voice is used as the id directly
VOICES = {"af": 0, "af_bella": 1, "af_nicole": 2, "af_sarah": 3, "af_sky": 4, "am_adam": 5, "am_michael": 6,
          "bf_emma": 7, "bf_isabella": 8, "bm_george": 9, "bm_lewis": 10}


class KokoroTTS:
    def __init__(self, model_dir: str, voice: str = "af", device: str = "auto", threads: int = 4):
        import sherpa_onnx  # optional dependency: pip install 'switchboard-gateway[speech]'
        from .parakeet import _provider

        p = lambda n: os.path.join(model_dir, n)
        for f in ("model.onnx", "voices.bin", "tokens.txt"):
            if not os.path.exists(p(f)):
                raise FileNotFoundError(f"{p(f)} not found; run scripts/fetch-models.sh")
        cfg = sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
            kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=p("model.onnx"), voices=p("voices.bin"),
                                                           tokens=p("tokens.txt"), data_dir=p("espeak-ng-data")),
            provider=_provider(device), num_threads=threads))
        self._tts = sherpa_onnx.OfflineTts(cfg)
        self.sample_rate = self._tts.sample_rate
        self._sid = int(voice) if voice.isdigit() else VOICES.get(voice, 0)

    def synthesize(self, text: str) -> np.ndarray:
        a = self._tts.generate(text, sid=self._sid, speed=1.0)
        return np.asarray(a.samples, dtype=np.float32)
