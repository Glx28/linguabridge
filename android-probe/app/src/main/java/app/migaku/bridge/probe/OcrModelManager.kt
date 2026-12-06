package app.migaku.bridge.probe

import android.content.Context
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.android.gms.common.moduleinstall.ModuleInstallClient
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** Script-level ML Kit capabilities. Language recognition is broader than Migaku/parser support. */
internal enum class OcrScript(
    val id: String,
    val displayName: String,
    val coverage: String,
) {
    LATIN("latin", "Latin", "French, English, Spanish, German and other Latin-script languages"),
    CHINESE("chinese", "Chinese", "Simplified and traditional Chinese"),
    DEVANAGARI("devanagari", "Devanagari", "Hindi, Marathi, Nepali, Sanskrit and other Devanagari-script text"),
    JAPANESE("japanese", "Japanese", "Japanese text"),
    KOREAN("korean", "Korean", "Korean text");

    fun recognizer(): TextRecognizer = when (this) {
        LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    }

}

internal enum class OcrModelPhase {
    UNKNOWN,
    CHECKING,
    NOT_INSTALLED,
    PENDING,
    DOWNLOADING,
    PAUSED,
    INSTALLING,
    READY,
    FAILED,
    CANCELED,
}

/** Google Play services owns storage and model sizes are not exposed by ModuleInstallClient. */
internal data class OcrModelState(
    val script: OcrScript,
    val phase: OcrModelPhase = OcrModelPhase.UNKNOWN,
    val progressPercent: Int? = null,
    val detailCode: Int? = null,
)

/**
 * On-demand manager for ML Kit's Google Play services recognizers.
 *
 * No OCR model is bundled or requested at install time. `ensureAvailable` checks only the script
 * needed for the current capture and requests that module once if it is missing. UI code can
 * observe accurate install phases and explicitly retry or release a script module.
 */
internal class OcrModelManager private constructor(context: Context) {
    fun interface Observer {
        fun onModelStateChanged(state: OcrModelState)
    }

    private val client: ModuleInstallClient = ModuleInstall.getClient(context.applicationContext)
    private val stateByScript = ConcurrentHashMap<OcrScript, OcrModelState>().apply {
        OcrScript.entries.forEach { put(it, OcrModelState(it)) }
    }
    private val observers = CopyOnWriteArraySet<Observer>()
    private val installListeners = ConcurrentHashMap<OcrScript, InstallStatusListener>()
    // Keep recognizer clients only while Play services is checking/installing a module.
    // Retaining one client per script would pin several recognizer resources in memory.
    private val installApis = ConcurrentHashMap<OcrScript, TextRecognizer>()

    fun state(script: OcrScript): OcrModelState = stateByScript.getValue(script)

    fun states(): List<OcrModelState> = OcrScript.entries.map(::state)

    fun observe(observer: Observer): AutoCloseable {
        observers += observer
        states().forEach(observer::onModelStateChanged)
        return AutoCloseable { observers -= observer }
    }

    /** Returns true only after Play services confirms the module is present. */
    fun ensureAvailable(script: OcrScript): Boolean {
        when (state(script).phase) {
            OcrModelPhase.READY -> return true
            OcrModelPhase.CHECKING,
            OcrModelPhase.PENDING,
            OcrModelPhase.DOWNLOADING,
            OcrModelPhase.PAUSED,
            OcrModelPhase.INSTALLING,
            OcrModelPhase.FAILED -> return false
            OcrModelPhase.UNKNOWN,
            OcrModelPhase.NOT_INSTALLED,
            OcrModelPhase.CANCELED -> checkAndInstall(script)
        }
        return false
    }

    /** Re-checks real Play services availability without starting a download. */
    fun refresh(script: OcrScript) {
        if (state(script).phase in activePhases) return
        checkAndInstall(script, installIfMissing = false)
    }

    /** Explicitly retries a failed/canceled model request or installs a chosen script. */
    fun install(script: OcrScript) {
        if (state(script).phase in activePhases) return
        checkAndInstall(script, installIfMissing = true)
    }

    /** Best effort only: Play services may retain a shared module used by other applications. */
    fun release(script: OcrScript, onComplete: (Boolean) -> Unit = {}) {
        val api = script.recognizer()
        client.releaseModules(api)
            .addOnSuccessListener {
                api.close()
                update(OcrModelState(script, OcrModelPhase.UNKNOWN))
                refresh(script)
                onComplete(true)
            }
            .addOnFailureListener { error ->
                api.close()
                update(OcrModelState(script, OcrModelPhase.FAILED, detailCode = errorCode(error)))
                onComplete(false)
            }
    }

