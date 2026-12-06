from __future__ import annotations

import json
import threading
import unittest
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from bridge.live_reader import ReaderState, make_handler
from http.server import ThreadingHTTPServer


class LiveReaderTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.state = ReaderState()
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(cls.state))
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.base = f"http://127.0.0.1:{cls.server.server_port}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=2)

    def post(self, path: str, payload: dict):
        request = Request(self.base + path, data=json.dumps(payload, ensure_ascii=False).encode(),
                          headers={"Content-Type": "application/json"}, method="POST")
        with urlopen(request) as response:
            return json.loads(response.read())

    def setUp(self):
        with self.state.lock:
            self.state.sequence = 0
            self.state.revision = 0
            self.state.events.clear()
            self.state.feed_by_language.clear()
            self.state.acks.clear()

    def get(self, path: str):
        with urlopen(self.base + path) as response:
            return response.headers.get_content_type(), response.read()

    def test_routes_serve_language_specific_semantic_reader(self):
        with urlopen(self.base + "/read/ja") as response:
            csp = response.headers.get("Content-Security-Policy", "")
            self.assertIn("frame-ancestors 'none'", csp)
        content_type, body = self.get("/read/ja")
        self.assertEqual(content_type, "text/html")
        self.assertIn(b'<html lang="ja">', body)
        self.assertIn("Japanese · Connecting".encode(), body)
        self.assertIn(b'<header class="reader-top">', body)
        self.assertIn(b"top:max(.5rem,env(safe-area-inset-top));right:1rem", body)
        self.assertIn(b"main{margin:0 auto;padding:3.5rem 24px 4rem}", body)
        self.assertIn(b"aria-expanded=\"false\"", body)
        self.assertIn(b"statusDetails.hidden = !expanded", body)
        self.assertIn(b"id=\"reader-clear\"", body)
        self.assertIn(b"action:'clear'", body)
        self.assertIn(b"#reading-feed{width:100%;max-width:59.25rem;margin:0 auto}", body)
        self.assertIn(b"font:400 1.25rem/1.8 Inter", body)
        self.assertIn(b'<article id="reading-feed"', body)
        self.assertIn(b"p.textContent = event.text", body)
        self.assertIn(b"--bg:#0a002a", body)
        self.assertIn(b"--elevation:#202047", body)
        self.assertIn(b"--elevation-2:#2b2b60", body)
        self.assertIn(b"b272ff", body)
        self.assertIn(b"--selection-bg:#493085", body)
        self.assertIn(b"::selection{background:var(--selection-bg);color:var(--purple)}", body)
        self.assertIn(b"--selection-bg:#ede3ff", body)
        self.assertIn(b":root[data-theme=light] .reader-status{box-shadow:", body)

    def test_capture_increments_revision_and_isolated_by_language(self):
        posted = self.post("/api/capture", {"event_id": "zh-test", "language": "zh", "text": "中文句子。"})
        self.assertEqual(posted["status"], "server_accepted")
        self.assertEqual(posted["revision"], 1)
        self.assertEqual(len(self.state.snapshot("zh")["events"]), 1)
        self.assertEqual(self.state.snapshot("fr")["events"], [])

    def test_replace_append_remove_events_are_ordered_and_ack_is_not_parse(self):
        for i, payload in enumerate((
            {"event_id": "ja-1", "language": "ja", "text": "今日は晴れです。"},
            {"event_id": "ja-2", "language": "ja", "action": "replace", "text": "駅はどこですか？"},
            {"event_id": "ja-1", "language": "ja", "action": "remove"},
        ), start=1):
            posted = self.post("/api/capture", payload)
            self.assertEqual(posted["revision"], i)
        snapshot = self.state.snapshot("ja", after=1)
        self.assertEqual([e["sequence"] for e in snapshot["events"]], [2, 3])
        self.assertEqual([e["action"] for e in snapshot["events"]], ["replace", "remove"])
        ack = self.post("/api/ack", {"client_id": "test-client", "stage": "dom_inserted", "sequence": 2})
        self.assertEqual(ack["stage"], "dom_inserted")
        self.assertNotIn("parsed", ack)

    def test_new_reader_receives_only_bounded_current_feed(self):
        for index in range(45):
            self.state.publish({
                "event_id": f"item-{index}", "language": "ja", "action": "append",
                "text": f"これは第{index}文です。",
            })
        snapshot = self.state.snapshot("ja")
        self.assertEqual(snapshot["sequence"], 45)
        self.assertEqual(len(snapshot["events"]), 30)
        self.assertEqual(snapshot["events"][0]["event_id"], "item-15")
        self.assertEqual(snapshot["events"][-1]["event_id"], "item-44")

    def test_initial_feed_reconstructs_replace_and_remove_state(self):
        self.state.publish({"event_id": "old", "language": "zh", "text": "旧句子。"})
        self.state.publish({"event_id": "new", "language": "zh", "action": "replace", "text": "新句子。"})
        self.state.publish({"event_id": "gone", "language": "zh", "text": "临时句子。"})
        self.state.publish({"event_id": "gone", "language": "zh", "action": "remove"})
        snapshot = self.state.snapshot("zh")
        self.assertEqual([event["text"] for event in snapshot["events"]], ["新句子。"])
        self.assertEqual(snapshot["events"][0]["action"], "replace")

    def test_clear_erases_visible_and_retained_text_for_one_language(self):
        self.state.publish({"event_id": "zh-one", "language": "zh", "text": "中文隐私句子。"})
        self.state.publish({"event_id": "fr-one", "language": "fr", "text": "Phrase conservée."})
        before = self.state.snapshot("zh")["sequence"]

        self.post("/api/capture", {
            "event_id": "clear-zh-test", "language": "zh", "action": "clear", "text": "",
        })

        self.assertEqual(self.state.snapshot("zh")["events"], [])
        delta = self.state.snapshot("zh", after=before)
        self.assertEqual([event["action"] for event in delta["events"]], ["clear"])
        self.assertNotIn("中文隐私句子。", json.dumps(delta, ensure_ascii=False))
        self.assertEqual([event["text"] for event in self.state.snapshot("fr")["events"]], ["Phrase conservée."])

    def test_rejects_invalid_language_action_and_empty_text(self):
        for payload in (
            {"event_id": "x", "language": "en", "text": "hello"},
            {"event_id": "y", "language": "fr", "action": "append", "text": "  "},
        ):
            request = Request(self.base + "/api/capture", data=json.dumps(payload).encode(),
                              headers={"Content-Type": "application/json"}, method="POST")
            with self.assertRaises(HTTPError) as error:
                urlopen(request)
            self.assertEqual(error.exception.code, 400)
            error.exception.close()

    def test_capture_rejects_cross_origin_and_safelisted_text_plain_requests(self):
        payload = json.dumps({"event_id": "cross-site", "language": "zh", "text": "不该进入阅读器。"}).encode()
        request = Request(
            self.base + "/api/capture", data=payload,
            headers={"Content-Type": "application/json", "Origin": "http://attacker.example"},
            method="POST",
        )
        with self.assertRaises(HTTPError) as error:
            urlopen(request)
        self.assertEqual(error.exception.code, 403)
        error.exception.close()

        request = Request(
            self.base + "/api/capture", data=payload,
            headers={"Content-Type": "text/plain"}, method="POST",
        )
        with self.assertRaises(HTTPError) as error:
            urlopen(request)
        self.assertEqual(error.exception.code, 415)
        error.exception.close()
        self.assertEqual(self.state.events, [])

    def test_acknowledgment_clients_are_bounded(self):
        for index in range(140):
            self.state.acknowledge(
                f"client-{index}", {"stage": "browser_received", "sequence": index}
            )
        self.assertLessEqual(len(self.state.acks), 128)
        self.assertIn("client-139", self.state.acks)


if __name__ == "__main__":
    unittest.main()
