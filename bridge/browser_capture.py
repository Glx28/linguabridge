"""Loopback HTTP ingress for the optional Chromium DOM capture extension.

The ingress accepts only events from one configured extension origin. Events
are handed to the shared Processor and DesktopBridgeRunner; this module never
forwards raw DOM text directly to Migaku.
"""
from __future__ import annotations

import argparse
import ipaddress
import json
import math
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlsplit

from .core import CaptureEvent, DuplicatePolicy, Processor, TARGET_LANGUAGES
from .desktop_bridge import DesktopBridgeRunner, create_receiver

MAX_EVENT_BYTES = 64 * 1024
MAX_TEXT_CHARS = 10_000
_EXTENSION_ID = re.compile(r"^[a-p]{32}$")


class CaptureRequestError(ValueError):
    pass


def extension_origin(extension_id: str) -> str:
    if not _EXTENSION_ID.fullmatch(extension_id):
        raise ValueError("extension ID must be 32 lowercase Chromium ID characters a-p")
    return f"chrome-extension://{extension_id}"


def validate_capture_payload(raw: bytes) -> CaptureEvent:
    if len(raw) > MAX_EVENT_BYTES:
        raise CaptureRequestError("request body is too large")
    try:
        value = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise CaptureRequestError("body must be UTF-8 JSON") from exc
    if not isinstance(value, dict):
        raise CaptureRequestError("body must be a JSON object")

    event_id = value.get("event_id")
    timestamp = value.get("timestamp")
    raw_text = value.get("raw_text")
    application_id = value.get("application_id")
    content_id = value.get("content_id")
    language_hint = value.get("language_hint")
    visibility_id = value.get("visibility_id")
    is_snapshot = value.get("is_snapshot")
    if not isinstance(event_id, str) or not 1 <= len(event_id) <= 128:
        raise CaptureRequestError("event_id must be a non-empty string of at most 128 characters")
    if isinstance(timestamp, bool) or not isinstance(timestamp, (int, float)) or not math.isfinite(timestamp):
        raise CaptureRequestError("timestamp must be finite")
    if not isinstance(is_snapshot, bool):
        raise CaptureRequestError("is_snapshot must be a boolean")
    if not isinstance(raw_text, str) or (not raw_text.strip() and not is_snapshot) or len(raw_text) > MAX_TEXT_CHARS:
        raise CaptureRequestError("raw_text must contain 1 to 10000 characters (empty only for snapshots)")
    if not isinstance(application_id, str) or not 1 <= len(application_id) <= 255:
        raise CaptureRequestError("application_id must be a non-empty origin of at most 255 characters")
    parsed = urlsplit(application_id)
    if parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password:
        raise CaptureRequestError("application_id must be an HTTP(S) origin")
    if parsed.path not in {"", "/"} or parsed.query or parsed.fragment:
        raise CaptureRequestError("application_id must not include a path, query, or fragment")
    if not isinstance(content_id, str) or not 1 <= len(content_id) <= 256:
        raise CaptureRequestError("content_id must be a stable block identifier")
    if language_hint is not None and (not isinstance(language_hint, str) or len(language_hint) > 16):
        raise CaptureRequestError("language_hint must be short text or null")
    if not isinstance(visibility_id, str) or not 1 <= len(visibility_id) <= 512:
        raise CaptureRequestError("visibility_id must identify the browser tab surface")

    # Values such as source and snapshot state are fixed by the receiver, not
    # trusted from an extension payload.
    return CaptureEvent(
        event_id=event_id,
        timestamp=float(timestamp),
        source="browser-dom",
        application_id=application_id,
        raw_text=raw_text,
        language_hint=language_hint,
        is_snapshot=is_snapshot,
        content_id=content_id,
        visibility_id=visibility_id,
    )


class BrowserCaptureService:
    """Own the shared processing queue and reader delivery worker."""

    def __init__(self, *, language: str, receiver: Any, db_path: str = ":memory:",
                 stable_ms: int = 700, min_submission_interval: float = 1.5,
                 max_batch_chars: int = 1000, max_batch_items: int = 8):
        if language not in TARGET_LANGUAGES:
            raise ValueError(f"language must be one of {sorted(TARGET_LANGUAGES)}")
        self.processor = Processor(language, stable_ms, db_path, DuplicatePolicy())
        self.runner = DesktopBridgeRunner(
            self.processor,
            receiver,
            min_submission_interval=min_submission_interval,
            max_batch_chars=max_batch_chars,
            max_batch_items=max_batch_items,
        )
        self.runner.start_background_drain()

    def handle_event(self, event: CaptureEvent) -> list[dict[str, Any]]:
        decisions, _ = self.runner.handle_event(event)
        return decisions

    def close(self) -> None:
        self.runner.stop_background_drain(timeout=None)
        self.processor.close()


