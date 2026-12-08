package app.migaku.bridge.probe

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrReconciliationResult(
    val lines: List<TextBlock>,
    /** Lines with unresolved competing readings are previewed but not sent to the reader yet. */
    val deferredLineIds: Set<String>,
    val correctedLineCount: Int,
)

/**
 * Reconciles near-identical OCR readings of the same on-screen line. It chooses
 * only text that an OCR engine actually returned; it never synthesizes or
 * language-model rewrites a sentence. Geometry, temporal agreement and OCR
 * confidence distinguish a correction from new content.
 */
class OcrTextReconciler(
    private val retentionMillis: Long = DEFAULT_RETENTION_MILLIS,
    private val maxTracks: Int = DEFAULT_MAX_TRACKS,
) {
    private val tracksByPackage = linkedMapOf<String, MutableList<Track>>()

    init {
        require(retentionMillis > 0)
        require(maxTracks > 0)
    }

    @Synchronized
    fun reconcile(packageName: String, input: List<TextBlock>, nowMillis: Long): OcrReconciliationResult {
        require(nowMillis >= 0)
        tracksByPackage.values.forEach { tracks -> tracks.removeAll { nowMillis - it.lastSeenAt > retentionMillis } }
        tracksByPackage.entries.removeAll { it.value.isEmpty() }
        val tracks = tracksByPackage.getOrPut(packageName) { mutableListOf() }
        val usedTracks = mutableSetOf<Track>()
        var corrected = 0
        val deferred = linkedSetOf<String>()

        val output = input.map { block ->
            val engine = confidenceSource(block)
            val track = tracks.asSequence()
                .filter { it !in usedTracks && it.engine == engine && sameRegion(it.lastBlock, block) }
                .maxByOrNull { geometryScore(it.lastBlock, block) }
            if (track == null) {
                val newTrack = Track(block, nowMillis, engine).also { it.observe(block) }
                tracks += newTrack
                usedTracks += newTrack
                if (!newTrack.hasDecisiveWinner()) deferred += lineId(block)
                return@map block
            }

            usedTracks += track
            val previousReading = track.winner().text
            val currentKey = comparisonText(block.text)
            val previousKey = comparisonText(previousReading)
            if (currentKey == previousKey) {
                track.observe(block)
                track.lastBlock = block
                track.lastSeenAt = nowMillis
                if (!track.hasDecisiveWinner()) deferred += lineId(block)
                return@map block
            }

            val canReconcile = isNearOcrVariant(previousReading, block.text)
            if (!canReconcile) {
                // New text in the same dialogue/subtitle region starts a fresh
                // reading track, including typewriter growth and new sentences.
                track.reset(block, nowMillis)
                if (!track.hasDecisiveWinner()) deferred += lineId(block)
                return@map block
            }

            track.observe(block)
            track.lastBlock = block
            track.lastSeenAt = nowMillis
            val winner = track.winner()
            val reconciled = block.copy(
                text = winner.text,
                confidence = winner.bestBlock.confidence,
                minimumSymbolConfidence = winner.bestBlock.minimumSymbolConfidence,
                qualityEvidence = winner.bestBlock.qualityEvidence,
            )
            if (comparisonText(reconciled.text) != currentKey) corrected++
            if (!track.hasDecisiveWinner()) deferred += lineId(reconciled)
            reconciled
        }

        while (tracks.size > maxTracks) tracks.removeAt(tracks.indices.minByOrNull { tracks[it].lastSeenAt } ?: 0)
        while (tracksByPackage.size > MAX_TRACKED_PACKAGES) tracksByPackage.remove(tracksByPackage.keys.first())
        return OcrReconciliationResult(output, deferred, corrected)
    }

    @Synchronized
    fun reset(packageName: String? = null) {
        if (packageName == null) tracksByPackage.clear() else tracksByPackage.remove(packageName)
    }

    companion object {
        const val DEFAULT_RETENTION_MILLIS = 3_000L
        const val DEFAULT_MAX_TRACKS = 300
        private const val MAX_TRACKED_PACKAGES = 4
        private const val MIN_FUZZY_CODE_POINTS = 6
        private const val MIN_SINGLE_EDIT_SIMILARITY = 0.82
        private const val MIN_DOUBLE_EDIT_SIMILARITY = 0.90
        private const val CONFIDENCE_MARGIN = 0.12
        private const val STRONG_SINGLE_CONFIDENCE = 0.78

        fun lineId(block: TextBlock): String =
            "${block.semanticGroupId.orEmpty()}\u0000${block.left},${block.top},${block.right},${block.bottom}"

        /** Comparison-only Unicode normalization; emitted OCR text is never normalized. */
        fun comparisonText(text: String): String = Normalizer.normalize(
            text.trim().lowercase().filterNot { it.isWhitespace() },
            Normalizer.Form.NFKC,
        )

        fun isNearOcrVariant(first: String, second: String): Boolean {
            val a = comparisonText(first).codePoints().toArray()
            val b = comparisonText(second).codePoints().toArray()
            if (a.contentEquals(b) || a.size < MIN_FUZZY_CODE_POINTS || b.size < MIN_FUZZY_CODE_POINTS) return false
            // Prefix growth is characteristic of typewriter dialogue, not a correction.
            if (isPrefix(a, b)) return false
            val maxLength = max(a.size, b.size)
            val maxEdits = if (maxLength >= 20) 2 else 1
            val distance = editDistanceAtMost(a, b, maxEdits) ?: return false
            val similarity = 1.0 - distance.toDouble() / maxLength
            return when (distance) {
                1 -> similarity >= MIN_SINGLE_EDIT_SIMILARITY
                2 -> similarity >= MIN_DOUBLE_EDIT_SIMILARITY
                else -> false
            }
        }

        private fun isPrefix(a: IntArray, b: IntArray): Boolean {
            if (a.size == b.size) return false
            val shorter = if (a.size < b.size) a else b
            val longer = if (a.size < b.size) b else a
            return shorter.indices.all { shorter[it] == longer[it] }
        }

        private fun editDistanceAtMost(first: IntArray, second: IntArray, limit: Int): Int? {
            if (abs(first.size - second.size) > limit) return null
            var previous = IntArray(second.size + 1) { it }
            for (i in first.indices) {
                val current = IntArray(second.size + 1)
                current[0] = i + 1
                var rowMinimum = current[0]
                for (j in second.indices) {
                    current[j + 1] = minOf(
                        current[j] + 1,
                        previous[j + 1] + 1,
                        previous[j] + if (first[i] == second[j]) 0 else 1,
                    )
                    rowMinimum = min(rowMinimum, current[j + 1])
                }
                if (rowMinimum > limit) return null
                previous = current
            }
            return previous[second.size].takeIf { it <= limit }
        }

        fun sameRegion(first: TextBlock, second: TextBlock): Boolean {
            if (validBounds(first) && validBounds(second)) {
                val overlap = overlapOfSmaller(first, second)
                if (overlap >= 0.45) return true
                val firstHeight = first.bottom - first.top
                val secondHeight = second.bottom - second.top
                val scale = min(firstHeight, secondHeight).coerceAtLeast(1)
                val centerX1 = (first.left + first.right) / 2
                val centerY1 = (first.top + first.bottom) / 2
                val centerX2 = (second.left + second.right) / 2
                val centerY2 = (second.top + second.bottom) / 2
                return abs(centerX1 - centerX2) <= max(12.0, scale * 1.5).toInt() &&
                    abs(centerY1 - centerY2) <= max(8.0, scale * .65).toInt()
            }
            return first.semanticGroupId != null && first.semanticGroupId == second.semanticGroupId
        }

        private fun geometryScore(first: TextBlock, second: TextBlock): Double =
            if (validBounds(first) && validBounds(second)) overlapOfSmaller(first, second) else 0.5

        private fun overlapOfSmaller(first: TextBlock, second: TextBlock): Double {
            val width = (min(first.right, second.right) - max(first.left, second.left)).coerceAtLeast(0)
            val height = (min(first.bottom, second.bottom) - max(first.top, second.top)).coerceAtLeast(0)
            val intersection = width.toLong() * height
            val firstArea = (first.right - first.left).coerceAtLeast(0).toLong() * (first.bottom - first.top).coerceAtLeast(0)
            val secondArea = (second.right - second.left).coerceAtLeast(0).toLong() * (second.bottom - second.top).coerceAtLeast(0)
            val smaller = min(firstArea, secondArea)
            return if (smaller <= 0) 0.0 else intersection.toDouble() / smaller
        }

        private fun validBounds(block: TextBlock) = block.right > block.left && block.bottom > block.top

        private fun confidenceSource(block: TextBlock): ConfidenceSource? =
            block.qualityEvidence?.lineConfidence?.source
                ?: block.qualityEvidence?.elementMedianConfidence?.source
                ?: block.qualityEvidence?.symbolMedianConfidence?.source

        private fun confidence(block: TextBlock): Double? = block.qualityEvidence?.lineConfidence?.value
            ?: block.qualityEvidence?.elementMedianConfidence?.value
            ?: block.qualityEvidence?.symbolMedianConfidence?.value
    }

    private data class Variant(
        val text: String,
        var observations: Int = 0,
        var confidenceSum: Double = 0.0,
        var confidenceCount: Int = 0,
        var bestBlock: TextBlock,
    ) {
        val meanConfidence: Double? get() = confidenceSum.takeIf { confidenceCount > 0 }?.div(confidenceCount)
        val score: Double get() = observations.toDouble() + (meanConfidence ?: 0.0)
    }

    private class Track(
        var lastBlock: TextBlock,
        var lastSeenAt: Long,
        val engine: ConfidenceSource?,
    ) {
        private val variants = linkedMapOf<String, Variant>()

        fun observe(block: TextBlock) {
            val key = comparisonText(block.text)
            val variant = variants.getOrPut(key) { Variant(block.text, bestBlock = block) }
            variant.observations++
            confidence(block)?.let { value ->
                variant.confidenceSum += value
                variant.confidenceCount++
                if (value > (confidence(variant.bestBlock) ?: -1.0)) variant.bestBlock = block
            }
            while (variants.size > MAX_VARIANTS) {
                val weakest = variants.entries.minByOrNull { it.value.score } ?: break
                variants.remove(weakest.key)
            }
        }

        fun winner(): Variant = variants.values.maxByOrNull { it.score } ?: error("track has no readings")

        fun hasDecisiveWinner(): Boolean {
            val ranked = variants.values.sortedByDescending { it.score }
            if (ranked.size < 2) {
                val only = ranked.firstOrNull() ?: return false
                return only.observations >= 2 || (only.meanConfidence ?: 0.0) >= STRONG_SINGLE_CONFIDENCE
            }
            val winner = ranked[0]
            val runnerUp = ranked[1]
            if (winner.observations > runnerUp.observations) return true
            val winnerConfidence = winner.meanConfidence ?: return false
            val runnerConfidence = runnerUp.meanConfidence ?: return false
            return winnerConfidence - runnerConfidence >= CONFIDENCE_MARGIN
        }

        fun reset(block: TextBlock, now: Long) {
            variants.clear()
            lastBlock = block
            lastSeenAt = now
            observe(block)
        }

        companion object { private const val MAX_VARIANTS = 4 }
    }

}
