import unittest
import sqlite3
import tempfile
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch

from bridge.android_delivery import send_command, submit_text
from bridge.core import CaptureEvent, DuplicatePolicy, Processor, classify_segment, normalize, segment_text


class FilteringTests(unittest.TestCase):
    def test_language_specific_text(self):
        cases = [
            ("今天我们去学校。", "zh", True),
            ("繁體中文測試", "zh", True),
            ("English navigation and article", "zh", False),
            ("私は新しい本を読みます。", "ja", True),
            ("東京", "ja", False),  # Han-only must stay ambiguous in strict mode.
            ("東京", "zh", False),  # Han-only text stays ambiguous without contextual evidence.
            ("rendez-vous", "fr", True),
            ("Je suis très heureuse aujourd'hui.", "fr", True),
            ("This is a useful article for you.", "fr", False),
            ("C'est bon.", "fr", True),
            ("Open Settings", "fr", False),
        ]
        for text, target, expected in cases:
            with self.subTest(text=text, target=target):
                self.assertEqual(classify_segment(text, target).accepted, expected)

    def test_normalization_removes_urls_and_invisible_chars(self):
        self.assertEqual(normalize("  你好\u200b https://example.com  世界  "), "你好 世界")

    def test_inline_latin_is_preserved_in_chinese_sentence(self):
        d = classify_segment("我在 Discord 上看到消息。", "zh")
        self.assertTrue(d.accepted)
        self.assertIn("Discord", d.text)

    def test_han_only_text_is_ambiguous_for_both_chinese_and_japanese_targets(self):
        for target in ("zh", "ja"):
            decision = classify_segment("東京", target)
            self.assertFalse(decision.accepted)
            self.assertEqual(decision.reason, "rejected:ambiguous-han-only")

    def test_low_confidence_han_only_prior_never_reaches_automatic_queue(self):
        # The classifier can use a selected-language prior for a long Han-only
        # block, but it cannot distinguish Chinese from kanji-only Japanese.
        text = "東京大阪名古屋京都北海道"
        for target in ("zh", "ja"):
            with self.subTest(target=target), Processor(target, stable_ms=0) as processor:
                first = CaptureEvent("first", 100.0, "fixture", "app", text, is_final=True)
                result = processor.process(first)
                self.assertEqual(len(result), 1)
                self.assertEqual(result[0].reason, "rejected:below-minimum-confidence")
                self.assertEqual(processor.queued(), [])

    def test_automatic_delivery_confidence_threshold_is_configurable_and_validated(self):
        text = "東京大阪名古屋京都北海道"
        with Processor("ja", stable_ms=0, minimum_confidence=0.55) as processor:
            result = processor.process(CaptureEvent("final", 100.0, "fixture", "app", text,
                                                     is_final=True))
            self.assertEqual(result[0].reason, "queued_final")
        for value in (-0.1, 1.1, float("nan"), float("inf"), True):
            with self.subTest(value=value), self.assertRaises(ValueError):
                Processor("zh", minimum_confidence=value)

    def test_mixed_french_english_is_split_before_processing(self):
        text = "The app showed: Bonjour, this is a test."
        spans = segment_text(text, target="fr")
        self.assertIn("Bonjour,", spans)
        self.assertIn("this", spans)

        with Processor("fr", stable_ms=100) as processor:
            processor.process(CaptureEvent("first", 100.0, "fixture", "app", text,
                                           is_snapshot=False))
            decisions = processor.process(CaptureEvent("second", 100.2, "fixture", "app", text,
                                                       is_snapshot=False))
            queued = [row["text"] for row in processor.queued()]
            self.assertEqual(queued, ["Bonjour,"])
            self.assertTrue(any(d.reason.startswith("rejected:") for d in decisions))
            self.assertNotIn("this is a test", "\n".join(queued))

    def test_known_short_french_word_survives_mixed_english_context(self):
        text = "This is a bonjour example."
        with Processor("fr", stable_ms=0) as processor:
            processor.process(CaptureEvent("first", 200.0, "fixture", "app", text,
                                           is_snapshot=False))
            processor.process(CaptureEvent("second", 200.1, "fixture", "app", text,
                                           is_snapshot=False))
            self.assertEqual([row["text"] for row in processor.queued()], ["bonjour"])

    def test_kimochi_french_ocr_soft_wrap_is_joined_before_filtering(self):
        text = ("Brave uses privacy-preserving product analytics to estimate the...\n"
                "Got itDisableLearn more　X\n"
                "Aujourd'hui, je voudrais aller à\n"
                "la bibliothèque.\n"
                "The library is open today.")
        with Processor("fr", stable_ms=100) as processor:
            first = CaptureEvent("scan-1", 500.0, "kimochi:scan:ppocr", "kimochi:active-source",
                                 text, is_snapshot=True, visibility_id="kimochi:source:fixture")
            second = CaptureEvent("scan-2", 500.2, "kimochi:scan:ppocr", "kimochi:active-source",
                                  text, is_snapshot=True, visibility_id="kimochi:source:fixture")
            processor.process(first)
            decisions = processor.process(second)
            self.assertEqual([row["text"] for row in processor.queued()],
                             ["Aujourd'hui, je voudrais aller à la bibliothèque."])
            self.assertTrue(any("English" in d.text or "library" in d.text for d in decisions if not d.accepted))

    def test_mixed_chinese_english_sends_target_span_and_preserves_embedded_name(self):
        text = "The app showed: 我在 Discord 上看到消息。"
        with Processor("zh", stable_ms=0) as processor:
            processor.process(CaptureEvent("first", 300.0, "fixture", "app", text,
                                           is_snapshot=False))
            processor.process(CaptureEvent("second", 300.1, "fixture", "app", text,
                                           is_snapshot=False))
            queued = [row["text"] for row in processor.queued()]
        self.assertEqual(queued, ["我在 Discord 上看到消息。"])
        self.assertNotIn("The app showed", "\n".join(queued))

    def test_mixed_japanese_english_sends_only_japanese_span(self):
        text = "The event is cancelled: 今日は中止です。"
        with Processor("ja", stable_ms=0) as processor:
            processor.process(CaptureEvent("first", 400.0, "fixture", "app", text,
                                           is_snapshot=False))
            processor.process(CaptureEvent("second", 400.1, "fixture", "app", text,
                                           is_snapshot=False))
            queued = [row["text"] for row in processor.queued()]
        self.assertEqual(queued, ["今日は中止です。"])
        self.assertNotIn("The event", "\n".join(queued))


