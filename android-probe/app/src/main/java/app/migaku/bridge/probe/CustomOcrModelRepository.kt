package app.migaku.bridge.probe

import android.content.Context
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/** A model accepted by this repository is specifically a Tesseract `.traineddata` file. */
internal data class ImportedTesseractModel(
    val languageCode: String,
    val file: File,
    val sizeBytes: Long,
    val selected: Boolean,
)

internal sealed class TesseractModelImportResult {
    data class Imported(val model: ImportedTesseractModel) : TesseractModelImportResult()
    data class Rejected(val reason: Reason) : TesseractModelImportResult()

    enum class Reason {
        UNSUPPORTED_FILE, INVALID_LANGUAGE_CODE, MODEL_ALREADY_EXISTS, EMPTY_FILE, TOO_LARGE, INVALID_MODEL, IO_ERROR,
    }
}

/** Pure filename/size rules, separated so invalid inputs can be tested without JNI. */
internal object TesseractModelFilePolicy {
    const val MAX_MODEL_BYTES: Long = 128L * 1024L * 1024L
    private val codePattern = Regex("[A-Za-z0-9_]{1,32}")

    fun languageCode(displayName: String): String? {
        val name = displayName.substringAfterLast('/').substringAfterLast('\\')
        if (!name.endsWith(".traineddata", ignoreCase = true)) return null
        val code = name.dropLast(".traineddata".length)
        return code.takeIf(codePattern::matches)?.lowercase(Locale.ROOT)
    }

    fun validateSize(sizeBytes: Long): TesseractModelImportResult.Reason? = when {
        sizeBytes <= 0L -> TesseractModelImportResult.Reason.EMPTY_FILE
        sizeBytes > MAX_MODEL_BYTES -> TesseractModelImportResult.Reason.TOO_LARGE
        else -> null
    }
}

/**
 * Private-storage importer and selector for Tesseract-compatible language data.
 * Call importModel/removeModel from an IO/background thread. Validation uses the native engine,
 * not extension or magic-byte checks, before a model is made visible/selectable.
 */
internal class CustomOcrModelRepository(context: Context) {
    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "custom_ocr")
    private val tessdata = File(root, "tessdata")
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun models(): List<ImportedTesseractModel> {
        val selected = selectedLanguageCode()
        return tessdata.listFiles()
            .orEmpty()
            .asSequence()
            .filter { it.isFile && it.name.endsWith(EXTENSION, ignoreCase = true) }
            .mapNotNull { file ->
                val code = TesseractModelFilePolicy.languageCode(file.name) ?: return@mapNotNull null
                ImportedTesseractModel(code, file, file.length(), code == selected)
            }
            .sortedBy { it.languageCode }
            .toList()
    }

    fun selectedLanguageCode(): String? = preferences.getString(KEY_SELECTED_LANGUAGE, null)
        ?.takeIf { Regex("[a-z0-9_]{1,32}").matches(it) && File(tessdata, "$it$EXTENSION").isFile }

    /** Selects one imported model for the screenshot OCR fallback; null restores ML Kit. */
    fun select(languageCode: String?): Boolean {
        if (languageCode == null) {
            preferences.edit().remove(KEY_SELECTED_LANGUAGE).apply()
            return true
        }
        val normalized = languageCode.lowercase(Locale.ROOT)
        if (!Regex("[a-z0-9_]{1,32}").matches(normalized) || !File(tessdata, "$normalized$EXTENSION").isFile) {
            return false
        }
        preferences.edit().putString(KEY_SELECTED_LANGUAGE, normalized).apply()
        return true
    }

    fun importModel(displayName: String, source: InputStream): TesseractModelImportResult {
        val code = TesseractModelFilePolicy.languageCode(displayName)
            ?: return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.UNSUPPORTED_FILE)
        if (!tessdata.exists() && !tessdata.mkdirs()) {
            return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR)
        }
        val destination = File(tessdata, "$code$EXTENSION")
        if (destination.exists()) {
            return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.MODEL_ALREADY_EXISTS)
        }
        val stage = File(root, "import-${System.nanoTime()}")
        val stageData = File(stage, "tessdata")
        val stagedFile = File(stageData, "$code$EXTENSION")
        try {
            if (!stageData.mkdirs()) return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR)
            var copied = 0L
            source.use { input ->
                stagedFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        val invalidSize = TesseractModelFilePolicy.validateSize(copied)
                        if (invalidSize != null && invalidSize != TesseractModelImportResult.Reason.EMPTY_FILE) {
                            return TesseractModelImportResult.Rejected(invalidSize)
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
            TesseractModelFilePolicy.validateSize(copied)?.let { return TesseractModelImportResult.Rejected(it) }
            if (!isLoadable(stage, code)) {
                return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.INVALID_MODEL)
            }
            try {
                Files.move(stagedFile.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                if (!stagedFile.renameTo(destination)) {
                    return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR)
                }
            }
            return TesseractModelImportResult.Imported(
                ImportedTesseractModel(code, destination, copied, selected = selectedLanguageCode() == code),
            )
        } catch (_: Exception) {
            return TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR)
        } finally {
            stage.deleteRecursively()
        }
    }

    fun remove(languageCode: String): Boolean {
        val code = languageCode.lowercase(Locale.ROOT)
        if (!Regex("[a-z0-9_]{1,32}").matches(code)) return false
        if (selectedLanguageCode() == code) select(null)
        return File(tessdata, "$code$EXTENSION").let { !it.exists() || it.delete() }
    }

    internal fun modelFile(languageCode: String): File? {
        val code = languageCode.lowercase(Locale.ROOT)
        if (!Regex("[a-z0-9_]{1,32}").matches(code)) return null
        return File(tessdata, "$code$EXTENSION").takeIf(File::isFile)
    }

    internal fun dataRoot(): File = root

    private fun isLoadable(dataRoot: File, code: String): Boolean {
        val api = try { TessBaseAPI() } catch (_: Exception) { return false }
        return try {
            api.init(dataRoot.absolutePath + File.separator, code)
        } catch (_: Exception) {
            false
        } finally {
            api.recycle()
        }
    }

    companion object {
        const val EXTENSION = ".traineddata"
        private const val PREFERENCES_NAME = "capture_probe"
        private const val KEY_SELECTED_LANGUAGE = "custom_ocr_selected_model"
    }
}
