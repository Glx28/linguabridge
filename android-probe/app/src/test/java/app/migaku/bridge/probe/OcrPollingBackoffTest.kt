package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrPollingBackoffTest {
    @Test
    fun unchangedScreenSlowsPollingToConfiguredMaximum() {
        val backoff = OcrPollingBackoff()
        assertEquals(1_000L, backoff.observe("dialogue"))
        assertEquals(1_500L, backoff.observe("dialogue"))
        assertEquals(2_500L, backoff.observe("dialogue"))
        assertEquals(5_000L, backoff.observe("dialogue"))
        assertEquals(5_000L, backoff.observe("dialogue"))
    }

    @Test
    fun changedTextRestoresFastPollingAndResetClearsHistory() {
        val backoff = OcrPollingBackoff()
        repeat(5) { backoff.observe("same") }
        assertEquals(1_000L, backoff.observe("new dialogue"))
        backoff.reset()
        assertEquals(1_000L, backoff.currentDelayMillis())
    }

    @Test
    fun unchangedFramesBackOffEvenWhenOcrWasSkipped() {
        val backoff = OcrPollingBackoff()
        assertEquals(1_000L, backoff.observe("dialogue"))
        assertEquals(1_500L, backoff.observeUnchangedFrame())
        assertEquals(2_500L, backoff.observeUnchangedFrame())
        assertEquals(5_000L, backoff.observeUnchangedFrame())
        assertEquals(5_000L, backoff.observeUnchangedFrame())

        assertEquals(1_000L, backoff.observe("new dialogue"))
    }

    @Test
    fun transientFailuresBackOffAndSuccessfulRecognitionResetsFailureDelay() {
        val backoff = OcrPollingBackoff()
        assertEquals(1_500L, backoff.observeFailure())
        assertEquals(3_000L, backoff.observeFailure())
        assertEquals(5_000L, backoff.observeFailure())
        assertEquals(10_000L, backoff.observeFailure())
        assertEquals(10_000L, backoff.observeFailure())

        assertEquals(1_000L, backoff.observe("recognized again"))
        assertEquals(1_000L, backoff.currentDelayMillis())
    }

    @Test
    fun sourceActivityResetsUnchangedBackoffButPreservesFailureBackoff() {
        val backoff = OcrPollingBackoff()
        repeat(5) { backoff.observeUnchangedFrame() }
        assertEquals(5_000L, backoff.currentDelayMillis())
        assertEquals(1_000L, backoff.observeActivity())

        backoff.observeFailure()
        assertEquals(1_500L, backoff.observeActivity())
    }
}
