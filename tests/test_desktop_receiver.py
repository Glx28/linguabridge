from __future__ import annotations

import json
import sys
import types
import unittest
from unittest.mock import patch

from bridge.desktop_receiver import (
    DesktopMigakuReceiver,
    DesktopReceiverError,
    _validate_endpoint,
)


class FakeResponse:
    def __init__(self, payload: bytes, url: str):
        self.payload = payload
        self.url = url

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return None

    def read(self):
        return self.payload

    def geturl(self):
        return self.url


class FakeCDPWebSocket:
    def __init__(self, *, lang="zh", mode="EDIT", modal=False):
        self.state = {
            "language": lang,
            "inputText": "已有内容。",
            "inputVisible": False,
            "mode": mode,
            "toggleDisabled": False,
            "modal": modal,
            "tokenCount": 4,
            "renderedText": "已有内容。",
            "theme": "dark",
        }
        self.sent = []
        self._response = None
        self.closed = False

    def send(self, value):
        request = json.loads(value)
        self.sent.append(request)
        result = {}
        if request["method"] == "Runtime.evaluate":
            expression = request["params"]["expression"]
            if "mgk:inspect" in expression:
                result = {"result": {"type": "object", "value": dict(self.state)}}
            elif "mgk:toggle" in expression:
                if self.state["mode"] == "EDIT":
                    self.state["mode"] = "READ"
                    self.state["inputVisible"] = True
                else:
                    self.state["mode"] = "EDIT"
                    self.state["inputVisible"] = False
                    self.state["tokenCount"] += 3
                    self.state["renderedText"] = "既有内容。 新しい Migaku parsing tokens."
                result = {"result": {"type": "boolean", "value": True}}
            elif "mgk:write" in expression:
                prefix = "})("
                raw = expression.rsplit(prefix, 1)[1].rsplit(")", 1)[0]
                self.state["inputText"] = json.loads(raw)
                result = {"result": {"type": "object", "value": {"ok": True, "text": self.state["inputText"]}}}
        self._response = json.dumps({"id": request["id"], "result": result})

    def recv(self):
        response, self._response = self._response, None
        return response

    def settimeout(self, timeout):
        pass

    def close(self):
        self.closed = True


class DesktopReceiverTests(unittest.TestCase):
    def test_cdp_endpoint_requires_loopback_ipv4_and_port(self):
        self.assertEqual(_validate_endpoint("http://127.0.0.1:9224"), "http://127.0.0.1:9224")
        for endpoint in ("http://0.0.0.0:9224", "http://192.168.1.2:9224",
                         "http://localhost:9224", "https://127.0.0.1:9224",
                         "http://127.0.0.1"):
            with self.subTest(endpoint=endpoint), self.assertRaises(ValueError):
                _validate_endpoint(endpoint)

    def test_timeouts_must_be_finite(self):
        for timeout in (float("nan"), float("inf"), -float("inf"), 0):
            with self.subTest(timeout=timeout), self.assertRaises(ValueError):
                DesktopMigakuReceiver(timeout=timeout)

        fake = FakeCDPWebSocket(mode="EDIT")
        target_list = [{"type": "page", "url": "chrome-extension://test/pages/clipboard/index.html",
                        "webSocketDebuggerUrl": "ws://127.0.0.1:9224/devtools/page/test-page"}]
        response = FakeResponse(json.dumps(target_list).encode(), "http://127.0.0.1:9224/json/list")
        websocket_module = types.SimpleNamespace(create_connection=lambda *a, **k: fake)
        with patch("urllib.request.urlopen", return_value=response), patch.dict(sys.modules, {"websocket": websocket_module}):
            receiver = DesktopMigakuReceiver()
            for parse_timeout in (float("nan"), float("inf"), -float("inf"), -0.01):
                with self.subTest(parse_timeout=parse_timeout), self.assertRaises(ValueError):
                    receiver.submit_text("新しい文です。", "zh", parse_timeout=parse_timeout)

    def _submit(self, fake, *, expected="zh", timeout=0.1, pages=1):
        target_list = [{
            "type": "page",
            "url": f"chrome-extension://test-id/pages/clipboard/index.html",
            "webSocketDebuggerUrl": "ws://127.0.0.1:9224/devtools/page/test-page",
        } for _ in range(pages)]
        response = FakeResponse(json.dumps(target_list).encode(), "http://127.0.0.1:9224/json/list")
        websocket_module = types.SimpleNamespace(create_connection=lambda *a, **k: fake)
        with patch("urllib.request.urlopen", return_value=response), patch.dict(sys.modules, {"websocket": websocket_module}):
            receiver = DesktopMigakuReceiver("http://127.0.0.1:9224", timeout=timeout)
            return receiver.submit_text("新しい文です。", expected, parse_timeout=timeout)

    def test_refuses_language_mismatch_before_mutating_clipboard_page(self):
        fake = FakeCDPWebSocket(lang="fr")
        with self.assertRaisesRegex(DesktopReceiverError, "language mismatch"):
            self._submit(fake, expected="zh")
        expressions = [item.get("params", {}).get("expression", "") for item in fake.sent]
        self.assertFalse(any("mgk:toggle" in e or "mgk:write" in e for e in expressions))
        self.assertTrue(fake.closed)

    def test_refuses_visible_modal_before_mutating(self):
        fake = FakeCDPWebSocket(modal=True)
        with self.assertRaisesRegex(DesktopReceiverError, "dialog or modal"):
            self._submit(fake)
        expressions = [item.get("params", {}).get("expression", "") for item in fake.sent]
        self.assertFalse(any("mgk:toggle" in e or "mgk:write" in e for e in expressions))

    def test_refuses_ambiguous_multiple_clipboard_targets(self):
        fake = FakeCDPWebSocket()
        with self.assertRaisesRegex(DesktopReceiverError, "multiple Migaku Clipboard"):
            self._submit(fake, pages=2)
        self.assertEqual(fake.sent, [])

    def test_appends_and_reports_parse_separately(self):
        fake = FakeCDPWebSocket(mode="EDIT")
        result = self._submit(fake)
        self.assertEqual(result.delivery_status, "delivered")
        self.assertEqual(result.parse_status, "confirmed")
        self.assertEqual(result.language, "zh")
        self.assertIn("已有内容。\n新しい文です。", fake.state["inputText"])
        expressions = [item.get("params", {}).get("expression", "") for item in fake.sent]
        self.assertFalse(any("navigator.clipboard" in expression.lower() for expression in expressions))

    def test_without_wait_never_claims_parse_confirmation(self):
        fake = FakeCDPWebSocket(mode="EDIT")
        target_list = [{"type": "page", "url": "chrome-extension://test/pages/clipboard/index.html",
                        "webSocketDebuggerUrl": "ws://127.0.0.1:9224/devtools/page/test-page"}]
        response = FakeResponse(json.dumps(target_list).encode(), "http://127.0.0.1:9224/json/list")
        websocket_module = types.SimpleNamespace(create_connection=lambda *a, **k: fake)
        with patch("urllib.request.urlopen", return_value=response), patch.dict(sys.modules, {"websocket": websocket_module}):
            result = DesktopMigakuReceiver().submit_text("新しい文です。", "zh")
        self.assertEqual(result.delivery_status, "delivered")
        self.assertEqual(result.parse_status, "unverified")


if __name__ == "__main__":
    unittest.main()
