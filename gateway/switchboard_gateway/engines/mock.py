"""Engines used by CI and development. MockTTS makes a quiet tone whose length follows the text, so
timing (playback, barge-in, hold) behaves like speech. MockSTT returns scripted text."""
from __future__ import annotations

from collections import deque

import numpy as np


class MockTTS:
    sample_rate = 24000

    def __init__(self, ms_per_char: float = 55.0, delay: float = 0.0):
        self.ms_per_char = ms_per_char
        self.delay = delay          # simulated synthesis time per sentence
        self.calls: list[str] = []

    def synthesize(self, text: str) -> np.ndarray:
        import time
        self.calls.append(text)
        if self.delay:
            time.sleep(self.delay)
        n = int(self.sample_rate * max(0.3, len(text) * self.ms_per_char / 1000))
        t = np.arange(n) / self.sample_rate
        return (0.15 * np.sin(2 * np.pi * 330 * t)).astype(np.float32)


class MockSTT:
    """`script` holds the next utterances. Tests (and the fake phone, through the test-only data channel
    message `test.script`) push the words the 'user' says; with no script it answers '(speech)'."""

    def __init__(self) -> None:
        self.script: deque[str] = deque()
        self.heard: list[int] = []   # sample counts, so tests can check what audio reached the engine

    def transcribe(self, pcm16k: np.ndarray) -> str:
        self.heard.append(len(pcm16k))
        if self.script:
            return self.script.popleft()
        return "(speech)" if len(pcm16k) else ""
