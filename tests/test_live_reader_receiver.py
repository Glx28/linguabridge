from __future__ import annotations

import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError

from bridge.live_reader import ReaderState, make_handler
from bridge.live_reader_receiver import (
    LiveReaderDeliveryError,
    LiveReaderReceiver,
    _validate_endpoint,
)


class LiveReaderReceiverTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.state = ReaderState()
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(cls.state))
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.endpoint = f"http://127.0.0.1:{cls.server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=2)

    def setUp(self):
        with self.state.lock:
            self.state.sequence = 0
            self.state.revision = 0
            self.state.events.clear()
            self.state.acks.clear()

    def test_endpoint_requires_loopback_ip_origin(self):
        self.assertEqual(_validate_endpoint("http://127.0.0.1:18765"), "http://127.0.0.1:18765")
        self.assertEqual(_validate_endpoint("http://[::1]:18765"), "http://[::1]:18765")
        for endpoint in (
            "http://localhost:18765", "http://0.0.0.0:18765", "http://192.168.1.8:18765",
            "https://127.0.0.1:18765", "http://127.0.0.1", "http://127.0.0.1:18765/api",
            "http://user@127.0.0.1:18765",
        ):
            with self.subTest(endpoint=endpoint), self.assertRaises(ValueError):
                _validate_endpoint(endpoint)

    def test_appends_exact_unicode_under_expected_language_and_does_not_claim_parse(self):
        text = "启用后可以自动解析动态追加的中文句子。"
        result = LiveReaderReceiver(self.endpoint).submit_text(text, "zh", parse_timeout=2.0)
        self.assertEqual(result.delivery_status, "delivered")
        self.assertEqual(result.parse_status, "unverified")
        self.assertEqual(result.language, "zh")
        self.assertEqual(result.appended_characters, len(text))
        self.assertEqual(result.sequence, 1)
        self.assertTrue(result.event_id.startswith("bridge-"))
        event = self.state.snapshot("zh")["events"][0]
        self.assertEqual(event["event_id"], result.event_id)
        self.assertEqual(event["text"], text)
        self.assertEqual(event["action"], "append")
        self.assertEqual(self.state.snapshot("fr")["events"], [])
        self.assertIn("Migaku parsing remain unverified", result.detail)

    def test_refuses_invalid_language_blank_text_and_bad_timeouts(self):
        receiver = LiveReaderReceiver(self.endpoint)
        for language in ("en", "", None):
            with self.subTest(language=language), self.assertRaises(ValueError):
                receiver.submit_text("Bonjour.", language)
        for text in ("", "  \n"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                receiver.submit_text(text, "fr")
        for timeout in (-1, float("inf"), float("nan")):
            with self.subTest(timeout=timeout), self.assertRaises(ValueError):
                receiver.submit_text("こんにちは。", "ja", parse_timeout=timeout)
        with self.assertRaises(ValueError):
            LiveReaderReceiver(self.endpoint, timeout=float("nan"))

    def test_server_rejection_is_not_reported_as_delivery(self):
        class RejectingHandler(BaseHTTPRequestHandler):
            def do_POST(self):
                self.send_response(400)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, fmt, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), RejectingHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            receiver = LiveReaderReceiver(f"http://127.0.0.1:{server.server_port}")
            with self.assertRaises(LiveReaderDeliveryError):
                receiver.submit_text("Je vous remercie.", "fr")
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_receiver_refuses_redirect_without_forwarding_payload(self):
        received = []

        class SinkHandler(BaseHTTPRequestHandler):
            def do_POST(self):
                received.append(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
                self.send_response(201)
                self.end_headers()

            def log_message(self, fmt, *args):
                pass

        sink = ThreadingHTTPServer(("127.0.0.1", 0), SinkHandler)
        sink_thread = threading.Thread(target=sink.serve_forever, daemon=True)
        sink_thread.start()
        location = f"http://127.0.0.1:{sink.server_port}/capture"

        class RedirectHandler(BaseHTTPRequestHandler):
            def do_POST(self):
                self.send_response(307)
                self.send_header("Location", location)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, fmt, *args):
                pass

        redirect = ThreadingHTTPServer(("127.0.0.1", 0), RedirectHandler)
        redirect_thread = threading.Thread(target=redirect.serve_forever, daemon=True)
        redirect_thread.start()
        try:
            receiver = LiveReaderReceiver(f"http://127.0.0.1:{redirect.server_port}")
            with self.assertRaises(LiveReaderDeliveryError):
                receiver.submit_text("句子", "zh")
            self.assertEqual(received, [])
        finally:
            redirect.shutdown()
            redirect.server_close()
            redirect_thread.join(timeout=2)
            sink.shutdown()
            sink.server_close()
            sink_thread.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
