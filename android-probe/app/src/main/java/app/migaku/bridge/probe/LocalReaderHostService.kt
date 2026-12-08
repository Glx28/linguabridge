package app.migaku.bridge.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.security.SecureRandom

/** User-started host for the Migaku Web live reader; never binds outside device loopback. */
class LocalReaderHostService : Service() {
    private var server: LocalMigakuReaderServer? = null
    private var feed: ReaderFeed? = null

    override fun onCreate() {
        super.onCreate()
        activeService = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_STICKY

        startInForeground("Starting loopback reader…")
        val store = ReaderFeed()
        val secret = randomToken()
        try {
            val localServer = LocalMigakuReaderServer.startWithFallback(
                store,
                secret,
                activeLanguage = { selectedLanguageCode() },
            )
            feed = store
            server = localServer
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                .putString(KEY_LAST_READER_BASE_URL, localServer.address).apply()
            startInForeground(readerStatus(localServer))
            BridgeDashboardState.readerStarted(readerUrl(localServer))
            Log.i(TAG, "loopback reader started on 127.0.0.1:${localServer.boundPort}; content is not logged")
        } catch (exception: Exception) {
            val detail = failureDetail(exception)
            startInForeground("Reader unavailable: $detail")
            BridgeDashboardState.readerFailed(detail)
            Log.e(TAG, "reader host failed: $detail")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.close()
        server = null
        feed = null
        BridgeDashboardState.readerStopped()
        if (activeService === this) activeService = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground(message: String) {
        val notification = buildNotification(message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun readerStatus(localServer: LocalMigakuReaderServer): String {
        return "Local reader: ${readerUrl(localServer)}"
    }

    private fun readerUrl(localServer: LocalMigakuReaderServer): String {
        val language = selectedLanguageCode()
        return "${localServer.address}/read/$language"
    }

    private fun selectedLanguageCode(): String = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        .getString(AccessibilityCaptureService.KEY_TARGET_LANGUAGE, "zh")
        .orEmpty()
        .takeIf { it in ReaderFeed.languages } ?: "zh"

    private fun refreshReaderStatus() {
        server?.let {
            val message = readerStatus(it)
            startInForeground(message)
            BridgeDashboardState.readerStarted(readerUrl(it))
        }
    }

    private fun failureDetail(exception: Exception): String {
        val detail = exception.message.orEmpty()
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .trim()
            .take(100)
        val type = exception.javaClass.simpleName.ifBlank { "StartError" }
        return if (detail.isEmpty()) type else "$type: $detail"
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = Intent(this, LocalReaderHostService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val retryIntent = Intent(this, LocalReaderHostService::class.java).setAction(ACTION_RETRY)
        val retryPendingIntent = PendingIntent.getService(
            this, 2, retryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("LinguaBridge")
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Retry", retryPendingIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop reader", stopPendingIntent).build())
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, "LinguaBridge local reader", NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Shows when the on-device reader server is running." })
    }

    private fun randomToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "MigakuReaderHost"
        private const val PREFERENCES = "capture_probe"
        const val KEY_LAST_READER_BASE_URL = "last_reader_base_url"
        private const val CHANNEL_ID = "migaku_reader_probe"
        private const val NOTIFICATION_ID = 6201
        private const val ACTION_STOP = "app.migaku.bridge.probe.STOP_READER_HOST"
        private const val ACTION_RETRY = "app.migaku.bridge.probe.RETRY_READER_HOST"

        @Volatile
        private var activeService: LocalReaderHostService? = null

        /** In-process producer hook; capture text remains local and is never written to Logcat. */
        fun appendCapturedText(language: String, eventId: String, text: String): Boolean {
            val store = activeService?.feed ?: return false
            store.publish(language, "append", eventId, text)
            return true
        }

        fun clearReaderContent(language: String? = null): Int = activeService?.feed?.clear(language) ?: 0

        fun updateLearningLanguage() {
            activeService?.refreshReaderStatus()
        }
    }
}
