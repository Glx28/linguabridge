package app.migaku.bridge.probe

import java.util.ArrayDeque

data class BridgeReaderStatus(
    val running: Boolean = false,
    val message: String = "Reader stopped",
    val url: String? = null,
)

data class BridgeActivityLogEntry(
    val timestampMillis: Long,
    val message: String,
    val applicationId: String? = null,
)

/** Small, in-memory dashboard state; entries contain capture metadata, never captured text. */
object BridgeDashboardState {
    private const val MAX_LOG_ENTRIES = 16
    private const val DUPLICATE_LOG_WINDOW_MS = 1_500L
    private val lock = Any()
    private val activityLog = ArrayDeque<BridgeActivityLogEntry>()

    @Volatile
    private var status = BridgeReaderStatus()

    @Volatile
    private var captureServiceConnected = false

    fun readerStatus(): BridgeReaderStatus = status
    fun isCaptureServiceConnected(): Boolean = captureServiceConnected

    fun captureServiceConnected(connected: Boolean) {
        captureServiceConnected = connected
        record(if (connected) "Capture monitoring active" else "Capture monitoring stopped")
    }

    fun readerStarted(url: String) {
        status = BridgeReaderStatus(running = true, message = "Reader active", url = url)
        record("Reader ready")
    }

    fun readerStarting() {
        status = BridgeReaderStatus(running = false, message = "Starting reader…")
    }

    fun readerFailed(detail: String) {
        status = BridgeReaderStatus(running = false, message = "Reader unavailable: $detail")
        record("Reader failed: $detail")
    }

    fun readerStopped() {
        status = BridgeReaderStatus()
        record("Reader stopped")
    }

    fun captureObserved(applicationId: String, source: String, blocks: Int, characters: Int) {
        record("Observed $blocks blocks / $characters chars · $source", applicationId)
    }

    fun captureDelivered(applicationId: String, language: String, sentences: Int) {
        record("Sent $sentences sentence(s) to /read/$language", applicationId)
    }

    fun captureFailed(applicationId: String, reason: String) {
        record("Reader handoff failed: $reason", applicationId)
    }

    fun recentActivity(): List<BridgeActivityLogEntry> = synchronized(lock) { activityLog.toList() }

    fun clearActivity() = synchronized(lock) { activityLog.clear() }

    private fun record(message: String, applicationId: String? = null) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val previous = activityLog.peekFirst()
            if (previous?.message == message && previous.applicationId == applicationId &&
                now - previous.timestampMillis < DUPLICATE_LOG_WINDOW_MS) return
            activityLog.addFirst(BridgeActivityLogEntry(now, message, applicationId))
            while (activityLog.size > MAX_LOG_ENTRIES) activityLog.removeLast()
        }
    }
}
