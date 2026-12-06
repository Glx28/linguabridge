# Kotlin/JVM shared-core feasibility spike

This is a small, dependency-free Kotlin/JVM module to evaluate moving the deterministic capture-event and target-language filtering logic into code that can run on Android and on desktop JVMs (Windows/Linux). It ports the current Python prototype's selected normalization, segmentation and language-gate behavior. It is a parity spike, not a statistically robust language identifier.

Run its corpus-conformance tests from this directory:

```sh
../android-probe/gradlew test --offline
```

The unit test reads the existing `../tests/data/language-filter-corpus.json` corpus directly. It checks the unambiguous expected target spans for Chinese, Japanese and French, plus capture-event metadata and Unicode normalization.

## Platform status

- **Android compatibility:** the artifact is plain Kotlin/JVM bytecode targeting Java 8 (compiled with a JDK 17 toolchain) and uses no Android APIs. Android's D8/R8 toolchain can consume this kind of library, but this spike has not yet been added as a dependency of `android-probe`, run through D8, or exercised on a phone.
- **Windows/Linux compatibility:** it has no OS-specific API and can run anywhere with a compatible JVM. No desktop app currently consumes it.
- **Not yet shared in production:** `bridge/core.py` remains the active Python processor, and the Android AccessibilityService still emits probe events without this filter. This module does not yet implement stabilization, duplicate lifecycle, persistence, queueing, batching, backpressure, or Migaku delivery. It must not be treated as the active pipeline until those parts are migrated and platform integrations use the same artifact.
- **Known accuracy limits:** the heuristic retains the prototype's Han-only ambiguity and cue-word-based French handling. Passing this small hand-authored corpus is a conformance check, not a claim of production precision/recall.
