package app.migaku.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageCatalogTest {
    @Test fun currentMigakuTargetsRemainTheOnlyAutomaticChoices() {
        assertEquals(setOf("zh", "ja", "fr"), LanguageCatalog.automaticTargets.map { it.code }.toSet())
        assertTrue(LanguageCatalog.automaticTargets.all { it.canSelectForAutomaticDelivery })
        assertEquals(MigakuReaderRouteCapability.VERIFIED, LanguageCatalog.find("zh")?.migakuReaderRoute)
        assertEquals(TargetFilteringCapability.HEURISTIC_WITH_LIMITATIONS, LanguageCatalog.find("fr")?.filtering)
    }

    @Test fun scriptOcrAvailabilityDoesNotClaimFilterOrReaderSupport() {
        val german = requireNotNull(LanguageCatalog.find("de"))
        val korean = requireNotNull(LanguageCatalog.find("ko"))
        val hindi = requireNotNull(LanguageCatalog.find("hi"))
        assertEquals("latin", german.ocrScriptModelId)
        assertEquals("korean", korean.ocrScriptModelId)
        assertEquals("devanagari", hindi.ocrScriptModelId)
        for (language in listOf(german, korean, hindi)) {
            assertEquals(TargetFilteringCapability.NOT_IMPLEMENTED, language.filtering)
            assertEquals(MigakuReaderRouteCapability.NOT_IMPLEMENTED, language.migakuReaderRoute)
            assertFalse(language.canSelectForAutomaticDelivery)
        }
    }

    @Test fun searchMatchesEnglishNativeNamesAndCode() {
        assertEquals("fr", LanguageCatalog.search("Français").single().code)
        assertEquals("ko", LanguageCatalog.search("한국어").single().code)
        assertEquals("de", LanguageCatalog.search("de").first().code)
        assertNotNull(LanguageCatalog.find("ZH"))
        assertNull(LanguageCatalog.find("xx"))
        assertTrue(LanguageCatalog.search("   ").size == LanguageCatalog.languages.size)
    }
}
