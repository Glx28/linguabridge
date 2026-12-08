package app.migaku.bridge.probe

import java.util.Locale
import java.security.MessageDigest

/**
 * Conservative sub-line segmentation for common social-feed metadata. This is used
 * only when a per-app profile asks for aggressive grouping or has learned a filter.
 * It does not rewrite OCR text in the normal/default capture mode.
 */
object OcrTextSegmentationPolicy {
    private val feedTypeTags = setOf("视频", "笔记", "直播", "图文")
    private val engagement = Regex("^[0-9]+(?:[.,][0-9]+)?\\s*(?:万|千|[kKmM])?\\s*(?:赞|评论|收藏|分享)$")
    private val author = Regex("^(?:来自|作者[:：]?)\\s*.+$")
    private val authorPrefix = Regex("\\s+(?=(?:来自|作者[:：]?)\\s*)")
    private val trailingEngagement = Regex("\\s+(?=[0-9]+(?:[.,][0-9]+)?\\s*(?:万|千|[kKmM])?\\s*(?:赞|评论|收藏|分享)$)")
    private val contentTagRule = "role:feed-type-tag"
    private val authorRule = "role:author-metadata"
    private val engagementRule = "role:engagement-metadata"
    private const val exactHashPrefix = "exact-sha256:"

    /** Split only at explicit feed boundaries and recognizable metadata roles. */
    fun split(text: String): List<String> = text
        .replace('\r', '\n')
        .split('\n')
        .flatMap { it.split(Regex("\\s*[|｜]\\s*")) }
        .flatMap(::splitFeedPiece)
        .map(String::trim)
        .filter(String::isNotEmpty)

    private fun splitFeedPiece(piece: String): List<String> {
        var remaining = piece.trim()
        if (remaining.isEmpty()) return emptyList()
        val result = mutableListOf<String>()

        val typeTag = Regex("^(视频|笔记|直播|图文)(?=\\s|$)").find(remaining)
        if (typeTag != null) {
            result += typeTag.value
            remaining = remaining.drop(typeTag.range.last + 1).trim()
        }

        val authorStart = authorPrefix.find(remaining)?.range?.first
        if (authorStart != null) {
            val lead = remaining.substring(0, authorStart).trim()
            if (lead.isNotEmpty()) result += splitTrailingEngagement(lead)
            remaining = remaining.substring(authorStart).trim()
        }

        if (remaining.isNotEmpty()) result += splitTrailingEngagement(remaining)
        return result
    }

    private fun splitTrailingEngagement(text: String): List<String> {
        val match = trailingEngagement.find(text) ?: return listOf(text)
        val lead = text.substring(0, match.range.first).trim()
        val tail = text.substring(match.range.first).trim()
        return listOfNotNull(lead.takeIf(String::isNotEmpty), tail.takeIf(String::isNotEmpty))
    }

    /** Convert a user-marked See less sample into an app-scoped rule. */
    fun rulesFor(text: String): Set<String> {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return emptySet()
        return setOf(when {
            normalized in feedTypeTags -> contentTagRule
            author.matches(normalized) -> authorRule
            engagement.matches(normalized) -> engagementRule
            else -> exactHashPrefix + digest(normalized)
        })
    }

    fun isSuppressed(text: String, rules: Set<String>): Boolean {
        if (rules.isEmpty()) return false
        val normalized = normalize(text)
        if (normalized.isEmpty()) return false
        return rules.any { rule ->
            when {
                rule == contentTagRule -> normalized in feedTypeTags
                rule == authorRule -> author.matches(normalized)
                rule == engagementRule -> engagement.matches(normalized)
                rule.startsWith(exactHashPrefix) -> digest(normalized) == rule.removePrefix(exactHashPrefix)
                else -> false
            }
        }
    }

    /** Remove only matching sub-pieces; preserve the remaining post text. */
    fun removeSuppressed(text: String, rules: Set<String>): String {
        if (rules.isEmpty()) return text
        val pieces = split(text)
        if (pieces.isEmpty()) return text.takeIf { !isSuppressed(it, rules) }.orEmpty()
        return pieces.filterNot { isSuppressed(it, rules) }.joinToString(" ").trim()
    }

    private fun normalize(text: String): String = text
        .replace('\u200B', ' ')
        .replace('\uFEFF', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()
        .lowercase(Locale.ROOT)

    private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}
