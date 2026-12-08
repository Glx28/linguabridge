package app.migaku.bridge.probe

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import app.migaku.bridge.core.LearningLanguage
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Full-screen, package-scoped OCR workbench. Preview strings remain in memory only. */
class AppOcrTuningActivity : Activity() {
    private lateinit var appTitle: TextView
    private lateinit var appIcon: ImageView
    private lateinit var liveStatus: TextView
    private lateinit var liveIndicator: TextView
    private lateinit var clearPreviewButton: Button
    private lateinit var appHint: TextView
    private lateinit var previewGroups: LinearLayout
    private lateinit var previewEmpty: TextView
    private lateinit var filteredToggle: TextView
    private lateinit var filteredGroups: LinearLayout
    private lateinit var calibrateButton: Button
    private lateinit var keepModeButton: Button
    private lateinit var seeLessModeButton: Button
    private lateinit var splitModeButton: Button
    private lateinit var sliders: LinearLayout
    private lateinit var excludedPackages: Set<String>
    private var appListMode = AppCaptureListMode.BLACKLIST
    private var selectedApp: InstalledAppOption? = null
    private var currentPreview: OcrPreviewSnapshot? = null
    private val groupLabels = mutableMapOf<String, OcrGroupLabel>()
    private val groupLabelTexts = mutableMapOf<String, Set<String>>()
    private var pendingCalibrationGroups: List<LabeledOcrGroup> = emptyList()
    private var markingMode = OcrGroupLabel.KEEP
    private var showFilteredLanguage = false
    private var calibrationPending = false
    private var calibrationRounds = 0
    private var calibrationInProgress = false
    private val calibrationExecutor = Executors.newSingleThreadExecutor()

    private val previewListener = OcrTuningPreview.Listener { snapshot ->
        runOnUiThread {
            if (snapshot.packageName == selectedApp?.packageName) {
                currentPreview = snapshot
                renderPreview(snapshot)
                if (calibrationPending && snapshot.lines.isNotEmpty()) verifyCalibration(snapshot)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.decorView.systemUiVisibility = 0
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val preferences = getSharedPreferences(PREFS, MODE_PRIVATE)
        excludedPackages = ExcludedAppSelection.parse(preferences.getString(KEY_EXCLUSIONS, null), packageName)
        appListMode = AppCaptureListMode.fromPreference(preferences.getString(KEY_APP_LIST_MODE, null))
        val savedPackage = savedInstanceState?.getString(STATE_PACKAGE)
            ?: preferences.getString(KEY_SELECTED_APP, null)
        selectedApp = InstalledAppExclusionsDialog.listInstalledApps(this)
            .firstOrNull { it.packageName == savedPackage }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            setBackgroundColor(BG)
        }
        page.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars()) else null
            @Suppress("DEPRECATION")
            val top = bars?.top ?: insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = bars?.bottom ?: insets.systemWindowInsetBottom
            view.setPadding(dp(16), top + dp(8), dp(16), bottom + dp(16))
            insets
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(BG)
            addView(page)
        }
        setContentView(scroll)

