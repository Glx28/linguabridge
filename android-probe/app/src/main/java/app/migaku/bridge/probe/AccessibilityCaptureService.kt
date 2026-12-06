package app.migaku.bridge.probe

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.app.KeyguardManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.migaku.bridge.core.LearningLanguage
import app.migaku.bridge.core.StableTextCaptureGate
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import org.json.JSONObject
import java.util.concurrent.Executors

class AccessibilityCaptureService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var pendingPackage: String? = null
    private var pendingEventType: Int = 0
    private var lastSnapshotKey: String? = null
    private val visiblePackages = VisiblePackageTracker()
    private val captureGates = mutableMapOf<LearningLanguage, StableTextCaptureGate>()
    private var duplicateHistoryStore: AndroidDuplicateHistoryStore? = null
    private var stabilityPackage: String? = null
    private var stabilityEventType: Int = 0
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private var ocrRecognizer: TextRecognizer? = null
    private var ocrRecognizerScript: OcrScript? = null
    private val ocrModelManager by lazy { OcrModelManager.get(this) }
    private val customOcrModels by lazy { CustomOcrModelRepository(this) }
    @Volatile private var customOcrEngine: CustomTesseractOcrEngine? = null
    private var ocrInFlight = false
    private var lastOcrAtElapsedMillis = Long.MIN_VALUE
    private var lastOcrCropGeometry: String? = null
    private var serviceDestroyed = false
    private var lastOcrSnapshotPackage: String? = null
    private var latestNativePackage: String? = null
    private var latestNativeBlocks: List<TextBlock> = emptyList()
    private var latestSensitiveInputVisible = false
    private var latestOcrBlocks: List<TextBlock> = emptyList()
    private var ocrPollingPackage: String? = null
    private val ocrBackoff = OcrPollingBackoff()

    private val captureListener = CaptureEventBus.Listener(::processForReader)

    private val captureRunnable = Runnable {
        val packageName = pendingPackage ?: return@Runnable
        captureCurrentWindow(packageName, pendingEventType)
    }

    /** A second native snapshot confirms the text stayed unchanged long enough. */
    private val stabilityCheckRunnable = Runnable {
        val packageName = stabilityPackage ?: return@Runnable
        captureCurrentWindow(packageName, stabilityEventType, stabilityCheck = true)
    }

    private val ocrPollRunnable = object : Runnable {
        override fun run() {
            val packageName = ocrPollingPackage ?: return
            if (serviceDestroyed) return
            val power = getSystemService(PowerManager::class.java)
            val keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
            if (keyguardLocked) {
                ocrPollingPackage = null
                handler.removeCallbacks(this)
                return
            }
            if (CapturePrivacyPolicy.shouldSuspend(power?.isInteractive == true, keyguardLocked = false)) {
                handler.postDelayed(this, SCREEN_OFF_RECHECK_MS)
                return
            }
            val activePackage = visibleCapturePackage(packageName)
            if (activePackage != packageName) {
                ocrPollingPackage = null
                if (activePackage != null && !isExcluded(activePackage)) {
                    captureCurrentWindow(activePackage, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                }
                return
            }
            captureCurrentWindow(packageName, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            if (ocrPollingPackage == packageName) handler.postDelayed(this, nextOcrPollDelay())
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        captureGates.clear()
        val ttl = selectedDuplicateTtl()
        duplicateHistoryStore?.close()
        duplicateHistoryStore = AndroidDuplicateHistoryStore(this)
        LearningLanguage.entries.forEach { language ->
            captureGates[language] = StableTextCaptureGate(
                language,
                duplicateTtlMillis = ttl,
                duplicateHistoryStore = requireNotNull(duplicateHistoryStore),
            )
        }
        CaptureEventBus.subscribe(captureListener)
        activeService = this
        BridgeDashboardState.captureServiceConnected(true)
        Log.i(TAG, "accessibility probe connected; content is not logged")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (isCaptureSuspended()) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            handler.removeCallbacks(ocrPollRunnable)
            handler.removeCallbacks(captureRunnable)
            clearLastVisiblePackage(event.eventType)
            return
        }
        val packageName = event.packageName?.toString() ?: return
        if (isExcluded(packageName)) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(event.eventType)
            return
        }
        pendingPackage = packageName
        pendingEventType = event.eventType
        handler.removeCallbacks(captureRunnable)
        handler.postDelayed(captureRunnable, COALESCE_DELAY_MS)
    }

    override fun onInterrupt() {
        handler.removeCallbacks(captureRunnable)
        handler.removeCallbacks(stabilityCheckRunnable)
        handler.removeCallbacks(ocrPollRunnable)
    }

    override fun onDestroy() {
        handler.removeCallbacks(captureRunnable)
        handler.removeCallbacks(stabilityCheckRunnable)
        handler.removeCallbacks(ocrPollRunnable)
        CaptureEventBus.unsubscribe(captureListener)
        duplicateHistoryStore?.close()
        duplicateHistoryStore = null
        BridgeDashboardState.captureServiceConnected(false)
        if (activeService === this) activeService = null
        serviceDestroyed = true
        if (!ocrInFlight) releaseOcrResources()
        super.onDestroy()
    }

    private fun captureCurrentWindow(
        eventPackage: String,
        eventType: Int,
        stabilityCheck: Boolean = false,
        forcePublish: Boolean = false,
    ) {
        if (isCaptureSuspended()) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(eventType)
            return
        }
        val root = sourceRootFor(eventPackage)
        if (root == null) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(eventType)
            publishSnapshot(eventPackage, eventType, emptyList())
            return
        }
        val rootPackage = root.packageName?.toString() ?: eventPackage
        if (isExcluded(rootPackage)) {
            ocrPollingPackage = null
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(eventType)
            @Suppress("DEPRECATION")
            root.recycle()
            return
        }
        val candidates = mutableListOf<TextSnapshotBuilder.Candidate>()
        val sensitiveInputVisible = booleanArrayOf(false)
        collectVisibleText(root, candidates, sensitiveInputVisible)
        val blocks = TextSnapshotBuilder.build(candidates)
        latestNativePackage = rootPackage
        latestNativeBlocks = blocks
        latestSensitiveInputVisible = sensitiveInputVisible[0]
        val targetTextAccessible = CaptureSourceFusion.hasConfidentTargetText(blocks, selectedLanguage())
        if (sensitiveInputVisible[0]) {
            ocrPollingPackage = null
            handler.removeCallbacks(ocrPollRunnable)
            handler.removeCallbacks(stabilityCheckRunnable)
            stabilityPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            visiblePackages.observe(rootPackage, false)?.let { publishSnapshot(it, eventType, emptyList()) }
            publishSnapshot(rootPackage, eventType, emptyList(), stabilityCheck, forcePublish)
            return
        }
        val visibleBlocks = if (lastOcrSnapshotPackage == rootPackage) {
            CaptureSourceFusion.merge(blocks, latestOcrBlocks) // Keep OCR text stable between polling frames.
        } else blocks
        visiblePackages.observe(rootPackage, visibleBlocks.isNotEmpty()).let { previous ->
            previous?.let { publishSnapshot(it, eventType, emptyList()) }
        }
        publishSnapshot(rootPackage, eventType, visibleBlocks, stabilityCheck, forcePublish)
        if (targetTextAccessible) {
            ocrPollingPackage = null
            handler.removeCallbacks(ocrPollRunnable)
            lastOcrSnapshotPackage = null
        } else if (CapturePrivacyPolicy.shouldUseOcrFallback(targetTextAccessible, false)) {
            if (ocrPollingPackage != rootPackage) {
                ocrPollingPackage = rootPackage
                ocrBackoff.reset()
                handler.removeCallbacks(ocrPollRunnable)
                handler.postDelayed(ocrPollRunnable, nextOcrPollDelay())
            }
            requestOcrSnapshot(rootPackage, eventType)
        }
    }

    private fun clearLastVisiblePackage(eventType: Int) {
        visiblePackages.clear()?.let { publishSnapshot(it, eventType, emptyList()) }
    }

    private fun groupedText(blocks: List<TextBlock>): String {
        val aggressiveness = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getInt(GROUPING_AGGRESSIVENESS_KEY, 50)
            .coerceIn(0, 100) / 100f
        return TextSnapshotBuilder.groupedText(blocks, aggressiveness)
    }

    private fun publishSnapshot(
        packageName: String,
        eventType: Int,
        blocks: List<TextBlock>,
        stabilityCheck: Boolean = false,
        forcePublish: Boolean = false,
        source: String = "accessibility",
    ) {
        val rawText = groupedText(blocks)
        val key = "$packageName\u0000$rawText"
        val changed = key != lastSnapshotKey
        if (!changed && !stabilityCheck && !forcePublish) return
        lastSnapshotKey = key
        val event = CaptureEvent(
            eventId = newCaptureEventId(),
            timestamp = System.currentTimeMillis() / 1000.0,
            source = source,
            applicationId = packageName,
            rawText = rawText,
            isSnapshot = true,
            visibilityId = "android-active-window:$packageName",
            blocks = blocks,
        )
        CaptureEventBus.publish(event)
        // Only non-content metadata goes to Logcat by default.
        if (changed) {
            Log.i(TAG, "snapshot package=$packageName eventType=$eventType blocks=${blocks.size} chars=${rawText.length}")
        }
        if (changed || forcePublish) {
            handler.removeCallbacks(stabilityCheckRunnable)
            if (blocks.isNotEmpty()) {
                stabilityPackage = packageName
                stabilityEventType = eventType
                handler.postDelayed(stabilityCheckRunnable, STABILITY_WINDOW_MS)
            } else {
                stabilityPackage = null
            }
        }
    }

    private fun processForReader(event: CaptureEvent) {
        if (captureGates.isEmpty()) return
        BridgeDashboardState.captureObserved(
            event.applicationId,
            event.source,
            event.blocks.size,
            event.rawText.length,
        )
        val language = selectedLanguage()
        val gate = captureGates[language] ?: return
        gate.setDuplicateTtl(selectedDuplicateTtl())
        val now = SystemClock.elapsedRealtime()
        val coreEvent = app.migaku.bridge.core.CaptureEvent(
            eventId = event.eventId,
            timestampEpochSeconds = event.timestamp,
            source = event.source,
            applicationId = event.applicationId,
            rawText = event.rawText,
            contentId = event.contentId,
            languageHint = event.languageHint,
            isSnapshot = event.isSnapshot,
            visibilityId = event.visibilityId,
        )
        val ready = runCatching { gate.process(coreEvent, now) }.getOrElse { error ->
            Log.w(TAG, "shared capture filter rejected event (${error.javaClass.simpleName})")
            return
        }
        ready.forEachIndexed { index, text ->
            // This is a Migaku Web reader feed handoff, not a parsing callback.
            val eventId = "capture-${event.eventId}-$index"
            val accepted = runCatching {
                LocalReaderHostService.appendCapturedText(language.code, eventId, text)
            }.getOrElse { error ->
                Log.w(TAG, "reader feed rejected capture (${error.javaClass.simpleName})")
                false
            }
            if (accepted) {
                gate.markDelivered(text, SystemClock.elapsedRealtime())
                BridgeDashboardState.captureDelivered(event.applicationId, language.code, 1)
            } else {
                gate.markFailed(text, SystemClock.elapsedRealtime())
                BridgeDashboardState.captureFailed(event.applicationId, "reader service is not running")
            }
        }
    }

    private fun selectedLanguage(): LearningLanguage {
        val selected = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getString(KEY_TARGET_LANGUAGE, LearningLanguage.CHINESE.code)
        return runCatching { LearningLanguage.fromCode(selected ?: LearningLanguage.CHINESE.code) }
            .getOrDefault(LearningLanguage.CHINESE)
    }

    private fun isCaptureSuspended(): Boolean {
        val captureEnabled = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getBoolean(KEY_CAPTURE_ENABLED, true)
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
        val keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        return !captureEnabled || CapturePrivacyPolicy.shouldSuspend(interactive, keyguardLocked)
    }

    /** Pause/resume capture without disabling the user's system accessibility permission. */
    fun onCaptureEnabledChanged(enabled: Boolean) {
        handler.removeCallbacks(captureRunnable)
        handler.removeCallbacks(stabilityCheckRunnable)
        handler.removeCallbacks(ocrPollRunnable)
        if (!enabled || isCaptureSuspended()) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            clearLastVisiblePackage(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        } else {
            refreshActiveWindow()
        }
    }

    private fun selectedDuplicateTtl(): Long? {
        val stored = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getLong(KEY_DUPLICATE_TTL_MILLIS, StableTextCaptureGate.DEFAULT_DUPLICATE_TTL_MILLIS)
        return if (stored < 0) null else stored
    }

    private fun refreshActiveWindow() {
        val root = rootInActiveWindow ?: return
        val packageName = try {
            root.packageName?.toString()
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        } ?: return
        if (!isExcluded(packageName)) {
            stabilityPackage = packageName
            stabilityEventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            captureCurrentWindow(packageName, stabilityEventType, forcePublish = true)
        }
    }

    /** Takes ownership of root and every child returned by getChild(), recycling each. */
    private fun collectVisibleText(
        root: AccessibilityNodeInfo,
        out: MutableList<TextSnapshotBuilder.Candidate>,
        sensitiveInputVisible: BooleanArray,
    ) {
        data class Visit(val node: AccessibilityNodeInfo, val groupId: String?, val path: String)
        val stack = ArrayDeque<Visit>()
        stack.add(Visit(root, null, "root:${root.className}"))
        while (stack.isNotEmpty()) {
            val visit = stack.removeLast()
            val node = visit.node
            try {
                if (!node.isVisibleToUser) continue
                val editable = node.isEditable
                val password = node.isPassword
                if (editable || password) {
                    sensitiveInputVisible[0] = true
                    continue
                }
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                val candidateText = if (text.isNotBlank()) text else description
                val item = node.collectionItemInfo
                val groupId = TextSnapshotBuilder.semanticGroupIdForNode(
                    nodePath = visit.path,
                    inheritedGroupId = visit.groupId,
                    isCollectionContainer = node.collectionInfo != null,
                    rowIndex = item?.rowIndex,
                    columnIndex = item?.columnIndex,
                )
                if (candidateText.isNotBlank()) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    out += TextSnapshotBuilder.Candidate(
                        candidateText,
                        bounds.left,
                        bounds.top,
                        bounds.right,
                        bounds.bottom,
                        visible = node.isVisibleToUser,
                        editable = editable,
                        password = password,
                        semanticGroupId = groupId,
                    )
                }
                for (index in node.childCount - 1 downTo 0) {
                    node.getChild(index)?.let { child ->
                        stack.add(Visit(child, groupId, "${visit.path}/${node.className}[$index]"))
                    }
                }
            } catch (exception: RuntimeException) {
                Log.w(TAG, "node traversal failed (${exception.javaClass.simpleName})")
            } finally {
                // getChild() returns a distinct owned AccessibilityNodeInfo. Release it
                // after reading; these wrappers can otherwise accumulate during long
                // running accessibility event streams (especially on API 28-32).
                @Suppress("DEPRECATION")
                node.recycle()
            }
        }
    }

    private fun isExcluded(packageName: String): Boolean {
        val configured = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getString(KEY_EXCLUDED_PACKAGES, "")
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        return CapturePackagePolicy.isExcluded(packageName, packageNameForBridge(), configured)
    }

    private fun packageNameForBridge(): String = applicationContext.packageName

    /** Event-triggered one-shot screenshot capability; pixels are immediately discarded. */
    fun requestOneAccessibilityScreenshot(callback: (String) -> Unit = {}) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback("unsupported: requires Android 11 / API 30")
            return
        }
        val displayId = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.displayId ?: Display.DEFAULT_DISPLAY
        takeScreenshot(displayId, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val buffer = screenshot.hardwareBuffer
                val size = "screenshot_ok:${buffer.width}x${buffer.height}"
                buffer.close()
                callback(size)
            }

            override fun onFailure(errorCode: Int) {
                callback("screenshot_failed:$errorCode")
            }
        })
    }

    private fun requestOcrSnapshot(eventPackage: String, eventType: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || serviceDestroyed || ocrInFlight) return
        val now = SystemClock.elapsedRealtime()
        val ocrSpeed = ocrScanSpeedPercent()
        val minimumRequestInterval = OcrScanCadence.minimumRequestIntervalMillis(
            DEFAULT_MIN_OCR_REQUEST_INTERVAL_MS,
            ocrSpeed,
            MIN_OCR_POLL_DELAY_MS,
        )
        if (lastOcrAtElapsedMillis != Long.MIN_VALUE && now - lastOcrAtElapsedMillis < minimumRequestInterval) return
        val language = selectedLanguage()
        val script = when (language) {
            LearningLanguage.CHINESE -> OcrScript.CHINESE
            LearningLanguage.JAPANESE -> OcrScript.JAPANESE
            LearningLanguage.FRENCH -> OcrScript.LATIN
        }
        val customModelCode = customOcrModels.selectedLanguageCode()
        val recognizer = if (customModelCode == null) {
            // Release the optional native engine on its serialized worker, after any in-flight
            // custom recognition, when the user switches back to ML Kit.
            if (customOcrEngine != null) {
                ocrExecutor.execute {
                    customOcrEngine?.close()
                    customOcrEngine = null
                }
            }
            // Only the selected ML Kit script is installed. Until Play services confirms it is
            // ready, keep accessibility capture active and let the next adaptive OCR poll retry.
            if (!ocrModelManager.ensureAvailable(script)) return
            recognizerFor(script)
        } else null
        ocrInFlight = true
        lastOcrAtElapsedMillis = now
        val displayId = Display.DEFAULT_DISPLAY
        takeScreenshot(displayId, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                var hardwareBitmap: Bitmap? = null
                var bitmap: Bitmap? = null
                try {
                    val hardwareBuffer: HardwareBuffer = screenshot.hardwareBuffer
                    try {
                        val colorSpace = screenshot.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
                        hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                        bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        hardwareBuffer.close()
                    }
                    hardwareBitmap?.recycle()
                    hardwareBitmap = null
                    val fullBitmap = bitmap
                    if (fullBitmap == null) {
                        finishOcr(eventPackage, eventType, language, null, "bitmap_unavailable")
                        return
                    }
                    val capture = cropOcrToActiveWindow(fullBitmap, eventPackage)
                    if (capture == null) {
                        fullBitmap.recycle()
                        bitmap = null
                        finishOcr(eventPackage, eventType, language, null, "source_window_unavailable")
                        return
                    }
                    fullBitmap.recycle()
                    val imageBitmap = capture.bitmap
                    bitmap = imageBitmap
                    if (customModelCode != null) {
                        ocrExecutor.execute {
                            try {
                                val lines = customTesseractEngine().recognize(customModelCode, imageBitmap)
                                    .map { line ->
                                        TextSnapshotBuilder.Candidate(
                                            line.text,
                                            line.bounds.left + capture.offsetX,
                                            line.bounds.top + capture.offsetY,
                                            line.bounds.right + capture.offsetX,
                                            line.bounds.bottom + capture.offsetY,
                                            visible = true,
                                            editable = false,
                                            password = false,
                                            confidence = line.confidence,
                                            semanticGroupId = "tesseract-line:${line.bounds.top}:${line.bounds.left}",
                                        )
                                    }
                                finishOcr(eventPackage, eventType, language, lines, null, imageBitmap)
                            } catch (error: Exception) {
                                finishOcr(
                                    eventPackage,
                                    eventType,
                                    language,
                                    null,
                                    "custom_ocr_failed:${error.javaClass.simpleName}",
                                    imageBitmap,
                                )
                            }
                        }
                        return
                    }
                    val image = InputImage.fromBitmap(imageBitmap, 0)
                    checkNotNull(recognizer).process(image)
                        .addOnSuccessListener(ocrExecutor) { text ->
                            val lines = text.textBlocks.flatMapIndexed { blockIndex, block -> block.lines.map { line -> blockIndex to line } }
                                .mapNotNull { line ->
                                    val (blockIndex, recognizedLine) = line
                                    val value = recognizedLine.text.trim()
                                    val bounds = recognizedLine.boundingBox
                                    val symbols = recognizedLine.elements.flatMap { it.symbols }
                                    val symbolConfidences = symbols.map { it.confidence.toDouble() }.filter { it >= 0.0 }
                                    val lineConfidence = recognizedLine.confidence.toDouble().takeIf { it >= 0.0 }
                                    if (value.isEmpty() || bounds == null) null else TextSnapshotBuilder.Candidate(
                                        value, bounds.left, bounds.top, bounds.right, bounds.bottom,
                                        visible = true, editable = false, password = false,
                                        confidence = lineConfidence,
                                        minimumSymbolConfidence = symbolConfidences.minOrNull(),
                                        semanticGroupId = "ocr-block:$blockIndex",
                                    )
                                }
                                .map { it.copy(
                                    left = it.left + capture.offsetX,
                                    top = it.top + capture.offsetY,
                                    right = it.right + capture.offsetX,
                                    bottom = it.bottom + capture.offsetY,
                                ) }
                            finishOcr(eventPackage, eventType, language, lines, null, imageBitmap)
                        }
                        .addOnFailureListener(ocrExecutor) { error ->
                            finishOcr(eventPackage, eventType, language, null, "recognition_failed:${error.javaClass.simpleName}", imageBitmap)
                        }
                } catch (error: Exception) {
                    hardwareBitmap?.recycle()
                    bitmap?.recycle()
                    finishOcr(eventPackage, eventType, language, null, "capture_failed:${error.javaClass.simpleName}")
                }
            }

            override fun onFailure(errorCode: Int) {
                finishOcr(eventPackage, eventType, language, null, "screenshot_failed:$errorCode")
            }
        })
    }

    private data class OcrCaptureBitmap(val bitmap: Bitmap, val offsetX: Int, val offsetY: Int)

    /** Restrict OCR to the active source app's pane, masking Migaku, bridge and other windows. */
    private fun cropOcrToActiveWindow(source: Bitmap, activePackage: String): OcrCaptureBitmap? {
        val region = CaptureWindowResolver.resolve(activePackage, captureWindowInfos()) ?: return null
        if (!CaptureWindowResolver.hasVisibleArea(region)) return null
        val left = region.bounds.left.coerceIn(0, source.width)
        val top = region.bounds.top.coerceIn(0, source.height)
        val right = region.bounds.right.coerceIn(0, source.width)
        val bottom = region.bounds.bottom.coerceIn(0, source.height)
        if (right <= left || bottom <= top) return null
        val cropGeometry = "$activePackage screenshot=${source.width}x${source.height} window=${region.bounds} crop=[$left,$top][$right,$bottom] masks=${region.masks.size}"
        if (cropGeometry != lastOcrCropGeometry) {
            lastOcrCropGeometry = cropGeometry
            Log.i(TAG, "OCR crop geometry $cropGeometry")
        }
        val masked = source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(masked)
        val paint = Paint().apply { color = android.graphics.Color.BLACK }
        region.masks.forEach { mask ->
            val maskLeft = mask.left.coerceIn(left, right)
            val maskTop = mask.top.coerceIn(top, bottom)
            val maskRight = mask.right.coerceIn(left, right)
            val maskBottom = mask.bottom.coerceIn(top, bottom)
            if (maskRight > maskLeft && maskBottom > maskTop) {
                canvas.drawRect(maskLeft.toFloat(), maskTop.toFloat(), maskRight.toFloat(), maskBottom.toFloat(), paint)
            }
        }
        val cropped = Bitmap.createBitmap(masked, left, top, right - left, bottom - top)
        masked.recycle()
        return OcrCaptureBitmap(cropped, left, top)
    }

    private fun sourceWindowIsVisible(packageName: String): Boolean =
        CaptureWindowResolver.resolve(packageName, captureWindowInfos())?.let(CaptureWindowResolver::hasVisibleArea) == true

    private fun captureWindowInfos(): List<CaptureWindowInfo> = windows.map { window ->
            var packageName: String? = null
            val root = try { window.root } catch (_: RuntimeException) { null }
            try {
                packageName = root?.packageName?.toString()
            } finally {
                @Suppress("DEPRECATION")
                root?.recycle()
            }
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            CaptureWindowInfo(
                packageName = packageName,
                bounds = CaptureRect(bounds.left, bounds.top, bounds.right, bounds.bottom),
                applicationWindow = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                layer = window.layer,
            )
    }

    private fun finishOcr(
        eventPackage: String,
        eventType: Int,
        language: LearningLanguage,
        lines: List<TextSnapshotBuilder.Candidate>?,
        failure: String?,
        bitmap: Bitmap? = null,
    ) {
        bitmap?.recycle()
        handler.post {
            ocrInFlight = false
            if (serviceDestroyed) {
                releaseOcrResources()
                return@post
            }
            if (isCaptureSuspended()) {
                ocrPollingPackage = null
                handler.removeCallbacks(ocrPollRunnable)
                return@post
            }
            if (failure != null) {
                Log.i(TAG, "OCR fallback $failure")
                if (failure.startsWith("screenshot_failed:")) {
                    ocrPollingPackage = null
                    handler.removeCallbacks(ocrPollRunnable)
                }
                if (lastOcrSnapshotPackage == eventPackage) {
                    visiblePackages.observe(eventPackage, false)?.let {
                        publishSnapshot(it, eventType, emptyList())
                    }
                    publishSnapshot(eventPackage, eventType, latestNativeBlocks, stabilityCheck = true, forcePublish = true)
                }
                return@post
            }
            if (language != selectedLanguage()) return@post
            val currentRoot = sourceRootFor(eventPackage)
            val currentPackage = currentRoot?.packageName?.toString()
            if (currentRoot != null && currentPackage == eventPackage) {
                val currentCandidates = mutableListOf<TextSnapshotBuilder.Candidate>()
                val currentSensitive = booleanArrayOf(false)
                collectVisibleText(currentRoot, currentCandidates, currentSensitive)
                latestNativePackage = eventPackage
                latestNativeBlocks = TextSnapshotBuilder.build(currentCandidates)
                latestSensitiveInputVisible = currentSensitive[0]
            } else if (currentRoot != null) {
                @Suppress("DEPRECATION")
                currentRoot.recycle()
            }
            if (currentPackage != eventPackage || isExcluded(currentPackage.orEmpty())) return@post
            val recognizedBlocks = TextSnapshotBuilder.build(lines.orEmpty())
            val ocrText = groupedText(recognizedBlocks)
            ocrBackoff.observe(ocrText)
            val ocrBlocks = recognizedBlocks.filter { OcrAutoDeliveryPolicy.accepts(it, language) }
            if (latestNativePackage != eventPackage) {
                latestNativePackage = eventPackage
                latestNativeBlocks = emptyList()
                latestSensitiveInputVisible = false
            }
            if (latestSensitiveInputVisible) {
                ocrPollingPackage = null
                handler.removeCallbacks(ocrPollRunnable)
                if (lastOcrSnapshotPackage == eventPackage) {
                    lastOcrSnapshotPackage = null
                    latestOcrBlocks = emptyList()
                    publishSnapshot(eventPackage, eventType, latestNativeBlocks, stabilityCheck = true, forcePublish = true)
                }
                return@post
            }
            if (CaptureSourceFusion.hasConfidentTargetText(latestNativeBlocks, language)) {
                ocrPollingPackage = null
                handler.removeCallbacks(ocrPollRunnable)
                lastOcrSnapshotPackage = null
                latestOcrBlocks = emptyList()
                return@post
            }
            latestOcrBlocks = ocrBlocks
            lastOcrSnapshotPackage = eventPackage.takeIf { ocrBlocks.isNotEmpty() }
            val blocks = CaptureSourceFusion.merge(latestNativeBlocks, ocrBlocks)
            visiblePackages.observe(eventPackage, blocks.isNotEmpty())?.let {
                publishSnapshot(it, eventType, emptyList())
            }
            val source = when {
                ocrBlocks.isNotEmpty() && latestNativeBlocks.isNotEmpty() -> "accessibility+ocr"
                ocrBlocks.isNotEmpty() -> "ocr"
                else -> "accessibility"
            }
            publishSnapshot(eventPackage, eventType, blocks, stabilityCheck = true, forcePublish = true, source = source)
        }
    }

    /**
     * In split-screen, Migaku may own input focus while another app remains visible.
     * Prefer the focused non-excluded app; when focus is on Migaku/bridge, use only
     * the event's still-visible application window, never a hidden stale activity.
     */
    private fun sourceRootFor(preferredPackage: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePackage = active?.packageName?.toString()
        if (active != null && !isExcluded(activePackage.orEmpty()) &&
            activePackage != null && sourceWindowIsVisible(activePackage)) return active
        if (active != null) {
            @Suppress("DEPRECATION")
            active.recycle()
        }
        if (isExcluded(preferredPackage)) return null
        if (!sourceWindowIsVisible(preferredPackage)) return null
        return windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { window ->
                val root = try { window.root } catch (_: RuntimeException) { null } ?: return@mapNotNull null
                if (root.packageName?.toString() == preferredPackage) root else {
                    @Suppress("DEPRECATION")
                    root.recycle()
                    null
                }
            }
            .firstOrNull()
    }

    private fun visibleCapturePackage(preferredPackage: String): String? {
        val active = rootInActiveWindow
        val activePackage = try { active?.packageName?.toString() } finally {
            @Suppress("DEPRECATION")
            active?.recycle()
        }
        if (activePackage != null && !isExcluded(activePackage) && sourceWindowIsVisible(activePackage)) return activePackage
        if (isExcluded(preferredPackage)) return null
        if (!sourceWindowIsVisible(preferredPackage)) return null
        return windows.asSequence().firstNotNullOfOrNull { window ->
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@firstNotNullOfOrNull null
            val root = try { window.root } catch (_: RuntimeException) { null } ?: return@firstNotNullOfOrNull null
            val packageName = try { root.packageName?.toString() } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }
            packageName?.takeIf { it == preferredPackage && !isExcluded(it) }
        }
    }

    private fun recognizerFor(script: OcrScript): TextRecognizer {
        if (ocrRecognizerScript != script) {
            ocrRecognizer?.close()
            ocrRecognizer = script.recognizer()
            ocrRecognizerScript = script
        }
        return checkNotNull(ocrRecognizer)
    }

    /** Tesseract is not thread-safe per instance; all access runs on the single OCR executor. */
    private fun customTesseractEngine(): CustomTesseractOcrEngine =
        customOcrEngine ?: CustomTesseractOcrEngine(customOcrModels).also { customOcrEngine = it }

    private fun releaseOcrResources() {
        ocrRecognizer?.close()
        ocrRecognizer = null
        ocrRecognizerScript = null
        customOcrEngine?.close()
        customOcrEngine = null
        ocrExecutor.shutdown()
    }

    private fun nextOcrPollDelay(): Long {
        val speed = ocrScanSpeedPercent()
        // 0 favors battery (2x adaptive backoff); 100 favors responsiveness
        // (0.5x). This changes polling cadence only, not OCR engine latency.
        return OcrScanCadence.delayMillis(ocrBackoff.currentDelayMillis(), speed, MIN_OCR_POLL_DELAY_MS)
    }

    private fun ocrScanSpeedPercent(): Int = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        .getInt(OCR_SCAN_SPEED_KEY, DEFAULT_OCR_SCAN_SPEED)


    companion object {
        private const val TAG = "MigakuCaptureProbe"
        private const val PREFERENCES = "capture_probe"
        private const val KEY_EXCLUDED_PACKAGES = "excluded_packages"
        private const val GROUPING_AGGRESSIVENESS_KEY = "grouping_aggressiveness"
        private const val OCR_SCAN_SPEED_KEY = "ocr_scan_speed"
        private const val DEFAULT_OCR_SCAN_SPEED = 50
        const val KEY_TARGET_LANGUAGE = "target_language"
        const val KEY_CAPTURE_ENABLED = "capture_enabled"
        const val KEY_DUPLICATE_TTL_MILLIS = "duplicate_ttl_millis"
        private const val COALESCE_DELAY_MS = 250L
        private const val DEFAULT_MIN_OCR_REQUEST_INTERVAL_MS = 700L
        private const val MIN_OCR_POLL_DELAY_MS = 500L
        private const val SCREEN_OFF_RECHECK_MS = 5_000L
        private const val STABILITY_WINDOW_MS = StableTextCaptureGate.DEFAULT_STABILITY_WINDOW_MILLIS

        @Volatile
        private var activeService: AccessibilityCaptureService? = null

        fun requestScreenshot(callback: (String) -> Unit = {}) {
            val service = activeService
            if (service == null) callback("service_not_connected")
            else service.requestOneAccessibilityScreenshot(callback)
        }

        /** Call after importing, selecting, or removing a custom OCR model in the app UI. */
        fun notifyCustomOcrModelSelectionChanged() {
            val service = activeService ?: return
            service.handler.post {
                if (service.serviceDestroyed) return@post
                // Queue release on the serialized OCR worker so it cannot race native inference.
                if (service.customOcrEngine != null) {
                    service.ocrExecutor.execute {
                        service.customOcrEngine?.close()
                        service.customOcrEngine = null
                    }
                }
                service.refreshActiveWindow()
            }
        }

        fun updateLearningLanguage(code: String) {
            val language = LearningLanguage.fromCode(code)
            activeService?.handler?.post {
                activeService?.refreshActiveWindow()
                Log.i(TAG, "selected language refreshed: ${language.code}")
            }
        }

        fun updateDuplicateTtl(ttlMillis: Long?) {
            require(ttlMillis == null || ttlMillis >= 0)
            activeService?.handler?.post {
                activeService?.captureGates?.values?.forEach { it.setDuplicateTtl(ttlMillis) }
            }
        }

        fun updateCaptureEnabled(enabled: Boolean) {
            activeService?.handler?.post { activeService?.onCaptureEnabledChanged(enabled) }
        }
    }
}
