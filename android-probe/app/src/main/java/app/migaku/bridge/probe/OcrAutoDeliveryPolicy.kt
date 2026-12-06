package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.StableTextCaptureGate
import app.migaku.bridge.core.TargetLanguageFilter

/** Conservative quality gate for pixel-derived text before it can reach Migaku. */
internal object OcrAutoDeliveryPolicy {
    const val MIN_LINE_CONFIDENCE = 0.80
    const val MIN_SYMBOL_CONFIDENCE = 0.40

    fun accepts(block: TextBlock, language: LearningLanguage): Boolean {
        val lineConfidence = block.confidence ?: return false
        val symbolConfidence = block.minimumSymbolConfidence ?: return false
        if (lineConfidence < MIN_LINE_CONFIDENCE || symbolConfidence < MIN_SYMBOL_CONFIDENCE) return false
        return TargetLanguageFilter(language).processText(block.text).any { decision ->
            decision.accepted && decision.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE
        }
    }
}
