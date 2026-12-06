package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrScanCadenceTest {
    @Test fun speedTradesPollingFrequencyForBattery() {
        assertEquals(2_000L, OcrScanCadence.delayMillis(1_000L, 0))
        assertEquals(1_000L, OcrScanCadence.delayMillis(1_000L, 50))
        assertEquals(500L, OcrScanCadence.delayMillis(1_000L, 100))
    }

    @Test fun clampsPercentAndKeepsMinimumDelay() {
        assertEquals(2_000L, OcrScanCadence.delayMillis(1_000L, -10))
        assertEquals(500L, OcrScanCadence.delayMillis(100L, 100))
    }

    @Test fun requestThrottleTracksTheSelectedScanSpeed() {
        assertEquals(1_400L, OcrScanCadence.minimumRequestIntervalMillis(700L, 0))
        assertEquals(700L, OcrScanCadence.minimumRequestIntervalMillis(700L, 50))
        assertEquals(500L, OcrScanCadence.minimumRequestIntervalMillis(700L, 100))
    }
}
