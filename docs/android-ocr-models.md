# Android OCR models

The Android probe now uses ML Kit Text Recognition v2 through unbundled Google Play services artifacts. This keeps recognition on-device while moving model bytes out of the APK. The app does not declare install-time OCR dependencies; it checks and requests only the script needed for the selected language when OCR fallback is actually required.

The model manager exposes script-level states (`UNKNOWN`, `CHECKING`, `NOT_INSTALLED`, `PENDING`, `DOWNLOADING`, `PAUSED`, `INSTALLING`, `READY`, `FAILED`, `CANCELED`) and download percentage where Google Play services reports byte totals. `OcrModelManager.get(context)` is the shared entry point for the app UI and capture service. `observe`, `state(s)`, `refresh`, `install`, and `release` expose status and actions without claiming unverified state.

## Model coverage

| Script model | Recognized coverage shown to users | Current bridge target use |
|---|---|---|
| Latin | French, English, Spanish, German and other Latin-script text | French |
| Chinese | Simplified and traditional Chinese | Chinese |
| Japanese | Japanese | Japanese |
| Devanagari | Hindi, Marathi, Nepali, Sanskrit and other Devanagari-script text | Not yet routed by the target-language processor |
| Korean | Korean | Not yet routed by the target-language processor |

OCR script recognition is distinct from language filtering, sentence segmentation, and Migaku parser support. The app must not advertise every language in an OCR script as fully supported for automatic delivery until those other stages support it.

## Operational limits

- Text Recognition v2 offers bundled or unbundled artifacts; its base OCR models are not exposed as arbitrary downloadable files. The application asks Google Play services to install an optional module using `ModuleInstallClient`.
- Play services owns and shares unbundled model storage across apps. The API reports progress but not an installed model's byte size or app-attributable storage consumption.
- `releaseModules` is best effort. It does not guarantee removal if another app uses the same model; the UI must label this accurately and must not show a guaranteed uninstall result.
- Download/install requires a working Google Play services implementation and may depend on network availability. Accessibility text capture remains independent of an OCR model.
- No screenshot, recognized text, or OCR request is sent to a cloud recognition endpoint by this integration.
- The current automatic target-language mapper remains Chinese → Chinese model, Japanese → Japanese model, French → Latin model. The extra script models establish recognition capability only; additional language filtering and Migaku routing are separate work.

## Verified documentation

- [ML Kit Text Recognition on Android](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) lists bundled and unbundled dependencies, script-specific recognizers, and explicit module install support. It describes unbundled artifacts as a much smaller APK increment than bundled model artifacts.
- [ML Kit model installation paths](https://developers.google.com/ml-kit/tips/installation-paths) explains that text-recognition models can be bundled or unbundled, are managed by Play services when unbundled, and do not support the user-managed dynamic-model API used by other ML Kit features.
- [Text Recognition v2 supported languages](https://developers.google.com/ml-kit/vision/text-recognition/v2/languages) distinguishes supported, experimental, and mapped language coverage and identifies the available script models.
- [Google Play services ModuleInstall API](https://developers.google.com/android/guides/module-install-apis) documents module availability checks, installation progress, completion, and listener cleanup.

## Custom model import assessment (2026-12-06)

ML Kit Text Recognition v2 does not offer an import hook for arbitrary OCR models. ML Kit's documented custom-model support is for image classification and object detection, with prescribed tensor/metadata contracts; it is not a way to replace Text Recognition's recognizer. Keep its current script modules as the default engine.

Two genuine user-managed alternatives were investigated:

- **Tesseract4Android** is the smallest integration path for user-supplied models. Its Android API accepts compatible Tesseract `.traineddata` files placed under the app-private `tessdata` directory; `TessBaseAPI.init()` verifies whether a named model can actually load, and inference can return recognized text plus line geometry through its result iterator. This supports a real import → validate → select → inference workflow, but only for Tesseract traineddata, not arbitrary `.tflite`, ONNX, Paddle, or ML Kit files. It adds native libraries and a second OCR engine, and model quality/performance varies by downloaded model. The library documentation states it embeds Tesseract 5.5.1 and requires v4-format traineddata. A future importer should use Android's document picker, copy into app-private storage with a size limit and safe language-code validation, verify by initializing the engine, and run recognition on a serialized worker. The file name/model code and source license should be shown to the user.
- **PaddleOCR Android** documents a mobile ONNX pipeline with separate detection and recognition models plus recognition configuration (`inference.yml`), using ONNX Runtime and OpenCV. This is a useful future path for specifically packaged PaddleOCR bundles, but it is not a generic ONNX OCR importer: preprocessing, output decoding, and character dictionaries are model-family-specific. The extra runtime and coordinated multi-file import make it larger than the Tesseract path.

**Implemented:** the Android app includes an optional Tesseract4Android runtime and an in-app OCR manager. `CustomOcrModelRepository` imports only `.traineddata` files into app-private storage, caps imports at 128 MiB, rejects duplicates, and calls Tesseract's native `init()` on a staged copy before listing it as available. The service keeps ML Kit as the default and uses Tesseract only after an imported model is explicitly selected; its line-level text, confidence and bounds enter the same shared snapshot/grouping/filter pipeline. UI controls import through Android's document picker, list/select/remove imported models, and manage on-demand Google Play script models. After a selection or removal, `AccessibilityCaptureService.notifyCustomOcrModelSelectionChanged()` serializes engine cleanup and recaptures the active window. The source model is user-provided; this feature does not download models or claim a model is safe, high-quality, or compatible until native initialization succeeds. The manager UI/build has been inspected on the Galaxy Z Flip6, but custom-model inference accuracy and battery impact remain unverified on-device.

The backend addition increases APK/native-library size and has not been benchmarked on the phone. Before enabling it for continuous use, test real imported models for OCR accuracy, CPU/battery, lifecycle, and native memory use against ML Kit. Do not advertise an imported traineddata model as support for a Migaku target language until the shared filtering and destination route also support that language.

Sources: [Tesseract4Android API and traineddata requirements](https://github.com/adaptech-cz/Tesseract4Android/blob/master/README.md), [PaddleOCR Android deployment](https://www.paddleocr.ai/latest/en/version3.x/inference_deployment/cross_platform/android_deployment.html), and [ML Kit custom-model limits](https://developers.google.com/ml-kit/custom-models).
