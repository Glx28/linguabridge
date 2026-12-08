package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import app.migaku.bridge.core.LearningLanguage

class AppOcrProfileTest {
    @Test
    fun tappingTheActiveChecklistModeClearsTheGroup() {
        assertEquals(OcrGroupLabel.KEEP, OcrGroupMarkingPolicy.toggle(null, OcrGroupLabel.KEEP))
        assertEquals(null, OcrGroupMarkingPolicy.toggle(OcrGroupLabel.KEEP, OcrGroupLabel.KEEP))
        assertEquals(OcrGroupLabel.SEE_LESS, OcrGroupMarkingPolicy.toggle(OcrGroupLabel.KEEP, OcrGroupLabel.SEE_LESS))
        assertEquals(null, OcrGroupMarkingPolicy.toggle(OcrGroupLabel.SEE_LESS, OcrGroupLabel.SEE_LESS))
        assertEquals(OcrGroupLabel.SPLIT, OcrGroupMarkingPolicy.toggle(null, OcrGroupLabel.SPLIT))
        assertEquals(null, OcrGroupMarkingPolicy.toggle(OcrGroupLabel.SPLIT, OcrGroupLabel.SPLIT))
    }

    @Test
    fun previewPartitionKeepsOcrTextVisibleAndSeparatesLanguageFilteredCandidates() {
        val target = OcrPreviewLine("你好", "message", 18, .9, true, "Included", languageAccepted = true)
        val filtered = OcrPreviewLine("Settings", "message", 12, .95, false, "Filtered by language", languageAccepted = false)
        val partition = OcrPreviewPartitionPolicy.partition(listOf(target, filtered))

        assertEquals(listOf("你好"), partition.groups.single().visibleTargetLines.map { it.text })
        assertEquals(listOf("你好", "Settings"), partition.groups.single().lines.map { it.text })
        assertEquals(listOf("Settings"), partition.languageFilteredLines.map { it.text })
        assertEquals(listOf("Settings"), partition.languageFilteredGroups.single().languageFilteredLines.map { it.text })
    }

    @Test
    fun previewGroupingUsesTheSameAggressivenessAsDeliveredText() {
        val first = OcrPreviewLine("第一行", "card", 20, .9, true, "Included", top = 0, bottom = 20)
        val second = OcrPreviewLine("第二行", "card", 20, .9, true, "Included", top = 25, bottom = 45)

        assertEquals(1, OcrPreviewPartitionPolicy.partition(listOf(first, second), 50).groups.size)
        assertEquals(2, OcrPreviewPartitionPolicy.partition(listOf(first, second), 100).groups.size)
    }

    @Test
    fun profileCodecPreservesIndependentPackageOverridesAndInheritance() {
        val encoded = AppOcrProfileCodec.encodeAll(
            mapOf("org.example.rednote" to AppOcrOverrides(minimumTextHeightDp = 13, languageFilterPercent = 86)),
        )
        val decoded = AppOcrProfileCodec.decodeAll(encoded)
        val global = AppOcrProfile(30, 0, 50, 50, languageFilterPercent = 72)

        assertEquals(AppOcrProfile(30, 13, 50, 50, 86), decoded.getValue("org.example.rednote").resolve(global))
        assertEquals(AppOcrProfile(30, 0, 50, 50, 72), (decoded["org.example.game"] ?: AppOcrOverrides()).resolve(global))
        assertEquals(13, decoded.getValue("org.example.rednote").minimumTextHeightDp)
        assertEquals(null, decoded.getValue("org.example.rednote").confidencePercent)
    }

