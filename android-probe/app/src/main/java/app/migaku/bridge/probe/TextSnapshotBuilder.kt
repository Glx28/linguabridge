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
            .map { TextBlock(it.text, it.left, it.top, it.right, it.bottom, it.confidence, it.minimumSymbolConfidence, it.semanticGroupId) }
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
     * while 1 inserts a paragraph break for almost any positive vertical gap.
     */
    fun groupedText(
        blocks: List<TextBlock>,
        aggressiveness: Float = DEFAULT_GROUPING_AGGRESSIVENESS,
    ): String {
        if (blocks.isEmpty()) return ""
        val intensity = aggressiveness.takeIf(Float::isFinite)
            ?.coerceIn(MIN_GROUPING_AGGRESSIVENESS, MAX_GROUPING_AGGRESSIVENESS)
            ?: DEFAULT_GROUPING_AGGRESSIVENESS
        val minimumGap = (DEFAULT_MIN_GROUP_GAP_PX * (1f - intensity) + AGGRESSIVE_MIN_GROUP_GAP_PX * intensity).toInt()
        val lineHeightRatio = DEFAULT_GROUP_GAP_HEIGHT_RATIO * (1f - intensity) + AGGRESSIVE_GROUP_GAP_HEIGHT_RATIO * intensity
        val ordered = blocks.sortedWith(compareBy<TextBlock> { it.top }.thenBy { it.left }.thenBy { it.bottom })
        val output = StringBuilder()
        var previous: TextBlock? = null
        for (block in ordered) {
            val prior = previous
            if (prior != null) {
                val verticalGap = block.top - prior.bottom
                val lineHeight = maxOf(1, prior.bottom - prior.top)
                val semanticBoundary = prior.semanticGroupId != block.semanticGroupId &&
                    (prior.semanticGroupId != null || block.semanticGroupId != null)
                val visualBoundary = verticalGap > maxOf(minimumGap, (lineHeight * lineHeightRatio).toInt())
                output.append(if (semanticBoundary || visualBoundary) "\n\n" else "\n")
            }
            output.append(block.text)
            previous = block
        }
        return output.toString()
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
    private const val DEFAULT_MIN_GROUP_GAP_PX = 36
    private const val AGGRESSIVE_MIN_GROUP_GAP_PX = 2
    private const val DEFAULT_GROUP_GAP_HEIGHT_RATIO = 1.6f
    private const val AGGRESSIVE_GROUP_GAP_HEIGHT_RATIO = 0.05f
}
