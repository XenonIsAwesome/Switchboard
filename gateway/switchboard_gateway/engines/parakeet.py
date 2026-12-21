"""NVIDIA Parakeet speech-to-text through sherpa-onnx (S4). GPU when available, CPU otherwise."""
from __future__ import annotations

import glob
import os

import numpy as np


def _provider(device: str) -> str:
    if device == "cpu":
        return "cpu"
    try:
        import onnxruntime as ort
        has_cuda = "CUDAExecutionProvider" in ort.get_available_providers()
    except Exception:
        has_cuda = False
    if device == "cuda" and not has_cuda:
        raise RuntimeError("stt.device = cuda but no CUDA onnxruntime provider is available")
    return "cuda" if has_cuda else "cpu"


class ParakeetSTT:
    def __init__(self, model_dir: str, device: str = "auto", threads: int = 4):
        import sherpa_onnx  # optional dependency: pip install 'switchboard-gateway[speech]'

        def pick(pattern: str) -> str:
            m = sorted(glob.glob(os.path.join(model_dir, pattern)))
            if not m:
                raise FileNotFoundError(f"{pattern} not found in {model_dir}; run scripts/fetch-models.sh")
            return m[0]

        self._r = sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=pick("encoder*.onnx"), decoder=pick("decoder*.onnx"), joiner=pick("joiner*.onnx"),
            tokens=pick("tokens.txt"), num_threads=threads, sample_rate=16000, feature_dim=80,
            decoding_method="greedy_search", model_type="nemo_transducer", provider=_provider(device))

    def transcribe(self, pcm16k: np.ndarray) -> str:
        s = self._r.create_stream()
        s.accept_waveform(16000, (pcm16k.astype(np.float32) / 32768.0))
        self._r.decode_stream(s)
        return s.result.text.strip()
