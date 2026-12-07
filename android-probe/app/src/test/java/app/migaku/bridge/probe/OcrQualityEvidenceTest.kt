package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrQualityEvidenceTest {
    @Test
    fun playServicesVersionDeterminesWhetherZeroMlKitConfidenceIsUnavailable() {
        assertEquals(
            ConfidenceAvailability.UNKNOWN,
            MlKitMetadataCapability.fromPlayServicesVersionName("22.29.99").lineAndElementConfidence,
        )
        assertEquals(
            ConfidenceAvailability.AVAILABLE,
            MlKitMetadataCapability.fromPlayServicesVersionName("22.30.0 (220300-123)").lineAndElementConfidence,
        )
        assertEquals(
            ConfidenceAvailability.AVAILABLE,
            MlKitMetadataCapability.fromPlayServicesVersionName("26.48.31 (260400-1032908445)").lineAndElementConfidence,
        )
        assertEquals(
            ConfidenceAvailability.UNKNOWN,
            MlKitMetadataCapability.fromPlayServicesVersionName(null).lineAndElementConfidence,
        )
    }

    @Test
    fun oldPlayServicesZeroIsUnknownButPositiveMlKitScoresRemainUsable() {
        val evidence = OcrQualityEvidenceBuilder.fromMlKit(
            lineConfidence = 0.0,
            elementConfidences = listOf(0.0, 0.8),
            symbolConfidences = emptyList(),
            capability = MlKitMetadataCapability(ConfidenceAvailability.UNKNOWN),
        )

        assertEquals(ConfidenceAvailability.UNKNOWN, evidence.lineConfidence?.availability)
        assertNull(evidence.lineConfidence?.value)
        assertEquals(0.8, evidence.elementMedianConfidence?.value!!, 0.0)
        assertEquals(ConfidenceAvailability.UNSUPPORTED, evidence.symbolMinimumConfidence?.availability)
        assertEquals(2, evidence.elementCount)
    }

    @Test
    fun modernMlKitPreservesRealZeroAndReportsElementQualitySeparately() {
        val evidence = OcrQualityEvidenceBuilder.fromMlKit(
            lineConfidence = 0.0,
            elementConfidences = listOf(0.0, 0.2, 0.4, 0.9),
            symbolConfidences = emptyList(),
            capability = MlKitMetadataCapability(ConfidenceAvailability.AVAILABLE),
            lowConfidenceThreshold = 0.3,
        )

        assertEquals(0.0, evidence.lineConfidence?.value!!, 0.0)
        assertEquals(0.3, evidence.elementMedianConfidence?.value!!, 1e-12)
        assertEquals(0.06, evidence.elementP10Confidence?.value!!, 1e-12)
        assertEquals(0.5, evidence.lowConfidenceElementFraction!!, 0.0)
        assertEquals(ConfidenceAvailability.UNSUPPORTED, evidence.symbolMedianConfidence?.availability)
    }

    @Test
    fun tesseractPercentIsNormalizedBeforeTheSharedLineThreshold() {
        val confidence = OcrQualityEvidenceBuilder.fromTesseractPercent(30.0)
        val lowConfidence = OcrQualityEvidenceBuilder.fromTesseractPercent(29.0)

        assertEquals(0.30, confidence.value!!, 0.0)
        assertEquals(ConfidenceSource.TESSERACT_LINE, confidence.source)
        assertTrue(OcrAutoDeliveryPolicy.passesQuality(block(confidence.value)))
        assertFalse(OcrAutoDeliveryPolicy.passesQuality(block(lowConfidence.value!!)))
        assertEquals(0.0, OcrQualityEvidenceBuilder.fromTesseractPercent(0.0).value!!, 0.0)
        assertEquals(1.0, OcrQualityEvidenceBuilder.fromTesseractPercent(100.0).value!!, 0.0)
        assertEquals(ConfidenceAvailability.UNKNOWN, OcrQualityEvidenceBuilder.fromTesseractPercent(-1.0).availability)
        assertEquals(ConfidenceAvailability.UNKNOWN, OcrQualityEvidenceBuilder.fromTesseractPercent(101.0).availability)
        assertEquals(ConfidenceAvailability.UNKNOWN, OcrQualityEvidenceBuilder.fromTesseractPercent(null).availability)
    }

    private fun block(confidence: Double) = TextBlock("recognized", 0, 0, 100, 30, confidence)
}
