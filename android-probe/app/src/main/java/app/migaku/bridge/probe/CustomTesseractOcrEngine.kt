package app.migaku.bridge.probe

import android.graphics.Bitmap
import android.graphics.Rect
import com.googlecode.tesseract.android.TessBaseAPI

internal data class CustomTesseractLine(
    val text: String,
    val bounds: Rect,
    val confidencePercent: Double?,
)

/** Serialized, reusable Tesseract runtime for imported `.traineddata` models. */
internal class CustomTesseractOcrEngine(
    private val repository: CustomOcrModelRepository,
) {
    private var api: TessBaseAPI? = null
    private var initializedCode: String? = null

    /** Blocking operation; call from the capture service's OCR worker only. */
    fun recognize(languageCode: String, bitmap: Bitmap): List<CustomTesseractLine> {
        val recognizer = recognizerFor(languageCode)
        recognizer.setImage(bitmap)
        // Forces recognition; ResultIterator exposes line text, confidence and screen-relative boxes.
        recognizer.getUTF8Text()
        val iterator = recognizer.resultIterator ?: return emptyList()
        val result = mutableListOf<CustomTesseractLine>()
        try {
            val lineLevel = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
            iterator.begin()
            while (true) {
                if (iterator.isAtBeginningOf(lineLevel)) {
                    val text = iterator.getUTF8Text(lineLevel)?.trim().orEmpty()
                    val bounds = iterator.getBoundingRect(lineLevel)
                    if (text.isNotEmpty() && bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                        result += CustomTesseractLine(
                            text = text,
                            bounds = bounds,
                            confidencePercent = iterator.confidence(lineLevel).toDouble()
                                .takeIf { it.isFinite() && it in 0.0..100.0 },
                        )
                    }
                }
                if (!iterator.next(lineLevel)) break
            }
        } finally {
            iterator.delete()
        }
        return result
    }

    fun close() {
        api?.recycle()
        api = null
        initializedCode = null
    }

    private fun recognizerFor(languageCode: String): TessBaseAPI {
        require(repository.modelFile(languageCode) != null) { "Imported OCR model is unavailable" }
        if (initializedCode == languageCode && api != null) return requireNotNull(api)
        close()
        val created = TessBaseAPI()
        val dataRoot = repository.dataRoot()
        val initialized = try {
            created.init(dataRoot.absolutePath + java.io.File.separator, languageCode)
        } catch (error: Exception) {
            created.recycle()
            throw IllegalArgumentException("Imported model is not loadable by Tesseract", error)
        }
        if (!initialized) {
            created.recycle()
            throw IllegalArgumentException("Imported model is not loadable by Tesseract")
        }
        created.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        api = created
        initializedCode = languageCode
        return created
    }
}
