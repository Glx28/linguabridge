"""Serialized Kimochi-to-Migaku desktop pipeline.

Input is either normalized CaptureEvent JSONL (``--stdin``) or the raw JSONL
stream from Kimochi's ``watch scan line source`` command. Captured text passes through
the shared Processor before it can reach the dedicated-profile Migaku receiver.
"""
from __future__ import annotations

import argparse
import json
import math
import subprocess
import sys
import threading
import time
from dataclasses import asdict, dataclass
from typing import Any, Iterable, TextIO

from .core import CaptureEvent, DuplicatePolicy, Processor, TARGET_LANGUAGES
from .kimochi_autostart import KimochiAutoOcr, KimochiAutoOcrError
from .desktop_receiver import DesktopMigakuReceiver
from .kimochi_adapter import translate_lines
from .live_reader_receiver import LiveReaderReceiver

_EMIT_LOCK = threading.Lock()


@dataclass(frozen=True)
class BatchResult:
    status: str
    queue_ids: tuple[int, ...]
    item_count: int
    characters: int
    parse_status: str | None = None
    detail: str = ""


class DesktopBridgeRunner:
    """Process capture events and deliver at most one bounded batch at a time."""

    def __init__(self, processor: Processor, receiver: Any, *,
                 max_batch_chars: int = 1000, max_batch_items: int = 8,
                 min_submission_interval: float = 1.5, parse_timeout: float = 0.0,
                 monotonic=time.monotonic):
        if not 1 <= max_batch_chars <= 10_000:
            raise ValueError("max_batch_chars must be between 1 and 10000")
        if max_batch_items < 1:
            raise ValueError("max_batch_items must be positive")
        if not math.isfinite(min_submission_interval) or min_submission_interval < 0:
            raise ValueError("min_submission_interval must be finite and non-negative")
        if not math.isfinite(parse_timeout) or parse_timeout < 0:
            raise ValueError("parse_timeout must be finite and non-negative")
        self.processor = processor
        self.receiver = receiver
        self.max_batch_chars = max_batch_chars
        self.max_batch_items = max_batch_items
        self.min_submission_interval = min_submission_interval
        self.parse_timeout = parse_timeout
        self.monotonic = monotonic
        self._next_submission = 0.0
        self._drain_lock = threading.Lock()
        self._wake = threading.Event()
        self._idle = threading.Condition()
        self._worker: threading.Thread | None = None
        self._stop = threading.Event()
        self._on_batch = None

    def handle_event(self, event: CaptureEvent) -> tuple[list[dict[str, Any]], BatchResult | None]:
        decisions = self.processor.process(event)
        output = [{"text": item.text, "accepted": item.accepted, "language": item.language,
                   "confidence": item.confidence, "reason": item.reason,
                   "digest": item.digest, "queue_id": item.queue_id} for item in decisions]
        if self._worker is not None and self._worker.is_alive():
            self._wake.set()
            return output, None
        return output, self.drain_once()

    def drain_once(self, *, force: bool = False) -> BatchResult | None:
        with self._drain_lock:
            return self._drain_once(force=force)

    def _drain_once(self, *, force: bool = False) -> BatchResult | None:
        now = self.monotonic()
        if not force and now < self._next_submission:
            return None

        rows = self.processor.queued()
        if not rows:
            return None

        selected: list[dict[str, Any]] = []
        char_count = 0
        for row in rows:
            if row["language"] != self.processor.target:
                # A corrupt/mismatched queue row must never be delivered under
                # the current Migaku language.
                self.processor.mark_failed(row["digest"], row["queue_id"])
                continue
            if len(row["text"]) > self.max_batch_chars:
                self.processor.mark_failed(row["digest"], row["queue_id"])
                return BatchResult(
                    "failed", (int(row["queue_id"]),), 1, len(row["text"]),
                    detail="one stable sentence exceeds max_batch_chars; increase the configured batch limit",
                )
            added = len(row["text"]) + (1 if selected else 0)
            if len(selected) >= self.max_batch_items or char_count + added > self.max_batch_chars:
                break
            selected.append(row)
            char_count += added
        if not selected:
            return None

        payload = "\n".join(row["text"] for row in selected)
        ids = tuple(int(row["queue_id"]) for row in selected)
        try:
            result = self.receiver.submit_text(
                payload, self.processor.target, parse_timeout=self.parse_timeout
            )
            if getattr(result, "delivery_status", None) != "delivered":
                raise RuntimeError("receiver did not confirm text handoff")
        except Exception as exc:
            # A failed attempt is not recorded as delivered and so cannot start
            # duplicate TTL. Keep a failed row visible in history; a later new
            # capture can enqueue the same sentence for another attempt.
            for row in selected:
                self.processor.mark_failed(row["digest"], row["queue_id"])
            self._next_submission = self.monotonic() + self.min_submission_interval
            return BatchResult("failed", ids, len(selected), len(payload), detail=str(exc))

        acknowledged = 0
        for row in selected:
            acknowledged += bool(self.processor.mark_delivered(
                row["digest"], queue_id=row["queue_id"]
            ))
        self._next_submission = self.monotonic() + self.min_submission_interval
        if acknowledged != len(selected):
            status = "partially_acknowledged"
        else:
            status = "delivered"
        return BatchResult(status, ids, len(selected), len(payload),
                           parse_status=getattr(result, "parse_status", "unverified"),
                           detail=getattr(result, "detail", ""))

    def start_background_drain(self, on_batch=None) -> None:
        """Start one worker that drains due batches without blocking capture.

        The worker serializes receiver calls, waits for the configured interval
        between successful or failed attempts, and stops retrying a failed row
        because that row has been moved to the Processor's failed history.
        """
        if self._worker is not None and self._worker.is_alive():
            raise RuntimeError("background drain is already running")
        self._on_batch = on_batch
        self._stop.clear()
        self._wake.set()
        self._worker = threading.Thread(target=self._background_loop,
                                        name="migaku-desktop-drain", daemon=True)
        self._worker.start()

    def stop_background_drain(self, timeout: float | None = 5.0) -> None:
        worker = self._worker
        if worker is None:
            return
        self._stop.set()
        self._wake.set()
        worker.join(timeout)
        if worker.is_alive():
            raise TimeoutError("background delivery worker did not stop in time")
        self._worker = None

    def wait_until_idle(self, timeout: float | None = None) -> bool:
        """Wait until no queued rows remain; failed rows count as settled."""
        deadline = None if timeout is None else time.monotonic() + timeout
        with self._idle:
            while self.processor.queued():
                if deadline is None:
                    self._idle.wait()
                    continue
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                self._idle.wait(remaining)
            return True

    def _background_loop(self) -> None:
        while not self._stop.is_set():
            rows = self.processor.queued()
            if not rows:
                self._wake.wait()
                self._wake.clear()
                continue

            wait_for = max(0.0, self._next_submission - self.monotonic())
            if wait_for > 0:
                self._wake.wait(wait_for)
                self._wake.clear()
                continue

            result = self.drain_once()
            if result is not None and self._on_batch is not None:
                try:
                    self._on_batch(result)
                except Exception as exc:
                    print(f"delivery status callback failed: {exc}", file=sys.stderr, flush=True)
            with self._idle:
                self._idle.notify_all()