    @Test
    fun languageSensitivityIncludesAmbiguousChineseOnlyWhenRelaxedButKeepsConflictsFiltered() {
        val ambiguousChinese = TextBlock("你也在吗", 0, 0, 120, 30)
        val japanese = TextBlock("今日はいい天気", 0, 40, 160, 70)
        val english = TextBlock("Hello, how are you?", 0, 80, 180, 110)

        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(ambiguousChinese, LearningLanguage.CHINESE))
        assertTrue(OcrAutoDeliveryPolicy.matchesLanguage(
            ambiguousChinese,
            LearningLanguage.CHINESE,
            languageFilterPercent = 80,
        ))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(
            japanese,
            LearningLanguage.CHINESE,
            languageFilterPercent = 100,
        ))
        assertFalse(OcrAutoDeliveryPolicy.matchesLanguage(
            english,
            LearningLanguage.CHINESE,
            languageFilterPercent = 100,
        ))
        assertEquals(.65, AppOcrLanguageSensitivity.minimumEvidence(50), 0.0001)
        assertEquals(.30, AppOcrLanguageSensitivity.minimumEvidence(100), 0.0001)
    }

    @Test
    fun languageCalibrationCanKeepAFilteredAmbiguousChineseGroup() {
        val filteredChinese = OcrPreviewLine(
            "你也在吗", "message", 20, .9, false, "Filtered by language",
            languageAccepted = false,
            languageEvidence = .45,
        )
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(filteredChinese))),
            AppOcrProfile(30, 0, 50, 50),
        )

        assertTrue(result!!.successful)
        assertTrue(result.languageFilterPercent > 50)
        assertTrue(filteredChinese.languageEvidence!! >= AppOcrLanguageSensitivity.minimumEvidence(result.languageFilterPercent))
    }

    @Test
    fun splitCalibrationRaisesGroupingUntilMarkedMultilineGroupSeparates() {
        val lines = listOf(
            OcrPreviewLine("第一段", "card", 20, .9, true, "Included", top = 0, bottom = 20),
            OcrPreviewLine("第二段", "card", 20, .9, true, "Included", top = 25, bottom = 45),
        )
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("split", OcrGroupLabel.SPLIT, lines)),
            AppOcrProfile(30, 0, 50, 50),
        )

        assertTrue(result!!.successful)
        assertTrue(result.groupingPercent > 50)
        assertTrue(AppOcrCalibrationPolicy.isSatisfied(
            listOf(LabeledOcrGroup("split", OcrGroupLabel.SPLIT, lines)),
            AppOcrProfile(30, 0, result.groupingPercent, 50),
        ))
    }

    @Test
    fun impossibleSplitDoesNotBlockLanguageCalibrationForOtherMarkedGroups() {
        val keep = OcrPreviewLine(
            "你也在吗", "message", 20, .9, false, "Filtered by language",
            languageAccepted = false,
            languageEvidence = .45,
        )
        val oneLineSplit = OcrPreviewLine("用户名", "single-line", 18, .8, true, "Included", top = 10, bottom = 28)
        val current = AppOcrProfile(30, 0, 50, 50)
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(
                LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("split", OcrGroupLabel.SPLIT, listOf(oneLineSplit)),
            ),
            current,
        )!!

        assertTrue(result.changed)
        assertTrue(result.languageFilterPercent > current.languageFilterPercent)
        assertEquals(current.groupingPercent, result.groupingPercent)
        assertEquals(0, result.keepGroupsUnmatched)
        assertEquals(1, result.splitGroupsUnmatched)
        assertFalse(result.satisfied)
    }

    @Test
    fun impossibleSplitProducesResultWithoutPretendingGroupingChanged() {
        val line = OcrPreviewLine("用户名", "single-line", 18, .8, true, "Included", top = 10, bottom = 28)
        val current = AppOcrProfile(30, 0, 50, 50)
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("split", OcrGroupLabel.SPLIT, listOf(line))),
            current,
        )!!

        assertFalse(result.changed)
        assertEquals(current.groupingPercent, result.groupingPercent)
        assertEquals(1, result.splitGroupsUnmatched)
        assertFalse(result.satisfied)
    }

    @Test
    fun splitCalibrationCanUseSentenceBoundariesInsideOneOcrLine() {
        val oneOcrLine = OcrPreviewLine(
            "第一句。第二句。", "post", 20, .9, true, "Included", top = 10, bottom = 30,
        )
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("post", OcrGroupLabel.SPLIT, listOf(oneOcrLine))),
            AppOcrProfile(30, 0, 50, 50),
        )!!

        assertTrue(result.successful)
        assertTrue(result.groupingPercent >= app.migaku.bridge.core.CaptureDeliveryGrouper.SEPARATE_DELIVERY_THRESHOLD)
        assertTrue(AppOcrCalibrationPolicy.isSatisfied(
            listOf(LabeledOcrGroup("post", OcrGroupLabel.SPLIT, listOf(oneOcrLine))),
            AppOcrProfile(30, 0, result.groupingPercent, 50),
        ))
    }

    @Test
    fun splitCalibrationMovesPastFalseSatisfiedStateAndForcesPreviewLineSeparation() {
        val lines = listOf(
            OcrPreviewLine("第一条内容", "post", 20, .9, true, "Included", top = 0, bottom = 24),
            OcrPreviewLine("第二条内容", "post", 20, .9, true, "Included", top = 20, bottom = 44),
            OcrPreviewLine("第三条内容", "post", 20, .9, true, "Included", top = 40, bottom = 64),
        )
        val current = AppOcrProfile(30, 0, 50, 88)
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("post", OcrGroupLabel.SPLIT, lines)),
            current,
        )!!

        assertEquals(TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT, result.groupingPercent)
        assertTrue(result.changed)
        assertTrue(result.satisfied)
        assertEquals(3, OcrPreviewPartitionPolicy.partition(lines, result.groupingPercent).groups.size)
    }

    @Test
    fun malformedProfilesAreIgnoredWithoutThrowing() {
        assertTrue(AppOcrProfileCodec.decodeAll("not-json").isEmpty())
    }

    @Test
    fun splitCalibrationCanSubdivideRednoteMetadataInsideOneAccessibilityLine() {
        val composite = OcrPreviewLine(
            "视频 Following 10/2 | 示例标题 | 城市 来自测试作者A 10赞",
            "post", 20, .9, true, "Included", top = 10, bottom = 40,
        )
        val splitResult = AppOcrCalibrationPolicy.calibrate(
            listOf(LabeledOcrGroup("post", OcrGroupLabel.SPLIT, listOf(composite))),
            AppOcrProfile(30, 0, 50, 50),
        )!!

        assertTrue(splitResult.satisfied)
        assertTrue(splitResult.groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT)
        val parts = OcrPreviewPartitionPolicy.partition(listOf(composite), splitResult.groupingPercent).groups
            .map { it.lines.single().text }
        assertEquals(listOf("视频", "Following 10/2", "示例标题", "城市", "来自测试作者A", "10赞"), parts)

        val keptCaption = OcrPreviewLine("这是正文标题", "post", 24, .9, true, "Included")
        val seeLess = OcrPreviewLine("视频", "post", 10, .9, true, "Included")
        val calibration = AppOcrCalibrationPolicy.calibrate(
            listOf(
                LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(keptCaption)),
                LabeledOcrGroup("username", OcrGroupLabel.SEE_LESS, listOf(seeLess)),
            ),
            AppOcrProfile(30, 0, splitResult.groupingPercent, 50),
        )!!
        assertTrue(calibration.satisfied)
        assertTrue(calibration.minimumTextHeightDp > seeLess.textHeightDp)
        assertTrue(calibration.minimumTextHeightDp <= keptCaption.textHeightDp)
        assertTrue(keptCaption.textHeightDp >= calibration.minimumTextHeightDp)
        assertFalse(seeLess.textHeightDp >= calibration.minimumTextHeightDp)
    }

    @Test
    fun appLearnedAuthorRuleRemovesOnlyTheMetadataPiece() {
        val rule = OcrTextSegmentationPolicy.rulesFor("来自测试作者A")
        assertEquals("视频 Following 10/2 示例标题 城市 10赞",
            OcrTextSegmentationPolicy.removeSuppressed(
                "视频 Following 10/2 | 示例标题 | 城市 来自测试作者B 10赞",
                rule,
            ),
        )
    }

    @Test
    fun profileCodecPersistsAppSpecificTextFilters() {
        val exactRule = OcrTextSegmentationPolicy.rulesFor("private sample phrase").single()
        assertTrue(exactRule.startsWith("exact-sha256:"))
        assertFalse(exactRule.contains("private sample phrase"))
        val overrides = AppOcrOverrides(suppressedTextRules = setOf("role:author-metadata", exactRule))
        val encoded = AppOcrProfileCodec.encodeAll(mapOf("com.example.feed" to overrides))
        assertEquals(overrides, AppOcrProfileCodec.decodeAll(encoded)["com.example.feed"])
    }

    @Test
    fun legacyCalibrationTextFiltersAreRemovedWithoutResettingSliderOverrides() {
        val oldProfile = AppOcrOverrides(
            confidencePercent = 5,
            minimumTextHeightDp = 12,
            groupingPercent = 90,
            languageFilterPercent = 79,
            suppressedTextRules = setOf("exact-sha256:old-calibration-rule"),
        )
        val cleaned = AppOcrProfileCodec.withoutSuppressedTextRules(oldProfile)

        assertEquals(5, cleaned.confidencePercent)
        assertEquals(12, cleaned.minimumTextHeightDp)
        assertEquals(90, cleaned.groupingPercent)
        assertEquals(79, cleaned.languageFilterPercent)
        assertEquals(null, cleaned.suppressedTextRules)
    }

    @Test
    fun textHeightGateUsesDensityAndZeroDisablesIt() {
        val block = TextBlock("small", 0, 0, 30, 24)
        assertTrue(OcrAutoDeliveryPolicy.passesMinimumTextHeight(block, 12, 2f))
        assertFalse(OcrAutoDeliveryPolicy.passesMinimumTextHeight(block, 13, 2f))
        assertTrue(OcrAutoDeliveryPolicy.passesMinimumTextHeight(block, 0, 2f))
    }

    @Test
    fun checklistCalibrationUsesSlidersToHideSmallerTextWithoutCreatingTextRules() {
        val keep = OcrPreviewLine("这是正文", "k", 20, .82, true, "Included")
        val noise = OcrPreviewLine("用户名", "n", 10, .31, true, "Included")
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(
                LabeledOcrGroup("k", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("n", OcrGroupLabel.SEE_LESS, listOf(noise)),
            ),
            AppOcrProfile(0, 0, 50, 50),
        )

        assertTrue(result!!.successful)
        assertTrue(keep.languageAccepted)
        assertTrue(keep.textHeightDp >= result.minimumTextHeightDp)
        assertTrue(keep.confidence!! * 100 >= result.confidencePercent)
        assertFalse(
            noise.textHeightDp >= result.minimumTextHeightDp &&
                (noise.confidence == null || noise.confidence!! * 100 >= result.confidencePercent),
        )
        assertTrue(AppOcrCalibrationPolicy.isSatisfied(
            listOf(
                LabeledOcrGroup("k", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("n", OcrGroupLabel.SEE_LESS, listOf(noise)),
            ),
            AppOcrProfile(
                result.confidencePercent,
                result.minimumTextHeightDp,
                50,
                50,
            ),
        ))
    }

    @Test
    fun autoCalibrationCannotHideOneGroupByAddingItsTextToAnAppFilter() {
        val keep = OcrPreviewLine("小红书正文", "keep", 18, .9, true, "Included")
        val username = OcrPreviewLine("视频", "username", 18, .9, true, "Included")
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(
                LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("username", OcrGroupLabel.SEE_LESS, listOf(username)),
            ),
            AppOcrProfile(30, 0, 50, 50),
        )!!

        assertFalse("Identical OCR evidence cannot be separated by sliders", result.satisfied)
        assertEquals(0, result.seeLessGroupsFiltered)
        assertEquals(1, result.seeLessGroupsUnmatched)
        assertEquals(0, result.minimumTextHeightDp)
        assertEquals(30, result.confidencePercent)
        assertEquals(50, result.languageFilterPercent)
        assertTrue(AppOcrCalibrationPolicy.isSatisfied(
            listOf(
                LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("username", OcrGroupLabel.SEE_LESS, listOf(username)),
            ),
            AppOcrProfile(result.confidencePercent, result.minimumTextHeightDp, 50, 50),
        ).not())
    }

    @Test
    fun calibrationUsesBestPartialSliderFitInsteadOfReturningUnchangedProfile() {
        val keep = OcrPreviewLine("正文内容", "keep", 24, .9, true, "Included")
        val smallUsername = OcrPreviewLine("作者名", "small", 10, .9, true, "Included")
        val sameSizeNoise = OcrPreviewLine("视频", "same-size", 24, .9, true, "Included")
        val groups = listOf(
            LabeledOcrGroup("keep", OcrGroupLabel.KEEP, listOf(keep)),
            LabeledOcrGroup("small", OcrGroupLabel.SEE_LESS, listOf(smallUsername)),
            LabeledOcrGroup("same-size", OcrGroupLabel.SEE_LESS, listOf(sameSizeNoise)),
        )

        val result = AppOcrCalibrationPolicy.calibrate(groups, AppOcrProfile(5, 0, 50, 50))!!

        assertTrue("Calibration should move a useful slider", result.changed)
        assertEquals(1, result.keptGroupsPassing)
        assertEquals(1, result.seeLessGroupsFiltered)
        assertEquals(1, result.seeLessGroupsUnmatched)
        assertTrue(result.minimumTextHeightDp in 11..24)
        assertFalse("Identical-size text cannot all be separated by size alone", result.satisfied)
        assertTrue(result.explanation.contains("best slider fit"))
    }

    @Test
    fun calibrationCannotOverrideLanguageFilterOrInventASeparation() {
        val keep = OcrPreviewLine("shared characters", "k", 20, .8, false, "Filtered by language", languageAccepted = false)
        val noise = OcrPreviewLine("other", "n", 20, .8, true, "Included")
        val result = AppOcrCalibrationPolicy.calibrate(
            listOf(
                LabeledOcrGroup("k", OcrGroupLabel.KEEP, listOf(keep)),
                LabeledOcrGroup("n", OcrGroupLabel.SEE_LESS, listOf(noise)),
            ),
            AppOcrProfile(30, 0, 50, 50),
        )
        assertFalse(result!!.successful)
        assertEquals(1, result.keepGroupsUnmatched)
    }
}
