package app.migaku.bridge.probe

/** Slows event-driven OCR polling on unchanged screens while keeping changed screens responsive. */
internal class OcrPollingBackoff(
    private val delaysMillis: List<Long> = listOf(1_000L, 1_500L, 2_500L, 5_000L),
) {
    private var previousText: String? = null
    private var unchangedCount = 0

    init {
        require(delaysMillis.isNotEmpty() && delaysMillis.all { it > 0 })
    }

    fun observe(text: String): Long {
        if (previousText == text) unchangedCount++ else unchangedCount = 0
        previousText = text
        return delaysMillis[unchangedCount.coerceAtMost(delaysMillis.lastIndex)]
    }

    fun currentDelayMillis(): Long = delaysMillis[unchangedCount.coerceAtMost(delaysMillis.lastIndex)]

    fun reset() {
        previousText = null
        unchangedCount = 0
    }
}
