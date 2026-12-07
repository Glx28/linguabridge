package app.migaku.bridge.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrPollRecoveryPolicyTest {
    @Test
    fun sourceEventRearmsLostPollWhenNoRecognitionIsRunning() {
        assertTrue(OcrPollRecoveryPolicy.shouldRearm(
            activeSourceMatches = true,
            serviceDestroyed = false,
            requestInFlight = false,
            pollCallbackScheduled = false,
        ))
    }

    @Test
    fun recoveryDoesNotScheduleForInactiveOrBusyCapture() {
        assertFalse(OcrPollRecoveryPolicy.shouldRearm(false, false, false, false))
        assertFalse(OcrPollRecoveryPolicy.shouldRearm(true, true, false, false))
        assertFalse(OcrPollRecoveryPolicy.shouldRearm(true, false, true, false))
        assertFalse(OcrPollRecoveryPolicy.shouldRearm(true, false, false, true))
    }
}
