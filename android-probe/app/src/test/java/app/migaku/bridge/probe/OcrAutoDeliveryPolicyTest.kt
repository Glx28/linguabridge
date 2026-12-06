package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrAutoDeliveryPolicyTest {
    @Test
    fun lowConfidenceOcrIsWithheldFromMigakuDelivery() {
        assertFalse(OcrAutoDeliveryPolicy.accepts(
            block("今天图书馆开门吗?", confidence = 0.71, symbolConfidence = 0.27),
            LearningLanguage.CHINESE,
        ))
    }

    @Test
    fun missingConfidenceIsNotTreatedAsVerified() {
        assertFalse(OcrAutoDeliveryPolicy.accepts(block("今日は図書館です。"), LearningLanguage.JAPANESE))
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

    private fun block(text: String, confidence: Double? = null, symbolConfidence: Double? = null) =
        TextBlock(text, 0, 0, 100, 30, confidence, symbolConfidence)
}
