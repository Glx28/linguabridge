package app.migaku.bridge.probe

import android.Manifest
import android.app.AlertDialog
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import android.widget.ProgressBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Compact, status-first setup screen; Migaku remains the reader and learning UI. */
class MainActivity : Activity() {
    private lateinit var readerState: TextView
    private lateinit var readerUrl: TextView
    private lateinit var captureState: TextView
    private lateinit var captureDetailState: TextView
    private lateinit var readerDetailState: TextView
    private lateinit var activityLog: TextView
    private lateinit var latestCapture: TextView
    private lateinit var showText: CheckBox
    private lateinit var statusDot: TextView
    private lateinit var statusDetails: LinearLayout
    private lateinit var advancedCard: LinearLayout
    private lateinit var readerAction: Button
    private lateinit var copyAction: Button
    private lateinit var captureAction: Button
    private lateinit var permissionSummary: TextView
    private lateinit var duplicateDetails: LinearLayout
    private lateinit var duplicateValue: TextView
    private lateinit var languageChips: LinearLayout
    private lateinit var languagePreferences: android.content.SharedPreferences
    private var favoriteLanguageCodes: MutableList<String> = mutableListOf()
    private var latestEvent: CaptureEvent? = null
    private var selectedLanguage = "zh"
    private var customOcrModelsRefresh: (() -> Unit)? = null

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            renderDashboard()
            refreshHandler.postDelayed(this, 1_000L)
        }
    }

    private val listener = CaptureEventBus.Listener { event ->
        runOnUiThread {
            latestEvent = event
            renderEvent(event)
            renderDashboard()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.decorView.systemUiVisibility = 0
        val preferences = getSharedPreferences(PREFS, MODE_PRIVATE)
        selectedLanguage = preferences.getString(
            AccessibilityCaptureService.KEY_TARGET_LANGUAGE,
            app.migaku.bridge.core.LearningLanguage.CHINESE.code,
        ) ?: "zh"
        if (app.migaku.bridge.core.LanguageCatalog.find(selectedLanguage)?.canSelectForAutomaticDelivery != true) {
            selectedLanguage = app.migaku.bridge.core.LearningLanguage.CHINESE.code
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            setBackgroundColor(BG)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val systemInsets = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.systemBars())
            } else null
            @Suppress("DEPRECATION")
            val top = systemInsets?.top ?: insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = systemInsets?.bottom ?: insets.systemWindowInsetBottom
            view.setPadding(dp(16), top + dp(8), dp(16), bottom + dp(12))
            insets
        }
        setContentView(ScrollView(this).apply {
            clipToPadding = false
            isFillViewport = true
            setBackgroundColor(BG)
            addView(root)
        })

        buildHeader(root)
        buildReaderCard(root)
        buildLanguageCard(root, preferences)
        buildDuplicateCard(root, preferences)
        buildActivityCard(root)
        buildAdvancedCard(root, preferences)
        renderDashboard()
    }

    private fun buildHeader(root: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("LinguaBridge", 24f, TEXT, bold = true))
        row.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        statusDot = TextView(this).apply {
            text = "●"
            textSize = 11f
            gravity = android.view.Gravity.CENTER
            contentDescription = "Capture status. Tap for details."
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener {
                statusDetails.visibility = if (statusDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                renderDashboard()
            }
        }
        row.addView(statusDot)
        root.addView(row)

        statusDetails = card().apply {
            visibility = View.GONE
            addView(label("Live status", 13f, PURPLE, bold = true))
            captureDetailState = label("Capture: waiting", 14f, TEXT)
            readerDetailState = label("Reader: stopped", 14f, TEXT)
            addView(captureDetailState, params(top = 7))
            addView(readerDetailState, params(top = 4))
        }
        root.addView(statusDetails, params(top = 8))
    }

    private fun buildReaderCard(root: LinearLayout) {
        val card = card()
        val captureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        captureState = label("Capture paused", 15f, TEXT, bold = true)
        captureRow.addView(captureState, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        captureAction = actionButton("Enable", SURFACE_ALT) { }.apply { minHeight = dp(44) }
        captureRow.addView(captureAction)
        card.addView(captureRow)

        permissionSummary = label("Accessibility · Notifications", 12f, SECONDARY).apply {
            setPadding(0, dp(2), 0, dp(8))
        }
        card.addView(permissionSummary)

        val readerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        readerState = label("Local reader · Offline", 14f, TEXT, bold = true)
        readerRow.addView(readerState, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        readerAction = actionButton("Start", PURPLE) { startReaderHost() }.apply { minHeight = dp(44) }
        readerRow.addView(readerAction)
        card.addView(readerRow, params(top = 4))

        card.addView(label("Open this website in Migaku Web", 12f, TEAL, bold = true), params(top = 8))
        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        readerUrl = label(currentReaderUrl(), 12f, TEXT).apply {
            setTextIsSelectable(true)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(0xFFB9FFD8.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFF143B2B.toInt(), 0xFF1B5139.toInt(), 0xFF143B2B.toInt()),
            ).apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), TEAL)
            }
        }
        urlRow.addView(readerUrl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        copyAction = actionButton("Copy", SURFACE_ALT) { copyReaderUrl() }.apply { minHeight = dp(44) }
        urlRow.addView(copyAction, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(6) })
        card.addView(urlRow, params(top = 4))
        root.addView(card, params(top = 10))
    }

    private fun buildCaptureCard(root: LinearLayout) {
        val card = card()
        card.addView(label("Permissions", 13f, PURPLE, bold = true))
        card.addView(actionButton("Accessibility settings", SURFACE_ALT) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, params(top = 4))
        root.addView(card, params(top = 8))
    }

    private fun buildLanguageCard(root: LinearLayout, preferences: android.content.SharedPreferences) {
        val card = card()
        languagePreferences = preferences
        favoriteLanguageCodes = preferences.getString(KEY_FAVORITE_LANGUAGES, "zh,ja,fr")
            .orEmpty().split(',').map(String::trim).filter { code ->
                app.migaku.bridge.core.LanguageCatalog.find(code)?.canSelectForAutomaticDelivery == true
            }.distinct().toMutableList()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(label("Capture language", 14f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(actionButton("Manage", SURFACE_ALT) { showLanguageManager() }.apply { minHeight = dp(40) })
        card.addView(header)
        languageChips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(languageChips)
        }
        card.addView(scroll, params(top = 2))
        root.addView(card, params(top = 8))
        renderLanguageChips()
    }

    private fun renderLanguageChips() {
        if (!::languageChips.isInitialized) return
        languageChips.removeAllViews()
        val profiles = favoriteLanguageCodes.mapNotNull(app.migaku.bridge.core.LanguageCatalog::find)
            .filter { it.canSelectForAutomaticDelivery }.toMutableList()
        app.migaku.bridge.core.LanguageCatalog.find(selectedLanguage)?.let { active ->
            if (active.canSelectForAutomaticDelivery && profiles.none { it.code == active.code }) profiles.add(0, active)
        }
        profiles.forEachIndexed { index, profile ->
            val chip = actionButton(profile.nativeName, if (selectedLanguage == profile.code) PURPLE else SURFACE_ALT) {
                selectLanguage(profile.code)
            }.apply {
                minHeight = dp(40)
                contentDescription = "${profile.nativeName}, ${profile.englishName}${if (selectedLanguage == profile.code) ", selected" else ""}"
            }
            val layout = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (index > 0) layout.marginStart = dp(6)
            languageChips.addView(chip, layout)
        }
    }

    private fun selectLanguage(code: String) {
        val profile = app.migaku.bridge.core.LanguageCatalog.find(code)
        if (profile?.canSelectForAutomaticDelivery != true) return
        selectedLanguage = profile.code
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit().putString(AccessibilityCaptureService.KEY_TARGET_LANGUAGE, selectedLanguage).apply()
        AccessibilityCaptureService.updateLearningLanguage(selectedLanguage)
        LocalReaderHostService.updateLearningLanguage()
        renderLanguageChips()
        renderDashboard()
    }

    private fun saveFavoriteLanguages() {
        languagePreferences.edit().putString(KEY_FAVORITE_LANGUAGES, favoriteLanguageCodes.joinToString(",")).apply()
        renderLanguageChips()
    }

    private fun showLanguageManager() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(SURFACE)
        }
        content.addView(label("Tap a language to select it. Tap ☆ to pin it on the home screen.", 12f, SECONDARY), params())
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var dialog: AlertDialog
        lateinit var renderRows: () -> Unit
        renderRows = {
            rows.removeAllViews()
            app.migaku.bridge.core.LanguageCatalog.languages.forEach { profile ->
                val selectable = profile.canSelectForAutomaticDelivery
                val selected = selectedLanguage == profile.code
                val favorite = profile.code in favoriteLanguageCodes
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(7), dp(4), dp(7))
                    background = rounded(if (selected) SURFACE_ALT else SURFACE, 10f)
                    isEnabled = selectable
                    isClickable = selectable
                    isFocusable = selectable
                    contentDescription = if (selectable) "Select ${profile.englishName}" else "${profile.englishName}: OCR script only; language filtering and reader routing are unavailable"
                }
                val marker = label(if (selected) "●" else "○", 19f, if (selected) PURPLE else SECONDARY, bold = true)
                marker.gravity = android.view.Gravity.CENTER
                row.addView(marker, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
                val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                details.addView(label(profile.nativeName, 16f, if (selectable) TEXT else SECONDARY, bold = true))
                details.addView(label(profile.englishName, 12f, if (selectable) SECONDARY else AMBER), params(top = 1))
                val capability = when {
                    selected -> "Selected for capture"
                    selectable -> "Available · tap row to select"
                    profile.ocrScriptModelId != null -> "${profile.ocrScriptModelId} OCR only · filtering unavailable"
                    else -> "Text only · filtering unavailable"
                }
                details.addView(label(capability, 11f, if (selectable) SECONDARY else AMBER), params(top = 2))
                if (favorite) {
                    val order = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                    val favoriteIndex = favoriteLanguageCodes.indexOf(profile.code)
                    if (favoriteIndex > 0) order.addView(actionButton("Earlier ↑", SURFACE_ALT) {
                        favoriteLanguageCodes.remove(profile.code)
                        favoriteLanguageCodes.add(favoriteIndex - 1, profile.code)
                        saveFavoriteLanguages()
                        renderRows()
                    }.apply { contentDescription = "Move ${profile.englishName} earlier" }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(4) })
                    if (favoriteIndex in 0 until favoriteLanguageCodes.lastIndex) order.addView(actionButton("Later ↓", SURFACE_ALT) {
                        favoriteLanguageCodes.remove(profile.code)
                        favoriteLanguageCodes.add(favoriteIndex + 1, profile.code)
                        saveFavoriteLanguages()
                        renderRows()
                    }.apply { contentDescription = "Move ${profile.englishName} later" }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
                    details.addView(order, params(top = 4))
                }
                row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val star = actionButton(if (favorite) "★" else "☆", if (favorite) PURPLE else SURFACE_ALT) {
                    if (favorite) favoriteLanguageCodes.remove(profile.code) else favoriteLanguageCodes.add(profile.code)
                    saveFavoriteLanguages()
                    renderRows()
                }.apply {
                    isEnabled = selectable
                    minWidth = 0
                    minHeight = 0
                    setPadding(0, 0, 0, 0)
                    contentDescription = if (favorite) "Unfavorite ${profile.englishName}" else "Favorite ${profile.englishName}"
                }
                row.addView(star, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
                row.setOnClickListener {
                    if (selectable) {
                        selectLanguage(profile.code)
                        dialog.dismiss()
                    }
                }
                rows.addView(row, params(top = 3))
            }
        }
        val list = ScrollView(this).apply {
            isFillViewport = true
            addView(rows)
        }
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(500)))
        dialog = AlertDialog.Builder(this)
            .setTitle("Languages")
            .setView(content)
            .setNegativeButton("Done", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(rounded(SURFACE, 16f))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(PURPLE)
            dialog.findViewById<TextView>(android.R.id.title)?.setTextColor(TEXT)
        }
        renderRows()
        dialog.show()
    }

    private fun showOcrModelManager() {
        val manager = OcrModelManager.get(applicationContext)
        val customModels = CustomOcrModelRepository(applicationContext)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(BG)
        }
        content.addView(card().apply {
            addView(label("On-device recognition", 15f, TEXT, bold = true))
            addView(label("OCR is used when an app does not expose readable text. Script recognition, language filtering, and reader support are separate capabilities.", 12f, SECONDARY), params(top = 4))
            addView(label("Play services does not report model sizes; removal may be shared with other apps.", 11f, SECONDARY), params(top = 4))
        }, params(top = 2))
        val customSection = card()
        customSection.addView(label("Your own model", 15f, PURPLE, bold = true))
        val modelLimitMiB = TesseractModelFilePolicy.MAX_MODEL_BYTES / (1024L * 1024L)
        customSection.addView(label("Import a Tesseract .traineddata file up to ${modelLimitMiB} MiB. .onnx and .tflite files are not supported.", 12f, SECONDARY), params(top = 3))
        customSection.addView(label("ML Kit stays active unless you select an imported model.", 11f, SECONDARY), params(top = 2))
        customSection.addView(actionButton("Import model…", SURFACE_ALT) { chooseCustomOcrModel() }, params(top = 8))
        val customRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        customSection.addView(customRows, params(top = 5))
        lateinit var renderCustomModels: () -> Unit
        renderCustomModels = {
            customRows.removeAllViews()
            val models = customModels.models()
            if (models.isEmpty()) {
                customRows.addView(label("No custom models imported.", 12f, SECONDARY), params(top = 4))
            }
            models.forEach { model ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                info.addView(label("${model.languageCode}${if (model.selected) " · Selected" else ""}", 13f, if (model.selected) TEAL else TEXT, bold = true))
                info.addView(label(formatModelSize(model.sizeBytes), 11f, SECONDARY), params(top = 1))
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(actionButton(if (model.selected) "Using" else "Use", if (model.selected) PURPLE else SURFACE_ALT) {
                    customModels.select(model.languageCode)
                    AccessibilityCaptureService.notifyCustomOcrModelSelectionChanged()
                    renderCustomModels()
                }.apply { isEnabled = !model.selected; minHeight = dp(40) })
                row.addView(actionButton("Remove", SURFACE_ALT) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Remove ${model.languageCode} model?")
                        .setMessage(if (model.selected) "This also switches screenshot OCR back to ML Kit." else "The imported file will be removed from this device.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Remove") { _, _ ->
                            customModels.remove(model.languageCode)
                            AccessibilityCaptureService.notifyCustomOcrModelSelectionChanged()
                            renderCustomModels()
                        }
                        .show()
                }.apply { minHeight = dp(40) }, params(start = 4))
                customRows.addView(row)
            }
        }
        customOcrModelsRefresh = renderCustomModels
        renderCustomModels()
        content.addView(customSection, params(top = 8))
        val modelSection = card()
        modelSection.addView(label("Google Play models", 15f, PURPLE, bold = true))
        modelSection.addView(label("Downloaded on demand for the selected script.", 12f, SECONDARY), params(top = 2))
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        modelSection.addView(rows, params(top = 6))
        val views = linkedMapOf<OcrScript, Pair<TextView, Pair<ProgressBar, Button>>>()
        OcrScript.entries.forEach { script ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = rounded(SURFACE_ALT, 10f)
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            header.addView(label(script.displayName, 14f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val action = actionButton("Check", SURFACE_ALT) { manager.refresh(script) }
            header.addView(action)
            row.addView(header)
            row.addView(label(script.coverage, 11f, SECONDARY), params(top = 2))
            val status = label("Checking availability…", 12f, SECONDARY).apply { setPadding(0, dp(3), 0, 0) }
            row.addView(status)
            val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                visibility = View.GONE
            }
            row.addView(progress)
            rows.addView(row, params(top = 5))
            views[script] = status to (progress to action)
        }
        content.addView(modelSection, params(top = 8))
        val dialog = AlertDialog.Builder(this)
            .setTitle("OCR models")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Done", null)
            .create()
        val observer = manager.observe { state ->
            runOnUiThread {
                val (status, controls) = views[state.script] ?: return@runOnUiThread
                val (progress, action) = controls
                status.text = when (state.phase) {
                    OcrModelPhase.UNKNOWN, OcrModelPhase.CHECKING -> "Checking availability…"
                    OcrModelPhase.NOT_INSTALLED -> "Not installed"
                    OcrModelPhase.PENDING -> "Waiting to download"
                    OcrModelPhase.DOWNLOADING -> state.progressPercent?.let { "Downloading · $it%" } ?: "Downloading"
                    OcrModelPhase.PAUSED -> "Download paused"
                    OcrModelPhase.INSTALLING -> "Installing"
                    OcrModelPhase.READY -> "Ready on this device"
                    OcrModelPhase.FAILED -> "Could not install · code ${state.detailCode ?: "unknown"}"
                    OcrModelPhase.CANCELED -> "Download canceled"
                }
                status.setTextColor(if (state.phase == OcrModelPhase.READY) TEAL else if (state.phase == OcrModelPhase.FAILED) ROSE else SECONDARY)
                progress.visibility = if (state.phase == OcrModelPhase.DOWNLOADING && state.progressPercent != null) View.VISIBLE else View.GONE
                state.progressPercent?.let { progress.progress = it }
                action.text = when (state.phase) {
                    OcrModelPhase.READY -> "Remove"
                    OcrModelPhase.NOT_INSTALLED, OcrModelPhase.FAILED, OcrModelPhase.CANCELED -> "Download"
                    OcrModelPhase.UNKNOWN, OcrModelPhase.CHECKING -> "Check"
                    else -> "Working…"
                }
                action.isEnabled = state.phase !in setOf(
                    OcrModelPhase.CHECKING, OcrModelPhase.PENDING, OcrModelPhase.DOWNLOADING,
                    OcrModelPhase.PAUSED, OcrModelPhase.INSTALLING,
                )
                action.setOnClickListener {
                    if (state.phase == OcrModelPhase.READY) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Remove ${state.script.displayName} OCR?")
                            .setMessage("Google Play services may share this module with other apps. Removal is best effort.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Remove") { _, _ -> manager.release(state.script) }
                            .show()
                    } else if (state.phase == OcrModelPhase.UNKNOWN || state.phase == OcrModelPhase.CHECKING) {
                        manager.refresh(state.script)
                    } else {
                        manager.install(state.script)
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            observer.close()
            customOcrModelsRefresh = null
        }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(rounded(BG, 18f))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(PURPLE)
            dialog.findViewById<TextView>(android.R.id.title)?.setTextColor(TEXT)
        }
        dialog.show()
        OcrScript.entries.forEach(manager::refresh)
    }

    private fun buildDuplicateCard(root: LinearLayout, preferences: android.content.SharedPreferences) {
        val card = card()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(label("Duplicate filter", 14f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        duplicateValue = label("", 12f, SECONDARY)
        header.addView(duplicateValue)
        header.setOnClickListener {
            duplicateDetails.visibility = if (duplicateDetails.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        header.contentDescription = "Duplicate filter. Tap to change duration."
        header.isClickable = true
        header.isFocusable = true
        card.addView(header)
        val choices = duplicateLifetimeChoices()
        val saved = preferences.getLong(
            AccessibilityCaptureService.KEY_DUPLICATE_TTL_MILLIS,
            app.migaku.bridge.core.StableTextCaptureGate.DEFAULT_DUPLICATE_TTL_MILLIS,
        )
        val index = choices.indexOfFirst { (it.second ?: -1L) == saved }
            .takeIf { it >= 0 } ?: choices.indexOfFirst { it.second == app.migaku.bridge.core.StableTextCaptureGate.DEFAULT_DUPLICATE_TTL_MILLIS }
        val value = label("", 13f, SECONDARY)
        val seek = SeekBar(this).apply {
            max = choices.lastIndex
            progress = index
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
        }
        fun updateChoice(position: Int, persist: Boolean) {
            val choice = choices[position.coerceIn(0, choices.lastIndex)]
            value.text = "Ignore for ${choice.first}; text must disappear and reappear before recapture."
            duplicateValue.text = choice.first
            if (persist) {
                val encoded = choice.second ?: -1L
                preferences.edit().putLong(AccessibilityCaptureService.KEY_DUPLICATE_TTL_MILLIS, encoded).apply()
                AccessibilityCaptureService.updateDuplicateTtl(choice.second)
            }
        }
        updateChoice(index, persist = false)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = updateChoice(progress, fromUser)
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        duplicateDetails = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(value, params(top = 6))
            addView(seek)
        }
        card.addView(duplicateDetails)
        root.addView(card, params(top = 8))
    }

    private fun buildActivityCard(root: LinearLayout) {
        val card = card()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label("Latest activity", 14f, TEXT, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(actionButton("Clear", SURFACE_ALT) { confirmClearActivityAndText() }.apply {
                minWidth = dp(48)
                contentDescription = "Clear activity and reader text"
            })
        }
        card.addView(header)
        activityLog = label("No captures published yet.", 13f, SECONDARY).apply { setPadding(0, dp(4), 0, 0) }
        card.addView(activityLog)
        latestCapture = label("Captured text is hidden by default.", 12f, SECONDARY).apply {
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        card.addView(latestCapture)
        root.addView(card, params(top = 8))
    }

    private fun buildAdvancedCard(root: LinearLayout, preferences: android.content.SharedPreferences) {
        root.addView(actionButton("Advanced settings & diagnostics", SURFACE_ALT) {
            advancedCard.visibility = if (advancedCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }, params(top = 8))
        advancedCard = card().apply { visibility = View.GONE }
        val card = advancedCard
        card.addView(label("Diagnostics", 14f, PURPLE, bold = true))
        val grouping = preferences.getInt(KEY_GROUPING_AGGRESSIVENESS, 50).coerceIn(0, 100)
        val groupingLabel = label("Text grouping · $grouping%", 13f, TEXT, bold = true)
        val groupingHint = label("Lower keeps nearby text together; higher separates smaller gaps into new lines.", 12f, SECONDARY)
        card.addView(groupingLabel, params(top = 8))
        card.addView(groupingHint, params(top = 2))
        val groupingSlider = SeekBar(this).apply {
            max = 100
            progress = grouping
            contentDescription = "Text grouping aggressiveness. Zero combines nearby blocks; one hundred separates small gaps."
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        preferences.edit().putInt(KEY_GROUPING_AGGRESSIVENESS, progress).apply()
                        groupingLabel.text = "Text grouping · $progress%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        card.addView(groupingSlider)

        val confidence = preferences.getInt(
            OcrAutoDeliveryPolicy.KEY_MIN_LINE_CONFIDENCE_PERCENT,
            OcrAutoDeliveryPolicy.DEFAULT_MIN_LINE_CONFIDENCE_PERCENT,
        ).coerceIn(0, 100)
        val confidenceLabel = label("OCR confidence threshold · $confidence%", 13f, TEXT, bold = true)
        card.addView(confidenceLabel, params(top = 8))
        card.addView(label("Lower values include less-certain OCR text; language filtering still applies.", 12f, SECONDARY), params(top = 2))
        card.addView(SeekBar(this).apply {
            max = 100
            progress = confidence
            contentDescription = "Minimum OCR line confidence. Lower values capture more uncertain text; higher values are stricter."
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        preferences.edit().putInt(OcrAutoDeliveryPolicy.KEY_MIN_LINE_CONFIDENCE_PERCENT, progress).apply()
                        confidenceLabel.text = "OCR confidence threshold · $progress%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })

        val languageFilter = preferences.getInt(AppOcrProfileStore.KEY_GLOBAL_LANGUAGE_FILTER, AppOcrLanguageSensitivity.DEFAULT_PERCENT).coerceIn(0, 100)
        val languageFilterLabel = label("Language filter sensitivity · ${AppOcrLanguageSensitivity.label(languageFilter)}", 13f, TEXT, bold = true)
        card.addView(languageFilterLabel, params(top = 8))
        card.addView(label("Default for apps without an override. Higher values include more ambiguous target-language text; clear evidence for another language stays filtered.", 12f, SECONDARY), params(top = 2))
        card.addView(SeekBar(this).apply {
            max = 100
            progress = languageFilter
            contentDescription = "Language filter sensitivity. Higher values include more ambiguous text in the selected learning language."
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        preferences.edit().putInt(AppOcrProfileStore.KEY_GLOBAL_LANGUAGE_FILTER, progress).apply()
                        languageFilterLabel.text = "Language filter sensitivity · ${AppOcrLanguageSensitivity.label(progress)}"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })

        val speed = preferences.getInt(KEY_OCR_SCAN_SPEED, 50).coerceIn(0, 100)
        val speedLabel = label("OCR scan responsiveness · $speed%", 13f, TEXT, bold = true)
        card.addView(speedLabel, params(top = 8))
        card.addView(label("Controls how often the screen is checked; it does not change OCR recognition accuracy or model speed.", 12f, SECONDARY), params(top = 2))
        card.addView(SeekBar(this).apply {
            max = 100
            progress = speed
            contentDescription = "OCR screen-check cadence. Lower uses less battery; higher checks more often."
            progressTintList = ColorStateList.valueOf(PURPLE)
            thumbTintList = ColorStateList.valueOf(TEAL)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        preferences.edit().putInt(KEY_OCR_SCAN_SPEED, progress).apply()
                        speedLabel.text = "OCR scan responsiveness · $progress%"
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
        card.addView(label("OCR models", 14f, PURPLE, bold = true), params(top = 12))
        card.addView(label("Install only the scripts you need. Google Play services manages model storage and does not expose model sizes.", 12f, SECONDARY), params(top = 2))
        card.addView(actionButton("Manage OCR models", SURFACE_ALT) { showOcrModelManager() }, params(top = 6))
        card.addView(actionButton("Tune OCR for an app", SURFACE_ALT) {
            startActivity(Intent(this, AppOcrTuningActivity::class.java))
        }, params(top = 6))
        card.addView(label("Application exclusions", 14f, PURPLE, bold = true), params(top = 12))
        val excludedCount = label("", 12f, SECONDARY)
        val manageExclusions = actionButton("Manage", SURFACE_ALT) {
            val current = ExcludedAppSelection.parse(preferences.getString(KEY_EXCLUSIONS, null), packageName)
            var currentSelections = current
            var mode = AppCaptureListMode.fromPreference(preferences.getString(KEY_APP_LIST_MODE, null))
            fun updateSummary(selected: Set<String>) {
                val count = selected - ExcludedAppSelection.requiredPackages(packageName)
                val appWord = if (count.size == 1) "app" else "apps"
                excludedCount.text = if (mode == AppCaptureListMode.BLACKLIST) {
                    "Blacklist · all apps except ${count.size} $appWord"
                } else {
                    "Whitelist · only ${count.size} selected $appWord"
                }
            }
            InstalledAppExclusionsDialog.show(
                this,
                current,
                mode,
                onChanged = { updated ->
                    currentSelections = updated
                    preferences.edit().putString(KEY_EXCLUSIONS, ExcludedAppSelection.serialize(updated, packageName)).apply()
                    updateSummary(updated)
                    AccessibilityCaptureService.refreshCaptureRules()
                },
                onModeChanged = { updatedMode ->
                    mode = updatedMode
                    preferences.edit().putString(KEY_APP_LIST_MODE, mode.preferenceValue).apply()
                    updateSummary(currentSelections)
                    AccessibilityCaptureService.refreshCaptureRules()
                },
            )
        }
        val exclusionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(excludedCount, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(manageExclusions)
        }
        val initialExclusions = ExcludedAppSelection.parse(preferences.getString(KEY_EXCLUSIONS, null), packageName)
        val listMode = AppCaptureListMode.fromPreference(preferences.getString(KEY_APP_LIST_MODE, null))
        val selectedApps = initialExclusions - ExcludedAppSelection.requiredPackages(packageName)
        val selectedAppWord = if (selectedApps.size == 1) "app" else "apps"
        excludedCount.text = if (listMode == AppCaptureListMode.BLACKLIST) {
            "Blacklist · all apps except ${selectedApps.size} $selectedAppWord"
        } else {
            "Whitelist · only ${selectedApps.size} selected $selectedAppWord"
        }
        card.addView(exclusionsRow, params(top = 5))

        card.addView(label("Synthetic samples test the reader feed; they are not live captures.", 12f, SECONDARY), params(top = 12))
        val testLanguages = listOf("zh" to "Chinese · 中文", "ja" to "Japanese · 日本語", "fr" to "French · Français")
        val testSelector = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, testLanguages.map { it.second }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(testLanguages.indexOfFirst { it.first == selectedLanguage }.coerceAtLeast(0))
            backgroundTintList = ColorStateList.valueOf(PURPLE)
            contentDescription = "Synthetic test sentence language"
        }
        card.addView(testSelector, params(top = 5))
        card.addView(actionButton("Send test sentence", SURFACE_ALT) {
            val language = testLanguages[testSelector.selectedItemPosition.coerceIn(0, testLanguages.lastIndex)].first
            val text = when (language) {
                "zh" -> "今天我想读一本书。"
                "ja" -> "今日は本を読みたいです。"
                else -> "Aujourd’hui, je voudrais lire un livre."
            }
            val added = LocalReaderHostService.appendCapturedText(language, "synthetic-${System.currentTimeMillis()}", text)
            Toast.makeText(this, if (added) "Synthetic sample sent to /read/$language" else "Start the reader first", Toast.LENGTH_SHORT).show()
        }, params(top = 5))
        card.addView(actionButton("Request one accessibility screenshot", SURFACE_ALT) {
            AccessibilityCaptureService.requestScreenshot { result ->
                runOnUiThread { Toast.makeText(this, result, Toast.LENGTH_SHORT).show() }
            }
        }, params(top = 5))
        showText = CheckBox(this).apply {
            text = "Reveal latest captured text on dashboard"
            textSize = 12f
            setTextColor(SECONDARY)
            setButtonTintList(ColorStateList.valueOf(PURPLE))
            isChecked = preferences.getBoolean(KEY_SHOW_TEXT, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(KEY_SHOW_TEXT, checked).apply()
                latestCapture.visibility = if (checked) View.VISIBLE else View.GONE
                latestEvent?.let(::renderEvent)
            }
        }
        card.addView(showText, params(top = 5))
        card.addView(label("Password/editable inputs are excluded. Captured text stays on-device; recent activity logs contain metadata only.", 12f, SECONDARY), params(top = 10))
        root.addView(card, params(top = 6))
    }

    private fun startReaderHost() {
        BridgeDashboardState.readerStarting()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            renderDashboard()
            return
        }
        startForegroundService(Intent(this, LocalReaderHostService::class.java))
        renderDashboard()
    }

    @Suppress("DEPRECATION")
    private fun chooseCustomOcrModel() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(picker, REQUEST_CUSTOM_OCR_MODEL)
    }

    @Deprecated("Uses ACTION_OPEN_DOCUMENT for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CUSTOM_OCR_MODEL || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val progress = AlertDialog.Builder(this)
            .setTitle("Validating Tesseract model")
            .setView(ProgressBar(this).apply { isIndeterminate = true })
            .setCancelable(false)
            .create()
        progress.show()
        Thread({
            val displayName = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor: Cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            val result = runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    CustomOcrModelRepository(applicationContext).importModel(displayName, stream)
                } ?: TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR)
            }.getOrElse { TesseractModelImportResult.Rejected(TesseractModelImportResult.Reason.IO_ERROR) }
            runOnUiThread {
                progress.dismiss()
                when (result) {
                    is TesseractModelImportResult.Imported -> {
                        Toast.makeText(this, "Imported ${result.model.languageCode} Tesseract model", Toast.LENGTH_LONG).show()
                        customOcrModelsRefresh?.invoke()
                    }
                    is TesseractModelImportResult.Rejected -> {
                        val message = when (result.reason) {
                            TesseractModelImportResult.Reason.UNSUPPORTED_FILE -> "Choose a .traineddata file."
                            TesseractModelImportResult.Reason.INVALID_LANGUAGE_CODE -> "The model filename needs a valid Tesseract language code."
                            TesseractModelImportResult.Reason.MODEL_ALREADY_EXISTS -> "A model with that language code is already imported. Remove it first."
                            TesseractModelImportResult.Reason.EMPTY_FILE -> "The selected model file is empty."
                            TesseractModelImportResult.Reason.TOO_LARGE -> "The selected model exceeds the ${TesseractModelFilePolicy.MAX_MODEL_BYTES / (1024L * 1024L)} MiB import limit."
                            TesseractModelImportResult.Reason.INVALID_MODEL -> "Tesseract could not load this model file."
                            TesseractModelImportResult.Reason.IO_ERROR -> "Could not read the selected file."
                        }
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "tesseract-model-import").start()
    }

    private fun formatModelSize(bytes: Long): String {
        val megabytes = bytes / (1024.0 * 1024.0)
        return String.format(Locale.getDefault(), "%.1f MiB · stored on this device", megabytes)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startReaderHost()
        else {
            BridgeDashboardState.readerFailed("notification permission was denied")
            renderDashboard()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.post(refreshRunnable)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        CaptureEventBus.subscribe(listener)
    }

    override fun onStop() {
        CaptureEventBus.unsubscribe(listener)
        super.onStop()
    }

    private fun renderDashboard() {
        if (!::readerState.isInitialized) return
        val reader = BridgeDashboardState.readerStatus()
        readerState.text = when {
            reader.running -> "Local reader · Online"
            reader.message.startsWith("Reader unavailable") -> "Local reader · Needs attention"
            reader.message.startsWith("Starting") -> "Local reader · Starting…"
            else -> "Local reader · Offline"
        }
        readerState.setTextColor(if (reader.running) TEAL else if (reader.message.startsWith("Reader unavailable")) ROSE else TEXT)
        readerUrl.text = currentReaderUrl()
        readerUrl.setTextColor(TEXT)
        readerAction.text = when {
            reader.running -> "Stop"
            reader.message.startsWith("Starting") -> "Starting…"
            else -> "Start"
        }
        readerAction.isEnabled = !reader.message.startsWith("Starting")
        readerAction.backgroundTintList = ColorStateList.valueOf(if (reader.running) SURFACE_ALT else PURPLE)
        readerAction.setOnClickListener {
            if (reader.running) {
                stopService(Intent(this, LocalReaderHostService::class.java))
            } else {
                startReaderHost()
            }
        }
        copyAction.isEnabled = true
        val permission = isAccessibilityEnabled()
        val connected = BridgeDashboardState.isCaptureServiceConnected()
        val captureEnabled = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getBoolean(AccessibilityCaptureService.KEY_CAPTURE_ENABLED, true)
        captureState.text = when {
            connected && captureEnabled -> "Capture active"
            connected -> "Capture paused"
            permission -> "Accessibility enabled · reconnecting"
            else -> "Capture needs accessibility access"
        }
        captureState.setTextColor(if (connected && captureEnabled) TEAL else if (connected || permission) AMBER else SECONDARY)
        captureAction.text = when {
            !permission -> "Enable"
            !connected -> "Reconnect"
            captureEnabled -> "Pause"
            else -> "Resume"
        }
        captureAction.setOnClickListener {
            if (!permission || !connected) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                val enabled = !captureEnabled
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(AccessibilityCaptureService.KEY_CAPTURE_ENABLED, enabled).apply()
                AccessibilityCaptureService.updateCaptureEnabled(enabled)
                renderDashboard()
            }
        }
        val notifications = if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) "Notifications ✓"
            else "Notifications off"
        permissionSummary.text = "${if (connected) "Accessibility ✓" else if (permission) "Accessibility reconnecting" else "Accessibility needed"}${if (connected && !captureEnabled) " · Capture paused" else ""} · $notifications"
        val active = connected && captureEnabled && reader.running
        statusDot.setTextColor(if (active) TEAL else if (connected || permission) AMBER else SECONDARY)
        statusDot.contentDescription = "${selectedLanguageName()} ${if (active) "live" else "paused"}. Tap for details."
        if (statusDetails.visibility == View.VISIBLE) {
            captureDetailState.text = "Capture: ${if (!connected && permission) "permission enabled, service disconnected" else if (!permission) "accessibility permission needed" else if (!captureEnabled) "paused" else "running"}"
            readerDetailState.text = if (reader.running) "Reader: ${reader.url}" else "Reader: ${reader.message}"
        }
        val meaningful = BridgeDashboardState.recentActivity().firstOrNull { item ->
            item.message.startsWith("Sent ") || item.message.startsWith("Reader failed") || item.message == "Reader ready"
        }
        activityLog.text = when {
            meaningful == null -> "No captures published yet"
            meaningful.message.startsWith("Sent ") -> {
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(meaningful.timestampMillis))
                val code = Regex("/read/(zh|ja|fr)").find(meaningful.message)?.groupValues?.get(1) ?: selectedLanguage
                val count = Regex("Sent (\\d+)").find(meaningful.message)?.groupValues?.get(1) ?: "1"
                "$time · $count item${if (count == "1") "" else "s"} added to ${languageName(code)} reader"
            }
            meaningful.message.startsWith("Reader failed") -> "Reader needs attention"
            else -> "Reader is ready"
        }
    }

    private fun confirmClearActivityAndText() {
        AlertDialog.Builder(this)
            .setTitle("Clear activity and reader text?")
            .setMessage("This clears the visible reader text for Chinese, Japanese, and French, plus recent activity from this app. It does not change Migaku cards or review data.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                LocalReaderHostService.clearReaderContent()
                BridgeDashboardState.clearActivity()
                latestEvent = null
                activityLog.text = "No captures published yet"
                latestCapture.text = "Captured text is hidden by default."
                latestCapture.visibility = View.GONE
                renderDashboard()
                Toast.makeText(this, "Activity and reader text cleared", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any {
            it.packageName == packageName && it.className.endsWith("AccessibilityCaptureService")
        }
    }

    private fun selectedLanguageName(): String = when (selectedLanguage) {
        "ja" -> "Japanese"
        "fr" -> "French"
        else -> "Chinese"
    }

    private fun languageName(code: String): String = when (code) {
        "ja" -> "Japanese"
        "fr" -> "French"
        else -> "Chinese"
    }

    private fun copyReaderUrl() {
        val url = currentReaderUrl()
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Local reader", url))
        val status = BridgeDashboardState.readerStatus()
        Toast.makeText(this, if (status.running) "Reader URL copied" else "Reader URL copied · start the reader before opening it", Toast.LENGTH_SHORT).show()
    }

    private fun currentReaderUrl(): String {
        val runningUrl = BridgeDashboardState.readerStatus().url
        if (!runningUrl.isNullOrBlank()) return runningUrl
        val preferences = getSharedPreferences(PREFS, MODE_PRIVATE)
        val base = preferences.getString(LocalReaderHostService.KEY_LAST_READER_BASE_URL, null)
            ?.trimEnd('/')
            ?: "http://127.0.0.1:${LocalMigakuReaderServer.DEFAULT_PORT}"
        return "$base/read/$selectedLanguage"
    }

    private fun renderEvent(event: CaptureEvent) {
        val metadata = "Latest capture · ${event.applicationId}\n${event.blocks.size} blocks · ${event.rawText.length} characters · ${event.source}"
        latestCapture.text = if (showText.isChecked) "$metadata\n\n${event.rawText}" else metadata
        latestCapture.visibility = if (showText.isChecked) View.VISIBLE else View.GONE
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(15))
        background = rounded(SURFACE, 18f)
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = true
    }

    private fun actionButton(value: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 13f
        setTextColor(TEXT)
        backgroundTintList = ColorStateList.valueOf(color)
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius.toInt()).toFloat()
    }

    private fun params(top: Int = 0, start: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top); marginStart = dp(start) }

    private fun weightedParams(start: Int = 0) = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
        marginStart = dp(start)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float) = (value * resources.displayMetrics.density).toInt()

    private fun duplicateLifetimeChoices(): List<Pair<String, Long?>> = listOf(
        "Every new encounter" to 0L,
        "10 seconds" to 10_000L,
        "30 seconds" to 30_000L,
        "1 minute" to 60_000L,
        "5 minutes" to 300_000L,
        "15 minutes" to 900_000L,
        "30 minutes" to 1_800_000L,
        "1 hour" to 3_600_000L,
        "6 hours" to 21_600_000L,
        "24 hours" to 86_400_000L,
        "7 days" to 604_800_000L,
        "Never this run" to null,
    )

    companion object {
        private const val PREFS = "capture_probe"
        private const val KEY_EXCLUSIONS = "excluded_packages"
        private const val KEY_APP_LIST_MODE = "capture_app_list_mode"
        private const val KEY_SHOW_TEXT = "show_latest_text"
        private const val KEY_GROUPING_AGGRESSIVENESS = "grouping_aggressiveness"
        private const val KEY_OCR_SCAN_SPEED = "ocr_scan_speed"
        private const val KEY_FAVORITE_LANGUAGES = "favorite_languages_ordered"
        private const val REQUEST_NOTIFICATIONS = 3027
        private const val REQUEST_CUSTOM_OCR_MODEL = 3028
        private const val BG = 0xFF101116.toInt()
        private const val SURFACE = 0xFF1B1D25.toInt()
        private const val SURFACE_ALT = 0xFF282A34.toInt()
        private const val TEXT = 0xFFECECF2.toInt()
        private const val SECONDARY = 0xFFA2A4B1.toInt()
        private const val PURPLE = 0xFFBBA5FA.toInt()
        private const val TEAL = 0xFF3DDC97.toInt()
        private const val AMBER = 0xFFF2B866.toInt()
        private const val ROSE = 0xFFF07883.toInt()
    }
}
