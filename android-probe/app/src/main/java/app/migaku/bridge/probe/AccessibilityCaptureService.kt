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
import app.migaku.bridge.core.LanguageEvidencePolicy
import app.migaku.bridge.core.CaptureDeliveryGrouper
import app.migaku.bridge.core.StableTextCaptureGate
import app.migaku.bridge.core.TargetLanguageFilter
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private var languageIdentifier: LanguageIdentifier? = null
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
    private var latestSensitiveInputUnmaskable = false
    private var latestSensitiveInputMasks: List<CaptureRect> = emptyList()
    private var latestUnlabeledVisualRegions = 0
    private var latestOcrBlocks: List<TextBlock> = emptyList()
    private val ocrTextReconciler = OcrTextReconciler()
    private var latestOcrLanguageEvidence: String? = null
    private val ocrDiagnosticAt = mutableMapOf<String, Long>()
    private var ocrPollingPackage: String? = null
    private val ocrBackoff = OcrPollingBackoff()
    private var lastAccessibilitySummaryAt = 0L
    private var scrollEventsSinceLog = 0
    private var contentEventsSinceLog = 0
    private var textEventsSinceLog = 0
    private var pendingTuningPackage: String? = null
    private var tuningForcedOcrPackage: String? = null
    private val visualChangeDetector = VisualChangeDetector()
    private var ocrScreenshotRequestCount = 0
    private var lastOcrScreenshotRequestAt = Long.MIN_VALUE
    @Volatile private var activeOcrRequestFinished: AtomicBoolean? = null
    @Volatile private var activeOcrRequestTimeout: Runnable? = null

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
            if (activePackage == null) {
                // Window focus/tree updates can briefly disappear during fast scrolling,
                // split-screen resize, or an activity transition. Keep the bounded poll
                // alive and retry discovery instead of silently disabling OCR.
                logOcrDiagnostic("poll-source-wait", "OCR poll waiting reason=source_window_temporarily_unavailable")
                handler.postDelayed(this, maxOf(nextOcrPollDelay(), SCREEN_OFF_RECHECK_MS))
                return
            }
            if (activePackage != packageName) {
                logOcrDiagnostic("poll-source-change", "OCR poll switching because the visible source changed")
                ocrPollingPackage = null
                if (!isExcluded(activePackage)) {
                    captureCurrentWindow(activePackage, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                }
                return
            }
            captureCurrentWindow(packageName, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            if (ocrPollingPackage == packageName) handler.postDelayed(this, nextOcrPollDelay())
        }
    }

    private val tuningRefreshRunnable = Runnable {
        val packageName = pendingTuningPackage ?: return@Runnable
        if (serviceDestroyed) return@Runnable
        if (isCaptureSuspended()) {
            OcrTuningPreview.updateStatus(packageName, "Capture is paused or the screen is locked")
            return@Runnable
        }
        if (isExcluded(packageName)) {
            OcrTuningPreview.updateStatus(packageName, "This app is excluded from capture")
            return@Runnable
        }
        val root = sourceRootFor(packageName)
        if (root == null) {
            OcrTuningPreview.publish(
                OcrPreviewSnapshot(
                    packageName,
                    System.currentTimeMillis(),
                    "Accessibility",
                    "Keep the source visible beside LinguaBridge",
                    emptyList(),
                ),
            )
            return@Runnable
        }
        @Suppress("DEPRECATION")
        root.recycle()
        if (ocrInFlight) {
            scheduleTuningRefreshRetry()
            return@Runnable
        }
        visualChangeDetector.reset()
        OcrTuningPreview.updateStatus(packageName, "Refreshing live OCR…")
        captureCurrentWindow(packageName, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, forcePublish = true)
    }

    private fun scheduleTuningRefreshRetry() {
        handler.postDelayed(tuningRefreshRunnable, PROFILE_REFRESH_RETRY_MS)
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
        ocrTextReconciler.reset()
        BridgeDashboardState.captureServiceConnected(true)
        Log.i(TAG, "accessibility probe connected; content is not logged")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // A new activity can reuse the same app window bounds while replacing all
        // rendered text. Treat window transitions as discovery boundaries instead
        // of letting a low-resolution frame comparison veto the first OCR pass.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            visualChangeDetector.reset()
            ocrBackoff.reset()
            ocrTextReconciler.reset()
        }
        if (isCaptureSuspended()) {
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            latestOcrLanguageEvidence = null
            handler.removeCallbacks(ocrPollRunnable)
            handler.removeCallbacks(captureRunnable)
            clearLastVisiblePackage(event.eventType)
            return
        }
        val packageName = event.packageName?.toString() ?: return
        if (isExcluded(packageName)) {
            val existingSource = ocrPollingPackage
            val powerInteractive = getSystemService(PowerManager::class.java)?.isInteractive == true
            val keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
            if (existingSource != null && CapturePrivacyPolicy.shouldKeepVisibleSourcePoll(
                    captureEnabled = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                        .getBoolean(KEY_CAPTURE_ENABLED, true),
                    screenInteractive = powerInteractive,
                    keyguardLocked = keyguardLocked,
                    sourceWindowVisible = sourceWindowIsVisible(existingSource),
                )
            ) {
                // In split-screen, the user can interact with Migaku while the source
                // remains visible. Preserve only that already-selected source poll;
                // the poller still captures the source window and masks overlays.
                logOcrDiagnostic(
                    "excluded-focus-$existingSource",
                    "OCR source poll retained reason=excluded_app_focus source_visible=true",
                )
                return
            }
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            latestOcrLanguageEvidence = null
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(event.eventType)
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> scrollEventsSinceLog++
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> contentEventsSinceLog++
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> textEventsSinceLog++
        }
        if ((event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
            ocrPollingPackage == packageName
        ) {
            // Some Android scroll containers report a subtree content change rather
            // than TYPE_VIEW_SCROLLED. Both indicate source activity; wake the
            // unchanged-frame backoff without clearing screenshot-failure backoff.
            val targetDelay = ocrBackoff.observeActivity()
            if (!ocrInFlight) scheduleNextOcrPoll(packageName, targetDelay)
        }
        logAccessibilityEventSummary()
        rearmLostOcrPollOnSourceEvent(packageName)
        pendingPackage = packageName
        pendingEventType = event.eventType
        handler.removeCallbacks(captureRunnable)
        handler.postDelayed(captureRunnable, COALESCE_DELAY_MS)
    }

    private fun logAccessibilityEventSummary() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAccessibilitySummaryAt < ACCESSIBILITY_SUMMARY_INTERVAL_MS) return
        lastAccessibilitySummaryAt = now
        val scroll = scrollEventsSinceLog
        val content = contentEventsSinceLog
        val text = textEventsSinceLog
        scrollEventsSinceLog = 0
        contentEventsSinceLog = 0
        textEventsSinceLog = 0
        if (scroll + content + text == 0) return
        logOcrDiagnostic(
            "accessibility-events",
            "Capture activity events scroll=$scroll content=$content text=$text",
        )
    }

    /**
     * Android normally preserves Handler callbacks, but an accessibility service
     * interruption or future lifecycle path can cancel the poll independently of
     * the current source marker. On API 29+, use the Handler's authoritative queue
     * state to repair that mismatch on the next event from the same source.
     */
    private fun rearmLostOcrPollOnSourceEvent(packageName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pollScheduled = handler.hasCallbacks(ocrPollRunnable)
        if (!OcrPollRecoveryPolicy.shouldRearm(
                activeSourceMatches = ocrPollingPackage == packageName,
                serviceDestroyed = serviceDestroyed,
                requestInFlight = ocrInFlight,
                pollCallbackScheduled = pollScheduled,
            )
        ) return

        logOcrDiagnostic(
            "poll-rearm-$packageName",
            "OCR polling recovered reason=source_event_without_scheduled_poll",
        )
        scheduleNextOcrPoll(packageName, nextOcrPollDelay())
    }

    override fun onInterrupt() {
        Log.i(TAG, "accessibility capture interrupted ocrPollActive=${ocrPollingPackage != null}")
        handler.removeCallbacks(captureRunnable)
        handler.removeCallbacks(stabilityCheckRunnable)
        handler.removeCallbacks(ocrPollRunnable)
        handler.removeCallbacks(tuningRefreshRunnable)
        // The runnable is gone, so retaining its package would make the next
        // accessibility event believe polling was already initialized and skip
        // scheduling a replacement timer.
        ocrPollingPackage = null
    }

    override fun onDestroy() {
        handler.removeCallbacks(captureRunnable)
        handler.removeCallbacks(stabilityCheckRunnable)
        handler.removeCallbacks(ocrPollRunnable)
        handler.removeCallbacks(tuningRefreshRunnable)
        activeOcrRequestTimeout?.let(handler::removeCallbacks)
        activeOcrRequestFinished?.set(true)
        activeOcrRequestTimeout = null
        activeOcrRequestFinished = null
        CaptureEventBus.unsubscribe(captureListener)
        duplicateHistoryStore?.close()
        duplicateHistoryStore = null
        // Android can tear down a replaced service instance after its successor
        // has already connected. Only the currently registered instance may
        // publish the disconnected transition to the dashboard.
        if (activeService === this) {
            activeService = null
            BridgeDashboardState.captureServiceConnected(false)
            Log.i(TAG, "accessibility probe disconnected")
        }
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
            latestOcrLanguageEvidence = null
            handler.removeCallbacks(ocrPollRunnable)
            clearLastVisiblePackage(eventType)
            return
        }
        val root = sourceRootFor(eventPackage)
        if (root == null) {
            val sourceStillVisible = !isExcluded(eventPackage) && sourceWindowIsVisible(eventPackage)
            if (ocrPollingPackage == eventPackage && sourceStillVisible) {
                // Preserve useful OCR state across a transiently unavailable
                // accessibility root. The already-scheduled poll retries discovery.
                logOcrDiagnostic("source-root-wait", "OCR capture waiting reason=source_root_temporarily_unavailable")
                return
            }
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            latestOcrLanguageEvidence = null
            handler.removeCallbacks(ocrPollRunnable)
            if (!sourceStillVisible) {
                latestNativePackage = eventPackage
                latestNativeBlocks = emptyList()
                OcrTuningPreview.publish(
                    OcrPreviewSnapshot(
                        eventPackage,
                        System.currentTimeMillis(),
                        "Accessibility",
                        "Source app is not visible",
                        emptyList(),
                    ),
                )
            }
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
        val sensitiveInputUnmaskable = booleanArrayOf(false)
        val sensitiveInputMasks = mutableListOf<CaptureRect>()
        val unlabeledVisualRegions = linkedSetOf<String>()
        val visualNodeStats = IntArray(4)
        val rootScreenBounds = Rect()
        root.getBoundsInScreen(rootScreenBounds)
        collectVisibleText(
            root,
            candidates,
            sensitiveInputVisible,
            sensitiveInputUnmaskable,
            sensitiveInputMasks,
            unlabeledVisualRegions,
            visualNodeStats,
            CaptureWindowResolver.resolve(rootPackage, captureWindowInfos()),
        )
        val rawBlocks = TextSnapshotBuilder.build(candidates)
        latestNativePackage = rootPackage
        latestSensitiveInputVisible = sensitiveInputVisible[0]
        latestSensitiveInputUnmaskable = sensitiveInputUnmaskable[0]
        latestSensitiveInputMasks = sensitiveInputMasks.distinct()
        val profile = AppOcrProfileStore.effective(this, rootPackage)
        if (latestSensitiveInputUnmaskable) {
            OcrTuningPreview.publish(
                OcrPreviewSnapshot(rootPackage, System.currentTimeMillis(), "OCR", "Preview hidden for sensitive input", emptyList()),
            )
        } else {
            OcrTuningPreview.publish(previewSnapshot(rootPackage, rawBlocks, "Accessibility", "Live source updated", profile, selectedLanguage()))
        }
        val sizePassed = rawBlocks.filter {
            OcrAutoDeliveryPolicy.passesMinimumTextHeight(it, profile.minimumTextHeightDp, resources.displayMetrics.density)
        }
        val blocks = prepareAppOcrBlocks(sizePassed, profile)
        latestNativeBlocks = blocks
        latestUnlabeledVisualRegions = unlabeledVisualRegions.size
        if (visualNodeStats[0] > 0) {
            logOcrDiagnostic(
                "coverage-$rootPackage",
                "Accessibility visual coverage package=$rootPackage window=${rootScreenBounds.width()}x${rootScreenBounds.height()} visualNodes=${visualNodeStats[0]} visibleVisualNodes=${visualNodeStats[1]} largeUnlabeled=${visualNodeStats[2]} labelledVisualNodes=${visualNodeStats[3]}",
            )
        }
        val targetTextAccessible = CaptureSourceFusion.hasConfidentTargetText(blocks, selectedLanguage())
        if (sensitiveInputVisible[0]) {
            logOcrDiagnostic(
                "sensitive-mask-$rootPackage",
                "Sensitive editable content excluded; OCR masks=${latestSensitiveInputMasks.size} " +
                    "unmaskable=${latestSensitiveInputUnmaskable}",
            )
        }
        val visibleBlocks = if (lastOcrSnapshotPackage == rootPackage) {
            CaptureSourceFusion.merge(blocks, latestOcrBlocks) // Keep OCR text stable between polling frames.
        } else blocks
        visiblePackages.observe(rootPackage, visibleBlocks.isNotEmpty()).let { previous ->
            previous?.let { publishSnapshot(it, eventType, emptyList()) }
        }
        publishSnapshot(
            rootPackage,
            eventType,
            visibleBlocks,
            stabilityCheck,
            forcePublish,
            languageEvidenceLanguage = latestOcrLanguageEvidence.takeIf { lastOcrSnapshotPackage == rootPackage },
        )
        val tuningRequested = pendingTuningPackage == rootPackage
        val normalOcrPolicyAllows = CapturePrivacyPolicy.shouldUseOcr(
            confidentTargetTextPresent = targetTextAccessible,
            unlabeledVisualRegionCount = latestUnlabeledVisualRegions,
            unmaskableSensitiveContentVisible = latestSensitiveInputUnmaskable,
        )
        // App tuning needs to expose visually rendered text even when the same screen
        // contains one accessible target-language label (for example a Rednote author).
        // Keep this demand scoped to the tuning page and the selected source package.
        val shouldUseOcr = CapturePrivacyPolicy.shouldUseOcr(
            confidentTargetTextPresent = targetTextAccessible,
            unlabeledVisualRegionCount = latestUnlabeledVisualRegions,
            unmaskableSensitiveContentVisible = latestSensitiveInputUnmaskable,
            tuningPreviewRequested = tuningRequested,
        )
        if (!shouldUseOcr) {
            logOcrDiagnostic("poll-stop-$rootPackage", "OCR polling stopped reason=accessible_target_text_available")
            ocrPollingPackage = null
            handler.removeCallbacks(ocrPollRunnable)
            lastOcrSnapshotPackage = null
            if (tuningForcedOcrPackage == rootPackage) tuningForcedOcrPackage = null
        } else {
            if (tuningRequested && !normalOcrPolicyAllows) tuningForcedOcrPackage = rootPackage
            if (ocrPollingPackage != rootPackage) {
                ocrPollingPackage = rootPackage
                ocrBackoff.reset()
                ocrScreenshotRequestCount = 0
                lastOcrScreenshotRequestAt = Long.MIN_VALUE
                handler.removeCallbacks(ocrPollRunnable)
                handler.postDelayed(ocrPollRunnable, nextOcrPollDelay())
            }
            if (latestUnlabeledVisualRegions > 0 && targetTextAccessible) {
                logOcrDiagnostic(
                    "supplement-$rootPackage",
                    "OCR scheduled package=$rootPackage mode=supplemental visualRegions=$latestUnlabeledVisualRegions",
                )
            }
            requestOcrSnapshot(rootPackage, eventType)
        }
    }

    private fun clearLastVisiblePackage(eventType: Int) {
        visiblePackages.clear()?.let { publishSnapshot(it, eventType, emptyList()) }
    }

    private fun groupedText(blocks: List<TextBlock>): String {
        return groupedText(blocks, null)
    }

    private fun groupedText(blocks: List<TextBlock>, packageName: String?): String {
        val aggressiveness = packageName?.let { AppOcrProfileStore.effective(this, it).groupingPercent }
            ?: getSharedPreferences(PREFERENCES, MODE_PRIVATE).getInt(GROUPING_AGGRESSIVENESS_KEY, 50)
        return TextSnapshotBuilder.groupedText(blocks, aggressiveness.coerceIn(0, 100) / 100f)
    }

    /** Apply app-learned metadata filters and optional sub-line grouping before classification. */
    private fun prepareAppOcrBlocks(blocks: List<TextBlock>, profile: AppOcrProfile): List<TextBlock> {
        val splitFurther = profile.groupingPercent >= TextSnapshotBuilder.FORCE_LINE_SPLIT_PERCENT ||
            profile.suppressedTextRules.isNotEmpty()
        return blocks.flatMap { block ->
            val parts = if (splitFurther) OcrTextSegmentationPolicy.split(block.text) else listOf(block.text)
            parts.ifEmpty { listOf(block.text) }.mapNotNull { part ->
                val filtered = OcrTextSegmentationPolicy.removeSuppressed(part, profile.suppressedTextRules)
                    .takeIf(String::isNotBlank) ?: return@mapNotNull null
                block.copy(text = filtered)
            }
        }
    }

    private fun previewSnapshot(
        packageName: String,
        blocks: List<TextBlock>,
        source: String,
        status: String,
        profile: AppOcrProfile,
        language: LearningLanguage,
        contextAcceptedGroups: Set<String> = emptySet(),
        density: Float = resources.displayMetrics.density,
    ): OcrPreviewSnapshot {
        val lines = blocks.take(MAX_TUNING_PREVIEW_LINES).map { block ->
            val heightDp = if (density > 0f) ((block.bottom - block.top).coerceAtLeast(0) / density).toInt() else 0
            val sizePass = OcrAutoDeliveryPolicy.passesMinimumTextHeight(block, profile.minimumTextHeightDp, density)
            val confidencePass = OcrAutoDeliveryPolicy.passesQuality(block, profile.confidencePercent)
            val languagePass = OcrAutoDeliveryPolicy.matchesLanguage(
                block,
                language,
                contextAccepted = block.semanticGroupId in contextAcceptedGroups,
                languageFilterPercent = profile.languageFilterPercent,
            )
            val reason = when {
                !sizePass -> "Below ${profile.minimumTextHeightDp} dp text size"
                !confidencePass -> "Below ${profile.confidencePercent}% confidence"
                !languagePass -> "Filtered by language"
                else -> "Included"
            }
            OcrPreviewLine(
                text = block.text,
                groupId = block.semanticGroupId,
                textHeightDp = heightDp,
                confidence = block.confidence,
                accepted = sizePass && confidencePass && languagePass,
                reason = reason,
                languageAccepted = languagePass,
                languageEvidence = OcrAutoDeliveryPolicy.languageEvidence(block, language),
                languageContextAccepted = block.semanticGroupId in contextAcceptedGroups,
                left = block.left,
                top = block.top,
                right = block.right,
                bottom = block.bottom,
            )
        }
        val shownStatus = if (blocks.size > lines.size) "$status · showing ${lines.size} of ${blocks.size}" else status
        return OcrPreviewSnapshot(packageName, System.currentTimeMillis(), source, shownStatus, lines)
    }

    private fun publishSnapshot(
        packageName: String,
        eventType: Int,
        blocks: List<TextBlock>,
        stabilityCheck: Boolean = false,
        forcePublish: Boolean = false,
        source: String = "accessibility",
        languageEvidenceLanguage: String? = null,
    ) {
        val rawText = groupedText(blocks, packageName)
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
            languageEvidenceLanguage = languageEvidenceLanguage,
            isSnapshot = true,
            visibilityId = "android-active-window:$packageName",
            blocks = blocks,
        )
        CaptureEventBus.publish(event)
        // Only non-content metadata goes to Logcat by default.
        if (changed) {
            Log.i(TAG, "snapshot package=$packageName eventType=$eventType blocks=${blocks.size} chars=${rawText.length} unlabeledVisualRegions=$latestUnlabeledVisualRegions")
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
        val appOcrProfile = AppOcrProfileStore.effective(this, event.applicationId)
        val languageFilterPercent = appOcrProfile.languageFilterPercent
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
            languageEvidenceLanguage = event.languageEvidenceLanguage,
            languageFilterPercent = languageFilterPercent,
            isSnapshot = event.isSnapshot,
            visibilityId = event.visibilityId,
            textSegments = event.blocks.map { block ->
                app.migaku.bridge.core.CaptureTextSegment(block.text, block.semanticGroupId)
            },
        )
        val gateResult = runCatching { gate.processWithDiagnostics(coreEvent, now) }.getOrElse { error ->
            Log.w(TAG, "shared capture filter rejected event (${error.javaClass.simpleName})")
            return
        }
        val gateDiagnostics = gateResult.diagnostics
        if (gateDiagnostics.filterRejected > 0 || gateDiagnostics.belowConfidence > 0 ||
            gateDiagnostics.suppressedDuplicate > 0 || gateDiagnostics.alreadyInFlight > 0 ||
            gateDiagnostics.waitingForStability > 0 || gateDiagnostics.eligible > 0
        ) {
            logOcrDiagnostic(
                "gate-${event.source}-${language.code}",
                "capture gate source=${event.source} language=${language.code} filterRejected=${gateDiagnostics.filterRejected} " +
                    "belowConfidence=${gateDiagnostics.belowConfidence} duplicate=${gateDiagnostics.suppressedDuplicate} " +
                    "inFlight=${gateDiagnostics.alreadyInFlight} waiting=${gateDiagnostics.waitingForStability} " +
                        "eligible=${gateDiagnostics.eligible} contextResolved=${gateDiagnostics.contextuallyResolved} " +
                        "reasons=${gateDiagnostics.rejectionReasons}",
            )
        }
        val ready = gateResult.ready
        val deliveryUnits = CaptureDeliveryGrouper.group(
            ready,
            event.blocks.map { block ->
                app.migaku.bridge.core.CaptureTextSegment(block.text, block.semanticGroupId)
            },
            groupingPercent = appOcrProfile.groupingPercent,
        )
        deliveryUnits.forEachIndexed { index, unit ->
            // This is a Migaku Web reader feed handoff, not a parsing callback.
            val eventId = "capture-${event.eventId}-$index"
            val accepted = runCatching {
                LocalReaderHostService.appendCapturedText(language.code, eventId, unit.text)
            }.getOrElse { error ->
                Log.w(TAG, "reader feed rejected capture (${error.javaClass.simpleName})")
                false
            }
            if (accepted) {
                unit.acceptedCandidates.forEach { text ->
                    gate.markDelivered(text, SystemClock.elapsedRealtime())
                }
                BridgeDashboardState.captureDelivered(
                    event.applicationId,
                    language.code,
                    unit.acceptedCandidates.size,
                )
            } else {
                unit.acceptedCandidates.forEach { text ->
                    gate.markFailed(text, SystemClock.elapsedRealtime())
                }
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
            latestOcrLanguageEvidence = null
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
        sensitiveInputUnmaskable: BooleanArray,
        sensitiveInputMasks: MutableList<CaptureRect>,
        unlabeledVisualRegions: MutableSet<String>,
        visualNodeStats: IntArray,
        visibleRegion: CaptureWindowRegion? = null,
    ) {
        data class Visit(
            val node: AccessibilityNodeInfo,
            val groupId: String?,
            val path: String,
            val scrollClip: CaptureRect?,
        )
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        val stack = ArrayDeque<Visit>()
        val rootClip = CaptureRect(rootBounds.left, rootBounds.top, rootBounds.right, rootBounds.bottom)
        stack.add(Visit(root, null, "root:${root.className}", rootClip))
        while (stack.isNotEmpty()) {
            val visit = stack.removeLast()
            val node = visit.node
            try {
                val className = node.className?.toString().orEmpty()
                val isVisualContainer = VISUAL_CONTAINER_CLASS_MARKERS.any { marker -> marker in className }
                if (isVisualContainer) visualNodeStats[0]++
                if (!node.isVisibleToUser) continue
                if (isVisualContainer) visualNodeStats[1]++
                val nodeBounds = Rect()
                node.getBoundsInScreen(nodeBounds)
                val candidateBounds = CaptureRect(nodeBounds.left, nodeBounds.top, nodeBounds.right, nodeBounds.bottom)
                val fullyVisible = CaptureWindowResolver.isWithinClip(candidateBounds, visit.scrollClip) &&
                    CaptureWindowResolver.isFullyVisible(candidateBounds, visibleRegion)
                val childScrollClip = if (node.isScrollable) intersectCaptureRects(visit.scrollClip, candidateBounds) else visit.scrollClip
                val editable = node.isEditable
                val password = node.isPassword
                if (editable || password) {
                    if (fullyVisible) sensitiveInputVisible[0] = true
                    val sensitiveBounds = Rect()
                    node.getBoundsInScreen(sensitiveBounds)
                    if (fullyVisible && (sensitiveBounds.isEmpty || !sensitiveBounds.intersect(rootBounds))) {
                        sensitiveInputUnmaskable[0] = true
                    } else if (fullyVisible) {
                        val maskMarginPx = (SENSITIVE_MASK_MARGIN_DP * resources.displayMetrics.density)
                            .toInt()
                            .coerceAtLeast(1)
                        sensitiveBounds.inset(-maskMarginPx, -maskMarginPx)
                        sensitiveBounds.intersect(rootBounds)
                        sensitiveInputMasks += CaptureRect(
                            sensitiveBounds.left,
                            sensitiveBounds.top,
                            sensitiveBounds.right,
                            sensitiveBounds.bottom,
                        )
                    }
                    continue
                }
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                val candidateText = if (text.isNotBlank()) text else description
                val genericDescription = description.trim().lowercase(Locale.ROOT) in GENERIC_VISUAL_DESCRIPTIONS
                val hasMeaningfulAccessibleLabel = text.isNotBlank() || description.isNotBlank() && !genericDescription
                if (isVisualContainer) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (OcrCoveragePolicy.isLargeUnlabeledVisualRegion(
                            bounds.width(), bounds.height(), rootBounds.width(), rootBounds.height(),
                            isVisualContainer = true,
                            hasMeaningfulAccessibleLabel = hasMeaningfulAccessibleLabel,
                        )
                    ) {
                        unlabeledVisualRegions += "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
                        visualNodeStats[2]++
                    }
                    if (hasMeaningfulAccessibleLabel) visualNodeStats[3]++
                }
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
                        visible = fullyVisible,
                        editable = editable,
                        password = password,
                        semanticGroupId = groupId,
                    )
                }
                for (index in node.childCount - 1 downTo 0) {
                    node.getChild(index)?.let { child ->
                    stack.add(Visit(child, groupId, "${visit.path}/${node.className}[$index]", childScrollClip))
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

    private fun intersectCaptureRects(first: CaptureRect?, second: CaptureRect): CaptureRect? {
        if (first == null) return second.takeIf(CaptureRect::isValid)
        val intersection = CaptureRect(
            maxOf(first.left, second.left),
            maxOf(first.top, second.top),
            minOf(first.right, second.right),
            minOf(first.bottom, second.bottom),
        )
        return intersection.takeIf(CaptureRect::isValid)
    }

    private fun isExcluded(packageName: String): Boolean {
        val configured = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getString(KEY_EXCLUDED_PACKAGES, "")
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
        val mode = AppCaptureListMode.fromPreference(
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).getString(KEY_APP_LIST_MODE, null),
        )
        return CapturePackagePolicy.isExcluded(packageName, packageNameForBridge(), configured, mode)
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
        val ocrSpeed = ocrScanSpeedPercent(eventPackage)
        val minimumRequestInterval = CapturePrivacyPolicy.minimumOcrIntervalMillis(
            DEFAULT_MIN_OCR_REQUEST_INTERVAL_MS,
            ocrSpeed,
            isSupplementalOcr(eventPackage),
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
            if (!ocrModelManager.ensureAvailable(script)) {
                logOcrDiagnostic("model-${script.id}", "OCR waiting script=${script.id} phase=${ocrModelManager.state(script).phase}")
                return
            }
            recognizerFor(script)
        } else null
        ocrInFlight = true
        lastOcrAtElapsedMillis = now
        logOcrDiagnostic("request-$eventPackage", "OCR request package=$eventPackage script=${script.id} customModel=${customModelCode != null}")
        val sourceRegion = ocrCaptureRegionFor(eventPackage)
        if (sourceRegion == null || !CaptureWindowResolver.hasVisibleArea(sourceRegion)) {
            ocrInFlight = false
            logOcrDiagnostic("window-$eventPackage", "OCR skipped package=$eventPackage reason=source_window_unavailable")
            return
        }
        val requestInterval = if (lastOcrScreenshotRequestAt == Long.MIN_VALUE) null
            else now - lastOcrScreenshotRequestAt
        lastOcrScreenshotRequestAt = now
        ocrScreenshotRequestCount++
        if (ocrScreenshotRequestCount % 4 == 0) {
            // Log only aggregate cadence metadata, without application names or text.
            Log.i(TAG, "OCR screenshot cadence requests=$ocrScreenshotRequestCount intervalMs=$requestInterval")
        }
        val screenshotRequestOrdinal = ocrScreenshotRequestCount
        val screenshotRequestStartedAt = now
        val requestFinished = AtomicBoolean(false)
        val requestStage = AtomicReference("screenshot")
        lateinit var requestTimeout: Runnable
        requestTimeout = Runnable {
            if (!requestFinished.compareAndSet(false, true)) return@Runnable
            if (activeOcrRequestFinished === requestFinished) {
                activeOcrRequestFinished = null
                activeOcrRequestTimeout = null
            }
            ocrInFlight = false
            if (serviceDestroyed) return@Runnable
            visualChangeDetector.reset()
            ocrBackoff.observeFailure()
            val retryDelay = if (ocrPollingPackage == eventPackage) {
                scheduleNextOcrPoll(eventPackage, nextOcrPollDelay())
            } else 0L
            Log.w(TAG, "OCR request timed out package=$eventPackage stage=${requestStage.get()} " +
                "timeoutMs=$OCR_REQUEST_TIMEOUT_MS retryDelayMs=$retryDelay")
        }
        activeOcrRequestFinished = requestFinished
        activeOcrRequestTimeout = requestTimeout
        handler.postDelayed(requestTimeout, OCR_REQUEST_TIMEOUT_MS)
        fun finishRequest(
            lines: List<TextSnapshotBuilder.Candidate>?,
            failure: String?,
            bitmap: Bitmap? = null,
            requestedRegion: CaptureWindowRegion? = null,
            requestedWindowScreenshot: Boolean? = null,
        ) {
            finishOcr(
                eventPackage,
                eventType,
                language,
                lines,
                failure,
                bitmap,
                requestedRegion,
                requestedWindowScreenshot,
                requestFinished,
                requestTimeout,
                requestStage,
            )
        }
        val useWindowScreenshot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            sourceRegion.windowId != null
        val displayId = Display.DEFAULT_DISPLAY
        val screenshotCallback = object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                if (requestFinished.get()) {
                    screenshot.hardwareBuffer.close()
                    return
                }
                val callbackStartedAt = SystemClock.elapsedRealtime()
                requestStage.set("bitmap_copy")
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
                    val bitmapReadyAt = SystemClock.elapsedRealtime()
                    val fullBitmap = bitmap
                    if (fullBitmap == null) {
                        finishRequest(null, "bitmap_unavailable")
                        return
                    }
                    val capture = cropOcrToActiveWindow(
                        fullBitmap,
                        eventPackage,
                        sourceRegion,
                        useWindowScreenshot,
                    )
                    val cropReadyAt = SystemClock.elapsedRealtime()
                    if (capture == null) {
                        fullBitmap.recycle()
                        bitmap = null
                        finishRequest(null, "source_window_unavailable")
                        return
                    }
                    if (capture.bitmap !== fullBitmap) fullBitmap.recycle()
                    val imageBitmap = capture.bitmap
                    bitmap = imageBitmap
                    val (thumbnailWidth, thumbnailHeight) = VisualChangeDetector.thumbnailSize(
                        imageBitmap.width,
                        imageBitmap.height,
                        VISUAL_THUMBNAIL_LONGEST_EDGE,
                    )
                    val thumbnail = Bitmap.createScaledBitmap(imageBitmap, thumbnailWidth, thumbnailHeight, true)
                    val pixels = IntArray(thumbnailWidth * thumbnailHeight)
                    thumbnail.getPixels(pixels, 0, thumbnailWidth, 0, 0, thumbnailWidth, thumbnailHeight)
                    if (thumbnail !== imageBitmap) thumbnail.recycle()
                    val fingerprintReadyAt = SystemClock.elapsedRealtime()
                    logOcrFrameTimings(
                        screenshotRequestOrdinal,
                        screenshotRequestStartedAt,
                        callbackStartedAt,
                        bitmapReadyAt,
                        cropReadyAt,
                        fingerprintReadyAt,
                    )
                    if (!visualChangeDetector.shouldProcess(
                            capture.geometryKey,
                            thumbnailWidth,
                            thumbnailHeight,
                            pixels,
                        )
                    ) {
                        imageBitmap.recycle()
                        bitmap = null
                        if (!completeOcrRequest(requestFinished, requestTimeout)) return
                        ocrInFlight = false
                        ocrBackoff.observeUnchangedFrame()
                        val nextDelay = nextOcrPollDelay()
                        if (ocrPollingPackage == eventPackage) {
                            // Treat the cadence as request-to-request. Screenshot
                            // latency already consumes part or all of this interval.
                            scheduleNextOcrPoll(eventPackage, nextDelay)
                        }
                        logOcrDiagnostic(
                            "unchanged-$eventPackage",
                            "OCR skipped package=$eventPackage reason=unchanged_source_frame changedPermille=${(visualChangeDetector.lastChangedFraction * 1000).toInt()} nextDelayMs=$nextDelay",
                        )
                        return
                    }
                    logOcrDiagnostic("image-$eventPackage", "OCR image ready package=$eventPackage crop=${imageBitmap.width}x${imageBitmap.height}")
                    if (customModelCode != null) {
                        requestStage.set("recognition")
                        ocrExecutor.execute {
                            try {
                                val lines = customTesseractEngine().recognize(customModelCode, imageBitmap)
                                    .map { line ->
                                        val bounds = capture.transform.bitmapToScreen(
                                            line.bounds.left, line.bounds.top,
                                            line.bounds.right, line.bounds.bottom,
                                        )
                                    val confidenceEvidence = OcrQualityEvidenceBuilder
                                        .fromTesseractPercent(line.confidencePercent)
                                        TextSnapshotBuilder.Candidate(
                                            line.text,
                                            bounds.left, bounds.top, bounds.right, bounds.bottom,
                                            visible = true,
                                            editable = false,
                                            password = false,
                                            confidence = confidenceEvidence.value,
                                            semanticGroupId = "tesseract-line:${line.bounds.top}:${line.bounds.left}",
                                            qualityEvidence = OcrQualityEvidence(lineConfidence = confidenceEvidence),
                                        )
                                    }
                                logOcrDiagnostic("recognized-$eventPackage", "OCR engine completed package=$eventPackage lines=${lines.size} engine=custom")
                                finishRequest(lines, null, imageBitmap, sourceRegion, useWindowScreenshot)
                            } catch (error: Exception) {
                                finishRequest(null, "custom_ocr_failed:${error.javaClass.simpleName}", imageBitmap)
                            }
                        }
                        return
                    }
                    val image = InputImage.fromBitmap(imageBitmap, 0)
                    requestStage.set("recognition")
                    checkNotNull(recognizer).process(image)
                        .addOnSuccessListener(ocrExecutor) { text ->
                            val gmsVersionName = runCatching {
                                @Suppress("DEPRECATION")
                                packageManager.getPackageInfo("com.google.android.gms", 0).versionName
                            }.getOrNull()
                            val mlKitCapability = MlKitMetadataCapability.fromPlayServicesVersionName(gmsVersionName)
                            var lineConfidenceUnknown = 0
                            var elementConfidenceUnknown = 0
                            var symbolMetadataUnsupported = 0
                            var elementCount = 0
                            var symbolCount = 0
                            val lines = text.textBlocks.flatMapIndexed { blockIndex, block -> block.lines.map { line -> blockIndex to line } }
                                .mapNotNull { line ->
                                    val (blockIndex, recognizedLine) = line
                                    val value = recognizedLine.text.trim()
                                    val bounds = recognizedLine.boundingBox
                                    val elements = recognizedLine.elements
                                    val symbols = elements.flatMap { it.symbols }
                                    elementCount += elements.size
                                    symbolCount += symbols.size
                                    if (symbols.isEmpty()) symbolMetadataUnsupported++
                                    val qualityEvidence = OcrQualityEvidenceBuilder.fromMlKit(
                                        lineConfidence = recognizedLine.confidence.toDouble(),
                                        elementConfidences = elements.map { it.confidence.toDouble() },
                                        symbolConfidences = symbols.map { it.confidence.toDouble() },
                                        capability = mlKitCapability,
                                    )
                                    val lineConfidence = qualityEvidence.lineConfidence?.value
                                    if (qualityEvidence.lineConfidence?.availability != ConfidenceAvailability.AVAILABLE) {
                                        lineConfidenceUnknown++
                                    }
                                    if (qualityEvidence.elementMedianConfidence?.availability != ConfidenceAvailability.AVAILABLE) {
                                        elementConfidenceUnknown++
                                    }
                                    if (value.isEmpty() || bounds == null) null else TextSnapshotBuilder.Candidate(
                                        value, bounds.left, bounds.top, bounds.right, bounds.bottom,
                                        visible = true, editable = false, password = false,
                                        confidence = lineConfidence,
                                        minimumSymbolConfidence = qualityEvidence.symbolMinimumConfidence?.value,
                                        semanticGroupId = "ocr-block:$blockIndex",
                                        qualityEvidence = qualityEvidence,
                                    )
                                }
                                .map { line ->
                                    val bounds = capture.transform.bitmapToScreen(
                                        line.left, line.top, line.right, line.bottom,
                                    )
                                    line.copy(
                                        left = bounds.left,
                                        top = bounds.top,
                                        right = bounds.right,
                                        bottom = bounds.bottom,
                                    )
                                }
                            logOcrDiagnostic(
                                "recognized-$eventPackage",
                                "OCR engine completed package=$eventPackage lines=${lines.size} engine=mlkit " +
                                    "gmsMetadata=${mlKitCapability.lineAndElementConfidence.name.lowercase(Locale.ROOT)} " +
                                    "lineConfidenceUnknown=$lineConfidenceUnknown elementConfidenceUnknown=$elementConfidenceUnknown " +
                                    "symbolMetadataUnsupported=$symbolMetadataUnsupported elementCount=$elementCount symbolCount=$symbolCount",
                            )
                            finishRequest(lines, null, imageBitmap, sourceRegion, useWindowScreenshot)
                        }
                        .addOnFailureListener(ocrExecutor) { error ->
                            logOcrDiagnostic("engine-failed-$eventPackage", "OCR engine failed package=$eventPackage reason=${error.javaClass.simpleName}")
                            finishRequest(null, "recognition_failed:${error.javaClass.simpleName}", imageBitmap)
                        }
                } catch (error: Exception) {
                    hardwareBitmap?.recycle()
                    bitmap?.recycle()
                    finishRequest(null, "capture_failed:${error.javaClass.simpleName}")
                }
            }

            override fun onFailure(errorCode: Int) {
                finishRequest(null, "screenshot_failed:$errorCode")
            }
        }
        if (useWindowScreenshot) {
            logOcrDiagnostic(
                "capture-mode-$eventPackage",
                "OCR capture package=$eventPackage mode=window windowId=${sourceRegion.windowId} bounds=${sourceRegion.bounds}",
            )
            runCatching {
                takeScreenshotOfWindow(checkNotNull(sourceRegion.windowId), ocrExecutor, screenshotCallback)
            }.onFailure { error ->
                Log.w(TAG, "window screenshot request failed (${error.javaClass.simpleName})")
                finishRequest(null, "window_screenshot_request_failed:${error.javaClass.simpleName}")
            }
        } else {
            logOcrDiagnostic(
                "capture-mode-$eventPackage",
                "OCR capture package=$eventPackage mode=display_fallback bounds=${sourceRegion.bounds}",
            )
            runCatching {
                takeScreenshot(displayId, ocrExecutor, screenshotCallback)
            }.onFailure { error ->
                Log.w(TAG, "display screenshot request failed (${error.javaClass.simpleName})")
                finishRequest(null, "screenshot_request_failed:${error.javaClass.simpleName}")
            }
        }
    }

    private data class OcrCaptureBitmap(
        val bitmap: Bitmap,
        val transform: OcrCoordinateTransform,
        val geometryKey: String,
    )

    private fun logOcrFrameTimings(
        requestOrdinal: Int,
        requestStartedAt: Long,
        callbackStartedAt: Long,
        bitmapReadyAt: Long,
        cropReadyAt: Long,
        fingerprintReadyAt: Long,
    ) {
        if (requestOrdinal % 4 != 0) return
        Log.i(
            TAG,
            "OCR frame timing requestToCallbackMs=${callbackStartedAt - requestStartedAt} " +
                "bitmapCopyMs=${bitmapReadyAt - callbackStartedAt} " +
                "cropMs=${cropReadyAt - bitmapReadyAt} " +
                "fingerprintMs=${fingerprintReadyAt - cropReadyAt}",
        )
    }

    /** Restrict OCR to the active source app's pane, masking other windows where present. */
    private fun cropOcrToActiveWindow(
        source: Bitmap,
        activePackage: String,
        region: CaptureWindowRegion,
        windowScreenshot: Boolean,
    ): OcrCaptureBitmap? {
        if (!CaptureWindowResolver.hasVisibleArea(region)) return null
        val mode = if (windowScreenshot) "window" else "display"
        val left = if (windowScreenshot) 0 else region.bounds.left.coerceIn(0, source.width)
        val top = if (windowScreenshot) 0 else region.bounds.top.coerceIn(0, source.height)
        val right = if (windowScreenshot) source.width else region.bounds.right.coerceIn(0, source.width)
        val bottom = if (windowScreenshot) source.height else region.bounds.bottom.coerceIn(0, source.height)
        if (right <= left || bottom <= top) return null
        val cropGeometry = "$activePackage mode=$mode screenshot=${source.width}x${source.height} window=${region.bounds} crop=[$left,$top][$right,$bottom] masks=${region.masks.size}"
        if (cropGeometry != lastOcrCropGeometry) {
            lastOcrCropGeometry = cropGeometry
            Log.i(TAG, "OCR crop geometry $cropGeometry")
        }
        val bitmap: Bitmap
        val transform: OcrCoordinateTransform
        if (windowScreenshot) {
            bitmap = if (region.masks.isEmpty()) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            }
            transform = OcrCoordinateTransform(
                region.bounds.left,
                region.bounds.top,
                source.width.toDouble() / region.bounds.width,
                source.height.toDouble() / region.bounds.height,
            )
        } else {
            if (right <= left || bottom <= top) return null
            val cropped = Bitmap.createBitmap(source, left, top, right - left, bottom - top)
            // Android may return the source object when the crop covers the full
            // display. The caller owns and recycles `source`, so keep an independent
            // buffer in that case.
            bitmap = if (cropped === source) {
                source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            } else cropped
            transform = OcrCoordinateTransform(left, top, 1.0, 1.0)
        }
        if (region.masks.isNotEmpty()) {
            val canvas = Canvas(bitmap)
            val paint = Paint().apply { color = android.graphics.Color.BLACK }
            region.masks.forEach { mask ->
                val bitmapMask = transform.screenToBitmap(mask)
                val maskLeft = bitmapMask.left.coerceIn(0, bitmap.width)
                val maskTop = bitmapMask.top.coerceIn(0, bitmap.height)
                val maskRight = bitmapMask.right.coerceIn(0, bitmap.width)
                val maskBottom = bitmapMask.bottom.coerceIn(0, bitmap.height)
                if (maskRight > maskLeft && maskBottom > maskTop) {
                    canvas.drawRect(maskLeft.toFloat(), maskTop.toFloat(), maskRight.toFloat(), maskBottom.toFloat(), paint)
                }
            }
        }
        return OcrCaptureBitmap(bitmap, transform, cropGeometry)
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
                windowId = window.id,
            )
    }

    private fun ocrCaptureRegionFor(packageName: String): CaptureWindowRegion? {
        val region = CaptureWindowResolver.resolve(packageName, captureWindowInfos()) ?: return null
        val sensitiveMasks = latestSensitiveInputMasks.takeIf { latestNativePackage == packageName }.orEmpty()
        return if (sensitiveMasks.isEmpty()) region
        else region.copy(masks = (region.masks + sensitiveMasks).distinct())
    }

    private fun completeOcrRequest(requestFinished: AtomicBoolean, requestTimeout: Runnable): Boolean {
        if (!requestFinished.compareAndSet(false, true)) return false
        handler.removeCallbacks(requestTimeout)
        if (activeOcrRequestFinished === requestFinished) {
            activeOcrRequestFinished = null
            activeOcrRequestTimeout = null
        }
        return true
    }

    private fun finishOcr(
        eventPackage: String,
        eventType: Int,
        language: LearningLanguage,
        lines: List<TextSnapshotBuilder.Candidate>?,
        failure: String?,
        bitmap: Bitmap? = null,
        requestedRegion: CaptureWindowRegion? = null,
        requestedWindowScreenshot: Boolean? = null,
        requestFinished: AtomicBoolean,
        requestTimeout: Runnable,
        requestStage: AtomicReference<String>,
    ) {
        bitmap?.recycle()
        requestStage.set(if (lines.isNullOrEmpty() || failure != null) "finalizing" else "language_identification")
        val finalize: (Set<String>) -> Unit = { evidenceGroups ->
            if (completeOcrRequest(requestFinished, requestTimeout)) {
                finishOcrOnMain(
                    eventPackage, eventType, language, lines, failure,
                    requestedRegion, requestedWindowScreenshot, evidenceGroups,
                )
            }
        }
        if (lines.isNullOrEmpty() || failure != null) finalize(emptySet())
        else identifyAmbiguousOcrGroupsAsync(eventPackage, language, lines, finalize)
    }

    private fun finishOcrOnMain(
        eventPackage: String,
        eventType: Int,
        language: LearningLanguage,
        lines: List<TextSnapshotBuilder.Candidate>?,
        failure: String?,
        requestedRegion: CaptureWindowRegion?,
        requestedWindowScreenshot: Boolean?,
        languageEvidenceGroups: Set<String>,
    ) {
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
                visualChangeDetector.reset()
                logOcrDiagnostic("failure-$eventPackage-$failure", "OCR fallback package=$eventPackage reason=$failure")
                if (failure.startsWith("screenshot_failed:")) {
                    val errorCode = failure.substringAfterLast(':').toIntOrNull()
                    if (errorCode != null && CapturePrivacyPolicy.shouldRetryScreenshotFailure(errorCode)) {
                        ocrBackoff.observeFailure()
                        if (ocrPollingPackage == eventPackage) {
                            val retryDelay = nextOcrPollDelay()
                            val actualDelay = scheduleNextOcrPoll(eventPackage, retryDelay)
                            logOcrDiagnostic(
                                "screenshot-retry-$eventPackage-$errorCode",
                                "OCR screenshot retry scheduled error=$errorCode delayMs=$actualDelay",
                            )
                        }
                    } else {
                        // A secure source must stay unprocessed, and lost accessibility
                        // access cannot be repaired by repeatedly requesting screenshots.
                        ocrPollingPackage = null
                        handler.removeCallbacks(ocrPollRunnable)
                        logOcrDiagnostic(
                            "screenshot-suspend-$eventPackage-$errorCode",
                            "OCR polling suspended after non-retryable screenshot failure error=$errorCode",
                        )
                    }
                } else if (ocrPollingPackage == eventPackage) {
                    ocrBackoff.observeFailure()
                    scheduleNextOcrPoll(eventPackage, nextOcrPollDelay())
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
            if (requestedRegion != null) {
                val currentRegion = ocrCaptureRegionFor(eventPackage)
                val currentWindowScreenshot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    currentRegion?.windowId != null
                if (!CaptureWindowResolver.sameCaptureGeometry(requestedRegion, currentRegion) ||
                    requestedWindowScreenshot != currentWindowScreenshot
                ) {
                    visualChangeDetector.reset()
                    logOcrDiagnostic(
                        "stale-geometry-$eventPackage",
                        "OCR result discarded package=$eventPackage reason=capture_geometry_changed",
                    )
                    return@post
                }
            }
            val currentRoot = sourceRootFor(eventPackage)
            val currentPackage = currentRoot?.packageName?.toString()
            if (currentRoot != null && currentPackage == eventPackage) {
                val currentCandidates = mutableListOf<TextSnapshotBuilder.Candidate>()
                val currentSensitive = booleanArrayOf(false)
                val currentSensitiveUnmaskable = booleanArrayOf(false)
                val currentSensitiveMasks = mutableListOf<CaptureRect>()
                val currentVisualRegions = linkedSetOf<String>()
                collectVisibleText(
                    currentRoot,
                    currentCandidates,
                    currentSensitive,
                    currentSensitiveUnmaskable,
                    currentSensitiveMasks,
                    currentVisualRegions,
                    IntArray(4),
                    CaptureWindowResolver.resolve(eventPackage, captureWindowInfos()),
                )
                latestNativePackage = eventPackage
                latestNativeBlocks = TextSnapshotBuilder.build(currentCandidates)
                latestSensitiveInputVisible = currentSensitive[0]
                latestSensitiveInputUnmaskable = currentSensitiveUnmaskable[0]
                latestSensitiveInputMasks = currentSensitiveMasks.distinct()
                latestUnlabeledVisualRegions = currentVisualRegions.size
            } else if (currentRoot != null) {
                @Suppress("DEPRECATION")
                currentRoot.recycle()
            }
            if (currentPackage != eventPackage || isExcluded(currentPackage.orEmpty())) {
                logOcrDiagnostic("stale-$eventPackage", "OCR result discarded requestedPackage=$eventPackage currentPackage=${currentPackage ?: "unavailable"} excluded=${isExcluded(currentPackage.orEmpty())}")
                return@post
            }
            if (requestedRegion != null && !CaptureWindowResolver.sameCaptureGeometry(
                    requestedRegion,
                    ocrCaptureRegionFor(eventPackage),
                )
            ) {
                logOcrDiagnostic(
                    "stale-mask-$eventPackage",
                    "OCR result discarded package=$eventPackage reason=sensitive_mask_geometry_changed",
                )
                return@post
            }
            val reconciliation = ocrTextReconciler.reconcile(
                eventPackage,
                TextSnapshotBuilder.build(lines.orEmpty()),
                SystemClock.elapsedRealtime(),
            )
            val recognizedBlocks = reconciliation.lines
            val ocrText = groupedText(recognizedBlocks, eventPackage)
            ocrBackoff.observe(ocrText)
            if (ocrPollingPackage == eventPackage) {
                val nextDelay = nextOcrPollDelay()
                val actualDelay = scheduleNextOcrPoll(eventPackage, nextDelay)
                logOcrDiagnostic(
                    "poll-result-$eventPackage",
                    "OCR poll state package=$eventPackage recognizedLines=${recognizedBlocks.size} " +
                        "nextDelayMs=$actualDelay",
                )
            }
            val profile = AppOcrProfileStore.effective(this, eventPackage)
            val confidenceThreshold = profile.confidencePercent
            val density = resources.displayMetrics.density
            val sizeBlocks = recognizedBlocks.filter {
                OcrAutoDeliveryPolicy.passesMinimumTextHeight(it, profile.minimumTextHeightDp, density)
            }
            val preparedBlocks = prepareAppOcrBlocks(sizeBlocks, profile)
            val qualityBlocks = preparedBlocks.filter { OcrAutoDeliveryPolicy.passesQuality(it, confidenceThreshold) }
            val decisions = qualityBlocks.flatMap { TargetLanguageFilter(language).processText(it.text) }
            val contextAcceptedGroups = qualityBlocks.asSequence()
                .filter { it.semanticGroupId != null }
                .groupBy { it.semanticGroupId }
                .filterValues { group ->
                    TargetLanguageFilter(language).processText(group.joinToString("\n") { it.text })
                        .any { it.accepted && it.confidence >= StableTextCaptureGate.DEFAULT_MINIMUM_CONFIDENCE }
                }
                .keys
                .plus(languageEvidenceGroups)
                .filterNotNull()
                .toSet()
            val ocrBlocks = qualityBlocks.filter { block ->
                OcrTextReconciler.lineId(block) !in reconciliation.deferredLineIds &&
                    OcrAutoDeliveryPolicy.matchesLanguage(
                    block,
                    language,
                    contextAccepted = block.semanticGroupId in contextAcceptedGroups,
                    languageFilterPercent = profile.languageFilterPercent,
                )
            }
            if (latestSensitiveInputUnmaskable) {
                OcrTuningPreview.publish(
                    OcrPreviewSnapshot(eventPackage, System.currentTimeMillis(), "OCR", "Preview hidden for sensitive input", emptyList()),
                )
            } else {
                OcrTuningPreview.publish(
                    previewSnapshot(
                        eventPackage,
                        recognizedBlocks,
                        "OCR",
                        "Live OCR updated · ${recognizedBlocks.size} text lines",
                        profile,
                        language,
                        contextAcceptedGroups,
                        density,
                    ),
                )
            }
            val hasLineConfidence = recognizedBlocks.count { it.confidence != null }
            val lineQuality = recognizedBlocks.count { (it.confidence ?: -1.0) >= confidenceThreshold / 100.0 }
            val hasSymbolConfidence = recognizedBlocks.count { it.minimumSymbolConfidence != null }
            val symbolQuality = recognizedBlocks.count { (it.minimumSymbolConfidence ?: -1.0) >= OcrAutoDeliveryPolicy.SYMBOL_CONFIDENCE_DIAGNOSTIC_THRESHOLD }
            val hanLines = recognizedBlocks.count { it.text.any(::isHanCharacter) }
            val hanLinePass = recognizedBlocks.count { it.text.any(::isHanCharacter) && (it.confidence ?: -1.0) >= confidenceThreshold / 100.0 }
            val hanSymbolPass = recognizedBlocks.count { it.text.any(::isHanCharacter) && (it.minimumSymbolConfidence ?: -1.0) >= OcrAutoDeliveryPolicy.SYMBOL_CONFIDENCE_DIAGNOSTIC_THRESHOLD }
            val hanQualityPass = qualityBlocks.count { it.text.any(::isHanCharacter) }
            val hanConfidences = recognizedBlocks.filter { it.text.any(::isHanCharacter) }.mapNotNull { it.confidence }
            val hanSymbolConfidences = recognizedBlocks.filter { it.text.any(::isHanCharacter) }.mapNotNull { it.minimumSymbolConfidence }
            val hanConfidenceRange = if (hanConfidences.isEmpty()) "none" else "${(hanConfidences.min() * 100).toInt()}-${(hanConfidences.max() * 100).toInt()}"
            val hanSymbolConfidenceRange = if (hanSymbolConfidences.isEmpty()) "none" else "${(hanSymbolConfidences.min() * 100).toInt()}-${(hanSymbolConfidences.max() * 100).toInt()}"
            val ocrGroups = recognizedBlocks.groupBy { it.semanticGroupId }
            val groupContextAccepted = contextAcceptedGroups.size
            logOcrDiagnostic(
                "result-$eventPackage",
                "OCR result package=$eventPackage lines=${recognizedBlocks.size} groups=${ocrGroups.size} groupContextAccepted=$groupContextAccepted languageIdAccepted=${languageEvidenceGroups.size} confidenceThreshold=$confidenceThreshold lineConfidence=$hasLineConfidence linePass=$lineQuality symbolConfidence=$hasSymbolConfidence symbolPass=$symbolQuality hanLines=$hanLines hanConfidenceRange=$hanConfidenceRange hanSymbolPass=$hanSymbolPass hanSymbolRange=$hanSymbolConfidenceRange hanQualityPass=$hanQualityPass qualityAccepted=${qualityBlocks.size} targetAccepted=${ocrBlocks.size} language=${language.name} decisions=${decisions.groupingBy { it.reason }.eachCount()}",
            )
            if (latestNativePackage != eventPackage) {
                latestNativePackage = eventPackage
                latestNativeBlocks = emptyList()
                latestSensitiveInputVisible = false
                latestSensitiveInputUnmaskable = false
                latestSensitiveInputMasks = emptyList()
            }
            if (latestSensitiveInputUnmaskable) {
                logOcrDiagnostic("sensitive-$eventPackage", "OCR suppressed reason=sensitive_input_bounds_unavailable")
                ocrPollingPackage = null
                handler.removeCallbacks(ocrPollRunnable)
                if (lastOcrSnapshotPackage == eventPackage) {
                    lastOcrSnapshotPackage = null
                    latestOcrBlocks = emptyList()
                    latestOcrLanguageEvidence = null
                    publishSnapshot(eventPackage, eventType, latestNativeBlocks, stabilityCheck = true, forcePublish = true)
                }
                return@post
            }
            latestOcrBlocks = ocrBlocks
            lastOcrSnapshotPackage = eventPackage.takeIf { ocrBlocks.isNotEmpty() }
            latestOcrLanguageEvidence = language.code.takeIf {
                ocrBlocks.isNotEmpty() && languageEvidenceGroups.isNotEmpty()
            }
            val blocks = CaptureSourceFusion.merge(latestNativeBlocks, ocrBlocks)
            visiblePackages.observe(eventPackage, blocks.isNotEmpty())?.let {
                publishSnapshot(it, eventType, emptyList())
            }
            val source = when {
                ocrBlocks.isNotEmpty() && latestNativeBlocks.isNotEmpty() -> "accessibility+ocr"
                ocrBlocks.isNotEmpty() -> "ocr"
                else -> "accessibility"
            }
            publishSnapshot(
                eventPackage,
                eventType,
                blocks,
                stabilityCheck = true,
                forcePublish = true,
                source = source,
                languageEvidenceLanguage = latestOcrLanguageEvidence,
            )
        }
    }

    /**
     * Run statistical language ID only for sufficiently long groups that the
     * existing target filter explicitly marks ambiguous. Do not block the OCR
     * executor while these optional hypotheses are produced.
     */
    private fun identifyAmbiguousOcrGroupsAsync(
        packageName: String,
        language: LearningLanguage,
        lines: List<TextSnapshotBuilder.Candidate>,
        onComplete: (Set<String>) -> Unit,
    ) {
        val filter = TargetLanguageFilter(language)
        val profile = AppOcrProfileStore.effective(this, packageName)
        val confidenceThreshold = profile.confidencePercent
        val groups = prepareAppOcrBlocks(TextSnapshotBuilder.build(lines), profile)
            .filter { OcrAutoDeliveryPolicy.passesMinimumTextHeight(it, profile.minimumTextHeightDp, resources.displayMetrics.density) }
            .filter { OcrAutoDeliveryPolicy.passesQuality(it, confidenceThreshold) }
            .filter {
                !OcrAutoDeliveryPolicy.matchesLanguage(
                    it,
                    language,
                    languageFilterPercent = profile.languageFilterPercent,
                )
            }
            .filter { filter.languageEvidenceReason(it.text) != null }
            .groupBy { it.semanticGroupId }
            .mapNotNull { (groupId, blocks) ->
                val id = groupId ?: return@mapNotNull null
                val text = blocks.joinToString("\n") { it.text }
                if (filter.languageEvidenceReason(text) != null) id to text else null
            }
            .take(MAX_LANGUAGE_ID_GROUPS_PER_PASS)
        if (groups.isEmpty()) {
            onComplete(emptySet())
            return
        }

        val completed = AtomicBoolean(false)
        val timeout = Runnable {
            if (completed.compareAndSet(false, true)) {
                logOcrDiagnostic(
                    "language-id-timeout-${language.code}",
                    "OCR language evidence timed out language=${language.code}",
                )
                onComplete(emptySet())
            }
        }
        handler.postDelayed(timeout, LANGUAGE_ID_TIMEOUT_MS)
        runCatching {
            val identifier = languageIdentifier ?: LanguageIdentification.getClient(
                LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build(),
            ).also { languageIdentifier = it }
            val tasks = groups.map { (id, text) -> id to identifier.identifyPossibleLanguages(text) }
            Tasks.whenAll(tasks.map { it.second }).addOnCompleteListener(ocrExecutor) { allComplete ->
                if (!completed.compareAndSet(false, true)) return@addOnCompleteListener
                handler.removeCallbacks(timeout)
                val accepted = if (!allComplete.isSuccessful) emptySet() else tasks.mapNotNull { (id, task) ->
                    if (!task.isSuccessful) return@mapNotNull null
                    val evidence = task.result.orEmpty().associate { candidate ->
                        candidate.languageTag.substringBefore('-') to candidate.confidence
                    }
                    val text = groups.firstOrNull { it.first == id }?.second ?: return@mapNotNull null
                    val evidenceReason = filter.languageEvidenceReason(text) ?: return@mapNotNull null
                    val accepted = LanguageEvidencePolicy.canResolveAmbiguity(language, text, evidence, evidenceReason)
                    val hypotheses = evidence.entries.sortedByDescending { it.value }.take(4)
                        .joinToString(",") { (tag, score) -> "$tag:${"%.2f".format(Locale.ROOT, score)}" }
                    logOcrDiagnostic(
                        "language-id-score-${language.code}-$id",
                        "OCR language evidence target=${language.code} reason=$evidenceReason candidates=$hypotheses resolved=$accepted",
                    )
                    if (accepted) id else null
                }
                onComplete(accepted.toSet())
            }
        }.onFailure { error ->
            handler.removeCallbacks(timeout)
            if (!completed.compareAndSet(false, true)) return@onFailure
            logOcrDiagnostic(
                "language-id-${language.code}",
                "OCR language evidence unavailable language=${language.code} reason=${error.javaClass.simpleName}",
            )
            onComplete(emptySet())
        }
    }

    private fun isHanCharacter(character: Char): Boolean = character.code in 0x3400..0x4DBF ||
        character.code in 0x4E00..0x9FFF || character.code in 0xF900..0xFAFF

    /** Metadata-only diagnostics, throttled so continuous capture does not flood logcat. */
    @Synchronized
    private fun logOcrDiagnostic(key: String, message: String) {
        val now = SystemClock.elapsedRealtime()
        val previous = ocrDiagnosticAt[key]
        if (previous != null && now - previous < OCR_DIAGNOSTIC_INTERVAL_MS) return
        ocrDiagnosticAt[key] = now
        Log.i(TAG, message)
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
        languageIdentifier?.close()
        languageIdentifier = null
        ocrExecutor.shutdown()
    }

    private fun nextOcrPollDelay(): Long {
        val speed = ocrScanSpeedPercent()
        // 0 favors battery (2x adaptive backoff); 100 favors responsiveness
        // (0.5x). This changes polling cadence only, not OCR engine latency.
        val packageName = ocrPollingPackage
        return CapturePrivacyPolicy.ocrPollDelayMillis(
            ocrBackoff.currentDelayMillis(),
            speed,
            packageName != null && isSupplementalOcr(packageName),
        )
    }

    /** Schedule against screenshot request start, not callback completion time. */
    private fun scheduleNextOcrPoll(packageName: String, targetIntervalMillis: Long): Long {
        if (ocrPollingPackage != packageName) return 0L
        val now = SystemClock.elapsedRealtime()
        val elapsed = if (lastOcrScreenshotRequestAt == Long.MIN_VALUE) 0L
            else (now - lastOcrScreenshotRequestAt).coerceAtLeast(0L)
        val minimumInterval = CapturePrivacyPolicy.minimumOcrIntervalMillis(
            DEFAULT_MIN_OCR_REQUEST_INTERVAL_MS,
            ocrScanSpeedPercent(),
            isSupplementalOcr(packageName),
        )
        val delay = OcrScanCadence.remainingDelayMillis(targetIntervalMillis, elapsed, minimumInterval)
        handler.removeCallbacks(ocrPollRunnable)
        handler.postDelayed(ocrPollRunnable, delay)
        return delay
    }

    private fun isSupplementalOcr(packageName: String): Boolean =
        pendingTuningPackage == packageName ||
            latestNativePackage == packageName &&
            latestUnlabeledVisualRegions > 0 &&
            !latestSensitiveInputUnmaskable &&
            CaptureSourceFusion.hasConfidentTargetText(latestNativeBlocks, selectedLanguage())

    private fun stopTuningForcedOcr(packageName: String) {
        if (tuningForcedOcrPackage != packageName) return
        tuningForcedOcrPackage = null
        if (ocrPollingPackage == packageName) {
            handler.removeCallbacks(ocrPollRunnable)
            ocrPollingPackage = null
            lastOcrSnapshotPackage = null
            latestOcrBlocks = emptyList()
            visualChangeDetector.reset()
        }
    }

    private fun ocrScanSpeedPercent(packageName: String? = ocrPollingPackage): Int = packageName?.let {
        AppOcrProfileStore.effective(this, it).scanSpeedPercent
    } ?: getSharedPreferences(PREFERENCES, MODE_PRIVATE).getInt(OCR_SCAN_SPEED_KEY, DEFAULT_OCR_SCAN_SPEED)


    companion object {
        private const val TAG = "MigakuCaptureProbe"
        private const val SENSITIVE_MASK_MARGIN_DP = 4f
        private const val PREFERENCES = "capture_probe"
        private const val KEY_EXCLUDED_PACKAGES = "excluded_packages"
        private const val KEY_APP_LIST_MODE = "capture_app_list_mode"
        private const val GROUPING_AGGRESSIVENESS_KEY = "grouping_aggressiveness"
        private const val OCR_SCAN_SPEED_KEY = "ocr_scan_speed"
        private const val DEFAULT_OCR_SCAN_SPEED = 50
        const val KEY_TARGET_LANGUAGE = "target_language"
        const val KEY_CAPTURE_ENABLED = "capture_enabled"
        const val KEY_DUPLICATE_TTL_MILLIS = "duplicate_ttl_millis"
        private const val COALESCE_DELAY_MS = 250L
        private const val DEFAULT_MIN_OCR_REQUEST_INTERVAL_MS = 700L
        private const val OCR_REQUEST_TIMEOUT_MS = 15_000L
        private val VISUAL_CONTAINER_CLASS_MARKERS = setOf("ImageView", "SurfaceView", "TextureView", "VideoView")
        private val GENERIC_VISUAL_DESCRIPTIONS = setOf(
            "image", "photo", "picture", "graphic", "video", "图片", "圖像", "照片", "视频", "影片", "影像",
            "画像", "写真", "動画", "vidéo", "photo", "image",
        )
        private const val OCR_DIAGNOSTIC_INTERVAL_MS = 10_000L
        private const val ACCESSIBILITY_SUMMARY_INTERVAL_MS = 10_000L
        private const val PROFILE_REFRESH_DEBOUNCE_MS = 300L
        private const val PROFILE_REFRESH_RETRY_MS = 350L
        private const val MAX_TUNING_PREVIEW_LINES = 100
        private const val SCREEN_OFF_RECHECK_MS = 5_000L
        private const val VISUAL_THUMBNAIL_LONGEST_EDGE = 128
        private const val MAX_LANGUAGE_ID_GROUPS_PER_PASS = 6
        private const val LANGUAGE_ID_TIMEOUT_MS = 900L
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

        fun setTuningPreviewPackage(packageName: String?) {
            val service = activeService ?: return
            service.handler.post {
                if (service.serviceDestroyed) return@post
                val previous = service.pendingTuningPackage
                if (previous != null && previous != packageName) {
                    service.stopTuningForcedOcr(previous)
                }
                service.pendingTuningPackage = packageName
                if (packageName == null) {
                    service.handler.removeCallbacks(service.tuningRefreshRunnable)
                } else {
                    service.handler.removeCallbacks(service.tuningRefreshRunnable)
                    service.handler.postDelayed(service.tuningRefreshRunnable, PROFILE_REFRESH_DEBOUNCE_MS)
                }
            }
        }

        fun refreshAppOcrProfile(packageName: String) {
            val service = activeService
            if (service == null) {
                OcrTuningPreview.updateStatus(packageName, "Accessibility capture service is disconnected")
                return
            }
            service.handler.post {
                if (service.serviceDestroyed) return@post
                service.pendingTuningPackage = packageName
                service.handler.removeCallbacks(service.tuningRefreshRunnable)
                service.handler.postDelayed(service.tuningRefreshRunnable, PROFILE_REFRESH_DEBOUNCE_MS)
            }
        }

        fun refreshCaptureRules() {
            val service = activeService ?: return
            service.handler.post {
                if (service.serviceDestroyed) return@post
                val source = service.ocrPollingPackage
                if (source != null && service.isExcluded(source)) {
                    service.handler.removeCallbacks(service.ocrPollRunnable)
                    service.ocrPollingPackage = null
                    service.lastOcrSnapshotPackage = null
                    service.latestOcrBlocks = emptyList()
                    service.latestOcrLanguageEvidence = null
                    service.clearLastVisiblePackage(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                } else {
                    service.refreshActiveWindow()
                }
            }
        }
    }
}
