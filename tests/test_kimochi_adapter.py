from __future__ import annotations

import json
import math
import unittest
from unittest.mock import patch

from bridge.kimochi_adapter import to_capture_event, translate_lines
from bridge.core import Processor


class KimochiAdapterTests(unittest.TestCase):
    def test_scan_maps_raw_ocr_event_to_capture_event(self):
        event = to_capture_event({
            "event": "scan", "id": 41, "at": 1_700_000_000_250,
            "engine": "paddleocr", "text": "今日はいい天気です。",
        })
        self.assertEqual(event.event_id, "41")
        self.assertEqual(event.timestamp, 1_700_000_000.25)
        self.assertEqual(event.source, "kimochi:scan:paddleocr")
        self.assertTrue(event.is_snapshot)
        self.assertIsNone(event.content_id)
        self.assertEqual(event.visibility_id, "kimochi:scan:paddleocr")

    def test_source_identity_survives_ocr_engine_changes(self):
        paddle = to_capture_event({
            "event": "scan", "id": 41, "at": 1_700_000_000_250,
            "engine": "paddleocr", "text": "今日はいい天気です。",
        }, selected_source_id="window-7")
        oneocr = to_capture_event({
            "event": "scan", "id": 42, "at": 1_700_000_000_850,
            "engine": "oneocr", "text": "今日はいい天気です。",
        }, selected_source_id="window-7")
        self.assertEqual(paddle.visibility_id, oneocr.visibility_id)
        self.assertEqual(paddle.visibility_id, "kimochi:source:window-7")

    def test_forwards_finalized_hook_and_ocr_log_but_skips_clipboard_lines(self):
        hook = to_capture_event({
            "event": "line", "id": 5, "timestamp": 9000, "session": "s1",
            "source": "hook", "text": "もう行きます。",
        })
        self.assertEqual(hook.source, "kimochi:line:hook")
        self.assertEqual(hook.application_id, "kimochi:session:s1")
        ocr = to_capture_event({"event": "line", "id": 6, "source": "ocr", "text": "Bonjour."})
        self.assertEqual(ocr.source, "kimochi:line:ocr")
        self.assertTrue(ocr.is_final)
        self.assertIsNone(to_capture_event({"event": "line", "id": 7, "source": "clipboard", "text": "user copy"}))

    def test_can_opt_into_additional_line_sources_without_losing_hooks(self):
        payload = {"event": "line", "id": 9, "source": "websocket", "text": "Bonjour."}
        self.assertIsNone(to_capture_event(payload))
        event = to_capture_event(payload, include_line_sources={"hook", "websocket"})
        self.assertEqual(event.raw_text, "Bonjour.")

    def test_non_finite_source_timestamps_fall_back_to_capture_time(self):
        for bad_timestamp in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(timestamp=bad_timestamp), patch("bridge.kimochi_adapter.time.time", return_value=1234.5):
                event = to_capture_event({
                    "event": "scan", "id": "bad-clock", "at": bad_timestamp,
                    "engine": "test", "text": "今日はいい天気です。",
                })
            self.assertEqual(event.timestamp, 1234.5)
            self.assertTrue(math.isfinite(event.timestamp))

    def test_stream_ignores_malformed_unknown_and_empty_hook_events_but_keeps_empty_scan_snapshot(self):
        lines = [
            "not json",
            json.dumps({"event": "status", "text": "ignore"}),
            json.dumps({"event": "scan", "id": 0, "at": 900, "engine": "x", "text": "  "}),
            json.dumps({"event": "line", "id": 2, "source": "hook", "text": "  "}),
            json.dumps({"event": "scan", "id": 1, "at": 1000, "engine": "x", "text": "中文句子。"}),
        ]
        events = list(translate_lines(lines))
        self.assertEqual([event.raw_text for event in events], ["  ", "中文句子。", ""])
        self.assertTrue(events[-1].is_snapshot)
        self.assertEqual(events[-1].visibility_id, events[-2].visibility_id)

    def test_translated_scan_events_enter_shared_stabilization_and_filter_pipeline(self):
        lines = [
            json.dumps({"event": "scan", "id": 1, "at": 1000, "engine": "x", "text": "今天我们去学校。"}),
            json.dumps({"event": "scan", "id": 2, "at": 1600, "engine": "x", "text": "今天我们去学校。"}),
        ]
        with Processor("zh", stable_ms=500) as processor:
            decisions = [decision for event in translate_lines(lines)
                         for decision in processor.process(event)]
            self.assertEqual([decision.reason for decision in decisions], ["stabilizing", "queued"])
            self.assertEqual(processor.queued()[0]["text"], "今天我们去学校。")

    def test_finalized_auto_ocr_log_line_joins_french_wrap_and_queues_immediately(self):
        payload = {"event": "line", "id": "line-1", "timestamp": 1000,
                   "session": "synthetic", "source": "ocr",
                   "text": "Aujourd'hui, je voudrais aller à la\nbibliothèque."}
        with Processor("fr", stable_ms=10_000) as processor:
            event = to_capture_event(payload)
            decisions = processor.process(event)
            self.assertEqual([d.text for d in decisions if d.accepted],
                             ["Aujourd'hui, je voudrais aller à la bibliothèque."])
            self.assertEqual(processor.queued()[0]["text"],
                             "Aujourd'hui, je voudrais aller à la bibliothèque.")

    def test_finalized_ocr_line_suppresses_parallel_scan_event(self):
        line = {"event": "line", "id": "line-1", "timestamp": 1000,
                "session": "synthetic", "source": "ocr", "text": "今日は図書館へ行きます。"}
        scan = {"event": "scan", "id": 2, "at": 1100, "engine": "ppocr",
                "text": "今日は図書館へ行きます。"}
        with Processor("ja", stable_ms=10_000) as processor:
            finalized = processor.process(to_capture_event(line))[0]
            parallel = processor.process(to_capture_event(scan))[0]
            self.assertTrue(finalized.accepted)
            self.assertEqual(finalized.reason, "queued_final")
            self.assertEqual(parallel.reason, "duplicate_queued")
            self.assertEqual(len(processor.queued()), 1)

    def test_empty_scan_snapshot_closes_visibility_for_duplicate_lifecycle(self):
        snapshots = [
            {"event": "scan", "id": 1, "at": 1000, "engine": "x", "text": "今天我们去学校。"},
            {"event": "scan", "id": 2, "at": 1800, "engine": "x", "text": "今天我们去学校。"},
            {"event": "scan", "id": 3, "at": 3000, "engine": "x", "text": ""},
        ]
        with Processor("zh", stable_ms=500) as processor:
            decisions = [processor.process(event)[0] if event.raw_text else processor.process(event)
                         for event in translate_lines(map(json.dumps, snapshots))]
            self.assertEqual(decisions[0].reason, "stabilizing")
            self.assertEqual(decisions[1].reason, "queued")
            self.assertEqual(decisions[2], [])

    def test_source_events_scope_scans_and_close_previous_visibility_without_window_names(self):
        lines = [
            json.dumps({"event": "source", "at": 1000,
                        "source": {"sourceId": "opaque-1", "type": "window",
                                   "name": "Private title", "appName": "Private app"}}),
            json.dumps({"event": "scan", "id": 1, "at": 1100, "engine": "x", "text": "今日は晴れです。"}),
            json.dumps({"event": "source", "at": 2000,
                        "source": {"sourceId": "opaque-2", "type": "display",
                                   "name": "Another private title"}}),
            json.dumps({"event": "scan", "id": 2, "at": 2100, "engine": "x", "text": "Bonjour."}),
            json.dumps({"event": "source", "at": 3000, "source": None}),
        ]
        events = list(translate_lines(lines))
        self.assertEqual(len(events), 4)
        self.assertEqual(events[0].visibility_id, "kimochi:source:opaque-1")
        self.assertEqual(events[0].application_id, "kimochi:source:opaque-1")
        self.assertEqual(events[1].raw_text, "")
        self.assertEqual(events[1].visibility_id, events[0].visibility_id)
        self.assertEqual(events[2].visibility_id, "kimochi:source:opaque-2")
        self.assertEqual(events[3].raw_text, "")
        self.assertEqual(events[3].visibility_id, events[2].visibility_id)
        self.assertNotIn("Private", repr(events))


if __name__ == "__main__":
    unittest.main()
