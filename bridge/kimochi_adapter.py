"""Translate Kimochi's JSONL watch stream into shared CaptureEvent records.

The adapter forwards raw ``scan`` events and finalized ``hook``/``ocr`` Log
lines by default. Kimochi OCR Log lines duplicate scan text, but are the only
event that guarantees Kimochi's own settle gate has completed; the shared
processor deduplicates the parallel event. Clipboard Log events can contain
ordinary user copies and are never forwarded by default. All target-language
filtering remains in :mod:`bridge.core`.
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import subprocess
import sys
import time
from typing import Any, Iterable

from .core import CaptureEvent, event_to_dict


def to_capture_event(payload: dict[str, Any], *, include_line_sources: set[str] | None = None,
                     selected_source_id: str | None = None) -> CaptureEvent | None:
    """Convert one documented Kimochi watch event; return None for status noise.

    Kimochi reports ``scan`` as a raw current OCR result and ``line`` as a Log
    entry. OCR Log lines are already stabilized by Kimochi Auto OCR, so they
    are marked final; native hooks remain finalized events too.
    """
    kind = payload.get("event")
    if kind not in {"scan", "line"}:
        return None
    text = payload.get("text")
    if not isinstance(text, str) or (kind == "line" and not text.strip()):
        return None

    if kind == "scan":
        source = "kimochi:scan:" + str(payload.get("engine") or "unknown")
        app_id = f"kimochi:source:{selected_source_id}" if selected_source_id else "kimochi:active-source"
        timestamp_ms = payload.get("at")
        content_id = None
        is_snapshot = True
    else:
        line_source = str(payload.get("source") or "unknown").lower()
        accepted_sources = include_line_sources if include_line_sources is not None else {"hook", "ocr"}
        if line_source not in accepted_sources:
            return None
        source = "kimochi:line:" + line_source
        session = str(payload.get("session") or "active")
        app_id = f"kimochi:session:{session}"
        timestamp_ms = payload.get("timestamp", payload.get("at"))
        content_id = None
        is_snapshot = False

    try:
        timestamp = float(timestamp_ms) / 1000 if timestamp_ms is not None else time.time()
    except (TypeError, ValueError):
        timestamp = time.time()
    if not math.isfinite(timestamp):
        # JSON parsers commonly accept the non-standard NaN/Infinity tokens.
        # Such values poison stabilization comparisons in the shared core, so
        # retain the capture while replacing an unusable source clock value.
        timestamp = time.time()
    event_id = str(payload.get("id") or f"{kind}-{timestamp_ms or time.time_ns()}")
    return CaptureEvent(
        event_id=event_id,
        timestamp=timestamp,
        source=source,
        application_id=app_id,
        raw_text=text,
        content_id=content_id,
        is_snapshot=is_snapshot,
        # Surface identity is the source, not the OCR engine. Switching engines
        # on one window must not create a new encounter for unchanged text.
        visibility_id=(f"kimochi:source:{selected_source_id}" if selected_source_id else source),
        is_final=(kind == "line"),
    )


def translate_lines(lines: Iterable[str], *, include_line_sources: set[str] | None = None):
    """Translate Kimochi events and close a scan surface when its source changes.

    Kimochi's documented ``source`` watch event carries source metadata. Only
    its opaque source ID is retained; window/app names are deliberately not
    copied into capture history.
    """
    selected_source_id: str | None = None
    last_scan: CaptureEvent | None = None
    for line in lines:
        try:
            payload = json.loads(line)
        except (json.JSONDecodeError, TypeError):
            continue
        if not isinstance(payload, dict):
            continue
        if payload.get("event") == "source":
            source = payload.get("source")
            candidate = source.get("sourceId") if isinstance(source, dict) else None
            next_source_id = str(candidate) if candidate not in (None, "") else None
            if next_source_id != selected_source_id and last_scan is not None:
                # An empty snapshot marks the old surface as no longer visible,
                # which lets shared duplicate lifecycle tracking close it.
                yield CaptureEvent(
                    event_id=f"source-change-{payload.get('at', time.time_ns())}",
                    timestamp=_timestamp(payload.get("at")),
                    source=last_scan.source,
                    application_id=last_scan.application_id,
                    raw_text="",
                    is_snapshot=True,
                    visibility_id=last_scan.visibility_id,
                )
                last_scan = None
            selected_source_id = next_source_id
            continue
        event = to_capture_event(payload, include_line_sources=include_line_sources,
                                 selected_source_id=selected_source_id)
        if event is not None:
            if event.is_snapshot:
                last_scan = event
            yield event
    # Closing a watch stream ends its currently visible scan surface. Without
    # this event, the shared duplicate gate cannot distinguish a later restart
    # from one continuously visible encounter.
    if last_scan is not None:
        yield CaptureEvent(
            event_id=f"source-ended-{time.time_ns()}",
            timestamp=time.time(),
            source=last_scan.source,
            application_id=last_scan.application_id,
            raw_text="",
            is_snapshot=True,
            visibility_id=last_scan.visibility_id,
        )


def _timestamp(timestamp_ms: Any) -> float:
    try:
        value = float(timestamp_ms) / 1000 if timestamp_ms is not None else time.time()
    except (TypeError, ValueError):
        value = time.time()
    return value if math.isfinite(value) else time.time()


def main() -> int:
    parser = argparse.ArgumentParser(description="Adapt Kimochi watch JSONL for the shared Migaku processor")
    parser.add_argument("--kimochi", default="kimochi", help="Kimochi executable path")
    parser.add_argument("--include-line-source", action="append", default=[],
                        help="also forward a Kimochi Log source (repeatable); defaults to hook only")
    parser.add_argument("--stdin", action="store_true", help="translate an existing Kimochi stream from stdin")
    args = parser.parse_args()

    if args.stdin:
        source = sys.stdin
        process = None
    else:
        executable = shutil.which(args.kimochi)
        if executable is None:
            parser.error(f"Kimochi executable not found: {args.kimochi}")
        try:
            process = subprocess.Popen(
                [executable, "watch", "scan", "line", "source"],
                stdout=subprocess.PIPE,
                stderr=None,
                text=True,
                encoding="utf-8",
                errors="replace",
                bufsize=1,
            )
        except OSError as exc:
            parser.error(f"could not start Kimochi watch: {exc}")
        assert process.stdout is not None
        source = process.stdout

    selected_sources = {"hook", "ocr", *args.include_line_source}
    try:
        for event in translate_lines(source, include_line_sources=selected_sources):
            print(json.dumps(event_to_dict(event), ensure_ascii=False), flush=True)
    except KeyboardInterrupt:
        pass
    finally:
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
    return process.returncode if process is not None and process.returncode not in (-15, None) else 0


if __name__ == "__main__":
    raise SystemExit(main())