        buildHeader(page)
        buildAppCard(page)
        buildLivePreview(page)
        buildSettings(page)
        renderSelectedApp()
    }

    override fun onResume() {
        super.onResume()
        excludedPackages = ExcludedAppSelection.parse(
            getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_EXCLUSIONS, null),
            packageName,
        )
        appListMode = AppCaptureListMode.fromPreference(
            getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_APP_LIST_MODE, null),
        )
        OcrTuningPreview.subscribe(previewListener)
        selectedApp?.let { app ->
            currentPreview = OcrTuningPreview.snapshot(app.packageName)
            currentPreview?.let(::renderPreview)
            AccessibilityCaptureService.setTuningPreviewPackage(app.packageName)
            AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
        }
        renderSelectedApp()
    }

    override fun onPause() {
        AccessibilityCaptureService.setTuningPreviewPackage(null)
        OcrTuningPreview.unsubscribe(previewListener)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        selectedApp?.packageName?.let { outState.putString(STATE_PACKAGE, it) }
        super.onSaveInstanceState(outState)
    }

    private fun buildHeader(root: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        row.addView(actionButton("‹", SURFACE_ALT) { finish() }.apply {
            contentDescription = "Back"
            minWidth = dp(48)
        })
        row.addView(label("App-specific OCR", 20f, TEXT, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        root.addView(row)
        root.addView(label("Tune recognition only for the selected app.", 12f, SECONDARY), params(top = 3))
    }

    private fun buildAppCard(root: LinearLayout) {
        val card = card()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        appIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        row.addView(appIcon, LinearLayout.LayoutParams(dp(42), dp(42)))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        appTitle = label("Choose an app", 16f, TEXT, true)
        appHint = label("Settings are saved per app", 11f, SECONDARY)
        info.addView(appTitle)
        info.addView(appHint, params(top = 2))
        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(actionButton("Choose", SURFACE_ALT) { chooseApp() })
        card.addView(row)
        root.addView(card, params(top = 10))
    }

    private fun buildLivePreview(root: LinearLayout) {
        val card = card()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label("Live OCR", 15f, TEXT, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            clearPreviewButton = actionButton("Clear", SURFACE_ALT) {
                val packageName = selectedApp?.packageName ?: return@actionButton
                groupLabels.clear()
                groupLabelTexts.clear()
                pendingCalibrationGroups = emptyList()
                calibrationPending = false
                OcrTuningPreview.clear(packageName)
            }
            addView(clearPreviewButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            liveIndicator = label("●", 14f, SECONDARY, true).apply { contentDescription = "Live OCR preview inactive" }
            addView(liveIndicator)
        }
        card.addView(header)
        liveStatus = label("Choose an app to start the preview.", 12f, SECONDARY)
        card.addView(liveStatus, params(top = 3))
        val markingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        markingRow.addView(label("Tap text to mark", 12f, SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        keepModeButton = actionButton("Keep", TEAL_DARK) {
            markingMode = OcrGroupLabel.KEEP
            renderMarkingMode()
            currentPreview?.let(::renderPreview)
        }
        seeLessModeButton = actionButton("See less", SURFACE_ALT) {
            markingMode = OcrGroupLabel.SEE_LESS
            renderMarkingMode()
            currentPreview?.let(::renderPreview)
        }
        splitModeButton = actionButton("Split", SURFACE_ALT) {
            markingMode = OcrGroupLabel.SPLIT
            renderMarkingMode()
            currentPreview?.let(::renderPreview)
        }
        listOf(keepModeButton, seeLessModeButton, splitModeButton).forEachIndexed { index, button ->
            markingRow.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = dp(5)
            })
        }
        renderMarkingMode()
        card.addView(markingRow, params(top = 8))
        card.addView(label("Tap again to clear. Keep/See less tune filtering; Split is yellow and tunes grouping.", 11f, SECONDARY), params(top = 2))
        previewEmpty = label("No live OCR text yet.", 13f, SECONDARY).apply { gravity = android.view.Gravity.CENTER; setPadding(0, dp(8), 0, dp(8)) }
        card.addView(previewEmpty, params(top = 6))
        previewGroups = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(previewGroups, params(top = 6))
        filteredToggle = label("", 12f, SECONDARY, true).apply {
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                showFilteredLanguage = !showFilteredLanguage
                currentPreview?.let(::renderPreview)
            }
        }
        card.addView(filteredToggle, params(top = 6))
        filteredGroups = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(filteredGroups)
        calibrateButton = actionButton("Auto calibrate", PURPLE) {
            autoCalibrate()
        }
        setCalibrationButtonEnabled(false)
        card.addView(calibrateButton, params(top = 6))
        card.addView(label("Marks are temporary. Calibration changes this app’s settings only.", 11f, SECONDARY), params(top = 2))
        root.addView(card, params(top = 10))
    }

    private fun buildSettings(root: LinearLayout) {
        val card = card()
        card.addView(label("Recognition settings", 15f, TEXT, true))
        card.addView(label("Changes apply to this app only; untouched values inherit global defaults.", 11f, SECONDARY), params(top = 3))
        sliders = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(sliders, params(top = 8))
        card.addView(actionButton("Reset this app to global defaults", SURFACE_ALT) {
            selectedApp?.let { app ->
                AppOcrProfileStore.reset(this, app.packageName)
                renderSettings()
                AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
            }
        }, params(top = 8))
        root.addView(card, params(top = 10))
    }

    private fun chooseApp() {
        InstalledAppOcrPicker.show(this, selectedApp?.packageName, excludedPackages, appListMode) { app ->
            selectedApp = app
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_SELECTED_APP, app.packageName).apply()
            currentPreview = OcrTuningPreview.snapshot(app.packageName)
            AccessibilityCaptureService.setTuningPreviewPackage(app.packageName)
            renderSelectedApp()
            currentPreview?.let(::renderPreview)
            AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
        }
    }

    private fun renderSelectedApp() {
        val app = selectedApp
        val appBlocked = app?.let {
            CapturePackagePolicy.isExcluded(it.packageName, packageName, excludedPackages, appListMode)
        } == true
        appTitle.text = app?.label ?: "Choose an app"
        appIcon.setImageDrawable(app?.icon ?: getDrawable(android.R.drawable.sym_def_app_icon))
        appHint.text = when {
            app == null -> "Pick any installed app to tune"
            appBlocked -> "Not active for capture · change this in App capture rules"
            else -> "Only OCR for ${app.label} uses these settings"
        }
        clearPreviewButton.isEnabled = app != null && !appBlocked
        renderSettings()
        if (app != null && currentPreview?.packageName != app.packageName) {
            currentPreview = OcrTuningPreview.snapshot(app.packageName)
        }
        if (app == null) {
            liveStatus.text = "Choose an app to start the preview."
            setLiveIndicator(false, false)
            previewGroups.removeAllViews()
            filteredToggle.visibility = View.GONE
            filteredGroups.removeAllViews()
            filteredGroups.visibility = View.GONE
            setCalibrationButtonEnabled(false)
            previewEmpty.visibility = View.VISIBLE
        } else if (appBlocked) {
            liveStatus.text = "This app is not enabled for capture."
            setLiveIndicator(false, true)
            previewEmpty.text = "Enable capture for this app in Excluded apps."
            previewEmpty.visibility = View.VISIBLE
            previewGroups.removeAllViews()
            filteredToggle.visibility = View.GONE
            filteredGroups.removeAllViews()
            filteredGroups.visibility = View.GONE
            setCalibrationButtonEnabled(false)
        } else if (currentPreview == null) {
            liveStatus.text = "Waiting for ${app.label}…"
            setLiveIndicator(false, false)
            filteredToggle.visibility = View.GONE
            filteredGroups.removeAllViews()
            filteredGroups.visibility = View.GONE
            setCalibrationButtonEnabled(false)
            previewEmpty.text = "No live OCR text yet."
            previewEmpty.visibility = View.VISIBLE
        } else {
            currentPreview?.let(::renderPreview)
        }
    }

    private fun renderSettings() {
        sliders.removeAllViews()
        val app = selectedApp ?: return
        val profile = AppOcrProfileStore.effective(this, app.packageName)
        addSlider(
            title = "Minimum text height",
            valueText = if (profile.minimumTextHeightDp == 0) "Any size" else "${profile.minimumTextHeightDp} dp",
            max = 60,
            progress = profile.minimumTextHeightDp,
            description = "Hide small text such as usernames and counters.",
            field = AppOcrField.TEXT_HEIGHT,
        ) { value -> if (value == 0) "Any size" else "$value dp" }
        addSlider(
            title = "OCR confidence",
            valueText = "${profile.confidencePercent}%",
            max = 100,
            progress = profile.confidencePercent,
            description = "Lower values keep less-certain text. Language filtering remains active.",
            field = AppOcrField.CONFIDENCE,
        ) { "$it%" }
        addSlider(
            title = "Language filter sensitivity",
            valueText = AppOcrLanguageSensitivity.label(profile.languageFilterPercent),
            max = 100,
            progress = profile.languageFilterPercent,
            description = "Higher values include more ambiguous target-language text. Clear evidence for another language stays filtered.",
            field = AppOcrField.LANGUAGE_FILTER,
        ) { AppOcrLanguageSensitivity.label(it) }
        addSlider(
            title = "Text grouping",
            valueText = "${profile.groupingPercent}%",
            max = 100,
            progress = profile.groupingPercent,
            description = "At 90%+, split every recognized line in a post into a separate reader entry.",
            field = AppOcrField.GROUPING,
        ) { "$it%" }
        addSlider(
            title = "Scan responsiveness",
            valueText = "${profile.scanSpeedPercent}%",
            max = 100,
            progress = profile.scanSpeedPercent,
            description = "Higher values check this app more often and may use more battery.",
            field = AppOcrField.SCAN_SPEED,
        ) { "$it%" }
    }

    private fun addSlider(
        title: String,
        valueText: String,
        max: Int,
        progress: Int,
        description: String,
        field: AppOcrField,
        format: (Int) -> String,
    ) {
        val app = selectedApp ?: return
        val labelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label(title, 13f, TEXT, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(label(valueText, 13f, PURPLE, true))
        }
        sliders.addView(labelRow, params(top = 7))
        sliders.addView(label(description, 11f, SECONDARY), params(top = 1))
        sliders.addView(SeekBar(this).apply {
            this.max = max
            this.progress = progress
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
            contentDescription = title
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    labelRow.getChildAt(1).let { (it as TextView).text = format(value) }
                    AppOcrProfileStore.setField(this@AppOcrTuningActivity, app.packageName, field, value)
                    AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
    }

    private fun renderPreview(snapshot: OcrPreviewSnapshot) {
        liveStatus.text = "${snapshot.source} · ${snapshot.status}"
        val active = snapshot.source == "OCR" && snapshot.status.startsWith("Live OCR updated")
        setLiveIndicator(active, snapshot.status.contains("fail", ignoreCase = true) || snapshot.status.contains("paused", ignoreCase = true))
        previewGroups.removeAllViews()
        filteredGroups.removeAllViews()
        val profile = selectedApp?.let { AppOcrProfileStore.effective(this, it.packageName) }
        val partition = OcrPreviewPartitionPolicy.partition(
            snapshot.lines,
            profile?.groupingPercent ?: 50,
            profile?.suppressedTextRules.orEmpty(),
        )
        val visibleGroups = partition.groups
        val languageFiltered = partition.languageFilteredLines
        previewEmpty.visibility = if (visibleGroups.isEmpty()) View.VISIBLE else View.GONE
        if (visibleGroups.isEmpty()) {
            previewEmpty.text = when {
                snapshot.lines.isEmpty() -> "No OCR text in this frame."
                languageFiltered.isNotEmpty() -> "No target-language text here."
                else -> "No OCR text in this frame."
            }
        }

        visibleGroups.forEachIndexed { index, group ->
            val lines = group.visibleTargetLines
            previewGroups.addView(markableGroup(group, lines), params(top = if (index == 0) 0 else 7))
        }

        filteredToggle.visibility = if (languageFiltered.isEmpty()) View.GONE else View.VISIBLE
        filteredToggle.text = "Filtered language · ${languageFiltered.size}  ${if (showFilteredLanguage) "⌃" else "⌄"}"
        filteredToggle.contentDescription = if (showFilteredLanguage) "Collapse language-filtered OCR text" else "Show language-filtered OCR text"
        filteredGroups.visibility = if (showFilteredLanguage) View.VISIBLE else View.GONE
        if (showFilteredLanguage) {
            filteredGroups.addView(label("Tap a candidate to mark it with the selected mode.", 11f, SECONDARY), params(top = 2))
            partition.languageFilteredGroups.forEachIndexed { index, group ->
                filteredGroups.addView(markableGroup(group, group.languageFilteredLines), params(top = if (index == 0) 4 else 7))
            }
        }
        val labeled = labeledGroups(snapshot)
        setCalibrationButtonEnabled(labeled.isNotEmpty())
    }

    private fun markableGroup(group: OcrPreviewGroup, lines: List<OcrPreviewLine>): View {
        val groupKey = stableGroupKey(lines)
        val selectedLabel = labelForGroup(groupKey, lines)
        val border = when (selectedLabel) {
            OcrGroupLabel.KEEP -> TEAL
            OcrGroupLabel.SEE_LESS -> ERROR
            OcrGroupLabel.SPLIT -> WARNING
            null -> GROUP_NEUTRAL_EDGE
        }
        val surface = when (selectedLabel) {
            OcrGroupLabel.KEEP -> GROUP_SURFACE
            OcrGroupLabel.SEE_LESS -> FILTER_SURFACE
            OcrGroupLabel.SPLIT -> SPLIT_SURFACE
            null -> SURFACE_ALT
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = outlined(surface, border)
            isClickable = true
            isFocusable = true
            val spokenText = lines.joinToString(" ") { it.text }
            contentDescription = when (selectedLabel) {
                OcrGroupLabel.KEEP -> "$spokenText, marked Keep"
                OcrGroupLabel.SEE_LESS -> "$spokenText, marked See less"
                OcrGroupLabel.SPLIT -> "$spokenText, marked Split"
                null -> "OCR text: $spokenText"
            }
            setOnClickListener { setGroupLabel(groupKey, lines, markingMode) }
            lines.forEach { line ->
                addView(label(line.text, 15f, if (line.accepted) TEXT else SECONDARY).apply {
                    minHeight = dp(40)
                    gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                    setPadding(dp(3), dp(4), dp(3), dp(4))
                    contentDescription = line.text
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { setGroupLabel(groupKey, lines, markingMode) }
                })
                val signal = when {
                line.suppressedByAppRule -> "Hidden by this app's text filter"
                line.accepted || !line.languageAccepted -> null
                    line.reason?.contains("confidence", true) == true -> "${line.confidence?.let { "${(it * 100).toInt()}% confidence" } ?: "Confidence unavailable"}"
                    line.reason?.startsWith("Below ") == true -> "${line.textHeightDp} dp text height"
                    else -> null
                }
                if (signal != null) addView(label(signal, 11f, SECONDARY).apply { setPadding(dp(3), 0, dp(3), dp(3)) })
            }
        }
    }

    private fun setCalibrationButtonEnabled(enabled: Boolean) {
        if (!::calibrateButton.isInitialized) return
        calibrateButton.isEnabled = enabled
        calibrateButton.backgroundTintList = ColorStateList.valueOf(if (enabled) PURPLE else SURFACE_ALT)
        calibrateButton.alpha = if (enabled) 1f else .62f
    }

    private fun setLiveIndicator(active: Boolean, warning: Boolean) {
        if (!::liveIndicator.isInitialized) return
        liveIndicator.setTextColor(when {
            active -> TEAL
            warning -> WARNING
            else -> SECONDARY
        })
        liveIndicator.contentDescription = when {
            active -> "Live OCR active"
            warning -> "Live OCR paused or unavailable"
            else -> "Live OCR waiting"
        }
    }

    private fun labelForGroup(groupKey: String, lines: List<OcrPreviewLine>): OcrGroupLabel? {
        groupLabels[groupKey]?.let { return it }
        val textKeys = lines.mapTo(linkedSetOf()) { stableLineKey(it.text) }
        return groupLabels.entries
            .filter { (key, _) -> groupLabelTexts[key].orEmpty().containsAll(textKeys) }
            .minByOrNull { (key, _) -> groupLabelTexts[key]?.size ?: Int.MAX_VALUE }
            ?.value
    }

    private fun setGroupLabel(groupKey: String, lines: List<OcrPreviewLine>, label: OcrGroupLabel) {
        val current = labelForGroup(groupKey, lines)
        val next = OcrGroupMarkingPolicy.toggle(current, label)
        val textKeys = lines.mapTo(linkedSetOf()) { stableLineKey(it.text) }
        if (next == null) {
            val affectedKeys = groupLabels.keys.filter { key -> key == groupKey || groupLabelTexts[key].orEmpty().containsAll(textKeys) }
            affectedKeys.forEach { key -> groupLabels.remove(key); groupLabelTexts.remove(key) }
        } else {
            groupLabels[groupKey] = next
            groupLabelTexts[groupKey] = textKeys
        }
        currentPreview?.let(::renderPreview)
    }

    private fun renderMarkingMode() {
        if (!::keepModeButton.isInitialized || !::seeLessModeButton.isInitialized || !::splitModeButton.isInitialized) return
        keepModeButton.backgroundTintList = ColorStateList.valueOf(
            if (markingMode == OcrGroupLabel.KEEP) TEAL_DARK else KEEP_IDLE,
        )
        seeLessModeButton.backgroundTintList = ColorStateList.valueOf(
            if (markingMode == OcrGroupLabel.SEE_LESS) ERROR_DARK else ERROR_IDLE,
        )
        splitModeButton.backgroundTintList = ColorStateList.valueOf(
            if (markingMode == OcrGroupLabel.SPLIT) SPLIT_DARK else SPLIT_IDLE,
        )
        keepModeButton.contentDescription = if (markingMode == OcrGroupLabel.KEEP) "Selected marking mode: Keep" else "Mark tapped groups Keep"
        seeLessModeButton.contentDescription = if (markingMode == OcrGroupLabel.SEE_LESS) "Selected marking mode: See less" else "Mark tapped groups See less"
        splitModeButton.contentDescription = if (markingMode == OcrGroupLabel.SPLIT) "Selected marking mode: Split" else "Mark tapped groups Split"
    }

    private fun autoCalibrate() {
        if (calibrationInProgress) return
        val app = selectedApp ?: return
        val snapshot = currentPreview
        if (snapshot == null || snapshot.lines.isEmpty()) {
            Toast.makeText(this, "Wait for live OCR groups first", Toast.LENGTH_SHORT).show()
            return
        }
        val groups = labeledGroups(snapshot)
        if (groups.isEmpty()) {
            Toast.makeText(this, "Choose a mode and mark at least one OCR group first.", Toast.LENGTH_SHORT).show()
            return
        }
        val profile = AppOcrProfileStore.effective(this, app.packageName)
        val packageName = app.packageName
        calibrationInProgress = true
        setCalibrationButtonEnabled(false)
        liveStatus.text = "Calibrating these examples…"
        calibrationExecutor.execute {
            val result = AppOcrCalibrationPolicy.calibrate(groups, profile)
            runOnUiThread {
                calibrationInProgress = false
                if (isFinishing || selectedApp?.packageName != packageName ||
                    AppOcrProfileStore.effective(this, packageName) != profile
                ) {
                    currentPreview?.let(::renderPreview)
                    return@runOnUiThread
                }
                finishCalibration(app, groups, profile, result)
            }
        }
    }

    private fun finishCalibration(
        app: InstalledAppOption,
        groups: List<LabeledOcrGroup>,
        profile: AppOcrProfile,
        result: OcrCalibrationResult?,
    ) {
        if (result == null) {
            currentPreview?.let(::renderPreview)
            return
        }
        clearLastLoggedText()
        // The verification pass owns its immutable copy; clear the user's visible
        // checklist immediately so old yellow/red/green marks cannot look active.
        clearChecklistMarks()
        if (result.changed) {
            calibrationPending = true
            calibrationRounds = 0
            pendingCalibrationGroups = groups
            AppOcrProfileStore.setField(this, app.packageName, AppOcrField.TEXT_HEIGHT, result.minimumTextHeightDp)
            AppOcrProfileStore.setField(this, app.packageName, AppOcrField.CONFIDENCE, result.confidencePercent)
            AppOcrProfileStore.setField(this, app.packageName, AppOcrField.LANGUAGE_FILTER, result.languageFilterPercent)
            AppOcrProfileStore.setField(this, app.packageName, AppOcrField.GROUPING, result.groupingPercent)
            renderSettings()
            liveStatus.text = "Calibrated · checking the next live OCR pass…"
            AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
        } else {
            liveStatus.text = result.explanation
        }
        showCalibrationSummary(profile, result, groups)
    }

    override fun onDestroy() {
        calibrationExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun clearChecklistMarks() {
        groupLabels.clear()
        groupLabelTexts.clear()
        markingMode = OcrGroupLabel.KEEP
        renderMarkingMode()
        currentPreview?.let(::renderPreview)
    }

    private fun clearLastLoggedText() {
        val languageCode = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getString(AccessibilityCaptureService.KEY_TARGET_LANGUAGE, LearningLanguage.CHINESE.code)
            .orEmpty()
            .takeIf { it in ReaderFeed.languages }
        LocalReaderHostService.clearReaderContent(languageCode)
        BridgeDashboardState.clearActivity()
    }

    private fun showCalibrationSummary(
        before: AppOcrProfile,
        result: OcrCalibrationResult,
        groups: List<LabeledOcrGroup>,
    ) {
        val changes = buildList {
            if (before.minimumTextHeightDp != result.minimumTextHeightDp) {
                add("Minimum text height: ${before.minimumTextHeightDp} → ${result.minimumTextHeightDp} dp")
            }
            if (before.confidencePercent != result.confidencePercent) {
                add("OCR confidence: ${before.confidencePercent}% → ${result.confidencePercent}%")
            }
            if (before.languageFilterPercent != result.languageFilterPercent) {
                add("Language filter: ${before.languageFilterPercent}% → ${result.languageFilterPercent}%")
            }
            if (before.groupingPercent != result.groupingPercent) {
                add("Grouping: ${before.groupingPercent}% → ${result.groupingPercent}%")
            }
        }
        val details = buildList {
            add(result.explanation)
            addAll(changes)
            val keepTotal = groups.count { it.label == OcrGroupLabel.KEEP }
            val seeLessTotal = groups.count { it.label == OcrGroupLabel.SEE_LESS }
            val splitTotal = groups.count { it.label == OcrGroupLabel.SPLIT }
            if (keepTotal > 0) add("Keep still visible: ${result.keptGroupsPassing}/$keepTotal")
            if (seeLessTotal > 0) add("See less removed: ${result.seeLessGroupsFiltered}/$seeLessTotal")
            if (splitTotal > 0) add("Split groups separated: ${result.splitGroupsSeparated}/$splitTotal")
            if (result.changed) add("Checking the next live OCR pass.")
        }.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("Auto calibration")
            .setMessage(details)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun verifyCalibration(snapshot: OcrPreviewSnapshot) {
        val app = selectedApp ?: run { calibrationPending = false; return }
        val groups = rebindChecklist(pendingCalibrationGroups, snapshot)
        if (AppOcrCalibrationPolicy.isSatisfied(groups, AppOcrProfileStore.effective(this, app.packageName))) {
            calibrationPending = false
            liveStatus.text = "Auto calibration verified against your marked groups."
            return
        }
        if (calibrationRounds >= MAX_CALIBRATION_ROUNDS) {
            calibrationPending = false
            liveStatus.text = "Calibration needs another sample · the current OCR did not match every mark."
            return
        }
        val current = AppOcrProfileStore.effective(this, app.packageName)
        val result = AppOcrCalibrationPolicy.calibrate(groups, current)
        if (result == null || !result.changed) {
            calibrationPending = false
            liveStatus.text = result?.explanation ?: "Calibration needs marked groups in the live preview."
            return
        }
        calibrationRounds++
        AppOcrProfileStore.setField(this, app.packageName, AppOcrField.TEXT_HEIGHT, result.minimumTextHeightDp)
        AppOcrProfileStore.setField(this, app.packageName, AppOcrField.CONFIDENCE, result.confidencePercent)
        AppOcrProfileStore.setField(this, app.packageName, AppOcrField.LANGUAGE_FILTER, result.languageFilterPercent)
        AppOcrProfileStore.setField(this, app.packageName, AppOcrField.GROUPING, result.groupingPercent)
        renderSettings()
        liveStatus.text = "Calibration pass ${calibrationRounds + 1} of $MAX_CALIBRATION_ROUNDS · checking live OCR…"
        AccessibilityCaptureService.refreshAppOcrProfile(app.packageName)
    }

    private fun labeledGroups(snapshot: OcrPreviewSnapshot): List<LabeledOcrGroup> {
        val grouping = selectedApp?.let { AppOcrProfileStore.effective(this, it.packageName).groupingPercent } ?: 50
        val profile = selectedApp?.let { AppOcrProfileStore.effective(this, it.packageName) }
        val partition = OcrPreviewPartitionPolicy.partition(snapshot.lines, grouping, profile?.suppressedTextRules.orEmpty())
        val groups = partition.groups.map { it to it.visibleTargetLines } +
            partition.languageFilteredGroups.map { it to it.languageFilteredLines }
        return groups.mapNotNull { (group, lines) ->
            val key = stableGroupKey(lines)
            val label = labelForGroup(key, lines) ?: return@mapNotNull null
            LabeledOcrGroup(key, label, lines, visualPart = ":visual:" in group.id)
        }
    }

    private fun rebindChecklist(checklist: List<LabeledOcrGroup>, snapshot: OcrPreviewSnapshot): List<LabeledOcrGroup> {
        val current = snapshot.lines.groupBy { stableLineKey(it.text) }
        return checklist.map { group ->
            group.copy(lines = group.lines.mapNotNull { current[stableLineKey(it.text)]?.firstOrNull() })
        }.filter { it.lines.isNotEmpty() }
    }

    private fun stableGroupKey(lines: List<OcrPreviewLine>): String {
        val text = lines.map { stableLineKey(it.text) }.joinToString("\u001f")
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(10).joinToString("") { "%02x".format(it) }
    }

    private fun stableLineKey(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun actionButton(text: String, color: Int, action: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(TEXT)
        backgroundTintList = ColorStateList.valueOf(color)
        setOnClickListener { action() }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = rounded(SURFACE, 15)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun outlined(color: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(11).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun params(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val PREFS = "capture_probe"
        const val KEY_EXCLUSIONS = "excluded_packages"
        private const val KEY_APP_LIST_MODE = "capture_app_list_mode"
        const val KEY_SELECTED_APP = "selected_ocr_tuning_package"
        const val STATE_PACKAGE = "selected_ocr_tuning_package_state"
        private const val BG = 0xFF101116.toInt()
        private const val SURFACE = 0xFF1B1D25.toInt()
        private const val SURFACE_ALT = 0xFF282A34.toInt()
        private const val TEXT = 0xFFECECF2.toInt()
        private const val SECONDARY = 0xFFA2A4B1.toInt()
        private const val PURPLE = 0xFFBBA5FA.toInt()
        private const val TEAL = 0xFF3DDC97.toInt()
        private const val TEAL_DARK = 0xFF245B4B.toInt()
        private const val KEEP_IDLE = 0xFF1E3E35.toInt()
        private const val ERROR = 0xFFF07883.toInt()
        private const val ERROR_DARK = 0xFF633B41.toInt()
        private const val ERROR_IDLE = 0xFF38262B.toInt()
        private const val WARNING = 0xFFF2B866.toInt()
        private const val GROUP_SURFACE = 0xFF202A2C.toInt()
        private const val GROUP_NEUTRAL_EDGE = 0xFF42444F.toInt()
        private const val FILTER_SURFACE = 0xFF342B30.toInt()
        private const val SPLIT_SURFACE = 0xFF332F24.toInt()
        private const val SPLIT_DARK = 0xFF62512A.toInt()
        private const val SPLIT_IDLE = 0xFF3B3325.toInt()
        private const val MAX_CALIBRATION_ROUNDS = 3
    }
}
