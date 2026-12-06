from __future__ import annotations

import json
import unittest
from pathlib import Path

from bridge.core import TARGET_LANGUAGES, classify_segment


CORPUS_PATH = Path(__file__).parent / "data" / "language-filter-corpus.json"


def load_cases():
    return json.loads(CORPUS_PATH.read_text(encoding="utf-8"))


class LanguageFilterCorpusTests(unittest.TestCase):
    def test_current_classifier_matches_recorded_baseline(self):
        """Keep exploratory behavior reproducible; this is not an accuracy claim."""
        cases = load_cases()
        self.assertGreaterEqual(len(cases), 25)
        for case in cases:
            self.assertEqual(set(case["baseline"]), TARGET_LANGUAGES, case["id"])
            for target in sorted(TARGET_LANGUAGES):
                with self.subTest(case=case["id"], target=target):
                    result = classify_segment(case["text"], target)
                    self.assertEqual(result.accepted, case["baseline"][target])

    def test_corpus_covers_equal_priority_languages_and_known_ambiguities(self):
        labels = {case["label"] for case in load_cases()}
        self.assertIn("zh", labels)
        self.assertIn("ja", labels)
        self.assertIn("fr", labels)
        self.assertIn("en", labels)
        self.assertIn("ambiguous_zh_ja", labels)
        self.assertIn("mixed_zh_en", labels)
        self.assertIn("mixed_ja_en", labels)
        self.assertIn("mixed_fr_en", labels)
        self.assertTrue(any(case["label"] == "fr" and case["text"] == "merci" for case in load_cases()))
        self.assertTrue(any(case["label"] == "fr" and case["text"] == "rendez-vous" for case in load_cases()))


if __name__ == "__main__":
    unittest.main()
