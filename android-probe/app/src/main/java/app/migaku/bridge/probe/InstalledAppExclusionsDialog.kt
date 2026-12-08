package app.migaku.bridge.probe

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

internal data class InstalledAppOption(
    val label: String,
    val packageName: String,
    val icon: Drawable?,
)

/** Native launcher-app picker. Package IDs stay in preferences; users see friendly app names. */
internal object InstalledAppExclusionsDialog {
    private data class AppRow(
        val label: String,
        val packageNames: Set<String>,
        val icon: Drawable?,
        val isDefault: Boolean = false,
        val isInstalled: Boolean = true,
    )

    fun listInstalledApps(activity: Activity): List<InstalledAppOption> {
        val pm = activity.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                // Some OEM/store-installed launcher activities are resolvable but
                // not marked DEFAULT. MATCH_DEFAULT_ONLY incorrectly hid those
                // installed apps (including Rednote on the test phone).
                pm.queryIntentActivities(launchIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launchIntent, 0)
            }
        }.getOrDefault(emptyList())
        return launchable.mapNotNull { info ->
            val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm)?.toString()?.trim().orEmpty() }.getOrDefault("")
                .ifBlank { packageName }
            InstalledAppOption(label, packageName, runCatching { info.loadIcon(pm) }.getOrNull())
        }.distinctBy(InstalledAppOption::packageName)
            .sortedBy { it.label.lowercase() }
    }

    fun show(
        activity: Activity,
        current: Set<String>,
        currentMode: AppCaptureListMode,
        onChanged: (Set<String>) -> Unit,
        onModeChanged: (AppCaptureListMode) -> Unit,
    ) {
        val bridgePackage = activity.packageName
        var selected = ExcludedAppSelection.normalize(current, bridgePackage)
        var mode = currentMode
        val apps = listApps(activity, selected)
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        root.addView(TextView(activity).apply {
            text = "Capture mode"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFECECF2.toInt())
        })
        val modePicker = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            id = android.view.View.generateViewId()
        }
        val blacklist = RadioButton(activity).apply {
            text = "Blacklist · capture all except selected apps"
            id = android.view.View.generateViewId()
            isChecked = mode == AppCaptureListMode.BLACKLIST
        }
        val whitelist = RadioButton(activity).apply {
            text = "Whitelist · capture only selected apps"
            id = android.view.View.generateViewId()
            isChecked = mode == AppCaptureListMode.WHITELIST
        }
        modePicker.addView(blacklist)
        modePicker.addView(whitelist)
        root.addView(modePicker)
        val search = EditText(activity).apply {
            hint = "Search installed apps"
            setSingleLine(true)
            contentDescription = "Search installed apps by name"
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        val filter = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
            id = android.view.View.generateViewId()
        }
        val all = RadioButton(activity).apply { text = "All apps"; id = android.view.View.generateViewId(); isChecked = true }
        val inactive = RadioButton(activity).apply { text = "Not captured"; id = android.view.View.generateViewId() }
        filter.addView(all); filter.addView(inactive)
        root.addView(filter)

        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(rows)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(400)))

        val dialog = AlertDialog.Builder(activity)
            .setTitle("App capture rules")
            .setView(root)
            .setPositiveButton("Done", null)
            .create()

        fun renderRows() {
            rows.removeAllViews()
            val term = search.text.toString().trim()
            val inactiveOnly = filter.checkedRadioButtonId == inactive.id
            val matches = apps.filter { app ->
                val isInactive = app.packageNames.all {
                    CapturePackagePolicy.isExcluded(it, bridgePackage, selected, mode)
                }
                (!inactiveOnly || isInactive) && (term.isEmpty() || app.label.contains(term, ignoreCase = true) ||
                    app.packageNames.any { it.contains(term, ignoreCase = true) })
            }

            fun addSection(label: String) {
                rows.addView(TextView(activity).apply {
                    text = label
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, dp(8), 0, dp(4))
                })
            }

            val defaults = matches.filter(AppRow::isDefault)
            val installed = matches.filterNot(AppRow::isDefault)
            if (defaults.isNotEmpty()) {
                addSection("ALWAYS BLOCKED")
                defaults.forEach { addAppRow(activity, rows, it, selected, bridgePackage, mode, ::dp) { next ->
                    selected = next
                    onChanged(next)
                    renderRows()
                } }
            }
            if (installed.isNotEmpty()) {
                addSection(if (inactiveOnly) "NOT CAPTURED" else "INSTALLED APPS")
                installed.forEach { addAppRow(activity, rows, it, selected, bridgePackage, mode, ::dp) { next ->
                    selected = next
                    onChanged(next)
                    renderRows()
                } }
            }
            if (matches.isEmpty()) {
                rows.addView(TextView(activity).apply {
                    text = if (inactiveOnly) "No apps match." else "No apps match."
                    setPadding(0, dp(12), 0, dp(12))
                })
            }
        }

        search.addTextChangedListener(SimpleTextWatcher(::renderRows))
        filter.setOnCheckedChangeListener { _, _ -> renderRows() }
        modePicker.setOnCheckedChangeListener { _, checkedId ->
            mode = if (checkedId == whitelist.id) AppCaptureListMode.WHITELIST else AppCaptureListMode.BLACKLIST
            onModeChanged(mode)
            renderRows()
        }
        renderRows()
        dialog.show()
    }

    private fun listApps(activity: Activity, selected: Set<String>): List<AppRow> {
        val pm = activity.packageManager
        val installedApps = listInstalledApps(activity).map { option ->
            AppRow(option.label, setOf(option.packageName), option.icon)
        }.toMutableList()

        val required = ExcludedAppSelection.requiredPackages(activity.packageName)
        val defaultPackages = required.filter { it != ExcludedAppSelection.MIGAKU_STABLE && it != ExcludedAppSelection.MIGAKU_ALPHA }
        val bridge = installedApps.firstOrNull { activity.packageName in it.packageNames }
        val migaku = installedApps.filter { app -> app.packageNames.any { it in setOf(ExcludedAppSelection.MIGAKU_STABLE, ExcludedAppSelection.MIGAKU_ALPHA) } }
        installedApps.removeAll { app -> app == bridge || app in migaku }
        installedApps.removeAll { app -> app.packageNames.any { it in defaultPackages } }

        val defaults = mutableListOf<AppRow>()
        val bridgeRow = bridge ?: AppRow("LinguaBridge", setOf(activity.packageName), runCatching {
            pm.getApplicationIcon(activity.applicationInfo)
        }.getOrNull(), isInstalled = true)
        defaults += bridgeRow.copy(label = "LinguaBridge", packageNames = setOf(activity.packageName), isDefault = true)

        val migakuPackages = setOf(ExcludedAppSelection.MIGAKU_STABLE, ExcludedAppSelection.MIGAKU_ALPHA)
        val migakuRow = migaku.firstOrNull()
        defaults += AppRow(
            "Migaku",
            migakuPackages,
            migakuRow?.icon,
            isDefault = true,
            isInstalled = migaku.isNotEmpty(),
        )

        // Retain unknown/uninstalled legacy exclusions in the picker so they aren't silently lost.
        val known = (installedApps + defaults).flatMap(AppRow::packageNames).toSet()
        val retained = (selected - known - required).map { packageName ->
            AppRow(packageName, setOf(packageName), null, isInstalled = false)
        }
        return (defaults + installedApps + retained)
            .distinctBy { it.packageNames }
            .sortedWith(compareBy<AppRow> { !it.isDefault }.thenBy { !it.isInstalled }.thenBy { it.label.lowercase() })
    }

    private fun addAppRow(
        activity: Activity,
        parent: LinearLayout,
        app: AppRow,
        selected: Set<String>,
        bridgePackage: String,
        mode: AppCaptureListMode,
        dp: (Int) -> Int,
        onChange: (Set<String>) -> Unit,
    ) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(4), 0, dp(4))
        }
        val icon = ImageView(activity).apply {
            setImageDrawable(app.icon ?: activity.getDrawable(android.R.drawable.sym_def_app_icon))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))
        val details = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        details.addView(TextView(activity).apply {
            text = app.label
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        details.addView(TextView(activity).apply {
            text = when {
                app.isDefault && app.label == "LinguaBridge" -> "Prevents self-capture · always blocked"
                app.isDefault -> "Prevents feedback loops · always blocked"
                mode == AppCaptureListMode.WHITELIST && app.packageNames.any { it in selected } -> "Allowed for capture"
                mode == AppCaptureListMode.WHITELIST -> "Not selected · capture blocked"
                app.packageNames.any { it in selected } -> "Excluded from capture"
                app.isInstalled -> app.packageNames.singleOrNull().orEmpty()
                else -> "Not installed · retained from saved exclusions"
            }
            textSize = 11f
            alpha = .72f
        })
        row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val required = app.isDefault || !ExcludedAppSelection.canChange(app.packageNames, bridgePackage)
        if (required) {
            row.addView(TextView(activity).apply {
                text = "Blocked"
                textSize = 11f
                setTextColor(0xFFA2A4B1.toInt())
                contentDescription = "${app.label} is always blocked"
            })
        } else {
            val toggle = Switch(activity).apply {
                isChecked = app.packageNames.any { it in selected }
                contentDescription = if (mode == AppCaptureListMode.WHITELIST) {
                    "Allow ${app.label} for capture"
                } else {
                    "Exclude ${app.label} from capture"
                }
                setOnCheckedChangeListener { _, checked ->
                    onChange(ExcludedAppSelection.toggle(selected, app.packageNames, checked, bridgePackage))
                }
            }
            row.addView(toggle)
        }
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}

/** Avoid adding a UI toolkit dependency for a single search field. */
internal class SimpleTextWatcher(private val changed: () -> Unit) : android.text.TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = changed()
    override fun afterTextChanged(s: android.text.Editable?) = Unit
}
