package app.migaku.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Test

class StableTextCaptureGateTest {
    private class FakeDuplicateHistoryStore : DuplicateHistoryStore {
        val entries = mutableMapOf<Pair<LearningLanguage, String>, Long>()

        override fun findDeliveredAt(
            language: LearningLanguage,
            canonicalText: String,
            nowElapsedMillis: Long,
        ): Long? = entries[language to canonicalText]

        override fun recordDelivered(
            language: LearningLanguage,
            canonicalText: String,
            deliveredAtElapsedMillis: Long,
        ) {
            entries[language to canonicalText] = deliveredAtElapsedMillis
        }

        override fun clear(language: LearningLanguage) {
            entries.keys.removeAll { it.first == language }
        }
    }

    private fun event(
        text: String,
        contentId: String = "window",
        languageEvidenceLanguage: String? = null,
        languageFilterPercent: Int? = null,
        textSegments: List<CaptureTextSegment> = emptyList(),
    ) = CaptureEvent(
        eventId = "event", timestampEpochSeconds = 1.0, source = "accessibility",
        applicationId = "fixture.app", rawText = text, contentId = contentId,
        languageEvidenceLanguage = languageEvidenceLanguage,
        languageFilterPercent = languageFilterPercent,
        isSnapshot = true, visibilityId = "surface-1",
        textSegments = textSegments,
    )

    @Test
    fun deliversOnlyAfterTheConfiguredUnchangedInterval() {
        val gate = StableTextCaptureGate(LearningLanguage.JAPANESE)
        val sentence = event("今日は本を読みます。")
        assertEquals(emptyList<String>(), gate.process(sentence, 0))
        assertEquals(emptyList<String>(), gate.process(sentence, 749))
        assertEquals(listOf("今日は本を読みます。"), gate.process(sentence, 750))
        assertEquals(true, gate.markDelivered("今日は本を読みます。", 750))
    }

    @Test
    fun diagnosticsDistinguishStabilityWaitFromDuplicateSuppressionWithoutText() {
        val gate = StableTextCaptureGate(LearningLanguage.JAPANESE)
        val sentence = "今日は本を読みます。"

        val first = gate.processWithDiagnostics(event(sentence), 0)
        assertEquals(emptyList<String>(), first.ready)
        assertEquals(1, first.diagnostics.waitingForStability)
        assertEquals(0, first.diagnostics.suppressedDuplicate)
        assertEquals(false, first.diagnostics.toString().contains(sentence))

        val stable = gate.processWithDiagnostics(event(sentence), 750)
        assertEquals(listOf(sentence), stable.ready)
        assertEquals(1, stable.diagnostics.eligible)
        assertEquals(true, gate.markDelivered(sentence, 750))

        val duplicate = gate.processWithDiagnostics(event(sentence, "other-window"), 1_000)
        assertEquals(emptyList<String>(), duplicate.ready)
        assertEquals(1, duplicate.diagnostics.suppressedDuplicate)
        assertEquals(0, duplicate.diagnostics.waitingForStability)
        assertEquals(false, duplicate.diagnostics.toString().contains(sentence))
    }

    @Test
    fun changedSnapshotRestartsStabilityAndDoesNotSendPrefix() {
        val gate = StableTextCaptureGate(LearningLanguage.JAPANESE)
        assertEquals(emptyList<String>(), gate.process(event("私は"), 0))
        assertEquals(emptyList<String>(), gate.process(event("私は本を"), 500))
        assertEquals(emptyList<String>(), gate.process(event("私は本を"), 1_249))
        assertEquals(listOf("私は本を"), gate.process(event("私は本を"), 1_250))
        assertEquals(true, gate.markDelivered("私は本を", 1_250))
    }

