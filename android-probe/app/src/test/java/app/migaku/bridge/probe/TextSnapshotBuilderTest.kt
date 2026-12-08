package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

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
    fun preservesConfidenceProvenanceThroughSnapshotConstruction() {
        val evidence = OcrQualityEvidence(
            lineConfidence = ConfidenceMeasurement(
                .73,
                ConfidenceSource.ML_KIT_LINE,
                ConfidenceAvailability.AVAILABLE,
            ),
            symbolMinimumConfidence = ConfidenceMeasurement(
                null,
                ConfidenceSource.ML_KIT_SYMBOL_MINIMUM,
                ConfidenceAvailability.UNSUPPORTED,
            ),
            elementCount = 3,
        )

        val block = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("OCR line", 1, 2, 30, 40, confidence = .73, qualityEvidence = evidence),
        )).single()

        assertEquals(evidence, block.qualityEvidence)
        assertEquals(.73, block.qualityEvidence?.lineConfidence?.value!!, 0.0)
        assertEquals(ConfidenceAvailability.UNSUPPORTED, block.qualityEvidence?.symbolMinimumConfidence?.availability)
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
    fun spatialLookupMatchesPreviousContainmentRulesAcrossRandomSnapshots() {
        val random = Random(20261206L)
        val candidates = (0 until 900).map { index ->
            val left = random.nextInt(700)
            val top = random.nextInt(1400)
            val width = random.nextInt(260) + 20
            val height = random.nextInt(90) + 12
            val text = when (index % 11) {
                0 -> "post $index has repeated child text row $index and footer $index"
                1 -> "row $index"
                else -> "text-$index"
            }
            TextSnapshotBuilder.Candidate(
                text = text,
                left = left,
                top = top,
                right = left + width,
                bottom = top + height,
                semanticGroupId = "group-${index % 9}",
            )
        }.toMutableList()
        // Add known nested children and duplicate geometry to exercise suppression and de-dup.
        candidates += TextSnapshotBuilder.Candidate("parent alpha child beta", 0, 0, 400, 100)
        candidates += TextSnapshotBuilder.Candidate("parent alpha", 10, 10, 150, 40)
        candidates += TextSnapshotBuilder.Candidate("child beta", 10, 55, 140, 85)
        candidates += candidates[2]

        assertEquals(referenceBuild(candidates), TextSnapshotBuilder.build(candidates))
    }

    @Test
    fun disjointLongFeedKeepsEveryBlock() {
        val candidates = (0 until 5_000).map { index ->
            val top = index * 18
            TextSnapshotBuilder.Candidate("line-$index", 0, top, 300, top + 14)
        }

        val blocks = TextSnapshotBuilder.build(candidates)
        assertEquals(5_000, blocks.size)
        assertEquals("line-4999", blocks.last().text)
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
    fun groupingGapIsResolutionIndependentForSplitScreenAndResizedText() {
        val normalScale = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first", 0, 0, 120, 20),
            TextSnapshotBuilder.Candidate("second", 0, 30, 120, 50),
        ))
        val doubledScale = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("first", 0, 0, 240, 40),
            TextSnapshotBuilder.Candidate("second", 0, 60, 240, 100),
        ))

        assertEquals(TextSnapshotBuilder.groupedText(normalScale, .5f), TextSnapshotBuilder.groupedText(doubledScale, .5f))
        assertEquals(TextSnapshotBuilder.groupedText(normalScale, 1f), TextSnapshotBuilder.groupedText(doubledScale, 1f))
        assertEquals("first\nsecond", TextSnapshotBuilder.groupedText(normalScale, 0f))
        assertEquals("first\n\nsecond", TextSnapshotBuilder.groupedText(normalScale, 1f))
    }

    @Test
    fun maximumGroupingAggressivenessCanSeparateNearTouchingOcrLines() {
        val lines = listOf(
            TextBlock("第一段", 0, 0, 100, 20, semanticGroupId = "post"),
            // OCR line bounds can overlap slightly even when the rendered text has a
            // perceptible row boundary, especially in dense social-media captions.
            TextBlock("第二段", 0, 18, 100, 38, semanticGroupId = "post"),
        )

        assertFalse(TextSnapshotBuilder.separatesByVisualGap(lines[0], lines[1], .5f))
        assertTrue(TextSnapshotBuilder.separatesByVisualGap(lines[0], lines[1], 1f))
        assertEquals("第一段\n\n第二段", TextSnapshotBuilder.groupedText(lines, 1f))
    }

    @Test
    fun maximumGroupingForcesBoundariesBetweenLinesInOneSemanticPost() {
        val lines = listOf(
            TextBlock("帖子第一行", 0, 0, 100, 24, semanticGroupId = "post"),
            TextBlock("帖子第二行", 0, 20, 100, 44, semanticGroupId = "post"),
        )
        assertEquals("帖子第一行\n\n帖子第二行", TextSnapshotBuilder.groupedText(lines, .9f))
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
    fun keepsMulticolumnFeedCardsContiguousInsteadOfInterleavingTheirLines() {
        val blocks = TextSnapshotBuilder.build(listOf(
            TextSnapshotBuilder.Candidate("left card first line", 0, 0, 180, 20, semanticGroupId = "feed:item:left"),
            TextSnapshotBuilder.Candidate("right card first line", 260, 12, 440, 32, semanticGroupId = "feed:item:right"),
            TextSnapshotBuilder.Candidate("left card second line", 0, 48, 180, 68, semanticGroupId = "feed:item:left"),
            TextSnapshotBuilder.Candidate("right card second line", 260, 64, 440, 84, semanticGroupId = "feed:item:right"),
        ))

        assertEquals(
            "left card first line\nleft card second line\n\nright card first line\nright card second line",
            TextSnapshotBuilder.groupedText(blocks, aggressiveness = 0f),
        )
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

    private fun referenceBuild(candidates: Iterable<TextSnapshotBuilder.Candidate>): List<TextBlock> {
        val blocks = candidates.asSequence()
            .filter { it.visible && !it.editable && !it.password }
            .map { it.copy(text = TextSnapshotBuilder.normalizeBlock(it.text)) }
            .filter { it.text.isNotEmpty() }
            .sortedWith(compareBy<TextSnapshotBuilder.Candidate> { it.top }.thenBy { it.left }.thenBy { it.bottom })
            .map {
                TextBlock(
                    it.text,
                    it.left,
                    it.top,
                    it.right,
                    it.bottom,
                    it.confidence,
                    it.minimumSymbolConfidence,
                    it.semanticGroupId,
                    it.qualityEvidence,
                )
            }
            .distinctBy { listOf(it.text, it.left, it.top, it.right, it.bottom, it.semanticGroupId) }
            .toList()

        return blocks.filterIndexed { index, candidate ->
            val contained = blocks.asSequence().withIndex()
                .filter { (otherIndex, other) ->
                    otherIndex != index && candidate.left <= other.left && candidate.top <= other.top &&
                        candidate.right >= other.right && candidate.bottom >= other.bottom &&
                        (candidate.left < other.left || candidate.top < other.top ||
                            candidate.right > other.right || candidate.bottom > other.bottom) &&
                        other.text.length >= 3 && candidate.text.contains(other.text)
                }
                .map { it.value.text }
                .distinct()
                .toList()
            val covered = contained.sumOf(String::length).coerceAtMost(candidate.text.length)
            !(contained.size >= 2 && covered.toDouble() / candidate.text.length.coerceAtLeast(1) >= .72)
        }
    }
}
