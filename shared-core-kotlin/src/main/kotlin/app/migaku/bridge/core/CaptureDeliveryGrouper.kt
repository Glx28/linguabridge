package app.migaku.bridge.core

import java.util.Locale

/** A reader append containing one or more independently accepted capture candidates. */
data class CaptureDeliveryUnit(
    val text: String,
    val acceptedCandidates: List<String>,
)

/**
 * Combines already accepted and stabilized lines only when they map to one
 * identifiable semantic region (for example, one OCR text block or one post).
 * Each candidate remains separately acknowledgeable by the stabilization gate,
 * so presentation grouping does not weaken duplicate suppression.
 */
object CaptureDeliveryGrouper {
    /** At high grouping aggressiveness, preserve sentence/line boundaries inside one semantic post. */
    const val SEPARATE_DELIVERY_THRESHOLD = 75

    fun separatesCandidateUnits(groupingPercent: Int): Boolean =
        groupingPercent.coerceIn(0, 100) >= SEPARATE_DELIVERY_THRESHOLD

    fun group(
        ready: List<String>,
        textSegments: List<CaptureTextSegment>,
        groupingPercent: Int = 50,
    ): List<CaptureDeliveryUnit> {
        if (ready.size < 2 || textSegments.none { it.semanticGroupId != null }) {
            return ready.map { CaptureDeliveryUnit(it, listOf(it)) }
        }
        // A post may be one semantic container but contain multiple complete OCR
        // lines or sentences. At high aggressiveness, keep those independently
        // acknowledgeable candidates as separate reader entries instead of
        // recombining the entire post into one large Migaku parse.
        if (separatesCandidateUnits(groupingPercent)) {
            return ready.map { CaptureDeliveryUnit(it, listOf(it)) }
        }

        val groupText = linkedMapOf<String, StringBuilder>()
        textSegments.forEach { segment ->
            val groupId = segment.semanticGroupId ?: return@forEach
            if (segment.text.isBlank()) return@forEach
            val builder = groupText.getOrPut(groupId) { StringBuilder() }
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(segment.text)
        }
        if (groupText.isEmpty()) return ready.map { CaptureDeliveryUnit(it, listOf(it)) }

        val groupsByCandidate = ready.associateWith { candidate ->
            val canonicalCandidate = canonicalize(candidate)
            groupText.asSequence()
                .filter { (_, text) -> canonicalize(text.toString()).contains(canonicalCandidate) }
                .map { it.key }
                .toList()
        }
        val candidatesByGroup = linkedMapOf<String, MutableList<String>>()
        ready.forEach { candidate ->
            val matchingGroups = groupsByCandidate[candidate].orEmpty()
            // Ambiguous membership must not merge text across cards. This also
            // covers an identical short phrase visible in two regions.
            if (matchingGroups.size != 1) return@forEach
            candidatesByGroup.getOrPut(matchingGroups.single()) { mutableListOf() } += candidate
        }

        val consumed = mutableSetOf<String>()
        val units = mutableListOf<CaptureDeliveryUnit>()
        ready.forEach { candidate ->
            if (candidate in consumed) return@forEach
            val matchingGroups = groupsByCandidate[candidate].orEmpty()
            val groupId = matchingGroups.singleOrNull()
            val members = groupId?.let(candidatesByGroup::get).orEmpty()
            if (members.size > 1) {
                units += CaptureDeliveryUnit(members.joinToString("\n"), members.toList())
                consumed += members
            } else {
                units += CaptureDeliveryUnit(candidate, listOf(candidate))
                consumed += candidate
            }
        }
        return units
    }

    private fun canonicalize(text: String): String =
        TargetLanguageFilter.normalize(text).lowercase(Locale.ROOT)
}
