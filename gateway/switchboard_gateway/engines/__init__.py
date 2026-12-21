"""Speech engines sit behind two tiny interfaces (S4): swap a voice or a language by configuration.

    class STT:  transcribe(pcm16k: np.ndarray[int16]) -> str
    class TTS:  sample_rate: int;  synthesize(text: str) -> np.ndarray   (mono, float32 or int16)
"""
from __future__ import annotations

from typing import Protocol

import numpy as np


class STT(Protocol):
    def transcribe(self, pcm16k: np.ndarray) -> str: ...


class TTS(Protocol):
    sample_rate: int

    def synthesize(self, text: str) -> np.ndarray: ...


def make_stt(cfg) -> STT:
    if cfg.stt_engine == "mock":
        from .mock import MockSTT
        return MockSTT()
    if cfg.stt_engine == "parakeet":
        from .parakeet import ParakeetSTT
        return ParakeetSTT(cfg.stt_model_dir, cfg.stt_device)
    raise ValueError(f"unknown stt engine {cfg.stt_engine!r}")


def make_tts(cfg) -> TTS:
    if cfg.tts_engine == "mock":
        from .mock import MockTTS
        return MockTTS()
    if cfg.tts_engine == "kokoro":
        from .kokoro import KokoroTTS
        return KokoroTTS(cfg.tts_model_dir, cfg.tts_voice, cfg.stt_device)
    raise ValueError(f"unknown tts engine {cfg.tts_engine!r}")