    @Test
    fun exactDuplicateIsSuppressedAcrossWindowsForThisProcess() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE)
        val sentence = "今天我们去学校。"
        assertEquals(emptyList<String>(), gate.process(event(sentence, "window-a"), 0))
        assertEquals(listOf(sentence), gate.process(event(sentence, "window-a"), 750))
        assertEquals(true, gate.markDelivered(sentence, 750))
        val otherSurface = event(sentence, "window-b").copy(visibilityId = "surface-2")
        assertEquals(emptyList<String>(), gate.process(otherSurface, 2_000))
        assertEquals(emptyList<String>(), gate.process(otherSurface, 2_750))
    }

    @Test
    fun unrelatedEnglishAndLowConfidenceHanOnlyTextAreNeverDelivered() {
        val zh = StableTextCaptureGate(LearningLanguage.CHINESE)
        val english = event("English navigation and article")
        assertEquals(emptyList<String>(), zh.process(english, 0))
        assertEquals(emptyList<String>(), zh.process(english, 750))

        val ambiguousHan = event("東京大阪名古屋京都北海道")
        assertEquals(emptyList<String>(), zh.process(ambiguousHan, 1_000))
        assertEquals(emptyList<String>(), zh.process(ambiguousHan, 1_750))
    }

    @Test
    fun relaxedSourceSensitivityCanDeliverAmbiguousHanOnlyTextAfterStabilization() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE)
        val candidate = event("你也在吗", languageFilterPercent = 80)
        assertEquals(emptyList<String>(), gate.process(candidate, 0))
        assertEquals(listOf("你也在吗"), gate.process(candidate, 750))
    }

    @Test
    fun defaultSensitivityKeepsAmbiguousHanOnlyTextRejected() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE)
        val candidate = event("你也在吗", languageFilterPercent = 50)
        assertEquals(emptyList<String>(), gate.process(candidate, 0))
        assertEquals(emptyList<String>(), gate.process(candidate, 750))
    }

    @Test
    fun maximumLanguageSensitivityStillRejectsExplicitlyJapaneseTextForChineseTarget() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE)
        val candidate = event("今日はいい天気です", languageFilterPercent = 100)
        assertEquals(emptyList<String>(), gate.process(candidate, 0))
        assertEquals(emptyList<String>(), gate.process(candidate, 750))
    }

    @Test
    fun longHanOnlySelectedTargetPriorCannotPassAutomaticConfidenceGate() {
        val text = "東京大阪名古屋京都北海道"
        for (language in listOf(LearningLanguage.CHINESE, LearningLanguage.JAPANESE)) {
            val gate = StableTextCaptureGate(language)
            val snapshot = event(text)
            assertEquals(emptyList<String>(), gate.process(snapshot, 0))
            assertEquals(emptyList<String>(), gate.process(snapshot, 750))
            assertEquals(emptyList<String>(), gate.process(snapshot, 1_500))
        }
    }

    @Test
    fun strongChineseEvidenceResolvesLowConfidenceHanOnlyTextWithinSameCard() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE, duplicateTtlMillis = null)
        val strong = "今天我们去公园。"
        val uncertain = "周末我想在家休息。"
        val snapshot = event(
            "$strong\n$uncertain",
            textSegments = listOf(
                CaptureTextSegment(strong, "card:left"),
                CaptureTextSegment(uncertain, "card:left"),
            ),
        )

        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        val ready = gate.processWithDiagnostics(snapshot, 750)
        assertEquals(listOf(strong, uncertain), ready.ready)
        assertEquals(1, ready.diagnostics.contextuallyResolved)
    }

    @Test
    fun semanticLanguageEvidenceDoesNotLeakAcrossCards() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE, duplicateTtlMillis = null)
        val strong = "今天我们去公园。"
        val uncertain = "周末我想在家休息。"
        val snapshot = event(
            "$strong\n$uncertain",
            textSegments = listOf(
                CaptureTextSegment(strong, "card:left"),
                CaptureTextSegment(uncertain, "card:right"),
            ),
        )

        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        val ready = gate.processWithDiagnostics(snapshot, 750)
        assertEquals(listOf(strong), ready.ready)
        assertEquals(0, ready.diagnostics.contextuallyResolved)
        assertEquals(1, ready.diagnostics.belowConfidence)
    }

    @Test
    fun repeatedAmbiguousTextInMultipleGroupsDoesNotBorrowContext() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE, duplicateTtlMillis = null)
        val strong = "今天我们去公园。"
        val uncertain = "周末我想在家休息。"
        val snapshot = event(
            "$strong\n$uncertain\n$uncertain",
            textSegments = listOf(
                CaptureTextSegment(strong, "card:left"),
                CaptureTextSegment(uncertain, "card:left"),
                CaptureTextSegment(uncertain, "card:right"),
            ),
        )

        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        val ready = gate.processWithDiagnostics(snapshot, 750)
        assertEquals(listOf(strong), ready.ready)
        assertEquals(0, ready.diagnostics.contextuallyResolved)
    }

    @Test
    fun statisticallyResolvedHanOnlyTextPassesOnlyForTheResolvedTarget() {
        val text = "周末我们去河边看日落，再买两杯热奶茶。"

        val unconfirmed = StableTextCaptureGate(LearningLanguage.CHINESE)
        val rejected = unconfirmed.processWithDiagnostics(event(text), 0)
        assertEquals(emptyList<String>(), rejected.ready)
        assertEquals(1, rejected.diagnostics.belowConfidence)

        val confirmed = StableTextCaptureGate(LearningLanguage.CHINESE)
        val evidence = event(text, languageEvidenceLanguage = "zh")
        assertEquals(emptyList<String>(), confirmed.process(evidence, 0))
        assertEquals(listOf(text), confirmed.process(evidence, 750))

        val wrongTarget = StableTextCaptureGate(LearningLanguage.JAPANESE)
        val wrongEvidence = event(text, languageEvidenceLanguage = "zh")
        assertEquals(emptyList<String>(), wrongTarget.process(wrongEvidence, 0))
        val wrongTargetResult = wrongTarget.processWithDiagnostics(wrongEvidence, 750)
        assertEquals(emptyList<String>(), wrongTargetResult.ready)
        assertEquals(1, wrongTargetResult.diagnostics.belowConfidence)
    }

    @Test
    fun frenchTextPreservesAccentsAndApostrophesAndEnglishIsRejected() {
        val gate = StableTextCaptureGate(LearningLanguage.FRENCH)
        val sentence = "Aujourd’hui, je voudrais lire un livre."
        val snapshot = event(sentence)
        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        assertEquals(listOf(sentence), gate.process(snapshot, 750))
        assertEquals(true, gate.markDelivered(sentence, 750))

        val english = event("Today I want to read a book.")
        assertEquals(emptyList<String>(), gate.process(english, 1_000))
        assertEquals(emptyList<String>(), gate.process(english, 1_750))
    }

    @Test
    fun emptySnapshotCancelsAnUnstableCandidate() {
        val gate = StableTextCaptureGate(LearningLanguage.JAPANESE)
        assertEquals(emptyList<String>(), gate.process(event("今日は本を読みます。"), 0))
        assertEquals(emptyList<String>(), gate.process(event(""), 400))
        assertEquals(emptyList<String>(), gate.process(event("今日は本を読みます。"), 500))
        assertEquals(listOf("今日は本を読みます。"), gate.process(event("今日は本を読みます。"), 1_250))
    }

    @Test
    fun duplicateTtlDoesNotResendTextThatRemainsVisible() {
        val gate = StableTextCaptureGate(
            LearningLanguage.JAPANESE,
            duplicateTtlMillis = 1_000,
            absenceGraceMillis = 100,
        )
        val sentence = event("今日は本を読みます。")
        assertEquals(emptyList<String>(), gate.process(sentence, 0))
        assertEquals(listOf("今日は本を読みます。"), gate.process(sentence, 750))
        assertEquals(true, gate.markDelivered("今日は本を読みます。", 750))
        assertEquals(emptyList<String>(), gate.process(sentence, 1_750))
        assertEquals(emptyList<String>(), gate.process(sentence, 2_500))
    }

    @Test
    fun durableDuplicateHistorySurvivesGateRecreationAndKeepsLanguageScope() {
        val history = FakeDuplicateHistoryStore()
        val sentenceText = "今天我想去学校。"
        val sentence = event(sentenceText)
        val firstRun = StableTextCaptureGate(
            LearningLanguage.CHINESE,
            duplicateTtlMillis = 1_000,
            absenceGraceMillis = 100,
            duplicateHistoryStore = history,
        )
        assertEquals(emptyList<String>(), firstRun.process(sentence, 0))
        assertEquals(listOf(sentenceText), firstRun.process(sentence, 750))
        assertEquals(true, firstRun.markDelivered(sentenceText, 750))

        val restarted = StableTextCaptureGate(
            LearningLanguage.CHINESE,
            duplicateTtlMillis = 1_000,
            absenceGraceMillis = 100,
            duplicateHistoryStore = history,
        )
        assertEquals(emptyList<String>(), restarted.process(sentence, 800))
        assertEquals(emptyList<String>(), restarted.process(event(""), 1_000))
        assertEquals(emptyList<String>(), restarted.process(sentence, 1_800))
        assertEquals(listOf(sentenceText), restarted.process(sentence, 2_550))

        val japanese = StableTextCaptureGate(
            LearningLanguage.JAPANESE,
            duplicateTtlMillis = 1_000,
            duplicateHistoryStore = history,
        )
        val japaneseText = "今日は本を読みます。"
        assertEquals(emptyList<String>(), japanese.process(event(japaneseText), 0))
        assertEquals(listOf(japaneseText), japanese.process(event(japaneseText), 750))
    }

    @Test
    fun duplicateCanReturnAfterTtlAndAConfirmedDisappearance() {
        val gate = StableTextCaptureGate(
            LearningLanguage.JAPANESE,
            duplicateTtlMillis = 1_000,
            absenceGraceMillis = 100,
        )
        val sentence = event("今日は本を読みます。")
        assertEquals(emptyList<String>(), gate.process(sentence, 0))
        assertEquals(listOf("今日は本を読みます。"), gate.process(sentence, 750))
        assertEquals(true, gate.markDelivered("今日は本を読みます。", 750))

        assertEquals(emptyList<String>(), gate.process(event(""), 1_850))
        assertEquals(emptyList<String>(), gate.process(sentence, 2_000))
        assertEquals(listOf("今日は本を読みます。"), gate.process(sentence, 2_750))
    }

    @Test
    fun reappearanceBeforeTtlDoesNotUnlockStaticTextAfterExpiry() {
        val gate = StableTextCaptureGate(
            LearningLanguage.JAPANESE,
            duplicateTtlMillis = 1_000,
            absenceGraceMillis = 100,
        )
        val sentence = event("今日は本を読みます。")
        assertEquals(emptyList<String>(), gate.process(sentence, 0))
        assertEquals(listOf("今日は本を読みます。"), gate.process(sentence, 750))
        assertEquals(true, gate.markDelivered("今日は本を読みます。", 750))
        assertEquals(emptyList<String>(), gate.process(event(""), 850))
        assertEquals(emptyList<String>(), gate.process(sentence, 950))
        assertEquals(emptyList<String>(), gate.process(sentence, 1_750))
        assertEquals(emptyList<String>(), gate.process(sentence, 2_500))
    }

    @Test
    fun failedHandoffCanRetryAndOnlySuccessfulHandoffStartsTtl() {
        val gate = StableTextCaptureGate(LearningLanguage.CHINESE)
        val sentence = "今天我们去学校。"
        val snapshot = event(sentence)
        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        assertEquals(listOf(sentence), gate.process(snapshot, 750))
        assertEquals(true, gate.markFailed(sentence, 750))
        assertEquals(listOf(sentence), gate.process(snapshot, 751))
        assertEquals(true, gate.markDelivered(sentence, 751))
        assertEquals(emptyList<String>(), gate.process(snapshot, 1_000))
    }

    @Test
    fun changingDuplicateLifetimePreservesDeliveredTextAndReleasesItAfterReappearance() {
        val gate = StableTextCaptureGate(
            LearningLanguage.JAPANESE,
            duplicateTtlMillis = 60_000,
            absenceGraceMillis = 100,
        )
        val sentence = "今日は本を読みます。"
        val snapshot = event(sentence)
        assertEquals(emptyList<String>(), gate.process(snapshot, 0))
        assertEquals(listOf(sentence), gate.process(snapshot, 750))
        assertEquals(true, gate.markDelivered(sentence, 750))

        gate.setDuplicateTtl(0)
        assertEquals(emptyList<String>(), gate.process(snapshot, 800))
        assertEquals(emptyList<String>(), gate.process(event(""), 900))
        assertEquals(emptyList<String>(), gate.process(snapshot, 1_001))
        assertEquals(listOf(sentence), gate.process(snapshot, 1_751))
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesStabilityWindowsBelowSevenHundredMilliseconds() {
        StableTextCaptureGate(LearningLanguage.CHINESE, stabilityWindowMillis = 699)
    }
}
