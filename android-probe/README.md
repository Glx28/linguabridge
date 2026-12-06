# Android capture preview

This module builds the LinguaBridge Android preview. It is an experimental capture utility, not a production release.

## Capture pipeline

- Android `AccessibilityService` coalesces event bursts and reads visible, non-editable, non-password text.
- The shared Kotlin core filters to Chinese, Japanese, or French, stabilizes changing text, and suppresses recently delivered duplicates.
- App exclusions include LinguaBridge and Migaku by default. User exclusions apply before text enters the local reader.
- If accessible text does not provide confident target-language content, Android 11+ screenshot OCR can use the selected ML Kit script recognizer. OCR is on-device, event-driven, rate-limited, and backs off when the display is unchanged.
- ML Kit recognition requires an available Google Play services model. The app requests a model only when needed. User imports are limited to Tesseract `.traineddata` files up to 128 MiB; arbitrary ONNX/TFLite imports are not supported.
- OCR lines pass confidence and shared language gates before reader delivery. Low-confidence text may be withheld, and high-confidence recognition errors can still occur.
- The local reader runs only after the user starts its foreground service. It binds to `127.0.0.1`, prefers port 18766, and falls back to an available port. Routes are `/read/zh`, `/read/ja`, and `/read/fr`; `/` redirects to the selected language.
- The reader feed distinguishes local acceptance from browser receipt and Migaku parsing. The app does not claim to observe an official parsing-completion callback.

## Build and tests

Requirements: JDK 17+, Android SDK Platform 36, and Android Build Tools 36 (or compatible versions accepted by the installed Gradle plugin).

```sh
./gradlew testDebugUnitTest assembleDebug
```

To build the synthetic capture fixture as well:

```sh
./gradlew :app:assembleDebug :capture-fixture:assembleDebug
```

The debug APK is created at `app/build/outputs/apk/debug/app-debug.apk`. Do not commit APKs, signing keys, local SDK configuration, or build output.

Python shared-core and desktop tests run from the repository root:

```sh
python3 -m unittest discover -s tests -v
```

## Install and configure

1. Install the APK and open LinguaBridge.
2. Enable the LinguaBridge AccessibilityService in Android Settings. Android displays the system consent screen because the service can read visible accessibility text.
3. Select Chinese, Japanese, or French. Keep the Migaku reader's language matched to this selection.
4. Start capture and, when using the on-device reader, start the local reader service.
5. Open the displayed loopback URL in Migaku Web on the same device.
6. Check the exclusion list and pause capture before viewing sensitive applications.

The service does not enable itself or bypass Android permissions. Screenshot OCR is subject to Android's protected-content restrictions and can be unavailable for secure windows.

## OCR coverage

| Model | Recognition coverage | Automatic target-language mapping |
|---|---|---|
| Latin | French, English, Spanish, German, and other Latin-script text | French |
| Chinese | Simplified and traditional Chinese | Chinese |
| Japanese | Japanese text | Japanese |
| Devanagari | Devanagari-script text | Not yet mapped to an automatic learning target |
| Korean | Korean text | Not yet mapped to an automatic learning target |

OCR script recognition does not itself provide language filtering or Migaku parser support. See [`docs/android-ocr-models.md`](../docs/android-ocr-models.md).

## Known limitations

- Accessibility trees differ between applications and may omit rendered text.
- OCR accuracy varies with font, orientation, contrast, and model quality. Vertical Japanese, manga, stylized games, and battery impact need broader testing.
- A live Xiaohongshu split-screen test confirmed that fresh accessible source text was within its visible pane. That run did not trigger screenshot OCR fallback; pixels-only split-screen crop alignment still needs a dedicated test.
- Android can delay background work or WebView updates. Doze, process death, and long-duration delivery are not guaranteed.
- Only Chinese, Japanese, and French are routed as automatic learning targets, even where OCR models recognize additional scripts.
- This Android module is a preview; it does not yet provide a polished distribution/update channel or a production support commitment.
