package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrModelCatalogTest {
    @Test
    fun exposesScriptArchitecturesRatherThanClaimingParserLanguageSupport() {
        assertEquals(
            setOf("latin", "chinese", "devanagari", "japanese", "korean"),
            OcrScript.entries.map { it.id }.toSet(),
        )
        assertTrue(OcrScript.LATIN.coverage.contains("French"))
        assertTrue(OcrScript.CHINESE.coverage.contains("traditional"))
        assertTrue(OcrScript.DEVANAGARI.coverage.contains("Hindi"))
        assertTrue(OcrScript.JAPANESE.coverage.contains("Japanese"))
        assertTrue(OcrScript.KOREAN.coverage.contains("Korean"))
    }

    @Test
    fun modelSizeIsUnknownUnlessTheBackendProvidesIt() {
        val state = OcrModelState(OcrScript.LATIN, OcrModelPhase.NOT_INSTALLED)
        assertEquals(null, state.progressPercent)
        assertEquals(null, state.detailCode)
    }
}
