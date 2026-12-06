#!/usr/bin/env python3
"""Optional diagnostic benchmark of Lingua against the reviewed local corpus.

Install lingua-language-detector in an isolated environment to run this. This
reports whole-record language presence, not span precision or production
accuracy. The corpus is small and hand-authored; it is intended to expose
failure modes before adding a model dependency to the capture path.
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

try:
    import resource
except ImportError:  # Windows has no stdlib resource module.
    resource = None

try:
    from lingua import Language, LanguageDetectorBuilder
except ImportError as exc:  # pragma: no cover - optional dependency
    raise SystemExit(
        "Install the optional probe dependency with: "
        "python -m pip install lingua-language-detector"
    ) from exc


ROOT = Path(__file__).resolve().parents[1]
CORPUS = ROOT / "tests/data/language-filter-corpus.json"
LANGUAGE = {"zh": Language.CHINESE, "ja": Language.JAPANESE,
            "fr": Language.FRENCH, "en": Language.ENGLISH}


def main() -> int:
    rows = json.loads(CORPUS.read_text(encoding="utf-8"))
    started = time.perf_counter()
    detector = (LanguageDetectorBuilder.from_languages(*LANGUAGE.values())
                .with_preloaded_language_models().build())
    init_seconds = time.perf_counter() - started
    confusion = {target: {"tp": 0, "fp": 0, "tn": 0, "fn": 0}
                 for target in ("zh", "ja", "fr")}
    errors = []
    classify_started = time.perf_counter()
    for row in rows:
        if row.get("ambiguous"):
            continue
        detected = detector.detect_multiple_languages_of(row["text"])
        detected_codes = {next(code for code, language in LANGUAGE.items()
                               if language == part.language)
                          for part in detected}
        for target in confusion:
            expected = row["label"] == target or target in row.get("expected_target_spans", {})
            actual = target in detected_codes
            key = ("tp" if actual else "fn") if expected else ("fp" if actual else "tn")
            confusion[target][key] += 1
            if expected != actual:
                errors.append({"id": row["id"], "target": target,
                               "expected": expected, "detected": sorted(detected_codes),
                               "text": row["text"]})
    elapsed = time.perf_counter() - classify_started
    peak_rss_mib = None
    if resource is not None:
        peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        # Linux reports KiB; macOS reports bytes.
        peak_rss_mib = peak / (1024 * 1024 if sys.platform == "darwin" else 1024)
    print(json.dumps({
        "model": "Lingua multilingual detector; zh/ja/fr/en candidates",
        "records": len(rows),
        "ambiguous_records_skipped": sum(bool(row.get("ambiguous")) for row in rows),
        "initialization_seconds": round(init_seconds, 4),
        "classification_seconds": round(elapsed, 4),
        "peak_rss_mib": round(peak_rss_mib, 1) if peak_rss_mib is not None else None,
        "confusion_by_target": confusion,
        "errors": errors,
        "limitation": "whole-record target presence on a small hand-authored corpus; not production accuracy",
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
