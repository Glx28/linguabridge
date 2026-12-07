package app.migaku.bridge.probe

import kotlin.math.pow

/** Maps a user speed preference to OCR polling cadence, not model recognition latency. */
internal object OcrScanCadence {
    /** Remaining delay for a start-to-start cadence after an asynchronous request finishes. */
    fun remainingDelayMillis(
        targetIntervalMillis: Long,
        elapsedSinceRequestMillis: Long,
        minimumIntervalMillis: Long,
    ): Long {
        require(targetIntervalMillis > 0L) { "target interval must be positive" }
        require(elapsedSinceRequestMillis >= 0L) { "elapsed time cannot be negative" }
        require(minimumIntervalMillis > 0L) { "minimum interval must be positive" }
        return maxOf(
            targetIntervalMillis - elapsedSinceRequestMillis,
            minimumIntervalMillis - elapsedSinceRequestMillis,
            0L,
        )
    }

    fun delayMillis(backoffMillis: Long, speedPercent: Int, minimumMillis: Long = 500L): Long {
        require(backoffMillis > 0L) { "backoff must be positive" }
        require(minimumMillis > 0L) { "minimum delay must be positive" }
        val speed = speedPercent.coerceIn(0, 100) / 100.0
        // Geometric interpolation keeps the middle stop at the unmodified backoff:
        // 0 -> 2x (battery), 50 -> 1x, 100 -> 0.5x (responsive).
        val multiplier = 2.0.pow(1.0 - 2.0 * speed)
        return (backoffMillis * multiplier).toLong().coerceAtLeast(minimumMillis)
    }

    fun minimumRequestIntervalMillis(
        defaultIntervalMillis: Long,
        speedPercent: Int,
        minimumIntervalMillis: Long = 500L,
    ): Long = delayMillis(defaultIntervalMillis, speedPercent, minimumIntervalMillis)
}
