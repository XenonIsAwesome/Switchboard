import wave
from pathlib import Path

import numpy as np

from switchboard_gateway.audio import FRAME_MS, IN_FRAME, TurnDetector, split_sentences

FIX = Path(__file__).parent / "fixtures"


def run(name, **kw):
    with wave.open(str(FIX / name)) as w:
        pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    d = TurnDetector(**kw)
    events = []
    for i in range(0, len(pcm) - IN_FRAME + 1, IN_FRAME):
        for ev in d.feed(pcm[i : i + IN_FRAME]):
            events.append((ev, i // IN_FRAME * FRAME_MS))
    return events


def at(events, name):
    return [t for e, t in events if e == name]


def test_one_turn_ends_after_900ms_silence():
    ev = run("utterance.wav")
    # speech spans 500..2000 ms, so the turn must end ~900 ms later (S2)
    assert at(ev, "speech_start") and 500 <= at(ev, "speech_start")[0] <= 640
    (end,) = at(ev, "turn_end")
    assert 2900 <= end <= 2980, end


def test_barge_in_after_250ms_of_speech():
    ev = run("utterance.wav")
    (b,) = at(ev, "barge")
    assert 740 <= b <= 860, b        # onset 500 ms + 250 ms threshold (frame start times) (S5)


def test_short_sounds_are_not_turns_or_barge_ins():
    ev = run("cough.wav")
    assert at(ev, "turn_end") == [] and at(ev, "barge") == []
    assert at(run("blip_220.wav"), "barge") == []          # 220 ms < 250 ms
    assert run("noise_only.wav") == []
    assert at(run("blip_220.wav"), "turn_end")          # but 220 ms of speech is still a (short) turn


def test_pause_shorter_than_silence_timeout_stays_one_turn():
    assert len(at(run("pause_inside.wav"), "turn_end")) == 1


def test_silence_timeout_is_configurable():
    ev = run("pause_inside.wav", silence_ms=400)           # a 500 ms pause now splits the turn
    assert len(at(ev, "turn_end")) >= 1 and at(ev, "turn_end")[0] < 2000


def test_audio_of_turn_is_returned_with_preroll():
    with wave.open(str(FIX / "utterance.wav")) as w:
        pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    d = TurnDetector()
    got = None
    for i in range(0, len(pcm) - IN_FRAME + 1, IN_FRAME):
        if "turn_end" in d.feed(pcm[i : i + IN_FRAME]):
            got = d.take()
            break
    assert got is not None and 1.5 <= len(got) / 16000 <= 2.9


def test_split_sentences():
    assert split_sentences("Hello there. How are you? Fine!") == ["Hello there.", "How are you?", "Fine!"]
    long = "word " * 100
    assert all(len(s) <= 220 for s in split_sentences(long)) and "".join(split_sentences(long)).replace(" ", "")
    assert split_sentences("  ") == []
