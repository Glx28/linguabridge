package app.migaku.bridge.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualChangeDetectorTest {
    @Test
    fun thumbnailPreservesPortraitAndLandscapeAspectRatios() {
        assertEquals(80 to 128, VisualChangeDetector.thumbnailSize(1752, 2800, 128))
        assertEquals(128 to 80, VisualChangeDetector.thumbnailSize(2800, 1752, 128))
        assertEquals(128 to 128, VisualChangeDetector.thumbnailSize(900, 900, 128))
        assertEquals(1 to 128, VisualChangeDetector.thumbnailSize(1, 2800, 128))
    }

    @Test
    fun identicalFramesAreSkippedAndChangedFrameIsProcessed() {
        val detector = VisualChangeDetector()
        val first = IntArray(64 * 64) { 0xff101010.toInt() }
        assertTrue(detector.shouldProcess("source@0,0,500,900", 64, 64, first))
        assertFalse(detector.shouldProcess("source@0,0,500,900", 64, 64, first.copyOf()))

        val changed = first.copyOf().also { pixels ->
            for (index in 0 until 32) pixels[index] = 0xffeeeeee.toInt()
        }
        assertTrue(detector.shouldProcess("source@0,0,500,900", 64, 64, changed))
        assertFalse(detector.shouldProcess("source@0,0,500,900", 64, 64, changed.copyOf()))
    }

    @Test
    fun changedGeometryAlwaysTriggersRediscovery() {
        val detector = VisualChangeDetector()
        val frame = IntArray(32 * 32) { 0xff555555.toInt() }
        assertTrue(detector.shouldProcess("pane-a", 32, 32, frame))
        assertTrue(detector.shouldProcess("pane-b", 32, 32, frame))
    }

    @Test
    fun changesAccumulateAgainstLastProcessedFrame() {
        val detector = VisualChangeDetector(changedPixelFractionThreshold = .01)
        val base = IntArray(100 * 100) { 0xff202020.toInt() }
        assertTrue(detector.shouldProcess("screen", 100, 100, base))
        val slight = base.copyOf().also { it[0] = 0xfff0f0f0.toInt() }
        assertFalse(detector.shouldProcess("screen", 100, 100, slight))
        val cumulative = slight.copyOf().also { pixels ->
            for (i in 1..150) pixels[i] = 0xfff0f0f0.toInt()
        }
        assertTrue(detector.shouldProcess("screen", 100, 100, cumulative))
    }
}
