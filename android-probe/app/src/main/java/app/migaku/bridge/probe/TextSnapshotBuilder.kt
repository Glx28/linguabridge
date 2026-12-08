package app.migaku.bridge.probe

/** Pure Kotlin filtering and ordering for node data; kept independent of Android APIs for tests. */
object TextSnapshotBuilder {
    data class Candidate(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val visible: Boolean = true,
        val editable: Boolean = false,
        val password: Boolean = false,
        val confidence: Double? = null,
        val minimumSymbolConfidence: Double? = null,
        val semanticGroupId: String? = null,
        val qualityEvidence: OcrQualityEvidence? = null,
    )

    /** Stable within one accessibility snapshot; path disambiguates separate lists with the same row indexes. */
    fun semanticGroupIdForNode(
        nodePath: String,
        inheritedGroupId: String?,
        isCollectionContainer: Boolean,
        rowIndex: Int?,
        columnIndex: Int?,
    ): String? {
        val container = if (isCollectionContainer) "$nodePath:collection" else inheritedGroupId
        return if (rowIndex != null && rowIndex >= 0 || columnIndex != null && columnIndex >= 0) {
            "${container ?: nodePath}:item:${rowIndex ?: -1}:${columnIndex ?: -1}"
        } else container
    }

    fun build(candidates: Iterable<Candidate>): List<TextBlock> {
        val blocks = candidates.asSequence()
            .filter { it.visible && !it.editable && !it.password }
            .map { it.copy(text = normalizeBlock(it.text)) }
            .filter { it.text.isNotEmpty() }
            .sortedWith(compareBy<Candidate> { it.top }.thenBy { it.left }.thenBy { it.bottom })
            .map {
                TextBlock(
                    it.text,
                    it.left,
                    it.top,
                    it.right,
                    it.bottom,
                    it.confidence,
                    it.minimumSymbolConfidence,
                    it.semanticGroupId,
                    it.qualityEvidence,
                )
            }
            .distinctBy { listOf(it.text, it.left, it.top, it.right, it.bottom, it.semanticGroupId) }
            .toList()
        return removeAggregatedContainers(blocks)
    }

    /**
     * Remove accessibility nodes that repeat the text exposed by their children.
     * Query the narrower of the candidate's horizontal and vertical ranges first,
     * avoiding an unconditional all-pairs scan on ordinary long feeds.
     */
    private fun removeAggregatedContainers(blocks: List<TextBlock>): List<TextBlock> {
        if (blocks.size < 3) return blocks
        val byLeft = blocks.indices.sortedWith(compareBy<Int> { blocks[it].left }.thenBy { it })
        val byTop = blocks.indices.sortedWith(compareBy<Int> { blocks[it].top }.thenBy { it })

        return blocks.filterIndexed { index, candidate ->
            val leftRange = rangeByCoordinate(byLeft, blocks, candidate.left, candidate.right) { it.left }
            val topRange = rangeByCoordinate(byTop, blocks, candidate.top, candidate.bottom) { it.top }
            val candidates = if (leftRange.last - leftRange.first <= topRange.last - topRange.first) {
                byLeft.subList(leftRange.first, leftRange.last)
            } else {
                byTop.subList(topRange.first, topRange.last)
            }

            val containedText = HashSet<String>()
            var coveredCharacters = 0
            var aggregate = false
            for (otherIndex in candidates) {
                if (otherIndex == index) continue
                val other = blocks[otherIndex]
                if (other.text.length < 3 || !contains(candidate, other) || !candidate.text.contains(other.text)) continue
                if (containedText.add(other.text)) {
                    coveredCharacters += other.text.length
                    if (containedText.size >= 2 &&
                        coveredCharacters.coerceAtMost(candidate.text.length).toDouble() /
                        candidate.text.length.coerceAtLeast(1) >= .72
                    ) {
                        aggregate = true
                        break
                    }
                }
            }
            !aggregate
        }
    }

    private fun rangeByCoordinate(
        sortedIndices: List<Int>,
        blocks: List<TextBlock>,
        minimum: Int,
        maximum: Int,
        coordinate: (TextBlock) -> Int,
    ): IntRangeExclusive {
        val start = lowerBound(sortedIndices, blocks, minimum, coordinate)
        val end = upperBound(sortedIndices, blocks, maximum, coordinate)
        return IntRangeExclusive(start, maxOf(start, end))
    }

