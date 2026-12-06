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
}
