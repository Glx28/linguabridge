package app.migaku.bridge.probe

/** Shared gate for stopping ambient capture when the display is asleep or locked. */
internal object CapturePrivacyPolicy {
    fun shouldSuspend(screenInteractive: Boolean, keyguardLocked: Boolean): Boolean =
        !screenInteractive || keyguardLocked

    fun shouldUseOcrFallback(confidentTargetTextPresent: Boolean, sensitiveInputVisible: Boolean): Boolean =
        !confidentTargetTextPresent && !sensitiveInputVisible
}
