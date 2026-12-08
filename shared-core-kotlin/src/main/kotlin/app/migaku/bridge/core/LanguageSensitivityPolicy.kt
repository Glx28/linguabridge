package app.migaku.bridge.core

/** User sensitivity mapping for ambiguous target-language evidence. */
object LanguageSensitivityPolicy {
    const val DEFAULT_PERCENT = 50

    /**
     * Returns the minimum classifier evidence accepted for a source setting.
     * At 50 the historic 0.65 gate is preserved; higher values admit weaker
     * ambiguous evidence, while explicit evidence for another language remains
     * ineligible regardless of this score.
     */
    fun minimumEvidence(percent: Int): Double {
        val value = percent.coerceIn(0, 100)
        val evidencePercent = if (value <= DEFAULT_PERCENT) {
            95 - value * 30 / DEFAULT_PERCENT
        } else {
            65 - (value - DEFAULT_PERCENT) * 35 / (100 - DEFAULT_PERCENT)
        }
        return evidencePercent / 100.0
    }
}
