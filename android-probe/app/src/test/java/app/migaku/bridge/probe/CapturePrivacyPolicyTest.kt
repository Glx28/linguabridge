package app.migaku.bridge.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePrivacyPolicyTest {
    @Test
    fun captureRunsOnlyWhenScreenIsInteractiveAndUnlocked() {
        assertFalse(CapturePrivacyPolicy.shouldSuspend(screenInteractive = true, keyguardLocked = false))
        assertTrue(CapturePrivacyPolicy.shouldSuspend(screenInteractive = false, keyguardLocked = false))
        assertTrue(CapturePrivacyPolicy.shouldSuspend(screenInteractive = true, keyguardLocked = true))
        assertTrue(CapturePrivacyPolicy.shouldSuspend(screenInteractive = false, keyguardLocked = true))
    }

    @Test
    fun ocrRunsForMissingTextOrUnlabeledVisualRegionsButNeverAroundSensitiveInputs() {
        assertTrue(CapturePrivacyPolicy.shouldUseOcr(false, 0, false))
        assertTrue(CapturePrivacyPolicy.shouldUseOcr(true, 1, false))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 0, false))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(false, 4, true))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 4, true))
    }

    @Test
    fun supplementalOcrHasABoundedCadenceEvenAtMaximumSpeed() {
        assertTrue(CapturePrivacyPolicy.minimumOcrIntervalMillis(700, 100, true) >= 2_500)
        assertTrue(CapturePrivacyPolicy.ocrPollDelayMillis(1_000, 100, true) >= 2_500)
        assertTrue(CapturePrivacyPolicy.minimumOcrIntervalMillis(700, 100, false) < 2_500)
    }
}
