from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer

from bridge.live_reader import ReaderState, make_handler


ROOT = Path(__file__).resolve().parents[1]


@unittest.skipIf(os.name == "nt", "the fake Kimochi executable uses a POSIX shebang")
class DesktopProcessIntegrationTests(unittest.TestCase):
    def test_default_auto_ocr_management_does_not_change_stdin_replay_mode(self):
        with tempfile.TemporaryDirectory(prefix="migaku-bridge-stdin-mode-") as directory:
            completed = subprocess.run(
                [
                    sys.executable, "-m", "bridge.desktop_bridge",
                    "--language", "zh", "--stdin", "--kimochi-path", "missing-kimochi",
                    "--db", str(Path(directory, "stdin.sqlite3")),
                    "--shutdown-drain-timeout", "0",
                ],
                cwd=ROOT,
                input="",
                capture_output=True,
                text=True,
                timeout=8,
                check=False,
            )
        self.assertEqual(completed.returncode, 0, completed.stderr)

    def test_spawned_kimochi_stream_is_filtered_and_delivered_to_loopback_reader(self):
        state = ReaderState()
        server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(state))
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        sentence = "我们今天一起去公园。"

        with tempfile.TemporaryDirectory(prefix="migaku-bridge-kimochi-integration-") as directory:
            tmp = Path(directory)
            fake_kimochi = tmp / "kimochi-fixture"
            auto_ocr_state = tmp / "auto-ocr.state"
            watch_count = tmp / "watch-count"
            fake_kimochi.write_text(
                "#!/usr/bin/env python3\n"
                "import json, pathlib, sys, time\n"
                f"auto_ocr_state = pathlib.Path({str(auto_ocr_state)!r})\n"
                f"watch_count = pathlib.Path({str(watch_count)!r})\n"
                "if len(sys.argv) > 1 and sys.argv[1] == 'auto-ocr':\n"
                "  operands = [arg for arg in sys.argv[2:] if arg not in ('--json', '--no-start', '--timeout', '20.0')]\n"
                "  enabled = auto_ocr_state.exists() and auto_ocr_state.read_text() == 'on'\n"
                "  if operands and operands[0] == 'on': enabled = True\n"
                "  if operands and operands[0] == 'off': enabled = False\n"
                "  auto_ocr_state.write_text('on' if enabled else 'off')\n"
                "  print(json.dumps({'autoOcr': enabled}))\n"
                "  raise SystemExit(0)\n"
                "if sys.argv[1:] != ['watch', 'scan', 'line', 'source']:\n"
                "  raise SystemExit(f'unexpected Kimochi watch args: {sys.argv[1:]}')\n"
                "session = int(watch_count.read_text()) if watch_count.exists() else 0\n"
                "watch_count.write_text(str(session + 1))\n"
                "auto_ocr_state.write_text('off')  # simulate volatile Auto OCR reset after restart\n"
                "time.sleep(0.1)\n"
                "if auto_ocr_state.read_text() != 'on': raise SystemExit('bridge did not re-enable Auto OCR')\n"
                "now = time.time_ns() // 1_000_000\n"
                "events = [\n"
                "  (0.0, {'event':'source','at':now,'source':{'sourceId':'wayland:window:50:340827','name':'synthetic fixture'}}),\n"
                "  (0.0, {'event':'scan','id':'scan-0','at':now,'engine':'fixture','text':'The English menu is open.'}),\n"
                f"  (0.1, {{'event':'scan','id':'scan-100','at':now+100,'engine':'fixture','text':{sentence!r}}}),\n"
                f"  (0.7, {{'event':'scan','id':'scan-800','at':now+800,'engine':'fixture','text':{sentence!r}}}),\n"
                "]\n"
                "for delay, payload in events:\n"
                "  time.sleep(delay)\n"
                "  print(json.dumps(payload, ensure_ascii=False), flush=True)\n",
                encoding="utf-8",
            )
            fake_kimochi.chmod(0o755)
            db_path = tmp / "integration.sqlite3"
            endpoint = f"http://127.0.0.1:{server.server_port}"
            try:
                completed = subprocess.run(
                    [
                        sys.executable, "-m", "bridge.desktop_bridge",
                        "--language", "zh",
                        "--receiver", "reader",
                        "--reader-endpoint", endpoint,
                        "--kimochi-path", str(fake_kimochi),
                        "--db", str(db_path),
                        "--stable-ms", "500",
                        "--min-submission-interval", "0",
                        "--shutdown-drain-timeout", "3",
                        "--kimochi-reconnect-min-seconds", "0.01",
                        "--kimochi-reconnect-max-seconds", "0.02",
                        "--kimochi-reconnect-limit", "1",
                    ],
                    cwd=ROOT,
                    capture_output=True,
                    text=True,
                    timeout=12,
                    check=False,
                )
                self.assertEqual(completed.returncode, 0, completed.stderr)
                feed = state.snapshot("zh")["events"]
                self.assertEqual([event["text"] for event in feed], [sentence],
                                 f"stdout={completed.stdout}\nstderr={completed.stderr}")
                self.assertEqual(state.snapshot("ja")["events"], [])
                self.assertEqual(state.snapshot("fr")["events"], [])
                output_records = [json.loads(line) for line in completed.stdout.splitlines() if line.strip()]
                self.assertTrue(any(
                    any(not decision["accepted"] for decision in row.get("decisions", []))
                    for row in output_records
                ), "expected English fixture text to be filtered before the receiver")
                self.assertEqual(auto_ocr_state.read_text(), "off",
                                 "the default session should restore Auto OCR it enabled")
                self.assertEqual(watch_count.read_text(), "2", "the bridge should reconnect once")
            finally:
                server.shutdown()
                server.server_close()
                server_thread.join(timeout=2)


if __name__ == "__main__":
    unittest.main()
