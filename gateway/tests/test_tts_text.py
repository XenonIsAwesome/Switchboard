"""Text clean-up in front of Kokoro: words and digits the lexicon cannot say must not be silently dropped (pure functions, no models)."""
from switchboard_gateway.engines.kokoro import number_words, speak_numbers, spell_unknown_words

KNOWN = set("she sells shells the a b c d e k l t u wasn't switchboard switchboards gateway items and now run".split())


def test_known_words_are_untouched():
    assert spell_unknown_words("She sells shells, wasn't it?", KNOWN | {"it"}) == "She sells shells, wasn't it?"


def test_unknown_word_is_spelled_out():
    assert spell_unknown_words("run kubectl now", KNOWN) == "run k u b e c t l now"


def test_possessive_the_lexicon_lacks():
    assert spell_unknown_words("Switchboard's gateway", KNOWN) == "switchboards gateway"


def test_numbers():
    assert [number_words(n) for n in (0, 13, 42, 100, 123, 2025, 1_000_000)] == [
        "zero", "thirteen", "forty two", "one hundred", "one hundred twenty three", "two thousand twenty five", "one million"]
    assert speak_numbers("42 items, 1,250 and 3.14") == "forty two items, one thousand two hundred fifty and three point one four"
