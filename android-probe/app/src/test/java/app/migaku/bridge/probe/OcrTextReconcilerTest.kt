package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrTextReconcilerTest {
    @Test
    fun unknownConfidenceWaitsForRepeatedSameReading() {
        val reconciler = OcrTextReconciler()
        val first = reconciler.reconcile(APP, listOf(block("今天我不想出去。")), 100)
        assertTrue(OcrTextReconciler.lineId(first.lines.single()) in first.deferredLineIds)

        val confirmed = reconciler.reconcile(APP, listOf(block("今天我不想出去。")), 700)
        assertTrue(confirmed.deferredLineIds.isEmpty())
        assertEquals("今天我不想出去。", confirmed.lines.single().text)
    }

    @Test
    fun repeatedNearVariantCorrectsOneCharacterWithoutInventingText() {
        val reconciler = OcrTextReconciler()
        reconciler.reconcile(APP, listOf(block("今天我不想出去。")), 100)
        val ambiguous = reconciler.reconcile(APP, listOf(block("今天我不想出云。")), 500)
        assertFalse(ambiguous.deferredLineIds.isEmpty())

        val corrected = reconciler.reconcile(APP, listOf(block("今天我不想出云。")), 900)
        assertTrue(corrected.deferredLineIds.isEmpty())
        assertEquals("今天我不想出云。", corrected.lines.single().text)
        assertEquals(0, corrected.correctedLineCount)
    }

    @Test
    fun confidenceCanChooseTheStrongerObservedReading() {
        val reconciler = OcrTextReconciler()
        reconciler.reconcile(APP, listOf(block("今天我不想出去。", confidence = .72)), 100)
        val result = reconciler.reconcile(APP, listOf(block("今天我不想出云。", confidence = .48)), 500)

        assertTrue(result.deferredLineIds.isEmpty())
        assertEquals("今天我不想出去。", result.lines.single().text)
        assertEquals(1, result.correctedLineCount)
    }

    @Test
    fun meaningfulChangeAndTypewriterGrowthAreNotReconciledAsOcrTypos() {
        assertFalse(OcrTextReconciler.isNearOcrVariant("今天我不想出去。", "今天我想去学校。"))
        assertFalse(OcrTextReconciler.isNearOcrVariant("今日はいい天気", "今日はいい天気ですね。"))
    }

    @Test
    fun separateGeometryDoesNotShareReadings() {
        val reconciler = OcrTextReconciler()
        reconciler.reconcile(APP, listOf(block("今天我不想出去。", left = 10)), 100)
        val result = reconciler.reconcile(APP, listOf(block("今天我不想出云。", left = 700)), 500)

        assertEquals("今天我不想出云。", result.lines.single().text)
        assertTrue(result.deferredLineIds.contains(OcrTextReconciler.lineId(result.lines.single())))
    }

    @Test
    fun expiredTrackDoesNotCorrectALaterEncounter() {
        val reconciler = OcrTextReconciler()
        reconciler.reconcile(APP, listOf(block("今天我不想出去。", confidence = .9)), 100)
        val later = reconciler.reconcile(APP, listOf(block("今天我不想出云。", confidence = .8)), 5_000)
        assertEquals("今天我不想出云。", later.lines.single().text)
        assertTrue(later.deferredLineIds.isEmpty())
    }

    private fun block(text: String, left: Int = 20, confidence: Double? = null): TextBlock {
        val evidence = confidence?.let {
            OcrQualityEvidence(
                lineConfidence = ConfidenceMeasurement(it, ConfidenceSource.ML_KIT_LINE, ConfidenceAvailability.AVAILABLE),
            )
        }
        return TextBlock(
            text = text,
            left = left,
            top = 100,
            right = left + 500,
            bottom = 150,
            confidence = confidence,
            semanticGroupId = "ocr-block:0",
            qualityEvidence = evidence,
        )
    }

    private companion object { const val APP = "test.ocr.reconcile" }
}
