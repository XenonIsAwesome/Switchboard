"""Kokoro text-to-speech through sherpa-onnx (S4). GPU when available, CPU otherwise."""
from __future__ import annotations

import os
import re

import numpy as np

_WORD = re.compile(r"[A-Za-z]+(?:'[A-Za-z]+)*")
_NUMBER = re.compile(r"\d[\d,]*(?:\.\d+)?")
_ONES = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
_TENS = "_ _ twenty thirty forty fifty sixty seventy eighty ninety".split()
_SCALES = [(10**9, "billion"), (10**6, "million"), (1000, "thousand")]


def number_words(n: int) -> str:
    """123 -> "one hundred twenty three" (sherpa-onnx drops digits, so numbers are written out before synthesis)."""
    if n < 20:
        return _ONES[n]
    if n < 100:
        return _TENS[n // 10] + (" " + _ONES[n % 10] if n % 10 else "")
    if n < 1000:
        return _ONES[n // 100] + " hundred" + (" " + number_words(n % 100) if n % 100 else "")
    for size, name in _SCALES:
        if n >= size:
            return number_words(n // size) + " " + name + (" " + number_words(n % size) if n % size else "")
    return str(n)


def speak_numbers(text: str) -> str:
    def fix(m: re.Match) -> str:
        t = m.group(0).rstrip(",")
        whole, _, frac = t.partition(".")
        whole = whole.replace(",", "")
        if not whole.isdigit() or len(whole) > 12:
            return " ".join(_ONES[int(c)] for c in t if c.isdigit())
        out = number_words(int(whole))
        return out + (" point " + " ".join(_ONES[int(c)] for c in frac) if frac else "")
    return _NUMBER.sub(fix, text)


def load_known_words(*lexicon_files: str) -> set[str]:
    """The words the lexicons can pronounce (first column, lower case)."""
    known: set[str] = set()
    for f in lexicon_files:
        if os.path.exists(f):
            with open(f, encoding="utf-8") as fh:
                for line in fh:
                    w = line.split(" ", 1)[0]
                    if w:
                        known.add(w.lower())
    return known


def spell_unknown_words(text: str, known: set[str]) -> str:
    """sherpa-onnx silently drops a word that is not in the lexicon, so the listener just misses it. Spell such words out letter by letter
    ("kubectl" -> "k u b e c t l"), which the lexicon pronounces as letter names, instead of losing them. Words it knows are untouched."""
    def fix(m: re.Match) -> str:
        w = m.group(0)
        lw = w.lower()
        if lw in known:
            return w
        if lw.endswith("'s") and lw[:-2] in known:       # a possessive the lexicon lacks: say the plural if it knows it, else the bare word
            return lw[:-2] + "s" if lw[:-2] + "s" in known else lw[:-2]
        letters = [c for c in lw if c.isalpha() and c in known]
        return " ".join(letters) if letters else w
    return _WORD.sub(fix, text)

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
        # The British lexicon covers words the American one lacks (for example plurals such as "seashells"); the American entry wins.
        lexicons = [p("lexicon-us-en.txt")] + ([p("lexicon-gb-en.txt")] if os.path.exists(p("lexicon-gb-en.txt")) else [])
        self._known = load_known_words(*lexicons)
        cfg = sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
            kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=p("model.onnx"), voices=p("voices.bin"),
                                                           tokens=p("tokens.txt"), data_dir=p("espeak-ng-data"),
                                                           dict_dir=p("dict"), lexicon=",".join(lexicons), lang="en-us"),
            provider=_provider(device), num_threads=threads))
        self._tts = sherpa_onnx.OfflineTts(cfg)
        self.sample_rate = self._tts.sample_rate
        self._sid = int(voice) if voice.isdigit() else VOICES.get(voice, VOICES["af_heart"])

    def synthesize(self, text: str) -> np.ndarray:
        a = self._tts.generate(spell_unknown_words(speak_numbers(text), self._known), sid=self._sid, speed=1.0)
        return np.asarray(a.samples, dtype=np.float32)
