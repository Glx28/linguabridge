package app.migaku.bridge.probe

import java.util.concurrent.CopyOnWriteArraySet

data class OcrPreviewLine(
    val text: String,
    val groupId: String?,
    val textHeightDp: Int,
    val confidence: Double?,
    val accepted: Boolean,
    val reason: String?,
    /** Kept separate so calibration can never override the target-language gate. */
    val languageAccepted: Boolean = true,
    val languageEvidence: Double? = null,
    val languageContextAccepted: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val suppressedByAppRule: Boolean = false,
)

data class OcrPreviewSnapshot(
    val packageName: String,
    val updatedAtMillis: Long,
    val source: String,
    val status: String,
    val lines: List<OcrPreviewLine>,
)

/** In-memory only: preview text is never written to preferences, history, or diagnostics. */
object OcrTuningPreview {
    fun interface Listener { fun onPreview(snapshot: OcrPreviewSnapshot) }

    @Volatile private var latest: OcrPreviewSnapshot? = null
    private val listeners = CopyOnWriteArraySet<Listener>()

    fun snapshot(packageName: String): OcrPreviewSnapshot? = latest?.takeIf { it.packageName == packageName }

    fun publish(snapshot: OcrPreviewSnapshot) {
        latest = snapshot
        listeners.forEach { listener -> runCatching { listener.onPreview(snapshot) } }
    }

    fun updateStatus(packageName: String, status: String) {
        val current = latest?.takeIf { it.packageName == packageName }
        publish(
            (current ?: OcrPreviewSnapshot(packageName, 0L, "OCR", status, emptyList()))
                .copy(updatedAtMillis = System.currentTimeMillis(), status = status),
        )
    }

    fun subscribe(listener: Listener) { listeners.add(listener) }
    fun unsubscribe(listener: Listener) { listeners.remove(listener) }
}
