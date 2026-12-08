package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.LanguageSensitivityPolicy
import app.migaku.bridge.core.TargetLanguageFilter

/** Conservative quality gate for pixel-derived text before it can reach Migaku. */
internal object OcrAutoDeliveryPolicy {
    const val KEY_MIN_LINE_CONFIDENCE_PERCENT = "ocr_min_confidence_percent"
    // Keep uncertain but target-language text for language and temporal gates.
    const val DEFAULT_MIN_LINE_CONFIDENCE_PERCENT = 30
    const val SYMBOL_CONFIDENCE_DIAGNOSTIC_THRESHOLD = 0.40

    fun passesQuality(block: TextBlock, minimumLineConfidencePercent: Int = DEFAULT_MIN_LINE_CONFIDENCE_PERCENT): Boolean {
        // Some unbundled ML Kit / Play services combinations report confidence as
        // unavailable. Unknown evidence must not be mistaken for a zero score.
        // Target-language filtering and StableTextCaptureGate still apply later.
        val lineConfidence = block.confidence ?: return true
        return lineConfidence >= minimumLineConfidencePercent.coerceIn(0, 100) / 100.0
    }

    fun passesMinimumTextHeight(block: TextBlock, minimumHeightDp: Int, density: Float): Boolean {
        if (minimumHeightDp <= 0) return true
        if (!density.isFinite() || density <= 0f) return false
        val heightPx = (block.bottom - block.top).coerceAtLeast(0)
        return heightPx / density >= minimumHeightDp.coerceIn(0, 60)
    }

    fun matchesLanguage(
        block: TextBlock,
        language: LearningLanguage,
        contextAccepted: Boolean = false,
        languageFilterPercent: Int = AppOcrLanguageSensitivity.DEFAULT_PERCENT,
    ): Boolean {
        val filter = TargetLanguageFilter(language)
        // Only ambiguous evidence may be relaxed by the user's sensitivity
        // setting. Explicitly conflicting evidence (kana in a Chinese target,
        // English markers, another language's lexical markers, etc.) remains
        // rejected at every slider position.
        val ambiguous = filter.languageEvidenceReason(block.text) != null
        if (contextAccepted && ambiguous) return true
        val evidence = languageEvidence(block, language) ?: return false
        return evidence >= AppOcrLanguageSensitivity.minimumEvidence(languageFilterPercent) &&
            (ambiguous || filter.processText(block.text).any { it.accepted })
    }

    /** Heuristic classifier evidence available for sensitivity tuning. */
    fun languageEvidence(block: TextBlock, language: LearningLanguage): Double? {
        val filter = TargetLanguageFilter(language)
        val decisions = filter.processText(block.text)
        val accepted = decisions.filter { it.accepted }.maxOfOrNull { it.confidence }
        if (accepted != null) return accepted
        if (filter.languageEvidenceReason(block.text) == null) return null
        return decisions.minOfOrNull { it.confidence }
    }

    fun accepts(
        block: TextBlock,
        language: LearningLanguage,
        minimumLineConfidencePercent: Int = DEFAULT_MIN_LINE_CONFIDENCE_PERCENT,
    ): Boolean = passesQuality(block, minimumLineConfidencePercent) && matchesLanguage(block, language)
}

/** Maps the language-filter slider onto the evidence floor for ambiguous text. */
internal object AppOcrLanguageSensitivity {
    const val DEFAULT_PERCENT = 50

    fun minimumEvidence(percent: Int): Double {
        return LanguageSensitivityPolicy.minimumEvidence(percent)
    }

    fun label(percent: Int): String {
        val value = percent.coerceIn(0, 100)
        val level = when {
            value < 25 -> "Strict"
            value < 45 -> "Careful"
            value < 60 -> "Balanced"
            value < 80 -> "Relaxed"
            else -> "Permissive"
        }
        return "$level · $value%"
    }
}
