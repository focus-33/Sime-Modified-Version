#!/usr/bin/env python3
"""Focused tests for pruning unconfirmed readings in augment_readings.py."""
import unittest

from augment_readings import filter_unconfirmed_readings


class FilterUnconfirmedReadingsTest(unittest.TestCase):
    def test_removes_single_character_reading_without_word_evidence(self):
        rows = [("厂", "chang"), ("厂", "an"), ("冷暖", "leng'nuan")]
        char_evidence = {"厂": {"chang"}}
        phrase_evidence = {"冷暖": {"leng'nuan"}}

        kept, removed = filter_unconfirmed_readings(
            rows, char_evidence, phrase_evidence
        )

        self.assertEqual(kept, [("厂", "chang"), ("冷暖", "leng'nuan")])
        self.assertEqual(removed, [("厂", "an")])

    def test_preserves_confirmed_common_polyphonic_readings(self):
        rows = [
            ("行", "xing"), ("行", "hang"),
            ("重", "zhong"), ("重", "chong"),
            ("乐", "le"), ("乐", "yue"),
        ]
        char_evidence = {
            "行": {"xing", "hang"},
            "重": {"zhong", "chong"},
            "乐": {"le", "yue"},
        }

        kept, removed = filter_unconfirmed_readings(rows, char_evidence, {})

        self.assertEqual(kept, rows)
        self.assertEqual(removed, [])

    def test_unconfirmed_character_readings_are_all_removed(self):
        rows = [("某", "mou"), ("某", "ou")]
        kept, removed = filter_unconfirmed_readings(rows, {}, {})

        self.assertEqual(kept, [])
        self.assertEqual(removed, rows)

    def test_phrase_pronunciation_must_match_the_complete_word(self):
        rows = [
            ("坑木厂", "keng'mu'chang"),
            ("坑木厂", "keng'mu'an"),
        ]
        phrase_evidence = {"坑木厂": {"keng'mu'chang"}}

        kept, removed = filter_unconfirmed_readings(rows, {}, phrase_evidence)

        self.assertEqual(kept, [("坑木厂", "keng'mu'chang")])
        self.assertEqual(removed, [("坑木厂", "keng'mu'an")])


if __name__ == "__main__":
    unittest.main()
