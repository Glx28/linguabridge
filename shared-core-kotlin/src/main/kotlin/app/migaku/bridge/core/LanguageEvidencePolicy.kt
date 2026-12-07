package app.migaku.bridge.core

/**
 * Conservative use of statistical language identification as supporting evidence.
 * Scores describe the best hypotheses for the whole input; they are not calibrated
 * probabilities and must not override clear script or lexical evidence.
 */
object LanguageEvidencePolicy {
    private const val STRONG_TARGET_SCORE = 0.78
    private const val MIN_MARGIN = 0.18

    /** Resolve only filter decisions explicitly marked ambiguous or prior-only. */
    fun canResolveAmbiguity(
        target: LearningLanguage,
        text: String,
        evidence: Map<String, Float>,
        baseReason: String,
    ): Boolean {
        if (baseReason !in AMBIGUOUS_REASONS[target].orEmpty()) return false
        val normalized = TargetLanguageFilter.normalize(text)
        val meaningfulLength = when (target) {
            LearningLanguage.CHINESE, LearningLanguage.JAPANESE -> normalized.count(::isHanOrKana)
            LearningLanguage.FRENCH -> normalized.count(::isLatinLetter)
        }
        val minimumLength = when (target) {
            LearningLanguage.CHINESE, LearningLanguage.JAPANESE -> 6
            LearningLanguage.FRENCH -> 16
        }
        if (meaningfulLength < minimumLength) return false

        val targetScore = evidence[target.code] ?: return false
        if (!targetScore.isFinite() || targetScore < STRONG_TARGET_SCORE) return false
        // Compare against every reported alternative, not only the most common
        // pair. In particular, French must not win merely because English scored
        // low when German, Spanish, Portuguese or Italian scored higher.
        val competingTargetScore = evidence.asSequence()
            .filter { (language, score) -> language != target.code && score.isFinite() }
            .maxOfOrNull { (_, score) -> score } ?: 0f
        return targetScore - competingTargetScore >= MIN_MARGIN
    }

    private fun isHanOrKana(char: Char): Boolean =
        char.code in 0x3400..0x4DBF || char.code in 0x4E00..0x9FFF ||
            char.code in 0xF900..0xFAFF || char.code in 0x3040..0x30FF ||
            char.code in 0x31F0..0x31FF

    private fun isLatinLetter(char: Char): Boolean = char.isLetter() && char.code < 0x0250

    private val AMBIGUOUS_REASONS = mapOf(
        LearningLanguage.CHINESE to setOf("rejected:ambiguous-han-only", "han-only-selected-target-prior"),
        LearningLanguage.JAPANESE to setOf("rejected:ambiguous-han-only", "han-only-selected-target-prior"),
        LearningLanguage.FRENCH to setOf("rejected:ambiguous-latin-text"),
    )
}