def _capture_events(source: Iterable[str], *, kimochi: bool) -> Iterable[CaptureEvent]:
    if kimochi:
        yield from translate_lines(source)
        return
    for line in source:
        try:
            payload = json.loads(line)
            if not isinstance(payload, dict):
                continue
            yield CaptureEvent.from_dict(payload)
        except (json.JSONDecodeError, KeyError, TypeError, ValueError):
            continue


def supervised_kimochi_events(
    executable: str,
    *,
    auto_ocr: KimochiAutoOcr | None = None,
    reconnect_min_seconds: float = 0.5,
    reconnect_max_seconds: float = 15.0,
    reconnect_limit: int = 0,
    popen=subprocess.Popen,
    sleep=time.sleep,
    monotonic=time.monotonic,
) -> Iterable[CaptureEvent]:
    """Keep ambient capture alive across Kimochi watch-process restarts.

    ``reconnect_limit=0`` means unlimited reconnects. A positive limit is
    useful for bounded diagnostics and integration tests. Auto OCR is queried
    on each session, while its controller remembers the state from the first
    session and restores that state only when this generator is closed.
    """
    if not math.isfinite(reconnect_min_seconds) or reconnect_min_seconds <= 0:
        raise ValueError("reconnect_min_seconds must be finite and positive")
    if not math.isfinite(reconnect_max_seconds) or reconnect_max_seconds < reconnect_min_seconds:
        raise ValueError("reconnect_max_seconds must be finite and at least the minimum")
    if isinstance(reconnect_limit, bool) or reconnect_limit < 0:
        raise ValueError("reconnect_limit must be a non-negative integer")

    restarts = 0
    delay = reconnect_min_seconds
    while True:
        started_at = monotonic()
        process = popen(
            [executable, "watch", "scan", "line", "source"],
            stdout=subprocess.PIPE, stderr=None, text=True,
            encoding="utf-8", errors="replace", bufsize=1,
        )
        try:
            if auto_ocr is not None:
                auto_ocr.enable_for_session()
            if process.stdout is None:
                raise RuntimeError("Kimochi watch process did not expose stdout")
            yield from _capture_events(process.stdout, kimochi=True)
        finally:
            if process.stdout is not None:
                process.stdout.close()
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

        restarts += 1
        if reconnect_limit and restarts > reconnect_limit:
            break
        if monotonic() - started_at >= 60:
            delay = reconnect_min_seconds
        print(
            f"Kimochi watch stream ended; reconnecting in {delay:g}s (restart {restarts})",
            file=sys.stderr, flush=True,
        )
        sleep(delay)
        delay = min(reconnect_max_seconds, delay * 2)


