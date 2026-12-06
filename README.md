# LinguaBridge

LinguaBridge is an experimental, local-first bridge for capturing visible language text and preparing it in a reader such as Migaku. The project combines shared filtering and duplicate handling with Android capture, desktop event adapters, and a loopback live reader.

> **Preview software:** this is not yet a finished cross-platform product. Android has a usable capture preview. Windows and Linux currently have Python adapters and launch scripts rather than a packaged desktop application. OCR and language filtering need broader accuracy testing before unattended use.

## Screenshots

These screenshots were supplied for this project and are included with permission. The Xiaohongshu screenshot demonstrates a live split-screen capture; the others show the Android dashboard and settings.

![Xiaohongshu and Migaku split-screen capture](docs/screenshots/4d5b9270201e27319aff09647cc5af12-2429072773.jpg)

![LinguaBridge dashboard](docs/screenshots/lingua-top-check.png)

![Capture and diagnostics settings](docs/screenshots/lingua-lang-check.png)

![OCR model manager](docs/screenshots/linguabridge-languages.png)

## What works today

- **Android preview:** AccessibilityService capture, language filtering and stabilization for Chinese, Japanese and French; a local reader; app exclusions; duplicate suppression; on-device OCR fallback; and a themed model manager.
- **OCR models:** on-demand Google Play services script models plus optional user-imported Tesseract `.traineddata` files (up to 128 MiB). Other custom formats, including `.onnx` and `.tflite`, are not accepted. No OCR model files are bundled.
- **Desktop processing:** Python filtering/queueing, Kimochi JSONL integration, a Chromium DOM-capture prototype, and an isolated-profile Migaku Clipboard/CDP adapter. These are development integrations, not a Windows/Linux desktop app.
- **Local reader:** Android and desktop loopback readers serve semantic language pages. The Android service prefers port 18766 and falls back to an available port; it binds to `127.0.0.1` only.

The shared language classifier is heuristic and has not been validated on a production-scale corpus. OCR confidence checks can still miss errors or reject useful text. See [current capabilities and limitations](docs/research-and-feasibility.md), [Android setup](android-probe/README.md), and [OCR model support](docs/android-ocr-models.md).

## Download the Android preview

Download the latest **LinguaBridge Android preview APK** from [GitHub Releases](https://github.com/Glx28/linguabridge/releases). Enable Android's install-from-this-source permission when prompted, then install the APK.

After installation:

1. Open LinguaBridge and grant its Accessibility permission in Android Settings. This permission lets the service read visible accessibility text in other apps.
2. Start capture and the local reader in LinguaBridge. Android keeps a foreground-service notification while the reader is running.
3. Open Migaku Web on the same device and navigate to the displayed `http://127.0.0.1:<port>/` URL. The root route redirects to the selected language.
4. Keep Migaku's learning language matched to LinguaBridge's active language.
5. Add only applications you trust to capture. Use the exclusion list and pause control around private content.

The reader is device-local; it does not need a desktop computer or cloud service. Android may require the reader to be foregrounded or resumed before its WebView processes updates. A reader handoff is not proof of Migaku parse completion.

This preview APK is a debug-signed build for testing. It is not a production release. Installing a later build signed with a different key may require uninstalling the previous preview first.

## Build and test

### Android

Requirements: JDK 17 or newer and Android SDK Platform 37 / Build Tools 36 (or compatible versions accepted by the project).

```sh
cd android-probe
./gradlew testDebugUnitTest assembleDebug
```

The installable preview APK is written to `android-probe/app/build/outputs/apk/debug/app-debug.apk`.

### Python desktop core and adapters

Requirements: Python 3.11 or newer. The core uses the standard library; the optional CDP receiver needs `websocket-client`.

```sh
python3 -m unittest discover -s tests -v
python3 -m bridge --language ja < examples/capture-events.jsonl
```

Linux launchers can be checked with:

```sh
./scripts/test-desktop-launchers.sh
```

### Chromium DOM capture prototype

Load `browser-extension/` as an unpacked extension, then follow its [setup guide](browser-extension/README.md). It sends visible page text to the loopback processor; it does not write directly to Migaku or use the system clipboard.

## Privacy and safety

- Screen and accessibility text are sensitive. Processing is local by default; there is no telemetry or cloud OCR.
- Screenshots are processed in memory and are not kept as capture history.
- Password/editable fields, excluded apps, the bridge itself, and Migaku are excluded by the Android capture adapter.
- The local reader binds only to loopback. Do not expose it to a network without adding authentication and reviewing the privacy implications.
- The desktop CDP receiver is version-sensitive. Use only a dedicated browser profile with debugging bound to loopback; do not attach it to a personal browser profile.
- Do not use game hooks with anti-cheat protected games. Respect Android secure-window restrictions.

## Project layout

- `shared-core-kotlin/` — shared Kotlin language catalog, filtering, stabilization and duplicate gate.
- `android-probe/` — Android AccessibilityService, local reader, OCR integration and preview app.
- `bridge/` — Python processing core, desktop adapters and readers.
- `browser-extension/` — optional Chromium DOM capture prototype.
- `tests/` — Python regression and integration tests.
- `docs/` — platform, privacy, research and OCR-support notes.

## License

Licensed under the MIT License. See [LICENSE](LICENSE).

LinguaBridge is not affiliated with or endorsed by Migaku. Migaku and related marks belong to their respective owners.
