# Adaptive Android capture

This document describes the current Android capture pipeline and its verified limits. It is an engineering status note, not a claim of production OCR accuracy.

## Capture path

1. Accessibility events select the active source window. The service applies user exclusions and suspends capture while the screen is locked or off. Password and editable nodes are excluded from accessibility text; known sensitive bounds are masked before OCR. If sensitive regions cannot be masked safely, OCR is suspended.
2. Accessible text and OCR candidates are reconciled, language-filtered, stabilized, deduplicated, and published to the loopback reader.
3. Android 14 and later prefer a screenshot of the selected source window. Earlier versions crop a display screenshot to source bounds and apply visibility masks. Geometry is rechecked before results are accepted; stale results are discarded.
4. ML Kit performs on-device text recognition. A low-resolution, aspect-preserving luminance fingerprint skips recognition when the source frame is unchanged. It is a coarse whole-window change detector; tracked text regions and video-aware subtitle change detection are not implemented.
5. Semantic group IDs are retained through reading-order formatting. Identified cards or text blocks remain contiguous; ungrouped candidates use geometric order. The formatter cannot infer source boundaries that accessibility or OCR does not expose.
6. Independently accepted lines are combined only when they share an unambiguous semantic group. Candidate stabilization and duplicate decisions remain independent.

## Confidence and language filtering

- The confidence control applies to line confidence. Unavailable confidence is represented as unknown, not zero.
- A universal minimum-symbol-confidence delivery gate is not used. Symbol statistics are diagnostic because availability varies by ML Kit packaging/version and individual weak symbols should not reject an otherwise useful line.
- OCR blocks retain confidence provenance and availability, including line confidence, element median/P10, symbol minimum/median, element counts, and low-confidence-element fraction.
- Tesseract confidence percentages are normalized to the shared 0–1 scale. Invalid or unknown values remain unknown.
- Statistical language identification supplements script and lexical evidence for ambiguous longer text. It does not silently rewrite OCR output. Strong contradictory evidence remains rejectable; uncertain candidates may be withheld.
- Chinese, Japanese, and French have regression coverage. Latin-language tests include Spanish, Portuguese, Italian, and German contrasts. These tests establish filtering behavior for the included fixtures, not broad end-to-end OCR accuracy.

## Polling and recovery

Unchanged OCR text and confirmed unchanged screenshots increase polling intervals through nominal delays of 1, 1.5, 2.5, and 5 seconds. The capture-speed preference scales cadence; supplemental OCR retains its configured minimum request interval. Request-to-request scheduling subtracts time already spent on an asynchronous screenshot/OCR operation. A serialized worker handles bitmap conversion, cropping, and fingerprinting.

Screenshot failures use capped retry delays. Secure-window failures and missing accessibility permission stop polling; the service does not bypass those platform restrictions. Accessibility service interruption clears the remembered poll package so a later source event can restore polling. On Android 10 and later, a source event can repair a missing Handler callback when no OCR request is active.

Source scroll and window-content-change events reset unchanged-frame backoff for the selected source. Android containers may report a content change instead of a distinct scroll event. This wakeup does not clear screenshot-error backoff, bypass the screenshot minimum interval, or disable unchanged-frame detection. Unit tests cover the backoff policy. Device-scale before/after capture-rate and battery benchmarks remain outstanding.

When an excluded application takes focus while the existing source remains visible in split-screen, the service can retain the already-selected source poll and continue cropping/masking to that source. It does not select the excluded application as a new OCR source.

## Validation and limits

Automated tests cover confidence metadata normalization, language evidence, semantic grouping, screenshot cadence, unchanged-frame detection, privacy masks, source-window geometry, and retry/backoff behavior. Android debug and synthetic fixture APKs build successfully. Synthetic device exercises have confirmed OCR-to-reader handoff and basic multilingual filtering; they are not a labeled recognition benchmark.

The current implementation still needs:

- Labeled per-language OCR precision/recall and CER/WER measurements.
- Text-region tracking and text-aware change detection for moving backgrounds.
- Controlled subtitle and incremental game-dialogue timing evaluation.
- Split-screen resize/rotation tests in both pane orientations.
- Long-session latency, battery, memory, and thermal measurements.
- Better semantic boundary evidence where source applications expose neither accessibility hierarchy nor clear visual containers.

Run automated tests and build the Android app from `android-probe`:

```sh
./gradlew :shared-core-kotlin:test :app:testDebugUnitTest :app:assembleDebug :capture-fixture:assembleDebug
```
