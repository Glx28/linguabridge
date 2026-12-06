from __future__ import annotations

import unittest
import threading
import time
from dataclasses import dataclass

from bridge.core import CaptureEvent, Processor
from bridge.desktop_bridge import DesktopBridgeRunner, create_receiver
from bridge.desktop_receiver import DesktopMigakuReceiver
from bridge.live_reader_receiver import LiveReaderReceiver


@dataclass
class FakeResult:
    delivery_status: str = "delivered"
    parse_status: str = "unverified"
    detail: str = "fake receiver"


class FakeReceiver:
    def __init__(self, *, fail: bool = False):
        self.calls = []
        self.fail = fail

    def submit_text(self, text, language, *, parse_timeout=0):
        self.calls.append((text, language, parse_timeout))
        if self.fail:
            raise RuntimeError("receiver disconnected")
        return FakeResult()


def event(text: str, stamp: float, event_id: str) -> CaptureEvent:
    return CaptureEvent(event_id, stamp, "synthetic", "game.exe", text, is_snapshot=False)


def enqueue(processor: Processor, text: str, index: int) -> None:
    processor.process(event(text, 100.0 + index, f"first-{index}"))
    decisions = processor.process(event(text, 101.0 + index, f"stable-{index}"))
    assert any(decision.reason == "queued" for decision in decisions)


class DesktopBridgeRunnerTests(unittest.TestCase):
    def test_receiver_selection_keeps_both_explicit_delivery_paths(self):
        self.assertIsInstance(create_receiver("reader", cdp="http://127.0.0.1:9224",
                                              reader_endpoint="http://127.0.0.1:18765"),
                              LiveReaderReceiver)
        self.assertIsInstance(create_receiver("clipboard", cdp="http://127.0.0.1:9224",
                                              reader_endpoint="http://127.0.0.1:18765"),
                              DesktopMigakuReceiver)
        with self.assertRaises(ValueError):
            create_receiver("other", cdp="http://127.0.0.1:9224",
                            reader_endpoint="http://127.0.0.1:18765")

    def test_shared_filter_precedes_receiver_and_delivery_is_acknowledged(self):
        with Processor("zh", stable_ms=500) as processor:
            receiver = FakeReceiver()
            runner = DesktopBridgeRunner(processor, receiver, min_submission_interval=0)
            first_decisions, first_batch = runner.handle_event(event("今天我们去学校。", 100, "1"))
            self.assertIsNone(first_batch)
            self.assertEqual(first_decisions[0]["reason"], "stabilizing")

            decisions, batch = runner.handle_event(event("今天我们去学校。", 101, "2"))
            self.assertEqual(decisions[0]["reason"], "queued")
            self.assertEqual(batch.status, "delivered")
            self.assertEqual(batch.parse_status, "unverified")
            self.assertEqual(receiver.calls, [("今天我们去学校。", "zh", 0.0)])
            self.assertEqual(processor.queued(), [])

    def test_english_never_reaches_receiver(self):
        with Processor("zh", stable_ms=0) as processor:
            receiver = FakeReceiver()
            runner = DesktopBridgeRunner(processor, receiver, min_submission_interval=0)
            runner.handle_event(event("The article explains the new feature.", 100, "1"))
            runner.handle_event(event("The article explains the new feature.", 101, "2"))
            self.assertEqual(receiver.calls, [])
            self.assertEqual(processor.queued(), [])

    def test_batches_are_bounded_by_items_and_characters(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天去学校。", 1)
            enqueue(processor, "明天去公园。", 2)
            enqueue(processor, "晚上回家。", 3)
            receiver = FakeReceiver()
            runner = DesktopBridgeRunner(processor, receiver, max_batch_items=2,
                                         max_batch_chars=40, min_submission_interval=0)
            batch = runner.drain_once()
            self.assertEqual(batch.item_count, 2)
            self.assertEqual(receiver.calls[0][0], "今天去学校。\n明天去公园。")
            self.assertEqual(len(processor.queued()), 1)
            self.assertEqual(runner.drain_once().item_count, 1)
            self.assertEqual(processor.queued(), [])

    def test_receiver_failure_is_not_acknowledged_or_recorded_as_delivered(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天去学校。", 1)
            receiver = FakeReceiver(fail=True)
            runner = DesktopBridgeRunner(processor, receiver, min_submission_interval=0)
            batch = runner.drain_once()
            self.assertEqual(batch.status, "failed")
            self.assertIn("receiver disconnected", batch.detail)
            self.assertEqual(processor.queued(), [])
            row = processor.db.execute("SELECT status FROM queue").fetchone()
            self.assertEqual(row[0], "failed")
            history_count = processor.db.execute("SELECT COUNT(*) FROM duplicate_history").fetchone()[0]
            self.assertEqual(history_count, 0)

    def test_inter_submission_interval_defers_next_batch(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天去学校。", 1)
            enqueue(processor, "明天去公园。", 2)
            clock = [0.0]
            receiver = FakeReceiver()
            runner = DesktopBridgeRunner(processor, receiver, max_batch_items=1,
                                         min_submission_interval=2, monotonic=lambda: clock[0])
            self.assertEqual(runner.drain_once().status, "delivered")
            self.assertIsNone(runner.drain_once())
            self.assertEqual(len(receiver.calls), 1)
            clock[0] = 2.0
            self.assertEqual(runner.drain_once().status, "delivered")
            self.assertEqual(len(receiver.calls), 2)

    def test_oversized_sentence_fails_explicitly_instead_of_blocking_queue(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天我们一起去学校学习中文。", 1)
            receiver = FakeReceiver()
            runner = DesktopBridgeRunner(processor, receiver, max_batch_chars=10,
                                         min_submission_interval=0)
            batch = runner.drain_once()
            self.assertEqual(batch.status, "failed")
            self.assertIn("exceeds max_batch_chars", batch.detail)
            self.assertEqual(receiver.calls, [])
            self.assertEqual(processor.queued(), [])

    def test_background_timer_drains_remainder_without_another_capture_event(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天去学校。", 1)
            enqueue(processor, "明天去公园。", 2)
            enqueue(processor, "晚上回家。", 3)
            receiver = FakeReceiver()
            completed = threading.Event()
            results = []

            def on_batch(result):
                results.append(result)
                if len(results) == 3:
                    completed.set()

            runner = DesktopBridgeRunner(processor, receiver, max_batch_items=1,
                                         min_submission_interval=0.05)
            runner.start_background_drain(on_batch)
            try:
                self.assertTrue(completed.wait(2), "timer did not drain the remaining batches")
                self.assertTrue(runner.wait_until_idle(timeout=1))
                self.assertEqual(len(receiver.calls), 3)
                self.assertEqual([result.status for result in results], ["delivered"] * 3)
                self.assertEqual(processor.queued(), [])
            finally:
                runner.stop_background_drain()

    def test_background_failure_does_not_retry_spin(self):
        with Processor("zh", stable_ms=0) as processor:
            enqueue(processor, "今天去学校。", 1)
            receiver = FakeReceiver(fail=True)
            completed = threading.Event()
            results = []
            runner = DesktopBridgeRunner(processor, receiver, min_submission_interval=0.01)
            runner.start_background_drain(lambda result: (results.append(result), completed.set()))
            try:
                self.assertTrue(completed.wait(1))
                time.sleep(0.15)
                self.assertEqual(len(receiver.calls), 1)
                self.assertEqual(len(results), 1)
                self.assertEqual(results[0].status, "failed")
                self.assertTrue(runner.wait_until_idle(timeout=0.2))
            finally:
                runner.stop_background_drain()


if __name__ == "__main__":
    unittest.main()
