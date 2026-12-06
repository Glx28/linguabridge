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
    fun ocrFallbackRunsWhenTargetTextIsNotAccessibleButNeverAroundSensitiveInputs() {
        assertTrue(CapturePrivacyPolicy.shouldUseOcrFallback(confidentTargetTextPresent = false, sensitiveInputVisible = false))
        assertFalse(CapturePrivacyPolicy.shouldUseOcrFallback(confidentTargetTextPresent = true, sensitiveInputVisible = false))
        assertFalse(CapturePrivacyPolicy.shouldUseOcrFallback(confidentTargetTextPresent = false, sensitiveInputVisible = true))
    }
}
