"""Optional real-browser DOM-extension smoke test.

This launches Chromium/Brave with an isolated temporary profile and the local
unpacked extension. It sends one synthetic fixture page through the browser,
the loopback ingress and the shared filter to a recording receiver. It does
not touch an everyday profile or a real Migaku receiver.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from bridge.browser_capture import BrowserCaptureService, create_server, extension_origin


EXTENSION = ROOT / "browser-extension"
FIXTURE_DIR = EXTENSION / "fixtures"
CDP_PORT = 18768
INGRESS_PORT = 18767


class RecordingReceiver:
    def __init__(self):
        self.payloads = []
        self.lock = threading.Lock()

    def submit_text(self, text, expected_language, *, parse_timeout=0):
        with self.lock:
            self.payloads.append((text, expected_language))
        return type("Delivery", (), {"delivery_status": "delivered", "parse_status": "unverified"})()


class QuietFixtureHandler(SimpleHTTPRequestHandler):
    def log_message(self, _format, *args):
        pass


def require_free_port(port: int) -> None:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
            raise RuntimeError(f"required smoke-test port is already in use: {port}")
    except ConnectionRefusedError:
        # A refused loopback connection means no listener; TIME_WAIT sockets do
        # not occupy a listening port (the local server enables address reuse).
        return


def wait_json(url: str, predicate, timeout: float = 12.0):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            with urlopen(url, timeout=0.5) as response:
                last = json.loads(response.read())
            if predicate(last):
                return last
        except Exception:
            pass
        time.sleep(0.1)
    raise RuntimeError(f"timed out waiting for {url}; last response={last!r}")


def main() -> int:
    browser = os.environ.get("MIGAKU_BRIDGE_BROWSER")
    candidates = [browser] if browser else ["brave", "chromium", "chromium-browser", "google-chrome"]
    binary = next((shutil.which(path) for path in candidates if path and shutil.which(path)), None)
    if not binary:
        raise SystemExit("Install Brave/Chromium or set MIGAKU_BRIDGE_BROWSER to run this optional smoke test.")
    require_free_port(CDP_PORT)
    require_free_port(INGRESS_PORT)

    fixture_server = ThreadingHTTPServer(("127.0.0.1", 0),
                                         lambda *args, **kwargs: QuietFixtureHandler(
                                             *args, directory=str(FIXTURE_DIR), **kwargs))
    fixture_thread = threading.Thread(target=fixture_server.serve_forever, daemon=True)
    fixture_thread.start()
    receiver = RecordingReceiver()
    service = None
    ingress = None
    browser_process = None
    with tempfile.TemporaryDirectory(prefix="migaku-bridge-browser-smoke-") as profile:
        command = [
            binary, "--headless=new", "--no-sandbox", "--disable-gpu", "--no-first-run",
            "--no-default-browser-check", "--disable-background-networking",
            "--disable-component-update", "--disable-sync",
            "--remote-debugging-address=127.0.0.1", f"--remote-debugging-port={CDP_PORT}",
            f"--user-data-dir={profile}", f"--disable-extensions-except={EXTENSION}",
            f"--load-extension={EXTENSION}", "about:blank",
        ]
        try:
            browser_process = subprocess.Popen(command, stdout=subprocess.DEVNULL,
                                               stderr=subprocess.DEVNULL)
            targets = wait_json(
                f"http://127.0.0.1:{CDP_PORT}/json/list",
                lambda items: any("chrome-extension://" in item.get("url", "") for item in items),
            )
            worker_target = next(item for item in targets
                                 if item.get("type") == "service_worker" and "chrome-extension://" in item.get("url", ""))
            extension_url = worker_target["url"]
            extension_id = extension_url.split("chrome-extension://", 1)[1].split("/", 1)[0]
            receiver = RecordingReceiver()
            service = BrowserCaptureService(language="zh", receiver=receiver, stable_ms=700,
                                            min_submission_interval=0)
            ingress = create_server("127.0.0.1", INGRESS_PORT,
                                    extension_id=extension_id, service=service)
            ingress_thread = threading.Thread(target=ingress.serve_forever, daemon=True)
            ingress_thread.start()

            fixture = f"http://127.0.0.1:{fixture_server.server_port}/mixed-page.html"
            new_target = f"http://127.0.0.1:{CDP_PORT}/json/new?{quote('about:blank', safe='')}"
            with urlopen(Request(new_target, method="PUT"), timeout=3) as response:
                target = json.loads(response.read())
            cdp_script = r'''
const page = new WebSocket(process.argv[1]);
const worker = new WebSocket(process.argv[2]);
let id = 0;
const send = (ws, method, params = {}) => ws.send(JSON.stringify({id: ++id, method, params}));
let opened = 0;
function ready() {
  if (++opened !== 2) return;
  send(page, "Runtime.enable"); send(page, "Log.enable"); send(page, "Page.enable");
  send(worker, "Runtime.enable"); send(worker, "Log.enable");
  setTimeout(() => send(page, "Page.navigate", {url: process.argv[3]}), 100);
  setTimeout(() => send(page, "Runtime.evaluate", {expression: "JSON.stringify({url:location.href,visibility:document.visibilityState,first:document.querySelector('main p')?.innerText})", returnByValue:true}), 2200);
  setTimeout(() => { page.close(); worker.close(); }, 5000);
}
page.onopen = ready;
worker.onopen = ready;
for (const ws of [page, worker]) ws.onmessage = ({data}) => {
  const m = JSON.parse(data);
  if (m.method === "Runtime.exceptionThrown") console.log("CDP_EXCEPTION", m.params.exceptionDetails.text);
  if (m.method === "Runtime.consoleAPICalled") console.log("CDP_CONSOLE", m.params.type, m.params.args.map(x => x.value || "").join(" "));
  if (m.method === "Log.entryAdded" && ["error", "warning"].includes(m.params.entry.level)) console.log("CDP_LOG", m.params.entry.level, m.params.entry.text);
  if (m.id && m.result?.result?.value) console.log("PAGE_STATE", m.result.result.value);
};
'''
            diagnostic = subprocess.run(["node", "-e", cdp_script, target["webSocketDebuggerUrl"],
                                         worker_target["webSocketDebuggerUrl"], fixture],
                                        capture_output=True, text=True, timeout=7)
            if diagnostic.returncode != 0:
                raise RuntimeError(f"CDP page diagnostic failed: {diagnostic.stderr[-500:]}")
            if "PAGE_STATE" not in diagnostic.stdout:
                raise RuntimeError(f"fixture page did not load through Chromium: {diagnostic.stdout[-500:]}")

            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                with receiver.lock:
                    delivered = list(receiver.payloads)
                if delivered:
                    break
                time.sleep(0.1)
            else:
                with urlopen(f"http://127.0.0.1:{CDP_PORT}/json/list", timeout=1) as response:
                    page_state = json.loads(response.read())
                raise RuntimeError(f"the browser extension did not deliver a target-language block; cdp={diagnostic.stdout!r}; targets={page_state!r}")

            joined = "\n".join(text for text, language in delivered if language == "zh")
            if "今天我们一起去公园。" not in joined:
                raise AssertionError(f"expected visible Chinese fixture text; received {delivered!r}")
            if any(language != "zh" for _text, language in delivered):
                raise AssertionError(f"wrong-language delivery: {delivered!r}")
            if any(english in joined for english in (
                "English navigation", "English explanations", "Bonjour", "这句已由 Migaku 解析",
                "空 contenteditable", "纯文本可编辑区",
            )):
                raise AssertionError(f"unrelated page text reached the receiver: {joined!r}")
            print(f"Browser DOM smoke passed: {delivered!r}")
            print("Isolated profile only; receiver is a local recording stub, not Migaku.")
            return 0
        finally:
            if ingress is not None:
                ingress.shutdown()
                ingress.server_close()
            if service is not None:
                service.close()
            if browser_process is not None:
                browser_process.terminate()
                try:
                    browser_process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    browser_process.kill()
                    browser_process.wait(timeout=5)
            fixture_server.shutdown()
            fixture_server.server_close()
            fixture_thread.join(timeout=2)


if __name__ == "__main__":
    raise SystemExit(main())
