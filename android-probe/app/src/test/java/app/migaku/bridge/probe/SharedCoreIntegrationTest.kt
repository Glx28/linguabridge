package app.migaku.bridge.probe

import app.migaku.bridge.core.CaptureEvent
import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.TargetLanguageFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedCoreIntegrationTest {
    @Test
    fun androidCanRunTheSharedFilterForAllSupportedLanguages() {
        val examples = listOf(
            Triple(LearningLanguage.CHINESE, "今天我们去学校。", "zh"),
            Triple(LearningLanguage.JAPANESE, "今日は天気がいいです。", "ja"),
            Triple(LearningLanguage.FRENCH, "Bonjour, je vous remercie.", "fr"),
        )
        for ((language, text, code) in examples) {
            val result = TargetLanguageFilter(language).process(
                CaptureEvent("android-$code", 123.0, "accessibility", "fixture.app", text),
            )
            assertEquals(listOf(text), result.acceptedText)
            assertEquals(language, result.target)
        }
    }

    @Test
    fun androidSharedFilterRejectsEnglishForEveryTarget() {
        for (language in LearningLanguage.entries) {
            val decisions = TargetLanguageFilter(language).processText("English navigation and article")
            assertTrue(decisions.isNotEmpty())
            assertFalse("target=$language", decisions.any { it.accepted })
        }
    }

    @Test
    fun sharedCaptureEventRejectsNonFiniteTimestamps() {
        for (timestamp in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            try {
                CaptureEvent("bad", timestamp, "accessibility", "fixture.app", "今天我们去学校。")
                throw AssertionError("non-finite timestamp must be rejected")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }
}
