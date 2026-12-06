package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TextSnapshotBuilderTest {
    @Test
    fun preservesOptionalOcrConfidenceSeparatelyFromNativeText() {
        val block = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("OCR line", 1, 2, 30, 40, confidence = .81, minimumSymbolConfidence = .43),
            TextSnapshotBuilder.Candidate("native text", 1, 50, 30, 90),
        ))
        assertEquals(.81, block[0].confidence!!, 0.0)
        assertEquals(.43, block[0].minimumSymbolConfidence!!, 0.0)
        assertNull(block[1].confidence)
        assertNull(block[1].minimumSymbolConfidence)
    }

    @Test
    fun filtersSensitiveNodesNormalizesAndOrdersVisibleBlocks() {
        val result = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("  Bonjour\nle monde  ", 10, 50, 200, 90),
            TextSnapshotBuilder.Candidate("secret", 0, 0, 100, 30, password = true),
            TextSnapshotBuilder.Candidate("typed by user", 0, 35, 200, 48, editable = true),
            TextSnapshotBuilder.Candidate("hidden", 0, 20, 100, 30, visible = false),
            TextSnapshotBuilder.Candidate("今日は晴れです。", 10, 10, 200, 40),
            TextSnapshotBuilder.Candidate("今日は晴れです。", 10, 10, 200, 40),
        ))

        assertEquals(listOf("今日は晴れです。", "Bonjour\nle monde"), result.map { it.text })
        assertEquals(listOf(10, 50), result.map { it.top })
    }

    @Test
    fun removesAggregatedContainerTextAndKeepsThreePostGroupsSeparate() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("今天去公園。\n明天去圖書館。\n晚上回家。", 0, 0, 500, 260),
            TextSnapshotBuilder.Candidate("今天去公園。", 12, 10, 210, 36, semanticGroupId = "feed:0"),
            TextSnapshotBuilder.Candidate("明天去圖書館。", 12, 108, 280, 134, semanticGroupId = "feed:1"),
            TextSnapshotBuilder.Candidate("晚上回家。", 12, 208, 190, 234, semanticGroupId = "feed:2"),
        ))

        assertEquals(listOf("今天去公園。", "明天去圖書館。", "晚上回家。"), blocks.map { it.text })
        assertEquals("今天去公園。\n\n明天去圖書館。\n\n晚上回家。", TextSnapshotBuilder.groupedText(blocks))
    }

    @Test
    fun separateWidelySpacedTextBlocksBecomeSeparateGroups() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("Aujourd’hui, je lis.", 10, 10, 200, 34),
            TextSnapshotBuilder.Candidate("Demain, je sors.", 10, 110, 180, 134),
            TextSnapshotBuilder.Candidate("Bonsoir à tous.", 10, 210, 180, 234),
        ))
        assertEquals(3, TextSnapshotBuilder.groupedText(blocks).split("\n\n").size)
    }

    @Test
    fun groupingSliderKeepsLazyDefaultAndBreaksAtSmallGapsWhenAggressive() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first line", 0, 0, 120, 20),
            TextSnapshotBuilder.Candidate("second line", 0, 25, 120, 45),
        ))

        assertEquals("first line\nsecond line", TextSnapshotBuilder.groupedText(blocks))
        assertEquals("first line\nsecond line", TextSnapshotBuilder.groupedText(blocks, aggressiveness = 0f))
        assertEquals("first line\n\nsecond line", TextSnapshotBuilder.groupedText(blocks, aggressiveness = 1f))
    }

    @Test
    fun sliderPreservesSemanticPostBoundariesAtEverySetting() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first post", 0, 0, 120, 20, semanticGroupId = "feed:0"),
            TextSnapshotBuilder.Candidate("second post", 0, 22, 120, 42, semanticGroupId = "feed:1"),
            TextSnapshotBuilder.Candidate("next line same post", 0, 50, 150, 70, semanticGroupId = "feed:1"),
        ))

        assertEquals("first post\n\nsecond post\nnext line same post", TextSnapshotBuilder.groupedText(blocks, 0f))
        assertEquals("first post\n\nsecond post\n\nnext line same post", TextSnapshotBuilder.groupedText(blocks, 1f))
    }

    @Test
    fun groupingSliderPreservesMultilineTextInsideRecognizedTextBlocks() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first OCR line\nsecond OCR line", 0, 0, 160, 45),
            TextSnapshotBuilder.Candidate("separate OCR block", 0, 49, 150, 69),
        ))

        assertEquals("first OCR line\nsecond OCR line\nseparate OCR block", TextSnapshotBuilder.groupedText(blocks, 0f))
        assertEquals("first OCR line\nsecond OCR line\n\nseparate OCR block", TextSnapshotBuilder.groupedText(blocks, 1f))
    }

    @Test
    fun invalidAndOutOfRangeSliderValuesAreBoundedSafely() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first", 0, 0, 80, 20),
            TextSnapshotBuilder.Candidate("second", 0, 25, 80, 45),
        ))
        assertEquals(TextSnapshotBuilder.groupedText(blocks, 0f), TextSnapshotBuilder.groupedText(blocks, Float.NaN))
        assertEquals(TextSnapshotBuilder.groupedText(blocks, 1f), TextSnapshotBuilder.groupedText(blocks, 2f))
        assertEquals(TextSnapshotBuilder.groupedText(blocks, 0f), TextSnapshotBuilder.groupedText(blocks, -1f))
    }

    @Test
    fun collectionItemGroupsIncludeTheirContainerAndFlowToDescendants() {
        val firstList = requireNotNull(TextSnapshotBuilder.semanticGroupIdForNode(
            nodePath = "root:feed/list[0]", inheritedGroupId = null,
            isCollectionContainer = true, rowIndex = null, columnIndex = null,
        ))
        val secondList = requireNotNull(TextSnapshotBuilder.semanticGroupIdForNode(
            nodePath = "root:feed/list[1]", inheritedGroupId = null,
            isCollectionContainer = true, rowIndex = null, columnIndex = null,
        ))
        val firstPost = TextSnapshotBuilder.semanticGroupIdForNode(
            nodePath = "unused", inheritedGroupId = firstList,
            isCollectionContainer = false, rowIndex = 0, columnIndex = 0,
        )
        val secondPost = TextSnapshotBuilder.semanticGroupIdForNode(
            nodePath = "unused", inheritedGroupId = secondList,
            isCollectionContainer = false, rowIndex = 0, columnIndex = 0,
        )
        assertEquals(false, firstPost == secondPost)
        assertEquals(firstPost, TextSnapshotBuilder.semanticGroupIdForNode(
            nodePath = "descendant", inheritedGroupId = firstPost,
            isCollectionContainer = false, rowIndex = null, columnIndex = null,
        ))
    }

    @Test
    fun normalizesInvisibleAndWhitespaceCharacters() {
        assertEquals("中文句子。", TextSnapshotBuilder.normalize(" \uFEFF中文\u200B句子。\n"))
    }
}
