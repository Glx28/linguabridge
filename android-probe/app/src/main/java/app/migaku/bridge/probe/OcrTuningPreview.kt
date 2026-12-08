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
    /** Timestamp for temporary near-OCR correction; never persisted. */
    val observedAtMillis: Long = 0L,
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

    private val lock = Any()
    private val latestByPackage = linkedMapOf<String, OcrPreviewSnapshot>()
    private val listeners = CopyOnWriteArraySet<Listener>()

    fun snapshot(packageName: String): OcrPreviewSnapshot? = synchronized(lock) { latestByPackage[packageName] }

    fun publish(snapshot: OcrPreviewSnapshot) {
        val accumulated = synchronized(lock) {
            val previous = latestByPackage[snapshot.packageName]
            val lines = accumulate(previous?.lines.orEmpty(), snapshot.lines, snapshot.source, snapshot.updatedAtMillis)
            snapshot.copy(lines = lines).also {
                latestByPackage[snapshot.packageName] = it
                while (latestByPackage.size > MAX_TRACKED_PACKAGES) {
                    latestByPackage.remove(latestByPackage.keys.first())
                }
            }
        }
        notifyListeners(accumulated)
    }

    fun updateStatus(packageName: String, status: String) {
        val updated = synchronized(lock) {
            val current = latestByPackage[packageName]
            (current ?: OcrPreviewSnapshot(packageName, 0L, "OCR", status, emptyList()))
                .copy(updatedAtMillis = System.currentTimeMillis(), status = status)
                .also { latestByPackage[packageName] = it }
        }
        notifyListeners(updated)
    }

    /** Clears only this in-memory tuning session; captured history and reader content are untouched. */
    fun clear(packageName: String) {
        val cleared = synchronized(lock) {
            val current = latestByPackage[packageName]
                ?: OcrPreviewSnapshot(packageName, 0L, "OCR", "Live OCR cleared", emptyList())
            current.copy(updatedAtMillis = System.currentTimeMillis(), status = "Live OCR cleared", lines = emptyList())
                .also { latestByPackage[packageName] = it }
        }
        notifyListeners(cleared)
    }

    private fun notifyListeners(snapshot: OcrPreviewSnapshot) {
        listeners.forEach { listener -> runCatching { listener.onPreview(snapshot) } }
    }

    private fun accumulate(
        existing: List<OcrPreviewLine>,
        incoming: List<OcrPreviewLine>,
        source: String,
        observedAtMillis: Long,
    ): List<OcrPreviewLine> {
        val result = existing.toMutableList()
        incoming.forEach { rawCandidate ->
            val candidate = rawCandidate.copy(observedAtMillis = observedAtMillis)
            val duplicateIndex = result.indexOfFirst { previous -> sameObservation(previous, candidate) }
            if (duplicateIndex >= 0) {
                // Refresh thresholds and language status from the latest pass.
                // Otherwise a line accepted under the previous sliders stays marked
                // accepted forever, making post-calibration verification stale.
                result[duplicateIndex] = candidate
                return@forEach
            }

            if (source.equals("OCR", ignoreCase = true)) {
                val correctionIndex = result.indexOfLast { previous ->
                    previous.observedAtMillis > 0L && observedAtMillis - previous.observedAtMillis in 0..3_000L &&
                        OcrTextReconciler.sameRegion(previous.toTextBlock(), candidate.toTextBlock()) &&
                        OcrTextReconciler.isNearOcrVariant(previous.text, candidate.text)
                }
                if (correctionIndex >= 0) {
                    result[correctionIndex] = candidate
                    return@forEach
                }
            }

            result += candidate
        }
        return result.takeLast(MAX_SESSION_LINES)
    }

    private fun sameObservation(first: OcrPreviewLine, second: OcrPreviewLine): Boolean {
        // The tuning screen is a session list, not a frame history. A repeated
        // exact line remains one item even if scrolling moved it or OCR assigned
        // a new block/parent identifier on the next pass. Keep fuzzy matching out
        // of this path so distinct Chinese/Japanese text is never collapsed.
        return normalize(first.text) == normalize(second.text)
    }

    private fun OcrPreviewLine.toTextBlock() = TextBlock(
        text = text,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        semanticGroupId = groupId,
    )

    private fun normalize(text: String): String = text.trim().replace(WHITESPACE, " ")

    fun subscribe(listener: Listener) { listeners.add(listener) }
    fun unsubscribe(listener: Listener) { listeners.remove(listener) }

    private const val MAX_SESSION_LINES = 200
    private const val MAX_TRACKED_PACKAGES = 8
    private val WHITESPACE = Regex("\\s+")
}
