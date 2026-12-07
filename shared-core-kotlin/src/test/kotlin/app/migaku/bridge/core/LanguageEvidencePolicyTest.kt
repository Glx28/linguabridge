package app.migaku.bridge.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageEvidencePolicyTest {
    @Test
    fun strongEvidenceCanResolveLongAmbiguousHanButNotShortPhrases() {
        val scores = mapOf("zh" to .91f, "ja" to .08f)
        assertTrue(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.CHINESE,
                "昨日学校文化活動開始会場案内文",
                scores,
                "rejected:ambiguous-han-only",
            ),
        )
        assertFalse(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.CHINESE,
                "昨日学校",
                scores,
                "rejected:ambiguous-han-only",
            ),
        )
    }

    @Test
    fun statisticalEvidenceCannotOverrideClearFilterDecisionOrWeakMargin() {
        val text = "昨日学校文化活動開始会場案内文"
        assertFalse(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.CHINESE,
                text,
                mapOf("zh" to .94f, "ja" to .72f),
                "accepted:chinese-lexical-context",
            ),
        )
        assertFalse(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.CHINESE,
                text,
                mapOf("zh" to .81f, "ja" to .70f),
                "rejected:ambiguous-han-only",
            ),
        )
    }

    @Test
    fun frenchNeedsEnoughLatinContextAndStrongSeparationFromEnglish() {
        assertTrue(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.FRENCH,
                "Cette phrase française partage plusieurs mots avec l'anglais",
                mapOf("fr" to .89f, "en" to .07f),
                "rejected:ambiguous-latin-text",
            ),
        )
        assertFalse(
            LanguageEvidencePolicy.canResolveAmbiguity(
                LearningLanguage.FRENCH,
                "information",
                mapOf("fr" to .99f, "en" to .0f),
                "rejected:ambiguous-latin-text",
            ),
        )
    }
}
