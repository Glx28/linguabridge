# Integration research and current feasibility

This page records reusable integration findings and the remaining engineering limits. It excludes local profiles, account data, authentication material, extracted application bundles, and captured user text.

## Migaku on desktop

Migaku's Chrome extension provides a Clipboard reader and can parse semantic webpage text when its site integration is enabled. Migaku does not publish a general external text-ingestion API for this project to rely on.

Two experimental routes are present:

- A dedicated-profile Chromium DevTools Protocol adapter that checks the visible Migaku Clipboard language, appends filtered text through its UI, and activates Read. This is unofficial and can break when the extension UI changes. It must only connect to a dedicated browser profile and a loopback debugging endpoint.
- A semantic local reader that appends already-filtered content to ordinary HTML. Dynamic Chinese/Japanese/French text has been observed becoming interactive in Migaku Web on tested browser builds. Reader acknowledgments mean that a browser received or inserted text; they are not official parser-completion acknowledgments.

Do not use the normal clipboard as an automatic feed. It can overwrite user content and can forward unrelated copied text.

## Migaku on Android

The Android Migaku app accepts `ACTION_SEND` with `text/plain`. Chinese, Japanese, and French text were verified when Migaku's active language matched the submitted language. This is a foreground activity handoff and can interrupt the source app; it is a fallback, not the silent background path.

The on-device Migaku Web reader has also been tested with a loopback HTTP reader hosted on the same Android device. Dynamic text became interactive for Chinese, Japanese, and French. Short background intervals were observed, but uninterrupted parsing through Doze, process death, or long suspension is not established. The bridge keeps recent content available locally and does not claim a parse callback.

## Capture adapters

- **Android:** AccessibilityService capture with visible-node filtering, password/editable suppression, app exclusions, event coalescing, language filtering, stabilization, and duplicate suppression. Screenshot OCR fallback uses Android's accessibility screenshot API and on-device ML Kit. Recent bounded scrolling checks confirmed reader updates continued during the run; they do not establish broad OCR accuracy, split-screen reliability, or long-session battery performance. See [adaptive Android capture](adaptive-capture.md) for current behavior and evidence.
- **Desktop Linux:** a Python event/queue core, Kimochi JSONL adapter, browser DOM prototype, and loopback reader are available. A local Kimochi v1.3 test on Niri demonstrated active OCR events for synthetic language fixtures after enabling Auto OCR. Cold-start activation and long-idle behavior remain open.
- **Windows:** shared Python processing and a PowerShell launcher exist. Native capture has not been implemented or verified.

Kimochi and other capture backends are optional external dependencies. Their unfiltered OCR output must pass through LinguaBridge filtering before any reader or clipboard receiver.

## Shared processing

The Python and Kotlin cores provide text normalization, target-language decisions, stabilization, language-scoped duplicate handling, batching/queueing primitives, and local-reader protocols. Chinese, Japanese, and French are the implemented learning targets. Language identification remains heuristic and the reviewed corpus is too small to establish production precision or recall. Han-only short strings are ambiguous; French short phrases can also be ambiguous.

Android's reader and OCR manager currently support:

- On-demand Google Play services OCR script modules for Latin, Chinese, Japanese, Devanagari, and Korean recognition. Recognition support does not imply that filtering or reader delivery is implemented for every language.
- Optional imported Tesseract `.traineddata` files up to 128 MiB. Other model formats such as ONNX and TFLite are not supported by this importer. Custom-model quality, speed, and battery use depend on the supplied model and are not benchmarked.

## Privacy and security

- Capture, filtering, and OCR run locally by default. No telemetry or cloud OCR is included.
- Android screenshot buffers are processed in memory and discarded. Captured text is not written to Logcat.
- The Android reader binds to `127.0.0.1`, uses a per-session token for writes, and is not a LAN server.
- Migaku and the bridge are default exclusions. User-configured app exclusions are applied before capture/delivery.
- Protected screen capture is not bypassed. Pause capture or add sensitive apps to the exclusion list when needed.
- The desktop CDP adapter is version-sensitive; never expose its debugging endpoint to the network or use it with a personal browser profile.

## Verification summary

The repository includes Android unit tests, shared Kotlin core tests, Python unit/integration tests, and Chromium extension smoke tests. Tests validate filtering rules and protocol behavior; curated fixtures do not represent production accuracy. Device demonstrations cover Android accessible text and reader behavior, not full continuous OCR accuracy or production battery life.

| Area | Current status |
|---|---|
| Android accessible text → shared filter → local reader | Implemented; verified on Android devices |
| Android OCR fallback | Implemented with on-demand ML Kit models; synthetic tests pass; live commercial-app and split-screen fallback accuracy needs more work |
| User-provided OCR model | Tesseract `.traineddata` import/select/remove implemented; device performance not benchmarked |
| Android → Migaku | On-device Web reader verified for zh/ja/fr; foreground `ACTION_SEND` fallback verified |
| Desktop Migaku receiver | Experimental dedicated-profile CDP/Clipboard and local-reader routes |
| Linux/Niri capture | Kimochi JSONL integration demonstrated; packaging and long-running reliability remain open |
| Windows capture application | Not implemented |
| Production release readiness | Not established |

See [Android setup and limits](../android-probe/README.md), [OCR model support](android-ocr-models.md), and [desktop platform notes](platform-desktop.md).
