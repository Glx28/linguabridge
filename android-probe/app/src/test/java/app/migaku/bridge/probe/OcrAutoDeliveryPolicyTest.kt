package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrAutoDeliveryPolicyTest {
    @Test
    fun lowMinimumSymbolScoreDoesNotVetoAnOtherwiseUsableLine() {
        assertTrue(OcrAutoDeliveryPolicy.accepts(
            block("今天图书馆开门吗?", confidence = 0.71, symbolConfidence = 0.27),
            LearningLanguage.CHINESE,
        ))
    }

    @Test
    fun missingConfidenceRemainsUnknownAndUsesLanguageAndStabilityGates() {
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(block("今日は図書館です。")))
        assertTrue(OcrAutoDeliveryPolicy.accepts(block("今日は図書館です。"), LearningLanguage.JAPANESE))
    }

    @Test
    fun highConfidenceTargetTextCanPassInEachSupportedLanguage() {
        assertTrue(OcrAutoDeliveryPolicy.accepts(block("今日は図書館です。", 0.91, 0.72), LearningLanguage.JAPANESE))
        assertTrue(OcrAutoDeliveryPolicy.accepts(block("今天我们去图书馆。", 0.91, 0.72), LearningLanguage.CHINESE))
        assertTrue(OcrAutoDeliveryPolicy.accepts(block("La bibliothèque est ouverte.", 0.91, 0.72), LearningLanguage.FRENCH))
    }

    @Test
    fun highConfidenceNonTargetTextIsStillRejected() {
        assertFalse(OcrAutoDeliveryPolicy.accepts(block("The library is open.", 0.99, 0.98), LearningLanguage.FRENCH))
    }

    @Test
    fun qualityAndLanguageRejectionsCanBeDiagnosedSeparately() {
        val clearEnglish = block("The library is open.", 0.99, 0.98)
        val noisyChinese = block("今天图书馆开门吗?", 0.71, 0.27)
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(clearEnglish))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(clearEnglish, LearningLanguage.CHINESE))
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(noisyChinese))
        assertTrue(OcrAutoDeliveryPolicy.matchesLanguage(noisyChinese, LearningLanguage.CHINESE))
    }

    @Test
    fun configurableConfidenceThresholdChangesOcrQualityGate() {
        val mediumConfidenceChinese = block("今天图书馆开门吗?", 0.58, 0.52)
        assertFalse(OcrAutoDeliveryPolicy.passesQuality(mediumConfidenceChinese, 60))
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(mediumConfidenceChinese, 55))
        assertTrue(OcrAutoDeliveryPolicy.accepts(mediumConfidenceChinese, LearningLanguage.CHINESE, 55))
        assertFalse(OcrAutoDeliveryPolicy.accepts(mediumConfidenceChinese, LearningLanguage.CHINESE, 70))
    }

    @Test
    fun genuinelyLowLineConfidenceStillFailsTheConfiguredQualityGate() {
        assertFalse(OcrAutoDeliveryPolicy.passesQuality(block("今日は図書館です。", 0.28, 0.04)))
    }

    @Test
    fun ambiguousHanOnlyLineCanUseLanguageEvidenceFromItsOwnOcrGroup() {
        val line = block("下午見", 0.74, 0.21)
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE))
        assertTrue(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE, contextAccepted = true))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE, contextAccepted = false))
    }

    @Test
    fun statisticallyResolvedLongHanOnlyLinePassesTheFinalBlockGate() {
        // This line has only a low-confidence selected-target prior until the
        // grouped language identifier resolves Chinese versus Japanese.
        val line = block("周末我们去河边看日落，再买两杯热奶茶。", 0.58, 0.31)
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(line, 30))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE))
        assertTrue(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE, contextAccepted = true))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(line, LearningLanguage.CHINESE, contextAccepted = false))
    }

    private fun block(text: String, confidence: Double? = null, symbolConfidence: Double? = null) =
        TextBlock(text, 0, 0, 100, 30, confidence, symbolConfidence)
}
