from __future__ import annotations

import argparse
import json
import sys

from .core import CaptureEvent, DuplicatePolicy, Processor, decision_to_dict


def main() -> int:
    parser = argparse.ArgumentParser(description="Filter JSONL capture events for Migaku")
    parser.add_argument("--language", required=True, choices=("zh", "ja", "fr"))
    parser.add_argument("--stable-ms", type=int, default=700)
    parser.add_argument("--minimum-confidence", type=float, default=0.65,
                        help="minimum classifier confidence for automatic delivery (0..1)")
    parser.add_argument("--db", default="bridge-history.sqlite3")
    parser.add_argument("--duplicate-ttl", default="3600",
                        help="seconds to suppress successfully delivered text; use 'never' for permanent suppression")
    parser.add_argument("--duplicate-scope", choices=("language_global", "application", "session"),
                        default="language_global")
    parser.add_argument("--absence-grace-ms", type=int, default=1500)
    parser.add_argument("--allow-repeat-while-visible", action="store_true",
                        help="disable reappearance requirement for full-screen snapshots")
    args = parser.parse_args()
    try:
        ttl = None if args.duplicate_ttl.lower() == "never" else float(args.duplicate_ttl)
        policy = DuplicatePolicy(
            ttl_seconds=ttl,
            scope=args.duplicate_scope,
            require_reappearance=not args.allow_repeat_while_visible,
            absence_grace_seconds=args.absence_grace_ms / 1000,
        )
    except ValueError as exc:
        parser.error(str(exc))
    try:
        processor = Processor(args.language, args.stable_ms, args.db, policy,
                              minimum_confidence=args.minimum_confidence)
    except ValueError as exc:
        parser.error(str(exc))
    try:
        for line in sys.stdin:
            try:
                event = CaptureEvent.from_dict(json.loads(line))
                decisions = processor.process(event)
                print(json.dumps({"event_id": event.event_id, "decisions": [decision_to_dict(d) for d in decisions]}, ensure_ascii=False), flush=True)
            except Exception as exc:
                print(json.dumps({"error": str(exc)}), file=sys.stderr, flush=True)
    finally:
        processor.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
