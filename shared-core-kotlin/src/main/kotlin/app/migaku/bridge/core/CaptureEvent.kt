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
    val isSnapshot: Boolean = true,
    val visibilityId: String? = null,
) {
    init {
        require(timestampEpochSeconds.isFinite()) { "capture timestamp must be finite" }
    }
}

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