def create_server(host: str, port: int, *, extension_id: str,
                  service: BrowserCaptureService) -> ThreadingHTTPServer:
    try:
        parsed = ipaddress.ip_address(host)
    except ValueError as exc:
        raise ValueError("capture server host must be a loopback IP literal") from exc
    if not parsed.is_loopback:
        raise ValueError("capture server binds to loopback only")
    allowed_origin = extension_origin(extension_id)

    class Handler(BaseHTTPRequestHandler):
        server_version = "MigakuBrowserCapture/1"
        sys_version = ""

        def log_message(self, _format: str, *args: Any) -> None:
            # DOM text and URLs can be private; do not log request payloads or paths.
            return

        def _origin_ok(self) -> bool:
            return self.headers.get("Origin") == allowed_origin

        def do_OPTIONS(self) -> None:  # noqa: N802
            if self.path != "/v1/capture" or not self._origin_ok():
                self.send_error(403)
                return
            self.send_response(204)
            self.send_header("Access-Control-Allow-Origin", allowed_origin)
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Methods", "POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Migaku-Bridge")
            self.send_header("Access-Control-Max-Age", "600")
            self.end_headers()

        def do_POST(self) -> None:  # noqa: N802
            if self.path != "/v1/capture":
                self.send_error(404, "unknown capture endpoint")
                return
            if not self._origin_ok():
                self.send_error(403, "configured extension origin required")
                return
            fetch_site = self.headers.get("Sec-Fetch-Site")
            # Chromium currently reports `same-site` for extension fetches to
            # loopback in some builds. The exact chrome-extension Origin is
            # the authorization boundary; still reject unknown metadata values.
            if fetch_site not in {None, "same-origin", "same-site", "cross-site", "none"}:
                self.send_error(403, "unexpected Fetch Metadata site")
                return
            if self.headers.get("X-Migaku-Bridge") != "v1":
                self.send_error(403, "bridge protocol header required")
                return
            content_type = self.headers.get_content_type()
            if content_type != "application/json":
                self.send_error(415)
                return
            raw_length = self.headers.get("Content-Length")
            try:
                length = int(raw_length) if raw_length is not None else -1
            except ValueError:
                length = -1
            if not 1 <= length <= MAX_EVENT_BYTES:
                self.send_error(413 if length > MAX_EVENT_BYTES else 400)
                return
            try:
                event = validate_capture_payload(self.rfile.read(length))
                decisions = service.handle_event(event)
            except CaptureRequestError as exc:
                self.send_error(400, str(exc))
                return
            except Exception:
                self.send_error(503, "capture pipeline unavailable")
                return

            response = json.dumps({
                "status": "processed",
                "event_id": event.event_id,
                "language": service.processor.target,
                "decisions": decisions,
            }, ensure_ascii=False).encode("utf-8")
            self.send_response(202)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", allowed_origin)
            self.send_header("Vary", "Origin")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

    class Server(ThreadingHTTPServer):
        daemon_threads = True
        allow_reuse_address = True

        def server_bind(self) -> None:
            super().server_bind()
            address = ipaddress.ip_address(self.server_address[0])
            if not address.is_loopback:
                self.server_close()
                raise ValueError("refusing a non-loopback browser capture bind")

    Server.address_family = 10 if parsed.version == 6 else 2
    return Server((host, port), Handler)


def main() -> int:
    parser = argparse.ArgumentParser(description="Loopback Chromium DOM capture ingress to Migaku")
    parser.add_argument("--language", required=True, choices=sorted(TARGET_LANGUAGES))
    parser.add_argument("--extension-id", required=True,
                        help="the 32-character ID shown by chrome://extensions")
    parser.add_argument("--host", default="127.0.0.1", help="loopback IP literal only")
    parser.add_argument("--port", type=int, default=18767)
    parser.add_argument("--reader-endpoint", default="http://127.0.0.1:18765")
    parser.add_argument("--cdp", default="http://127.0.0.1:9224")
    parser.add_argument("--receiver", choices=("reader", "clipboard"), default="reader")
    parser.add_argument("--db", default="browser-capture-history.sqlite3")
    parser.add_argument("--stable-ms", type=int, default=700)
    parser.add_argument("--min-submission-interval", type=float, default=1.5)
    parser.add_argument("--max-batch-chars", type=int, default=1000)
    parser.add_argument("--max-batch-items", type=int, default=8)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("port must be between 1 and 65535")
    try:
        receiver = create_receiver(args.receiver, cdp=args.cdp, reader_endpoint=args.reader_endpoint)
        service = BrowserCaptureService(
            language=args.language, receiver=receiver, db_path=args.db,
            stable_ms=args.stable_ms, min_submission_interval=args.min_submission_interval,
            max_batch_chars=args.max_batch_chars, max_batch_items=args.max_batch_items,
        )
        server = create_server(args.host, args.port, extension_id=args.extension_id, service=service)
    except (ValueError, OSError) as exc:
        parser.error(str(exc))
    print(f"Browser DOM capture listening on http://{args.host}:{args.port}; learning language={args.language}; payloads are not logged", file=sys.stderr)
    try:
        server.serve_forever(poll_interval=0.25)
    except KeyboardInterrupt:
        pass
    finally:
        server.shutdown()
        server.server_close()
        service.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
