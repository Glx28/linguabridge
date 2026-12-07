package app.migaku.bridge.probe

/** Where a confidence score came from; values from different engines are not interchangeable. */
enum class ConfidenceSource {
    ML_KIT_LINE,
    ML_KIT_ELEMENT_MEDIAN,
    ML_KIT_ELEMENT_P10,
    ML_KIT_SYMBOL_MINIMUM,
    ML_KIT_SYMBOL_MEDIAN,
    TESSERACT_LINE,
}

enum class ConfidenceAvailability {
    AVAILABLE,
    UNKNOWN,
    UNSUPPORTED,
}

/** A normalized 0..1 score, or explicit metadata about why no score exists. */
data class ConfidenceMeasurement(
    val value: Double?,
    val source: ConfidenceSource,
    val availability: ConfidenceAvailability,
) {
    init {
        require(value == null || value.isFinite() && value in 0.0..1.0) {
            "available confidence must be finite and normalized to 0..1"
        }
        require((availability == ConfidenceAvailability.AVAILABLE) == (value != null)) {
            "only available confidence measurements may contain a value"
        }
    }
}

data class OcrQualityEvidence(
    val lineConfidence: ConfidenceMeasurement? = null,
    val elementMedianConfidence: ConfidenceMeasurement? = null,
    val elementP10Confidence: ConfidenceMeasurement? = null,
    val symbolMinimumConfidence: ConfidenceMeasurement? = null,
    val symbolMedianConfidence: ConfidenceMeasurement? = null,
    val lowConfidenceElementFraction: Double? = null,
    val elementCount: Int = 0,
    val symbolCount: Int = 0,
)

/** ML Kit documents line/element confidence as unavailable (zero) on old GMS. */
data class MlKitMetadataCapability(
    val lineAndElementConfidence: ConfidenceAvailability,
) {
    companion object {
        private val VERSION_PREFIX = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?")

        fun fromPlayServicesVersionName(versionName: String?): MlKitMetadataCapability {
            val match = versionName?.let(VERSION_PREFIX::find)
                ?: return MlKitMetadataCapability(ConfidenceAvailability.UNKNOWN)
            val major = match.groupValues[1].toIntOrNull()
                ?: return MlKitMetadataCapability(ConfidenceAvailability.UNKNOWN)
            val minor = match.groupValues[2].toIntOrNull()
                ?: return MlKitMetadataCapability(ConfidenceAvailability.UNKNOWN)
            val available = major > 22 || major == 22 && minor >= 30
            return MlKitMetadataCapability(
                if (available) ConfidenceAvailability.AVAILABLE else ConfidenceAvailability.UNKNOWN,
            )
        }
    }
}

/** Normalizes confidence fields and preserves availability/provenance for diagnostics. */
object OcrQualityEvidenceBuilder {
    fun fromMlKit(
        lineConfidence: Double,
        elementConfidences: List<Double>,
        symbolConfidences: List<Double>,
        capability: MlKitMetadataCapability,
        lowConfidenceThreshold: Double = 0.30,
    ): OcrQualityEvidence {
        require(lowConfidenceThreshold.isFinite() && lowConfidenceThreshold in 0.0..1.0)
        val line = mlKitMeasurement(
            lineConfidence,
            ConfidenceSource.ML_KIT_LINE,
            capability.lineAndElementConfidence,
        )
        val elements = elementConfidences.mapNotNull { score ->
            mlKitMeasurement(score, ConfidenceSource.ML_KIT_ELEMENT_MEDIAN, capability.lineAndElementConfidence).value
        }.sorted()
        val elementAvailability = if (elements.isNotEmpty()) {
            ConfidenceAvailability.AVAILABLE
        } else capability.lineAndElementConfidence.takeUnless { it == ConfidenceAvailability.AVAILABLE }
            ?: ConfidenceAvailability.UNKNOWN
        val symbols = symbolConfidences.mapNotNull { it.takeIf(Double::isFinite)?.takeIf { score -> score in 0.0..1.0 } }
            .sorted()
        val symbolAvailability = if (symbolConfidences.isEmpty()) {
            ConfidenceAvailability.UNSUPPORTED
        } else if (symbols.isEmpty()) {
            ConfidenceAvailability.UNKNOWN
        } else ConfidenceAvailability.AVAILABLE

        return OcrQualityEvidence(
            lineConfidence = line,
            elementMedianConfidence = aggregate(elements, ConfidenceSource.ML_KIT_ELEMENT_MEDIAN, elementAvailability, .5),
            elementP10Confidence = aggregate(elements, ConfidenceSource.ML_KIT_ELEMENT_P10, elementAvailability, .1),
            symbolMinimumConfidence = aggregate(symbols, ConfidenceSource.ML_KIT_SYMBOL_MINIMUM, symbolAvailability, 0.0),
            symbolMedianConfidence = aggregate(symbols, ConfidenceSource.ML_KIT_SYMBOL_MEDIAN, symbolAvailability, .5),
            lowConfidenceElementFraction = elements.takeIf { it.isNotEmpty() }
                ?.count { it < lowConfidenceThreshold }?.toDouble()?.div(elements.size),
            elementCount = elementConfidences.size,
            symbolCount = symbolConfidences.size,
        )
    }

    /** Tesseract ResultIterator confidence is expressed as 0..100, not 0..1. */
    fun fromTesseractPercent(score: Double?): ConfidenceMeasurement = when {
        score == null || !score.isFinite() || score !in 0.0..100.0 ->
            ConfidenceMeasurement(null, ConfidenceSource.TESSERACT_LINE, ConfidenceAvailability.UNKNOWN)
        else -> ConfidenceMeasurement(score / 100.0, ConfidenceSource.TESSERACT_LINE, ConfidenceAvailability.AVAILABLE)
    }

    private fun mlKitMeasurement(
        score: Double,
        source: ConfidenceSource,
        capability: ConfidenceAvailability,
    ): ConfidenceMeasurement {
        if (capability == ConfidenceAvailability.UNSUPPORTED) {
            return ConfidenceMeasurement(null, source, ConfidenceAvailability.UNSUPPORTED)
        }
        if (!score.isFinite() || score !in 0.0..1.0) {
            return ConfidenceMeasurement(null, source, ConfidenceAvailability.UNKNOWN)
        }
        if (score == 0.0 && capability == ConfidenceAvailability.UNKNOWN) {
            return ConfidenceMeasurement(null, source, ConfidenceAvailability.UNKNOWN)
        }
        return ConfidenceMeasurement(score, source, ConfidenceAvailability.AVAILABLE)
    }

    private fun aggregate(
        sortedValues: List<Double>,
        source: ConfidenceSource,
        availabilityWhenEmpty: ConfidenceAvailability,
        quantile: Double,
    ): ConfidenceMeasurement {
        if (sortedValues.isEmpty()) return ConfidenceMeasurement(null, source, availabilityWhenEmpty)
        val position = quantile * (sortedValues.size - 1)
        val lowerIndex = position.toInt().coerceIn(sortedValues.indices)
        val upperIndex = (lowerIndex + 1).coerceAtMost(sortedValues.lastIndex)
        val fraction = position - lowerIndex
        val value = sortedValues[lowerIndex] +
            (sortedValues[upperIndex] - sortedValues[lowerIndex]) * fraction
        return ConfidenceMeasurement(value, source, ConfidenceAvailability.AVAILABLE)
    }
}