class PipelineTests(unittest.TestCase):
    def processor(self, *args, **kwargs):
        processor = Processor(*args, **kwargs)
        self.addCleanup(processor.close)
        return processor

    def event(self, text, timestamp, content_id="line-1", **kwargs):
        return CaptureEvent("e", timestamp, "fixture", "game.exe", text, content_id=content_id, **kwargs)

    def test_stabilizes_before_queueing_and_dedupes(self):
        p = self.processor("ja", stable_ms=500)
        first = p.process(self.event("私は本を読みます。", 10.0))[0]
        second = p.process(self.event("私は本を読みます。", 10.6))[0]
        third = p.process(self.event("私は本を読みます。", 11.0))[0]
        duplicate = p.process(self.event("私は本を読みます。", 12.0, "new-screen"))[0]
        self.assertEqual(first.reason, "stabilizing")
        self.assertEqual(second.reason, "queued")
        self.assertEqual(third.reason, "duplicate_queued")
        self.assertEqual(duplicate.reason, "duplicate_queued")
        self.assertEqual(len(p.queued()), 1)
        self.assertEqual(p.queued()[0]["text"], "私は本を読みます。")

    def test_non_target_never_enters_queue(self):
        p = self.processor("fr")
        result = p.process(self.event("The settings are open", 1))[0]
        self.assertFalse(result.accepted)
        self.assertEqual(p.queued(), [])

    def test_duplicate_ttl_starts_after_delivery_and_requires_reappearance(self):
        policy = DuplicatePolicy(ttl_seconds=5, absence_grace_seconds=0.5)
        p = self.processor("ja", stable_ms=0, duplicate_policy=policy)
        sentence = "今日は図書館へ行きます。"
        def snapshot(text, timestamp):
            return self.event(text, timestamp, is_snapshot=True, visibility_id="foreground")

        p.process(snapshot(sentence, 1.0))
        queued = p.process(snapshot(sentence, 1.1))[0]
        self.assertEqual(queued.reason, "queued")
        self.assertTrue(p.mark_delivered(queued.digest, now=1.2))

        # Even after TTL, repeated observations of continuously visible text
        # do not create another parse request.
        p.process(snapshot(sentence, 7.0))
        held = p.process(snapshot(sentence, 7.1))[0]
        self.assertEqual(held.reason, "duplicate_waiting_for_reappearance")

        # Empty source snapshots represent a region with no readable text.
        p.process(snapshot("  ", 7.2))
        p.process(snapshot("  ", 8.0))
        p.process(snapshot(sentence, 8.1))
        returned = p.process(snapshot(sentence, 8.2))[0]
        self.assertEqual(returned.reason, "queued")

    def test_reappearance_before_ttl_does_not_unlock_static_text_after_expiry(self):
        p = self.processor("ja", stable_ms=0, duplicate_policy=DuplicatePolicy(
            ttl_seconds=5, absence_grace_seconds=0.5))
        sentence = "今日は図書館へ行きます。"
        snap = lambda text, t: self.event(text, t, is_snapshot=True, visibility_id="game-dialogue")
        p.process(snap(sentence, 1.0))
        first = p.process(snap(sentence, 1.1))[0]
        p.mark_delivered(first.digest, now=1.2)
        p.process(snap("  ", 2.0))
        p.process(snap("  ", 2.6))
        self.assertEqual(p.process(snap(sentence, 2.7))[0].reason, "duplicate_ttl")
        self.assertEqual(p.process(snap(sentence, 2.8))[0].reason, "duplicate_ttl")
        p.process(snap(sentence, 7.0))
        waiting = p.process(snap(sentence, 7.1))[0]
        self.assertEqual(waiting.reason, "duplicate_waiting_for_reappearance")
        p.process(snap("  ", 7.2))
        p.process(snap("  ", 7.8))
        p.process(snap(sentence, 7.9))
        self.assertEqual(p.process(snap(sentence, 8.0))[0].reason, "queued")

    def test_ttl_is_anchored_to_success_and_failed_delivery_is_retryable(self):
        p = self.processor("fr", stable_ms=0, duplicate_policy=DuplicatePolicy(ttl_seconds=30))
        text = "Je vous remercie beaucoup."
        p.process(self.event(text, 1.0, is_snapshot=False))
        first = p.process(self.event(text, 1.1, is_snapshot=False))[0]
        self.assertEqual(first.reason, "queued")
        self.assertTrue(p.mark_failed(first.digest))
        p.process(self.event(text, 2.0, is_snapshot=False))
        retried = p.process(self.event(text, 2.1, is_snapshot=False))[0]
        self.assertEqual(retried.reason, "queued")
        self.assertTrue(p.mark_delivered(retried.digest, now=2.2))
        p.process(self.event(text, 3.0, is_snapshot=False))
        suppressed = p.process(self.event(text, 3.1, is_snapshot=False))[0]
        self.assertEqual(suppressed.reason, "duplicate_ttl")

    def test_never_policy_and_manual_history_reset(self):
        p = self.processor("zh", stable_ms=0, duplicate_policy=DuplicatePolicy(ttl_seconds=None))
        text = "我们现在出发吧。"
        p.process(self.event(text, 1.0))
        first = p.process(self.event(text, 1.1))[0]
        p.mark_delivered(first.digest, now=1.2)
        p.process(self.event(text, 2.0))
        suppressed = p.process(self.event(text, 2.1))[0]
        self.assertEqual(suppressed.reason, "duplicate_never")
        p.clear_duplicate_history()
        p.process(self.event(text, 3.0))
        self.assertEqual(p.process(self.event(text, 3.1))[0].reason, "queued")

    def test_migrates_legacy_permanent_digest_queue(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            db_path = Path(temp_dir) / "legacy.sqlite3"
            db = sqlite3.connect(db_path)
            db.execute("CREATE TABLE queue (digest TEXT NOT NULL, language TEXT NOT NULL, text TEXT NOT NULL, first_seen REAL NOT NULL, source TEXT NOT NULL, app_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'queued', PRIMARY KEY(digest, language))")
            db.execute("INSERT INTO queue VALUES ('old-digest','fr','Bonjour.',1,'test','app','queued')")
            db.commit()
            db.close()
            p = self.processor("fr", db_path=db_path)
            self.assertEqual(p.queued()[0]["digest"], "old-digest")
            self.assertIn("queue_id", p.queued()[0])

    def test_application_scope_does_not_block_another_application(self):
        p = self.processor("ja", stable_ms=0, duplicate_policy=DuplicatePolicy(scope="application"))
        text = "今日は図書館へ行きます。"
        app_a = CaptureEvent("a", 1.0, "screen", "game-a", text)
        app_b = CaptureEvent("b", 1.0, "screen", "game-b", text)
        p.process(app_a)
        first = p.process(CaptureEvent("a2", 1.1, "screen", "game-a", text))[0]
        self.assertEqual(first.reason, "queued")
        p.process(app_b)
        second = p.process(CaptureEvent("b2", 1.1, "screen", "game-b", text))[0]
        self.assertEqual(second.reason, "queued")
        self.assertEqual(len(p.queued()), 2)

    def test_concurrent_observations_are_serialized_and_queue_once(self):
        p = self.processor("ja", stable_ms=0)
        event = self.event("今日は図書館へ行きます。", 10.0)
        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(lambda _: p.process(event)[0].reason, range(32)))
        self.assertEqual(results.count("queued"), 1)
        self.assertEqual(len(p.queued()), 1)

    def test_duplicate_policy_rejects_non_finite_timing(self):
        for value in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(value=value), self.assertRaises(ValueError):
                DuplicatePolicy(ttl_seconds=value)
            with self.subTest(absence=value), self.assertRaises(ValueError):
                DuplicatePolicy(absence_grace_seconds=value)

    def test_capture_and_processing_timestamps_must_be_finite(self):
        for bad in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(timestamp=bad), self.assertRaises(ValueError):
                CaptureEvent("bad", bad, "fixture", "app", "今天我们去学校。")
        p = self.processor("zh", stable_ms=0)
        event = self.event("今天我们去学校。", 1.0)
        for bad in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(now=bad), self.assertRaises(ValueError):
                p.process(event, now=bad)


class AndroidDeliveryTests(unittest.TestCase):
    def test_intent_command_preserves_unicode_and_multiline_payload(self):
        text = "我今天要去图书馆。\n你呢？"
        command = send_command(text)
        self.assertEqual(command[:2], ["adb", "shell"])
        self.assertIn("com.migaku.android.alpha", command[2])
        self.assertIn("text/plain", command[2])
        # The payload is one shell-quoted argument, including its newline.
        self.assertTrue(command[2].endswith("'我今天要去图书馆。\n你呢？'"))

    def test_delivery_reports_activity_handoff_not_parsing_success(self):
        completed = type("Completed", (), {"returncode": 0, "stdout": "Status: ok", "stderr": ""})()
        with patch("bridge.android_delivery.subprocess.run", return_value=completed) as run:
            result = submit_text("Bonjour, je vous remercie.", "fr")
        self.assertEqual(result.status, "activity_accepted")
        self.assertEqual(result.expected_language, "fr")
        self.assertEqual(result.parse_status, "unverified")
        self.assertIn("Bonjour, je vous remercie.", run.call_args.args[0][2])

    def test_refuses_blank_payload(self):
        with self.assertRaises(ValueError):
            send_command("  \n  ")


if __name__ == "__main__":
    unittest.main()
