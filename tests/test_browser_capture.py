from __future__ import annotations

import json
import threading
import time
import unittest
import urllib.error
import urllib.request
from dataclasses import dataclass

from bridge.browser_capture import (
    BrowserCaptureService,
    CaptureRequestError,
    create_server,
    extension_origin,
    validate_capture_payload,
)


EXTENSION_ID = "a" * 32
ORIGIN = extension_origin(EXTENSION_ID)


@dataclass
class FakeDelivery:
    delivery_status: str = "delivered"
    parse_status: str = "unverified"
    detail: str = "test receiver accepted text"


class RecordingReceiver:
    def __init__(self):
        self.payloads = []
        self.lock = threading.Lock()

    def submit_text(self, text, expected_language, *, parse_timeout=0):
        with self.lock:
            self.payloads.append((text, expected_language))
        return FakeDelivery()


def payload(text, *, event_id="e1", is_snapshot=True):
    return {
        "event_id": event_id,
        "timestamp": time.time(),
        "application_id": "https://example.test",
        "raw_text": text,
        "content_id": "block-1",
        "language_hint": "zh-CN",
        "visibility_id": "tab-1:block-1",
        "is_snapshot": is_snapshot,
    }


class BrowserCaptureValidationTests(unittest.TestCase):
    def test_payload_becomes_shared_capture_event_without_trusting_source_fields(self):
        value = payload("这是一个测试句子。")
        value["source"] = "forged"
        value["application_id"] = "https://example.test/ignored?query=1"
        value["application_id"] = "https://example.test"
        event = validate_capture_payload(json.dumps(value, ensure_ascii=False).encode())
        self.assertEqual(event.raw_text, "这是一个测试句子。")
        self.assertEqual(event.source, "browser-dom")
        self.assertEqual(event.language_hint, "zh-CN")
        self.assertTrue(event.is_snapshot)

    def test_empty_snapshot_is_allowed_only_for_visibility_end(self):
        event = validate_capture_payload(json.dumps(payload("", is_snapshot=True)).encode())
        self.assertEqual(event.raw_text, "")
        value = payload("", is_snapshot=False)
        with self.assertRaises(CaptureRequestError):
            validate_capture_payload(json.dumps(value).encode())

    def test_rejects_invalid_origin_fields_and_oversize_text(self):
        cases = []
        value = payload("text")
        value["application_id"] = "file:///etc/passwd"
        cases.append(value)
        value = payload("text")
        value["timestamp"] = float("nan")
        cases.append(value)
        value = payload("x" * 10_001)
        cases.append(value)
        for item in cases:
            with self.subTest(item=item):
                with self.assertRaises(CaptureRequestError):
                    validate_capture_payload(json.dumps(item).encode())
        with self.assertRaises(ValueError):
            extension_origin("z" * 32)


class BrowserCaptureHttpTests(unittest.TestCase):
    def setUp(self):
        self.receiver = RecordingReceiver()
        self.service = BrowserCaptureService(
            language="zh", receiver=self.receiver, stable_ms=0,
            min_submission_interval=0,
        )
        self.server = create_server("127.0.0.1", 0, extension_id=EXTENSION_ID, service=self.service)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.endpoint = f"http://127.0.0.1:{self.server.server_port}/v1/capture"

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.service.close()

    def send(self, item, *, origin=ORIGIN, fetch_site="cross-site", content_type="application/json"):
        request = urllib.request.Request(
            self.endpoint,
            data=json.dumps(item, ensure_ascii=False).encode("utf-8"),
            headers={
                "Origin": origin,
                "Sec-Fetch-Site": fetch_site,
                "Content-Type": content_type,
                "X-Migaku-Bridge": "v1",
            },
            method="POST",
        )
        return urllib.request.urlopen(request, timeout=2)

    def test_only_configured_extension_origin_can_submit(self):
        with self.assertRaises(urllib.error.HTTPError) as caught:
            self.send(payload("这是测试文本。"), origin="https://attacker.test")
        self.assertEqual(caught.exception.code, 403)
        caught.exception.close()
        self.assertEqual(self.receiver.payloads, [])

    def test_target_text_flows_through_shared_filter_and_stabilizer(self):
        for index in range(2):
            value = payload("这是一个测试句子。", event_id=f"zh-{index}")
            with self.send(value) as response:
                result = json.loads(response.read())
                self.assertEqual(response.status, 202)
                self.assertEqual(result["language"], "zh")
        self.assertTrue(self.service.runner.wait_until_idle(timeout=2))
        self.assertEqual(self.receiver.payloads, [("这是一个测试句子。", "zh")])

    def test_english_is_filtered_before_delivery(self):
        for index in range(2):
            value = payload("This is an English paragraph.", event_id=f"en-{index}")
            with self.send(value) as response:
                json.loads(response.read())
        self.assertTrue(self.service.runner.wait_until_idle(timeout=0.2))
        self.assertEqual(self.receiver.payloads, [])

    def test_accepts_json_preflight_only_from_configured_extension(self):
        request = urllib.request.Request(
            self.endpoint,
            headers={
                "Origin": ORIGIN,
                "Access-Control-Request-Method": "POST",
                "Access-Control-Request-Headers": "content-type,x-migaku-bridge",
            },
            method="OPTIONS",
        )
        with urllib.request.urlopen(request, timeout=2) as response:
            self.assertEqual(response.status, 204)
            self.assertEqual(response.headers["Access-Control-Allow-Origin"], ORIGIN)


if __name__ == "__main__":
    unittest.main()
