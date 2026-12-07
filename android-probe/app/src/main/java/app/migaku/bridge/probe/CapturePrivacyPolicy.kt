package app.migaku.bridge.probe

/** Shared gate for stopping ambient capture when the display is asleep or locked. */
internal object CapturePrivacyPolicy {
    fun shouldSuspend(screenInteractive: Boolean, keyguardLocked: Boolean): Boolean =
        !screenInteractive || keyguardLocked

    fun shouldUseOcr(
        confidentTargetTextPresent: Boolean,
        unlabeledVisualRegionCount: Int,
        sensitiveInputVisible: Boolean,
    ): Boolean = !sensitiveInputVisible &&
        (!confidentTargetTextPresent || unlabeledVisualRegionCount > 0)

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

    private const val MIN_OCR_POLL_DELAY_MS = 500L
    private const val MIN_SUPPLEMENTAL_OCR_INTERVAL_MS = 2_500L
}
