package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.StableTextCaptureGate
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

    fun matchesLanguage(block: TextBlock, language: LearningLanguage, contextAccepted: Boolean = false): Boolean {
        val filter = TargetLanguageFilter(language)
        val accepted = filter.processText(block.text).any { decision ->
            decision.accepted && decision.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE
        }
        return accepted || contextAccepted && filter.isContextuallyAmbiguous(block.text)
    }

    fun accepts(
        block: TextBlock,
        language: LearningLanguage,
        minimumLineConfidencePercent: Int = DEFAULT_MIN_LINE_CONFIDENCE_PERCENT,
    ): Boolean = passesQuality(block, minimumLineConfidencePercent) && matchesLanguage(block, language)
}
