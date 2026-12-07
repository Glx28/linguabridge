package app.migaku.bridge.core

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TargetLanguageFilterTest {
    @Test
    fun matchesExistingUnambiguousCorpusTargetSpans() {
        val repoRoot = File(requireNotNull(System.getProperty("migaku.repo.root")))
        val corpus = JSONArray(File(repoRoot, "tests/data/language-filter-corpus.json").readText())
        for (index in 0 until corpus.length()) {
            val row = corpus.getJSONObject(index)
            if (row.optBoolean("ambiguous")) continue
            val id = row.getString("id")
            val text = row.getString("text")
            for (language in LearningLanguage.entries) {
                val actual = TargetLanguageFilter(language).processText(text)
                    .filter(TextDecision::accepted).map(TextDecision::text)
                val expected = row.optJSONObject("expected_target_spans")?.optJSONArray(language.code)
                    ?.toStringList()
                    ?: if (row.getString("label") == language.code) listOf(TargetLanguageFilter.normalize(text)) else emptyList()
                assertEquals("$id target=${language.code}", expected, actual)
            }
        }
    }

    @Test
    fun captureEventKeepsMetadataAndUsesTheSameFilter() {
        val event = CaptureEvent("evt-1", 12.5, "browser-dom", "https://example.test", "The example: 今日は中止です。")
        val result = TargetLanguageFilter(LearningLanguage.JAPANESE).process(event)
        assertEquals("evt-1", result.eventId)
        assertEquals(LearningLanguage.JAPANESE, result.target)
        assertEquals(listOf("今日は中止です。"), result.acceptedText)
    }

    @Test
    fun chineseJapaneseAndFrenchRemainSeparateTargets() {
        assertTrue(TargetLanguageFilter(LearningLanguage.CHINESE).processText("今天我们去学校。").single().accepted)
        assertTrue(TargetLanguageFilter(LearningLanguage.JAPANESE).processText("今日は天気がいいです。").single().accepted)
        assertTrue(TargetLanguageFilter(LearningLanguage.FRENCH).processText("Bonjour, je vous remercie.").single().accepted)
    }

    @Test
    fun shortChineseChatLinesUseCommonSimplifiedAndTraditionalEvidence() {
        val simplified = TargetLanguageFilter(LearningLanguage.CHINESE).processText("这个地方很好").single()
        val traditional = TargetLanguageFilter(LearningLanguage.CHINESE).processText("這個地方很好").single()
        assertTrue(simplified.accepted)
        assertTrue(traditional.accepted)
        assertTrue(simplified.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE)
        assertTrue(traditional.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE)
        assertTrue(TargetLanguageFilter(LearningLanguage.JAPANESE).processText("这个地方很好").single().accepted.not())
    }

    @Test
    fun longHanOnlyTextAcceptedBySelectedTargetPriorRequestsLanguageEvidence() {
        val text = "周末我们去河边看日落，再买两杯热奶茶。"
        val decision = TargetLanguageFilter(LearningLanguage.CHINESE).processText(text).single()
        assertTrue(decision.accepted)
        assertEquals("han-only-selected-target-prior", decision.reason)
        assertEquals("han-only-selected-target-prior", TargetLanguageFilter(LearningLanguage.CHINESE).languageEvidenceReason(text))
        assertEquals(null, TargetLanguageFilter(LearningLanguage.JAPANESE).languageEvidenceReason("今日は天気がいいです。"))
    }

    @Test
    fun normalizationPreservesAccentsAndUnicodeText() {
        assertEquals("C'est déjà l'été.", TargetLanguageFilter.normalize("C'est déjà l'été.\u200b"))
    }

    @Test
    fun normalizationPreservesFullWidthChineseAndJapanesePunctuation() {
        val chinese = "今天图书馆开门吗？"
        val japanese = "今日は図書館が開いていますか？"
        assertEquals(chinese, TargetLanguageFilter.normalize(chinese))
        assertEquals(japanese, TargetLanguageFilter.normalize(japanese))
        assertEquals(listOf(chinese), TargetLanguageFilter(LearningLanguage.CHINESE).processText(chinese).map(TextDecision::text))
        assertEquals(listOf(japanese), TargetLanguageFilter(LearningLanguage.JAPANESE).processText(japanese).map(TextDecision::text))
    }

    @Test
    fun frenchDoesNotTreatAnyLatinDiacriticAsProofOfFrench() {
        val french = TargetLanguageFilter(LearningLanguage.FRENCH)
        assertTrue(french.processText("Bonjour").single().accepted)
        assertTrue(french.processText("Café").single().accepted)
        assertTrue(french.processText("Je connais Señor.").single().accepted)
        assertTrue(french.processText("Ils sont partis.").single().accepted)
        assertTrue(french.processText("J'ai terminé.").single().accepted)
        assertTrue(french.processText("Ça va ?").single().accepted)
        assertFalse(french.processText("Grüße").single().accepted)
        assertFalse(french.processText("città").single().accepted)
    }

    private fun JSONArray.toStringList(): List<String> = (0 until length()).map { getString(it) }
}
