"""Generates the audio fixtures used by the turn-taking tests (16 kHz mono WAV). Speech is stood in for by
syllable-modulated harmonic tones over faint noise, which is what an energy VAD keys on. Run once; the
files are committed so the tests read fixed audio."""
import wave
from pathlib import Path

import numpy as np

RATE = 16000
OUT = Path(__file__).parent / "fixtures"
rng = np.random.default_rng(7)


def silence(ms):
    return 0.0015 * rng.standard_normal(RATE * ms // 1000)


def speech(ms):
    t = np.arange(RATE * ms // 1000) / RATE
    env = 0.65 + 0.35 * np.sin(2 * np.pi * 4 * t)
    return 0.16 * env * (np.sin(2 * np.pi * 180 * t) + 0.6 * np.sin(2 * np.pi * 540 * t)) + 0.0015 * rng.standard_normal(len(t))


def save(name, *parts):
    x = np.concatenate(parts)
    with wave.open(str(OUT / name), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes((np.clip(x, -1, 1) * 32767).astype(np.int16).tobytes())


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    save("utterance.wav", silence(500), speech(1500), silence(1500))          # one clean turn
    save("pause_inside.wav", silence(300), speech(800), silence(500), speech(900), silence(1500))   # 500 ms pause: still one turn
    save("cough.wav", silence(500), speech(150), silence(2000))                # too short to be a turn or a barge-in
    save("blip_220.wav", silence(300), speech(220), silence(2000))             # under barge-in threshold, over min speech
    save("noise_only.wav", silence(3000))
    save("two_turns.wav", silence(300), speech(1000), silence(1200), speech(1000), silence(1200))