    private fun checkAndInstall(script: OcrScript, installIfMissing: Boolean = true) {
        if (state(script).phase in activePhases) return
        update(OcrModelState(script, OcrModelPhase.CHECKING))
        val api = script.recognizer()
        client.areModulesAvailable(api)
            .addOnSuccessListener { response ->
                api.close()
                if (response.areModulesAvailable()) {
                    update(OcrModelState(script, OcrModelPhase.READY))
                } else {
                    update(OcrModelState(script, OcrModelPhase.NOT_INSTALLED))
                    if (installIfMissing) requestInstall(script)
                }
            }
            .addOnFailureListener { error ->
                api.close()
                update(OcrModelState(script, OcrModelPhase.FAILED, detailCode = errorCode(error)))
            }
    }

    private fun requestInstall(script: OcrScript) {
        if (state(script).phase in activePhases) return
        val api = script.recognizer()
        installApis.put(script, api)?.close()
        val listener = InstallStatusListener { update -> handleInstallUpdate(script, update) }
        installListeners[script] = listener
        val request = ModuleInstallRequest.newBuilder()
            .addApi(api)
            .setListener(listener)
            .build()
        update(OcrModelState(script, OcrModelPhase.PENDING))
        client.installModules(request)
            .addOnSuccessListener { response ->
                if (response.areModulesAlreadyInstalled()) {
                    completeListener(script)
                    update(OcrModelState(script, OcrModelPhase.READY))
                } else if (state(script).phase == OcrModelPhase.PENDING) {
                    update(OcrModelState(script, OcrModelPhase.PENDING))
                }
            }
            .addOnFailureListener { error ->
                completeListener(script)
                closeInstallApi(script)
                update(OcrModelState(script, OcrModelPhase.FAILED, detailCode = errorCode(error)))
            }
    }

    private fun handleInstallUpdate(script: OcrScript, update: ModuleInstallStatusUpdate) {
        val progress = update.progressInfo?.let { info ->
            if (info.totalBytesToDownload > 0L) {
                ((info.bytesDownloaded * 100L) / info.totalBytesToDownload).toInt().coerceIn(0, 100)
            } else null
        }
        val phase = when (update.installState) {
            InstallState.STATE_PENDING -> OcrModelPhase.PENDING
            InstallState.STATE_DOWNLOADING -> OcrModelPhase.DOWNLOADING
            InstallState.STATE_DOWNLOAD_PAUSED -> OcrModelPhase.PAUSED
            InstallState.STATE_INSTALLING -> OcrModelPhase.INSTALLING
            InstallState.STATE_COMPLETED -> OcrModelPhase.READY
            InstallState.STATE_CANCELED -> OcrModelPhase.CANCELED
            InstallState.STATE_FAILED -> OcrModelPhase.FAILED
            else -> OcrModelPhase.UNKNOWN
        }
        update(OcrModelState(script, phase, progress, update.errorCode.takeIf { it != 0 }))
        if (phase in terminalPhases) completeListener(script)
    }

    private fun completeListener(script: OcrScript) {
        installListeners.remove(script)?.let(client::unregisterListener)
        closeInstallApi(script)
    }

    private fun update(state: OcrModelState) {
        stateByScript[state.script] = state
        observers.forEach { observer -> observer.onModelStateChanged(state) }
    }

    private fun closeInstallApi(script: OcrScript) {
        installApis.remove(script)?.close()
    }

    private fun errorCode(error: Exception): Int? =
        (error as? com.google.android.gms.common.api.ApiException)?.statusCode

    companion object {
        private val activePhases = setOf(
            OcrModelPhase.CHECKING,
            OcrModelPhase.PENDING,
            OcrModelPhase.DOWNLOADING,
            OcrModelPhase.PAUSED,
            OcrModelPhase.INSTALLING,
        )
        private val terminalPhases = setOf(OcrModelPhase.READY, OcrModelPhase.FAILED, OcrModelPhase.CANCELED)

        @Volatile private var instance: OcrModelManager? = null

        fun get(context: Context): OcrModelManager = instance ?: synchronized(this) {
            instance ?: OcrModelManager(context.applicationContext).also { instance = it }
        }
    }
}
