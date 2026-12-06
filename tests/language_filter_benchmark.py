"""Small deterministic pipeline diagnostic; not a production accuracy claim."""
from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import statistics
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from test_language_filter_corpus import load_cases
from bridge.core import CaptureEvent, Processor, TARGET_LANGUAGES


def run_pipeline(text: str, language: str) -> tuple[list[str], list[float]]:
    """Run one fixture and return queued spans plus per-event processing ms."""
    durations_ms = []
    with Processor(language, stable_ms=0) as processor:
        for index, timestamp in enumerate((1.0, 1.1)):
            started = time.perf_counter()
            processor.process(CaptureEvent(
                event_id=f"benchmark-{index}", timestamp=timestamp,
                source="fixture", application_id="benchmark", raw_text=text,
                is_snapshot=False,
            ))
            durations_ms.append((time.perf_counter() - started) * 1000)
        return [row["text"] for row in processor.queued()], durations_ms


def expected_spans(case: dict, target: str) -> list[str] | None:
    if case["ambiguous"]:
        return None
    if case["label"] == target:
        return [case["text"]]
    return case.get("expected_target_spans", {}).get(target, [])


def main() -> int:
    cases = load_cases()
    rows = defaultdict(lambda: {"tp": 0, "fp": 0, "fn": 0, "tn": 0, "leaked_spans": 0})
    latencies_ms = []
    for case in cases:
        for target in sorted(TARGET_LANGUAGES):
            expected = expected_spans(case, target)
            if expected is None:
                continue
            actual, durations = run_pipeline(case["text"], target)
            latencies_ms.extend(durations)
            row = rows[target]
            expected_set, actual_set = set(expected), set(actual)
            row["tp"] += len(expected_set & actual_set)
            row["fn"] += len(expected_set - actual_set)
            leaked = actual_set - expected_set
            row["fp"] += len(leaked)
            row["leaked_spans"] += len(leaked)
            if not expected and not actual:
                row["tn"] += 1

    print(f"End-to-end filtering diagnostic ({len(cases)} hand-authored examples; ambiguous Han excluded)")
    print("language  span precision  span recall  TP FP FN TN  non-target spans queued")
    for target in ("zh", "ja", "fr"):
        row = rows[target]
        precision = row["tp"] / max(1, row["tp"] + row["fp"])
        recall = row["tp"] / max(1, row["tp"] + row["fn"])
        print(f"{target:8}  {precision:14.2f}  {recall:11.2f}  "
              f"{row['tp']:2} {row['fp']:2} {row['fn']:2} {row['tn']:2}  {row['leaked_spans']}")
    ordered = sorted(latencies_ms)
    p95_index = min(len(ordered) - 1, int(0.95 * len(ordered)))
    print(f"shared pipeline latency: p50={statistics.median(ordered):.3f} ms, "
          f"p95={ordered[p95_index]:.3f} ms ({len(ordered)} event calls; local synthetic corpus)")
    print("Exact span labels measure the shared pipeline, including mixed-language extraction.")
    print("This small diagnostic is not a production benchmark; expand it with reviewed real OCR samples.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
