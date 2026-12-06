"""Loopback-only live reader feasibility server for Migaku integration tests.

This is an experiment harness, not yet a production receiver. It exposes only
synthetic or already-filtered text and uses plain text DOM insertion.
"""
from __future__ import annotations

import argparse
import json
import threading
import time
from dataclasses import dataclass, asdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlparse

LANGUAGES = {"zh", "ja", "fr"}
MAX_TEXT = 10_000
MAX_REQUEST_BYTES = MAX_TEXT * 4 + 4096
MAX_ACK_CLIENTS = 128
MAX_READER_ITEMS = 30


@dataclass(frozen=True)
class ReaderEvent:
    sequence: int
    event_id: str
    language: str
    action: str
    text: str
    created_at: float


class ReaderState:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.sequence = 0
        self.revision = 0
        self.events: list[ReaderEvent] = []
        self.feed_by_language: dict[str, list[ReaderEvent]] = {}
        self.acks: dict[str, dict[str, Any]] = {}

    def publish(self, data: dict[str, Any]) -> ReaderEvent:
        lang = data.get("language")
        action = data.get("action", "append")
        text = data.get("text", "")
        event_id = data.get("event_id")
        if lang not in LANGUAGES:
            raise ValueError("language must be zh, ja, or fr")
        if action not in {"append", "replace", "remove", "clear"}:
            raise ValueError("action must be append, replace, remove, or clear")
        if not isinstance(text, str) or len(text) > MAX_TEXT:
            raise ValueError(f"text must be a string of at most {MAX_TEXT} characters")
        if action not in {"remove", "clear"} and not text.strip():
            raise ValueError("append/replace text cannot be empty")
        if not isinstance(event_id, str) or not event_id or len(event_id) > 128:
            raise ValueError("event_id must be a non-empty string of at most 128 characters")
        with self.lock:
            if action == "clear":
                self.events = [event for event in self.events if event.language != lang]
                self.feed_by_language.pop(lang, None)
            self.sequence += 1
            self.revision += 1
            event = ReaderEvent(self.sequence, event_id, lang, action, text, time.time())
            self.events.append(event)
            self.events = self.events[-500:]
            feed = self.feed_by_language.setdefault(lang, [])
            if action == "replace":
                feed.clear()
                feed.append(event)
            elif action == "append":
                feed.append(event)
                del feed[:-MAX_READER_ITEMS]
            elif action == "remove":
                feed[:] = [item for item in feed if item.event_id != event_id]
            return event

    def snapshot(self, lang: str, after: int = 0) -> dict[str, Any]:
        with self.lock:
            return {
                "language": lang,
                "revision": self.revision,
                "sequence": self.sequence,
                # A new reader receives only the current bounded feed, rather
                # than replaying up to 500 historical events and reparsing them.
                "events": [asdict(e) for e in (
                    self.feed_by_language.get(lang, []) if after == 0
                    else [event for event in self.events
                          if event.language == lang and event.sequence > after]
                )],
            }

    def acknowledge(self, client_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        stage = payload.get("stage")
        if stage not in {"browser_received", "dom_inserted"}:
            raise ValueError("ack stage must be browser_received or dom_inserted")
        record = {"stage": stage, "sequence": payload.get("sequence"), "at": time.time()}
        with self.lock:
            client = self.acks.setdefault(client_id, {"stages": {}})
            client["stages"][stage] = record
            client["latest_stage"] = stage
            client["latest_sequence"] = payload.get("sequence")
            if len(self.acks) > MAX_ACK_CLIENTS:
                oldest = sorted(
                    self.acks,
                    key=lambda key: self.acks[key].get("stages", {}).get(
                        self.acks[key].get("latest_stage"), {}
                    ).get("at", 0),
                )[:len(self.acks) - MAX_ACK_CLIENTS]
                for old_client in oldest:
                    if old_client != client_id:
                        self.acks.pop(old_client, None)
        return record


HTML = r'''<!doctype html>
<html lang="__LANG__">
<head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Migaku live reader probe (__LANG__)</title>
<meta name="theme-color" content="#0a002a">
<style>
:root{color-scheme:dark;--bg:#0a002a;--elevation:#202047;--elevation-2:#2b2b60;--text:#fff;--secondary:rgba(255,255,255,.6);--divider:rgba(255,255,255,.19);--purple:#b272ff;--teal:#00c7a4;--rose:#fe4670;--selection-bg:#493085}
*{box-sizing:border-box}html,body{min-height:100%;margin:0;background:var(--bg);color:var(--text)}
body{font:400 1.25rem/1.8 Inter,system-ui,-apple-system,"Noto Sans SC","Noto Sans JP",sans-serif}
::selection{background:var(--selection-bg);color:var(--purple)}
main{margin:0 auto;padding:3.5rem 24px 4rem}#reading-feed{width:100%;max-width:59.25rem;margin:0 auto}
.reader-top{position:fixed;top:max(.5rem,env(safe-area-inset-top));right:1rem;z-index:4;display:flex;align-items:flex-start;gap:.2rem;pointer-events:none}
.reader-status{pointer-events:auto;display:flex;align-items:center;justify-content:center;gap:.55rem;width:2.75rem;height:2.75rem;margin:0;padding:0;border:0;border-radius:999px;background:transparent;color:var(--secondary);font-family:inherit;font-size:.8rem;font-weight:600;line-height:1.2;letter-spacing:.015em;cursor:pointer;box-shadow:none}
.reader-status[aria-expanded=true]{width:auto;min-height:2.5rem;height:auto;padding:.5rem .8rem;border:1px solid var(--divider);border-radius:999px 0 0 999px;background:rgba(43,43,96,.9);box-shadow:0 3px 12px rgba(0,0,0,.14);backdrop-filter:blur(10px);-webkit-backdrop-filter:blur(10px)}
.reader-status:focus-visible{outline:2px solid var(--purple);outline-offset:3px}
.reader-clear{pointer-events:auto;min-height:2.5rem;margin:0;padding:.45rem .75rem;border:1px solid var(--divider);border-left:0;border-radius:0 999px 999px 0;background:rgba(43,43,96,.9);color:var(--text);font-family:inherit;font-size:.75rem;font-weight:600;line-height:1.2;cursor:pointer;box-shadow:0 3px 12px rgba(0,0,0,.14);backdrop-filter:blur(10px);-webkit-backdrop-filter:blur(10px)}.reader-clear[hidden]{display:none}.reader-clear:focus-visible{outline:2px solid var(--purple);outline-offset:3px}
.reader-status__details{display:flex;align-items:center;gap:.55rem;white-space:nowrap}
.reader-status__details[hidden]{display:none}
.reader-status__language{color:var(--text)}.reader-status__dot{flex:none;width:.5rem;height:.5rem;border-radius:50%;background:var(--teal);box-shadow:0 0 0 .18rem rgba(0,199,164,.14)}
.reader-status[data-connection=reconnecting] .reader-status__dot{background:var(--rose);box-shadow:0 0 0 .18rem rgba(254,70,112,.14)}
#reading-feed p{margin:0;padding:0 0 2rem;line-height:1.8;overflow-wrap:anywhere}
#reading-feed p+p{padding-top:1rem}
:root[data-theme=light]{color-scheme:light;--bg:#fff;--elevation:#ede3ff;--elevation-2:#fff;--text:#00005a;--secondary:rgba(0,0,90,.6);--divider:rgba(0,0,90,.15);--purple:#672fc3;--teal:#00a98c;--rose:#fe4670;--selection-bg:#ede3ff}:root[data-theme=light] .reader-status{box-shadow:0 4px 12px rgba(0,0,90,.08)}
</style></head>
<body><header class="reader-top"><button type="button" id="reader-status-toggle" class="reader-status" aria-expanded="false" aria-controls="reader-status-details" aria-label="Reader status: Connecting"><span class="reader-status__dot" aria-hidden="true"></span><span class="reader-status__details" id="reader-status-details" hidden><span id="state" role="status" aria-live="polite">__LANG_LABEL__ · Connecting</span></span></button><button id="reader-clear" class="reader-clear" type="button" aria-label="Clear this language's reader text" hidden>Clear text</button></header><main><article id="reading-feed" aria-label="Captured reading text"></article></main>
<script>
(() => {
  const lang = '__LANG__', feed = document.querySelector('#reading-feed');
  const status = document.querySelector('#state');
  const statusToggle = document.querySelector('#reader-status-toggle');
  const statusDetails = document.querySelector('#reader-status-details');
  const clearButton = document.querySelector('#reader-clear');
  const languageLabel = ({zh:'Chinese',ja:'Japanese',fr:'French'})[lang] || lang;
  status.textContent = `${languageLabel} · Connecting`;
  statusToggle.addEventListener('click', () => {
    const expanded = statusToggle.getAttribute('aria-expanded') !== 'true';
    statusToggle.setAttribute('aria-expanded', String(expanded));
    statusDetails.hidden = !expanded;
    clearButton.hidden = !expanded;
  });
  clearButton.addEventListener('click', async () => {
    if (!confirm('Clear all captured text for this language from the reader?')) return;
    clearButton.disabled = true;
    try {
      const response = await fetch('/api/capture', {method:'POST',headers:{'content-type':'application/json'},
        body:JSON.stringify({language:lang,action:'clear',event_id:`clear-${lang}-${crypto.randomUUID()}`,text:''})});
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      setStatus('Cleared');
    } catch (error) {
      setStatus('Clear failed');
      status.dataset.error = error.message;
    } finally { clearButton.disabled = false; }
  });
  const setStatus = value => {
    status.textContent = `${languageLabel} · ${value}`;
    statusToggle.dataset.connection = value === 'Live' ? 'live' : 'reconnecting';
    statusToggle.setAttribute('aria-label', `Reader status: ${languageLabel}, ${value}`);
  };
  const clientId = `reader-${lang}-${crypto.randomUUID()}`;
  let lastSequence = 0;
  const ack = (stage, sequence) => fetch('/api/ack', {method:'POST',headers:{'content-type':'application/json'},
    body:JSON.stringify({client_id:clientId,stage,sequence})}).catch(()=>{});
  async function poll() {
    try {
      const response = await fetch(`/api/current?language=${lang}&after=${lastSequence}`, {cache:'no-store'});
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const snapshot = await response.json();
      const receivedSequence = Math.max(snapshot.sequence || 0, snapshot.events.length
        ? snapshot.events[snapshot.events.length - 1].sequence : lastSequence);
      ack('browser_received', receivedSequence);
      lastSequence = Math.max(lastSequence, receivedSequence);
      for (const event of snapshot.events) {
        lastSequence = Math.max(lastSequence, event.sequence);
        if (event.action === 'clear') { feed.replaceChildren(); continue; }
        if (event.action === 'replace') feed.replaceChildren();
        if (event.action === 'remove') {
          document.querySelector(`[data-capture-id="${CSS.escape(event.event_id)}"]`)?.remove();
          continue;
        }
        const p = document.createElement('p');
        p.dataset.captureId = event.event_id;
        p.dataset.sequence = String(event.sequence);
        p.textContent = event.text;
        feed.append(p);
      }
      if (snapshot.events.length) ack('dom_inserted', lastSequence);
      setStatus('Live');
      status.dataset.revision = String(snapshot.revision);
      status.dataset.sequence = String(lastSequence);
    } catch (error) {
      setStatus('Reconnecting');
      status.dataset.error = error.message;
    } finally { setTimeout(poll, 750); }
  }
  poll();
})();
</script></body></html>'''


def make_handler(state: ReaderState):
    class Handler(BaseHTTPRequestHandler):
        server_version = "MigakuLiveReaderProbe/0.1"

        def log_message(self, fmt: str, *args: Any) -> None:
            pass

        def send_json(self, value: Any, status: int = 200) -> None:
            payload = json.dumps(value, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > MAX_REQUEST_BYTES:
                raise ValueError("request body too large")
            data = json.loads(self.rfile.read(length))
            if not isinstance(data, dict):
                raise ValueError("request body must be a JSON object")
            return data

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            if parsed.path.startswith("/read/"):
                lang = parsed.path.removeprefix("/read/")
                if lang not in LANGUAGES:
                    self.send_error(404)
                    return
                labels = {"zh": "Chinese", "ja": "Japanese", "fr": "French"}
                payload = HTML.replace("__LANG__", lang).replace("__LANG_LABEL__", labels[lang]).encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Security-Policy", "default-src 'self'; script-src 'unsafe-inline'; connect-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            if parsed.path == "/api/current":
                from urllib.parse import parse_qs
                query = parse_qs(parsed.query)
                lang = query.get("language", [""])[0]
                if lang not in LANGUAGES:
                    self.send_json({"error": "language must be zh, ja, or fr"}, 400)
                    return
                try:
                    after = max(0, int(query.get("after", ["0"])[0]))
                except ValueError:
                    self.send_json({"error": "after must be an integer"}, 400)
                    return
                self.send_json(state.snapshot(lang, after))
                return
            if parsed.path == "/api/status":
                with state.lock:
                    self.send_json({"revision": state.revision, "sequence": state.sequence,
                                    "acknowledgments": state.acks})
                return
            self.send_error(404)

        def do_POST(self) -> None:
            try:
                content_type = self.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
                if content_type != "application/json":
                    self.send_json({"error": "Content-Type must be application/json"}, 415)
                    return
                origin = self.headers.get("Origin")
                if origin is not None:
                    parsed_origin = urlparse(origin)
                    expected_host = str(self.headers.get("Host", "")).lower()
                    if (parsed_origin.scheme != "http" or parsed_origin.netloc.lower() != expected_host
                            or parsed_origin.path not in {"", "/"} or parsed_origin.query
                            or parsed_origin.fragment):
                        self.send_json({"error": "cross-origin requests are not accepted"}, 403)
                        return
                fetch_site = self.headers.get("Sec-Fetch-Site")
                if fetch_site and fetch_site.lower() not in {"same-origin", "none"}:
                    self.send_json({"error": "cross-site requests are not accepted"}, 403)
                payload = self.read_json()
                if self.path == "/api/capture":
                    event = state.publish(payload)
                    with state.lock:
                        revision = state.revision
                    self.send_json({"status": "server_accepted", "revision": revision, **asdict(event)}, 201)
                elif self.path == "/api/ack":
                    client_id = payload.get("client_id")
                    if not isinstance(client_id, str) or not client_id:
                        raise ValueError("client_id is required")
                    self.send_json(state.acknowledge(client_id, payload))
                else:
                    self.send_error(404)
            except (ValueError, TypeError, json.JSONDecodeError) as exc:
                self.send_json({"error": str(exc)}, 400)

    return Handler


def serve(host: str = "127.0.0.1", port: int = 8765) -> ThreadingHTTPServer:
    if host not in {"127.0.0.1", "::1"}:
        raise ValueError("the feasibility reader must bind to loopback")
    if host == "::1":
        import socket

        class IPv6ThreadingHTTPServer(ThreadingHTTPServer):
            address_family = socket.AF_INET6

        server = IPv6ThreadingHTTPServer((host, port), make_handler(ReaderState()))
    else:
        server = ThreadingHTTPServer((host, port), make_handler(ReaderState()))
    return server


def main() -> int:
    parser = argparse.ArgumentParser(description="Loopback Migaku live-reader experiment")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    server = serve(args.host, args.port)
    print(f"Live reader: http://127.0.0.1:{server.server_port}/read/zh")
    print(f"Synthetic event example: curl -X POST http://127.0.0.1:{server.server_port}/api/capture -H 'Content-Type: application/json' -d '{{\"event_id\":\"probe-1\",\"language\":\"zh\",\"text\":\"我今天要去图书馆。\"}}'")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