    private fun lowerBound(
        sortedIndices: List<Int>,
        blocks: List<TextBlock>,
        value: Int,
        coordinate: (TextBlock) -> Int,
    ): Int {
        var low = 0
        var high = sortedIndices.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (coordinate(blocks[sortedIndices[middle]]) < value) low = middle + 1 else high = middle
        }
        return low
    }

    private fun upperBound(
        sortedIndices: List<Int>,
        blocks: List<TextBlock>,
        value: Int,
        coordinate: (TextBlock) -> Int,
    ): Int {
        var low = 0
        var high = sortedIndices.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (coordinate(blocks[sortedIndices[middle]]) <= value) low = middle + 1 else high = middle
        }
        return low
    }

    private data class IntRangeExclusive(val first: Int, val last: Int)

    /**
     * Keep paragraph/list boundaries while retaining lines belonging to one text group.
     * [aggressiveness] is a UI-friendly 0..1 value: 0 keeps the previous lazy threshold,
     * while 1 inserts a paragraph break for near-touching lines, tolerating a small
     * amount of OCR-box overlap. This lets the app-specific Split control separate
     * tightly packed wrapped text instead of being limited to visibly empty pixels.
     */
    fun groupedText(
        blocks: List<TextBlock>,
        aggressiveness: Float = DEFAULT_GROUPING_AGGRESSIVENESS,
    ): String {
        if (blocks.isEmpty()) return ""
        val intensity = aggressiveness.takeIf(Float::isFinite)
            ?.coerceIn(MIN_GROUPING_AGGRESSIVENESS, MAX_GROUPING_AGGRESSIVENESS)
            ?: DEFAULT_GROUPING_AGGRESSIVENESS
        val ordered = orderSemanticGroupsForReading(blocks)
        val output = StringBuilder()
        var previous: TextBlock? = null
        for (block in ordered) {
            val prior = previous
            if (prior != null) {
                val semanticBoundary = prior.semanticGroupId != block.semanticGroupId &&
                    (prior.semanticGroupId != null || block.semanticGroupId != null)
                val visualBoundary = separatesByVisualGap(prior, block, intensity)
                val forcedLineBoundary = intensity >= FORCE_LINE_SPLIT_PERCENT / 100f &&
                    prior.semanticGroupId != null && prior.semanticGroupId == block.semanticGroupId
                output.append(if (semanticBoundary || visualBoundary || forcedLineBoundary) "\n\n" else "\n")
            }
            output.append(block.text)
            previous = block
        }
        return output.toString()
    }

    /** Shared geometry rule for text rendering, the live preview, and Split calibration. */
    fun separatesByVisualGap(previous: TextBlock, current: TextBlock, aggressiveness: Float): Boolean {
        val intensity = aggressiveness.takeIf(Float::isFinite)
            ?.coerceIn(MIN_GROUPING_AGGRESSIVENESS, MAX_GROUPING_AGGRESSIVENESS)
            ?: DEFAULT_GROUPING_AGGRESSIVENESS
        val lineGapRatio = DEFAULT_GROUP_GAP_HEIGHT_RATIO * (1f - intensity) + AGGRESSIVE_GROUP_GAP_HEIGHT_RATIO * intensity
        val verticalGap = current.top - previous.bottom
        val previousHeight = maxOf(1, previous.bottom - previous.top)
        val currentHeight = maxOf(1, current.bottom - current.top)
        val localLineHeight = maxOf(1f, (previousHeight + currentHeight) / 2f)
        return verticalGap / localLineHeight > lineGapRatio
    }

    /**
     * Keep semantically identified cards or OCR text blocks contiguous. A global
     * y/x sort interleaves lines from adjacent columns (for example, a masonry feed)
     * even when the capture adapter has already identified each card independently.
     * Unidentified blocks retain the prior geometric reading order.
     */
    private fun orderSemanticGroupsForReading(blocks: List<TextBlock>): List<TextBlock> {
        if (blocks.size < 2 || blocks.all { it.semanticGroupId == null }) {
            return blocks.sortedWith(compareBy<TextBlock> { it.top }.thenBy { it.left }.thenBy { it.bottom })
        }

        data class GroupKey(val semanticId: String?, val ungroupedIndex: Int?)
        data class PositionedBlock(val index: Int, val block: TextBlock)
        data class SemanticGroup(val blocks: List<PositionedBlock>) {
            val top: Int = this.blocks.minOf { positioned: PositionedBlock -> positioned.block.top }
            val left: Int = this.blocks.minOf { positioned: PositionedBlock -> positioned.block.left }
            val stableIndex: Int = this.blocks.minOf { positioned: PositionedBlock -> positioned.index }
        }

        return blocks.withIndex()
            .map { PositionedBlock(it.index, it.value) }
            .groupBy { positioned ->
                val semanticId = positioned.block.semanticGroupId
                if (semanticId == null) GroupKey(null, positioned.index) else GroupKey(semanticId, null)
            }
            .map { (_, members) -> SemanticGroup(members) }
            .sortedWith(compareBy<SemanticGroup> { it.top }.thenBy { it.left }.thenBy { it.stableIndex })
            .flatMap { group ->
                group.blocks.sortedWith(
                    compareBy<PositionedBlock> { it.block.top }
                        .thenBy { it.block.left }
                        .thenBy { it.block.bottom }
                        .thenBy { it.index },
                ).map { it.block }
            }
    }

    fun normalize(text: String): String = text
        .replace("\u200B", "")
        .replace("\uFEFF", "")
        .replace(Regex("[\\t\\r\\n ]+"), " ")
        .trim()

    fun normalizeBlock(text: String): String = text
        .replace("\u200B", "")
        .replace("\uFEFF", "")
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .joinToString("\n") { line -> line.replace(Regex("[\\t ]+"), " ").trim() }
        .trim()

    private fun contains(parent: TextBlock, child: TextBlock): Boolean =
        parent.left <= child.left && parent.top <= child.top && parent.right >= child.right && parent.bottom >= child.bottom &&
            (parent.left < child.left || parent.top < child.top || parent.right > child.right || parent.bottom > child.bottom)

    const val DEFAULT_GROUPING_AGGRESSIVENESS = 0f
    const val MIN_GROUPING_AGGRESSIVENESS = 0f
    const val MAX_GROUPING_AGGRESSIVENESS = 1f
    const val FORCE_LINE_SPLIT_PERCENT = 90
    private const val DEFAULT_GROUP_GAP_HEIGHT_RATIO = 1.6f
    private const val AGGRESSIVE_GROUP_GAP_HEIGHT_RATIO = -0.15f
}
