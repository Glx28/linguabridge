package app.migaku.bridge.probe

/** Decides whether a new source event should repair a lost OCR timer. */
internal object OcrPollRecoveryPolicy {
    fun shouldRearm(
        activeSourceMatches: Boolean,
        serviceDestroyed: Boolean,
        requestInFlight: Boolean,
        pollCallbackScheduled: Boolean,
    ): Boolean = activeSourceMatches && !serviceDestroyed && !requestInFlight && !pollCallbackScheduled
}
