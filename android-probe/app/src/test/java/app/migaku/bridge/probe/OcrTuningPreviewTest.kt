package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrTuningPreviewTest {
    @Test
    fun previewAccumulatesNewTextAndDeduplicatesRepeatedFrames() {
        val packageName = "test.preview.accumulation"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshot(packageName, line("左上角文字", group = "card-a", left = 20, top = 30)))
        OcrTuningPreview.publish(snapshot(packageName, line("右侧新文字", group = "card-b", left = 400, top = 30)))
        OcrTuningPreview.publish(snapshot(packageName, line("左上角文字", group = "card-a", left = 20, top = 30)))

        assertEquals(listOf("左上角文字", "右侧新文字"), OcrTuningPreview.snapshot(packageName)!!.lines.map { it.text })
    }

    @Test
    fun emptyFramesAndStatusUpdatesDoNotEraseSessionTextButClearDoes() {
        val packageName = "test.preview.clear"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshot(packageName, line("本次识别", group = "g")))
        OcrTuningPreview.publish(OcrPreviewSnapshot(packageName, 2L, "OCR", "No text in this frame", emptyList()))
        OcrTuningPreview.updateStatus(packageName, "Waiting for next frame")
        assertEquals(listOf("本次识别"), OcrTuningPreview.snapshot(packageName)!!.lines.map { it.text })

        OcrTuningPreview.clear(packageName)
        assertEquals(emptyList<OcrPreviewLine>(), OcrTuningPreview.snapshot(packageName)!!.lines)
    }

    @Test
    fun exactDuplicateScansAtDifferentPositionsRemainOneTuningItem() {
        val packageName = "test.preview.positions"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshot(packageName, line("关注", group = "one", left = 20, top = 30)))
        OcrTuningPreview.publish(snapshot(packageName, line("关注", group = "two", left = 700, top = 600)))

        assertEquals(listOf("关注"), OcrTuningPreview.snapshot(packageName)!!.lines.map { it.text })
    }

    @Test
    fun duplicateLineRefreshesItsAcceptanceFromTheLatestSliderPass() {
        val packageName = "test.preview.latest-decision"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshot(packageName, line("用户名", "bubble").copy(accepted = true)))
        OcrTuningPreview.publish(snapshot(packageName, line("用户名", "bubble").copy(
            accepted = false,
            reason = "Below minimum text height",
        )))

        val latest = OcrTuningPreview.snapshot(packageName)!!.lines.single()
        assertEquals(false, latest.accepted)
        assertEquals("Below minimum text height", latest.reason)
    }

    @Test
    fun nearOcrCorrectionReplacesRecentLineAtSameRegion() {
        val packageName = "test.preview.ocr-correction"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshotAt(packageName, 1_000L, line("今天我不想出去。", "bubble", 20, 30)))
        OcrTuningPreview.publish(snapshotAt(packageName, 1_600L, line("今天我不想出云。", "bubble", 22, 30)))

        assertEquals(listOf("今天我不想出云。"), OcrTuningPreview.snapshot(packageName)!!.lines.map { it.text })
    }

    @Test
    fun nearTextAtAnotherRegionIsNotTreatedAsCorrection() {
        val packageName = "test.preview.ocr-other-region"
        OcrTuningPreview.clear(packageName)
        OcrTuningPreview.publish(snapshotAt(packageName, 1_000L, line("今天我不想出去。", "bubble-a", 20, 30)))
        OcrTuningPreview.publish(snapshotAt(packageName, 1_600L, line("今天我不想出云。", "bubble-b", 700, 600)))

        assertEquals(2, OcrTuningPreview.snapshot(packageName)!!.lines.size)
    }

    private fun snapshot(packageName: String, vararg lines: OcrPreviewLine) =
        OcrPreviewSnapshot(packageName, System.currentTimeMillis(), "OCR", "Live OCR updated", lines.toList())

    private fun snapshotAt(packageName: String, timestamp: Long, vararg lines: OcrPreviewLine) =
        OcrPreviewSnapshot(packageName, timestamp, "OCR", "Live OCR updated", lines.toList())

    private fun line(text: String, group: String, left: Int = 0, top: Int = 0) = OcrPreviewLine(
        text = text,
        groupId = group,
        textHeightDp = 18,
        confidence = .9,
        accepted = true,
        reason = "Included",
        left = left,
        top = top,
        right = left + 100,
        bottom = top + 24,
    )
}
