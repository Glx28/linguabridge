package app.migaku.bridge.probe

/** Slows event-driven OCR polling on unchanged screens while keeping changed screens responsive. */
internal class OcrPollingBackoff(
    private val delaysMillis: List<Long> = listOf(1_000L, 1_500L, 2_500L, 5_000L),
    private val failureDelaysMillis: List<Long> = listOf(1_500L, 3_000L, 5_000L, 10_000L),
) {
    private var previousText: String? = null
    private var unchangedCount = 0
    private var failureCount = 0

    init {
        require(delaysMillis.isNotEmpty() && delaysMillis.all { it > 0 })
        require(failureDelaysMillis.isNotEmpty() && failureDelaysMillis.all { it > 0 })
    }

    fun observe(text: String): Long {
        failureCount = 0
        if (previousText == text) unchangedCount++ else unchangedCount = 0
        previousText = text
        return delaysMillis[unchangedCount.coerceAtMost(delaysMillis.lastIndex)]
    }

    /** A successful screenshot with no visual change is stable evidence even when OCR was skipped. */
    fun observeUnchangedFrame(): Long {
        failureCount = 0
        unchangedCount++
        return currentDelayMillis()
    }

    /** Relevant source activity invalidates unchanged-frame backoff only. */
    fun observeActivity(): Long {
        unchangedCount = 0
        previousText = null
        return currentDelayMillis()
    }

    /** Record a recoverable screenshot failure without disabling future polling. */
    fun observeFailure(): Long {
        failureCount++
        return currentDelayMillis()
    }

    fun currentDelayMillis(): Long {
        val stableDelay = delaysMillis[unchangedCount.coerceAtMost(delaysMillis.lastIndex)]
        val failureDelay = if (failureCount == 0) 0L else
            failureDelaysMillis[(failureCount - 1).coerceAtMost(failureDelaysMillis.lastIndex)]
        return maxOf(stableDelay, failureDelay)
    }

    fun reset() {
        previousText = null
        unchangedCount = 0
        failureCount = 0
    }
}
