package app.migaku.bridge.probe

import android.accessibilityservice.AccessibilityService

/** Shared gate for stopping ambient capture when the display is asleep or locked. */
internal object CapturePrivacyPolicy {
    fun shouldSuspend(screenInteractive: Boolean, keyguardLocked: Boolean): Boolean =
        !screenInteractive || keyguardLocked

    fun shouldKeepVisibleSourcePoll(
        captureEnabled: Boolean,
        screenInteractive: Boolean,
        keyguardLocked: Boolean,
        sourceWindowVisible: Boolean,
    ): Boolean = captureEnabled && !shouldSuspend(screenInteractive, keyguardLocked) && sourceWindowVisible

    fun shouldUseOcr(
        confidentTargetTextPresent: Boolean,
        unlabeledVisualRegionCount: Int,
        unmaskableSensitiveContentVisible: Boolean,
        tuningPreviewRequested: Boolean = false,
    ): Boolean = !unmaskableSensitiveContentVisible &&
        (tuningPreviewRequested || !confidentTargetTextPresent || unlabeledVisualRegionCount > 0)

    fun minimumOcrIntervalMillis(
        defaultIntervalMillis: Long,
        speedPercent: Int,
        supplemental: Boolean,
    ): Long {
        val configured = OcrScanCadence.minimumRequestIntervalMillis(
            defaultIntervalMillis,
            speedPercent,
            MIN_OCR_POLL_DELAY_MS,
        )
        return if (supplemental) maxOf(configured, MIN_SUPPLEMENTAL_OCR_INTERVAL_MS) else configured
    }

    fun ocrPollDelayMillis(backoffMillis: Long, speedPercent: Int, supplemental: Boolean): Long {
        val configured = OcrScanCadence.delayMillis(backoffMillis, speedPercent, MIN_OCR_POLL_DELAY_MS)
        return if (supplemental) maxOf(configured, MIN_SUPPLEMENTAL_OCR_INTERVAL_MS) else configured
    }

    /** Retry documented transient errors only; secure-window and lost-access errors fail closed. */
    fun shouldRetryScreenshotFailure(errorCode: Int): Boolean = errorCode in setOf(
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT,
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY,
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW,
    )

    private const val MIN_OCR_POLL_DELAY_MS = 500L
    private const val MIN_SUPPLEMENTAL_OCR_INTERVAL_MS = 2_500L
}
