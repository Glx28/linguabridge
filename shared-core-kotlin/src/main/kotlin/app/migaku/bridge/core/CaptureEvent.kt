package app.migaku.bridge.core

/** Platform-neutral text event; platform adapters should not perform language filtering. */
data class CaptureEvent(
    val eventId: String,
    val timestampEpochSeconds: Double,
    val source: String,
    val applicationId: String,
    val rawText: String,
    val confidence: Double? = null,
    val contentId: String? = null,
    val languageHint: String? = null,
    /** Target language independently resolved for uncertain lines in this snapshot. */
    val languageEvidenceLanguage: String? = null,
    /** Optional per-source language sensitivity (0 strict, 50 legacy, 100 permissive). */
    val languageFilterPercent: Int? = null,
    val isSnapshot: Boolean = true,
    val visibilityId: String? = null,
    /** Text fragments retain their source semantic group for safe local context. */
    val textSegments: List<CaptureTextSegment> = emptyList(),
) {
    init {
        require(timestampEpochSeconds.isFinite()) { "capture timestamp must be finite" }
    }
}

data class CaptureTextSegment(
    val text: String,
    val semanticGroupId: String?,
)

enum class LearningLanguage(val code: String) {
    CHINESE("zh"), JAPANESE("ja"), FRENCH("fr");

    companion object {
        fun fromCode(code: String): LearningLanguage = entries.firstOrNull { it.code == code }
            ?: throw IllegalArgumentException("unsupported learning language: $code")
    }
}

data class TextDecision(
    val text: String,
    val accepted: Boolean,
    val language: String?,
    val confidence: Double,
    val reason: String,
)

data class FilterResult(
    val eventId: String,
    val target: LearningLanguage,
    val decisions: List<TextDecision>,
) {
    val acceptedText: List<String> get() = decisions.filter(TextDecision::accepted).map(TextDecision::text)
}