def _emit(stream: TextIO, event_id: str, decisions: list[dict[str, Any]],
          batch: BatchResult | None) -> None:
    payload: dict[str, Any] = {"event_id": event_id, "decisions": decisions}
    if batch is not None:
        payload["delivery"] = asdict(batch)
    with _EMIT_LOCK:
        print(json.dumps(payload, ensure_ascii=False), file=stream, flush=True)


def create_receiver(kind: str, *, cdp: str, reader_endpoint: str) -> Any:
    if kind == "clipboard":
        return DesktopMigakuReceiver(cdp)
    if kind == "reader":
        return LiveReaderReceiver(reader_endpoint)
    raise ValueError("receiver must be clipboard or reader")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Filter Kimochi capture events, then submit bounded batches to Migaku"
    )
    parser.add_argument("--language", required=True, choices=sorted(TARGET_LANGUAGES),
                        help="learning language; with --receiver reader, ensure Migaku is set to the same language")
    parser.add_argument("--stdin", action="store_true",
                        help="read CaptureEvent JSONL from stdin instead of starting Kimochi")
    parser.add_argument("--kimochi", action="store_true",
                        help="read Kimochi watch scan line JSONL from stdin (default: start Kimochi)")
    parser.add_argument("--kimochi-path", default="kimochi")
    parser.add_argument("--no-kimochi-auto-ocr", dest="manage_kimochi_auto_ocr", action="store_false",
                        default=True,
                        help="leave Kimochi Auto OCR unchanged (for hook-only/manual capture setups)")
    parser.add_argument("--kimochi-reconnect-min-seconds", type=float, default=0.5,
                        help="minimum delay before restarting a closed Kimochi watch stream")
    parser.add_argument("--kimochi-reconnect-max-seconds", type=float, default=15.0,
                        help="maximum exponential backoff between Kimochi watch restarts")
    parser.add_argument("--kimochi-reconnect-limit", type=int, default=0,
                        help="maximum restarts (0 means keep monitoring until stopped; useful for diagnostics)")
    parser.add_argument("--cdp", default="http://127.0.0.1:9224",
                        help="loopback CDP endpoint for a dedicated Migaku-enabled Chromium profile")
    parser.add_argument("--receiver", choices=("reader", "clipboard"), default="reader",
                        help="reader appends to the themed loopback page; clipboard uses CDP and checks Migaku's selected language")
    parser.add_argument("--reader-endpoint", default="http://127.0.0.1:18765",
                        help="loopback-only live-reader server origin (receiver=reader)")
    parser.add_argument("--db", default="bridge-history.sqlite3")
    parser.add_argument("--stable-ms", type=int, default=700)
    parser.add_argument("--minimum-confidence", type=float, default=0.65,
                        help="minimum classifier confidence for automatic delivery (0..1)")
    parser.add_argument("--duplicate-ttl", default="3600")
    parser.add_argument("--duplicate-scope", choices=("language_global", "application", "session"),
                        default="language_global")
    parser.add_argument("--absence-grace-ms", type=int, default=1500)
    parser.add_argument("--allow-repeat-while-visible", action="store_true")
    parser.add_argument("--max-batch-chars", type=int, default=1000)
    parser.add_argument("--max-batch-items", type=int, default=8)
    parser.add_argument("--min-submission-interval", type=float, default=1.5)
    parser.add_argument("--parse-timeout", type=float, default=0,
                        help="clipboard receiver only: wait for visible Migaku parsing; live-reader parsing cannot be observed")
    parser.add_argument("--shutdown-drain-timeout", type=float, default=30,
                        help="seconds to drain queued batches after finite input ends")
    args = parser.parse_args()

    try:
        if args.receiver == "reader" and args.parse_timeout > 0:
            raise ValueError("--parse-timeout is only available with --receiver clipboard; live-reader parsing is unobservable")
        ttl = None if args.duplicate_ttl.lower() == "never" else float(args.duplicate_ttl)
        policy = DuplicatePolicy(ttl_seconds=ttl, scope=args.duplicate_scope,
                                 require_reappearance=not args.allow_repeat_while_visible,
                                 absence_grace_seconds=args.absence_grace_ms / 1000)
        receiver = create_receiver(args.receiver, cdp=args.cdp,
                                   reader_endpoint=args.reader_endpoint)
        runner_options = dict(max_batch_chars=args.max_batch_chars,
                              max_batch_items=args.max_batch_items,
                              min_submission_interval=args.min_submission_interval,
                              parse_timeout=args.parse_timeout)
        if not math.isfinite(args.shutdown_drain_timeout) or args.shutdown_drain_timeout < 0:
            raise ValueError("shutdown_drain_timeout must be finite and non-negative")
        if not math.isfinite(args.minimum_confidence) or not 0 <= args.minimum_confidence <= 1:
            raise ValueError("minimum_confidence must be a finite number from 0 to 1")
    except (ValueError, TypeError) as exc:
        parser.error(str(exc))

    source = None
    executable = None
    kimochi_auto_ocr = None
    if not args.stdin:
        import shutil
        executable = shutil.which(args.kimochi_path)
        if executable is None:
            parser.error(f"Kimochi executable not found: {args.kimochi_path}")

    processor = Processor(args.language, args.stable_ms, args.db, policy,
                          minimum_confidence=args.minimum_confidence)
    runner = DesktopBridgeRunner(processor, receiver, **runner_options)
    events = None
    try:
        if args.stdin:
            source = sys.stdin
            events = _capture_events(source, kimochi=args.kimochi)
        else:
            if args.manage_kimochi_auto_ocr:
                kimochi_auto_ocr = KimochiAutoOcr(executable)
            source = supervised_kimochi_events(
                executable,
                auto_ocr=kimochi_auto_ocr,
                reconnect_min_seconds=args.kimochi_reconnect_min_seconds,
                reconnect_max_seconds=args.kimochi_reconnect_max_seconds,
                reconnect_limit=args.kimochi_reconnect_limit,
            )
            events = source
        runner.start_background_drain(
            lambda batch: _emit(sys.stdout, "scheduled-drain", [], batch)
        )
        for event in events:
            decisions, _ = runner.handle_event(event)
            _emit(sys.stdout, event.event_id, decisions, None)
    except KeyboardInterrupt:
        pass
    except KimochiAutoOcrError as exc:
        print(f"Kimochi Auto OCR: {exc}", file=sys.stderr, flush=True)
        return 2
    except ValueError as exc:
        parser.error(str(exc))
    finally:
        try:
            if source is not None and source is not sys.stdin:
                close_source = getattr(source, "close", None)
                if close_source is not None:
                    close_source()
            if not runner.wait_until_idle(timeout=args.shutdown_drain_timeout):
                print("queued batches remain; they are preserved in the SQLite queue", file=sys.stderr, flush=True)
        finally:
            try:
                # The worker's HTTP/CDP calls use finite network timeouts; wait
                # for any in-flight batch before closing its SQLite connection.
                runner.stop_background_drain(timeout=None)
            finally:
                processor.close()
                if kimochi_auto_ocr is not None:
                    try:
                        kimochi_auto_ocr.restore_after_session()
                    except KimochiAutoOcrError as exc:
                        print(f"Kimochi Auto OCR cleanup: {exc}", file=sys.stderr, flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
