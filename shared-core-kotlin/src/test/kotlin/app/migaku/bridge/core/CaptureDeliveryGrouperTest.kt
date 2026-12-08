package app.migaku.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureDeliveryGrouperTest {
    @Test
    fun combinesReadyLinesInsideEachSemanticCardWithoutMergingAdjacentCards() {
        val leftFirst = "今天我们去公园。"
        val leftSecond = "明天我们回家。"
        val right = "今天我们去学校。"

        val grouped = CaptureDeliveryGrouper.group(
            ready = listOf(leftFirst, right, leftSecond),
            textSegments = listOf(
                CaptureTextSegment(leftFirst, "post:left"),
                CaptureTextSegment(right, "post:right"),
                CaptureTextSegment(leftSecond, "post:left"),
            ),
        )

        assertEquals(
            listOf(
                CaptureDeliveryUnit("$leftFirst\n$leftSecond", listOf(leftFirst, leftSecond)),
                CaptureDeliveryUnit(right, listOf(right)),
            ),
            grouped,
        )
    }

    @Test
    fun identicalCandidateInMultipleGroupsIsNotMergedWithEitherGroup() {
        val repeated = "周末我想在家休息。"
        val grouped = CaptureDeliveryGrouper.group(
            ready = listOf("今天我们去公园。", repeated, "明天我们去学校。"),
            textSegments = listOf(
                CaptureTextSegment("今天我们去公园。", "post:left"),
                CaptureTextSegment(repeated, "post:left"),
                CaptureTextSegment(repeated, "post:right"),
                CaptureTextSegment("明天我们去学校。", "post:right"),
            ),
        )

        assertEquals(
            listOf(
                CaptureDeliveryUnit("今天我们去公园。", listOf("今天我们去公园。")),
                CaptureDeliveryUnit(repeated, listOf(repeated)),
                CaptureDeliveryUnit("明天我们去学校。", listOf("明天我们去学校。")),
            ),
            grouped,
        )
    }

    @Test
    fun ungroupedCandidatesAndFrenchUnicodeRemainUnchanged() {
        val french = "Aujourd’hui, je voudrais lire un livre."
        assertEquals(
            listOf(CaptureDeliveryUnit(french, listOf(french)), CaptureDeliveryUnit("other", listOf("other"))),
            CaptureDeliveryGrouper.group(listOf(french, "other"), emptyList()),
        )
    }

    @Test
    fun highGroupingAggressivenessKeepsSentencesFromOnePostAsSeparateReaderEntries() {
        val first = "第一句。"
        val second = "第二句。"
        assertEquals(
            listOf(CaptureDeliveryUnit(first, listOf(first)), CaptureDeliveryUnit(second, listOf(second))),
            CaptureDeliveryGrouper.group(
                ready = listOf(first, second),
                textSegments = listOf(CaptureTextSegment("第一句。第二句。", "post")),
                groupingPercent = 88,
            ),
        )
        assertEquals(
            listOf(CaptureDeliveryUnit("$first\n$second", listOf(first, second))),
            CaptureDeliveryGrouper.group(
                ready = listOf(first, second),
                textSegments = listOf(CaptureTextSegment("第一句。第二句。", "post")),
                groupingPercent = 50,
            ),
        )
    }
}
