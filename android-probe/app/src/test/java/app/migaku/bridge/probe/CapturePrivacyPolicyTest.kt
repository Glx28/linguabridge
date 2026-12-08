package app.migaku.bridge.probe

import android.accessibilityservice.AccessibilityService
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
    fun excludedAppFocusPreservesPollingOnlyForVisibleUnlockedSource() {
        assertTrue(CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(true, true, false, true))
        assertFalse(CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(false, true, false, true))
        assertFalse(CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(true, false, false, true))
        assertFalse(CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(true, true, true, true))
        assertFalse(CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(true, true, false, false))
    }

    @Test
    fun ocrContinuesWhenSensitiveFieldsCanBeMaskedAndStopsWhenTheyCannot() {
        // A maskable composer does not block OCR of the rest of a messaging window.
        assertTrue(CapturePrivacyPolicy.shouldUseOcr(false, 0, false))
        assertTrue(CapturePrivacyPolicy.shouldUseOcr(true, 1, false))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 0, false))
        // Unknown bounds fail closed to avoid OCR of unmasked sensitive input.
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(false, 4, true))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 4, true))
    }

    @Test
    fun appTuningRequestsOcrEvenWhenAccessibleTargetTextExistsButStillHonorsSensitiveContent() {
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 0, false))
        assertTrue(CapturePrivacyPolicy.shouldUseOcr(true, 0, false, tuningPreviewRequested = true))
        assertFalse(CapturePrivacyPolicy.shouldUseOcr(true, 0, true, tuningPreviewRequested = true))
    }

    @Test
    fun supplementalOcrHasABoundedCadenceEvenAtMaximumSpeed() {
        assertTrue(CapturePrivacyPolicy.minimumOcrIntervalMillis(700, 100, true) >= 2_500)
        assertTrue(CapturePrivacyPolicy.ocrPollDelayMillis(1_000, 100, true) >= 2_500)
        assertTrue(CapturePrivacyPolicy.minimumOcrIntervalMillis(700, 100, false) < 2_500)
    }

    @Test
    fun transientScreenshotFailuresRetryButPrivacyAndPermissionErrorsStop() {
        assertTrue(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR))
        assertTrue(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT))
        assertTrue(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY))
        assertTrue(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW))
        assertFalse(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))
        assertFalse(CapturePrivacyPolicy.shouldRetryScreenshotFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS))
        assertFalse(CapturePrivacyPolicy.shouldRetryScreenshotFailure(-1))
    }
}
