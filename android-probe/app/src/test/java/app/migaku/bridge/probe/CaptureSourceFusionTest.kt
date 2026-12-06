package app.migaku.bridge.probe

import app.migaku.bridge.core.LearningLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureSourceFusionTest {
    @Test
    fun nonTargetAccessibleUiDoesNotBlockOcrForMissingTargetText() {
        assertFalse(CaptureSourceFusion.hasConfidentTargetText(listOf(block("English menu")), LearningLanguage.CHINESE))
        assertTrue(CaptureSourceFusion.hasConfidentTargetText(listOf(block("今天要去图书馆。")), LearningLanguage.CHINESE))
        assertFalse(CaptureSourceFusion.hasConfidentTargetText(listOf(block("The library is open.")), LearningLanguage.FRENCH))
        assertTrue(CaptureSourceFusion.hasConfidentTargetText(listOf(block("La bibliothèque est ouverte.")), LearningLanguage.FRENCH))
    }

    @Test
    fun overlappingPunctuationOrSingleCharacterOcrVariantPrefersNativeText() {
        val native = block("今天图书馆开门吗？", 100, 300, 800, 420)
        val punctuationVariant = block("今天图书馆开门吗?", 110, 300, 790, 420)
        assertEquals(listOf(native), CaptureSourceFusion.merge(listOf(native), listOf(punctuationVariant)))
    }

    @Test
    fun ocrTextOutsideAccessibleBoundsIsPreservedAndSortedWithNativeText() {
        val native = block("English menu", 20, 20, 500, 80)
        val ocr = block("La bibliothèque est ouverte.", 40, 300, 900, 390)
        assertEquals(listOf(native, ocr), CaptureSourceFusion.merge(listOf(native), listOf(ocr)))
    }

    @Test
    fun distinctMeaningfulTextInOverlappingBoundsIsNotCollapsed() {
        val native = block("今日は晴れです。", 100, 100, 700, 180)
        val different = block("今日は雨です。", 110, 100, 690, 180)
        assertEquals(listOf(native, different), CaptureSourceFusion.merge(listOf(native), listOf(different)))
    }

    private fun block(text: String, left: Int = 10, top: Int = 10, right: Int = 300, bottom: Int = 60) =
        TextBlock(text, left, top, right, bottom)
}
