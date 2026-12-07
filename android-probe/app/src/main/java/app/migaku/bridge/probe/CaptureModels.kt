package app.migaku.bridge.probe

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/** One visible accessibility text node with its screen-space rectangle. */
data class TextBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    /** Normalized OCR line confidence in 0..1; null when unknown or not OCR-derived. */
    val confidence: Double? = null,
    /** Lowest recognized-symbol confidence when available. */
    val minimumSymbolConfidence: Double? = null,
    /** Accessibility collection item identity, when Android exposes one. */
    val semanticGroupId: String? = null,
    /** Engine and confidence availability metadata for OCR-derived blocks. */
    val qualityEvidence: OcrQualityEvidence? = null,
)

/** Platform-neutral event shape compatible with bridge.core.CaptureEvent. */
class CaptureEvent(
    val eventId: String,
    val timestamp: Double,
    val source: String,
    val applicationId: String,
    val rawText: String,
    val confidence: Double? = null,
    val contentId: String? = null,
    val languageHint: String? = null,
    val languageEvidenceLanguage: String? = null,
    val isSnapshot: Boolean = true,
    val visibilityId: String? = applicationId,
    val blocks: List<TextBlock>,
) {
    /** Extra block geometry is additive; Python CaptureEvent ignores unknown fields. */
    fun toJsonLine(): String {
        val blocksJson = JSONArray()
        blocks.forEach { block ->
            blocksJson.put(JSONObject().apply {
                put("text", block.text)
                block.confidence?.let { put("confidence", it) }
                block.minimumSymbolConfidence?.let { put("minimum_symbol_confidence", it) }
                block.semanticGroupId?.let { put("semantic_group_id", it) }
                block.qualityEvidence?.let { evidence ->
                    put("quality_evidence", JSONObject().apply {
                        evidence.lineConfidence?.let { put("line", it.toJson()) }
                        evidence.elementMedianConfidence?.let { put("element_median", it.toJson()) }
                        evidence.elementP10Confidence?.let { put("element_p10", it.toJson()) }
                        evidence.symbolMinimumConfidence?.let { put("symbol_minimum", it.toJson()) }
                        evidence.symbolMedianConfidence?.let { put("symbol_median", it.toJson()) }
                        evidence.lowConfidenceElementFraction?.let { put("low_confidence_element_fraction", it) }
                        put("element_count", evidence.elementCount)
                        put("symbol_count", evidence.symbolCount)
                    })
                }
                put("bounds", JSONObject().apply {
                    put("left", block.left)
                    put("top", block.top)
                    put("right", block.right)
                    put("bottom", block.bottom)
                })
            })
        }
        return JSONObject().apply {
            put("event_id", eventId)
            put("timestamp", timestamp)
            put("source", source)
            put("application_id", applicationId)
            put("raw_text", rawText)
            if (confidence != null) put("confidence", confidence) else put("confidence", JSONObject.NULL)
            if (contentId != null) put("content_id", contentId) else put("content_id", JSONObject.NULL)
            if (languageHint != null) put("language_hint", languageHint) else put("language_hint", JSONObject.NULL)
            if (languageEvidenceLanguage != null) put("language_evidence_language", languageEvidenceLanguage)
            else put("language_evidence_language", JSONObject.NULL)
            put("is_snapshot", isSnapshot)
            put("visibility_id", visibilityId)
            put("blocks", blocksJson)
        }.toString()
    }

    override fun toString(): String = "CaptureEvent(id=$eventId, app=$applicationId, blocks=${blocks.size}, chars=${rawText.length})"
}

private fun ConfidenceMeasurement.toJson(): JSONObject = JSONObject().apply {
    if (value != null) put("value", value) else put("value", JSONObject.NULL)
    put("source", source.name.lowercase(Locale.ROOT))
    put("availability", availability.name.lowercase(Locale.ROOT))
}

/** In-process boundary for connecting the OS adapter to the shared core later. */
object CaptureEventBus {
    fun interface Listener {
        fun onCapture(event: CaptureEvent)
    }

    private val listeners = CopyOnWriteArraySet<Listener>()

    fun subscribe(listener: Listener) {
        listeners.add(listener)
    }

    fun unsubscribe(listener: Listener) {
        listeners.remove(listener)
    }

    fun publish(event: CaptureEvent) {
        listeners.forEach { it.onCapture(event) }
    }
}

internal fun newCaptureEventId(): String = UUID.randomUUID().toString()
