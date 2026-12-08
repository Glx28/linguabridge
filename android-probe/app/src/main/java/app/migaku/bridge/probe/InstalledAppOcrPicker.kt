package app.migaku.bridge.probe

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal object InstalledAppOcrPicker {
    fun show(
        activity: Activity,
        selectedPackage: String?,
        excludedPackages: Set<String>,
        mode: AppCaptureListMode,
        onSelect: (InstalledAppOption) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val apps = InstalledAppExclusionsDialog.listInstalledApps(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        val search = EditText(activity).apply {
            hint = "Search installed apps"
            setSingleLine(true)
            contentDescription = "Search installed apps by name"
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(activity).apply { addView(rows) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(430)))

        val title = TextView(activity).apply {
            text = "Choose an app to tune"
            textSize = 19f
            setTextColor(0xFFECECF2.toInt())
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(activity)
            .setCustomTitle(title)
            .setView(root)
            .setNegativeButton("Cancel", null)
            .create()
        fun render() {
            rows.removeAllViews()
            val query = search.text.toString().trim()
            val matches = apps.filter { app ->
                query.isEmpty() || app.label.contains(query, true) || app.packageName.contains(query, true)
            }
            matches.forEach { app ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(0, dp(5), 0, dp(5))
                    isClickable = true
                    isFocusable = true
                    background = GradientDrawable().apply {
                        setColor(0xFF282A34.toInt())
                        cornerRadius = dp(9).toFloat()
                    }
                }
                row.addView(ImageView(activity).apply {
                    setImageDrawable(app.icon ?: activity.getDrawable(android.R.drawable.sym_def_app_icon))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(38), dp(38)))
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, dp(8), 0)
                }
                info.addView(TextView(activity).apply {
                    text = app.label
                    textSize = 14f
                    setTextColor(0xFFECECF2.toInt())
                    setTypeface(typeface, Typeface.BOLD)
                })
                val blocked = CapturePackagePolicy.isExcluded(app.packageName, activity.packageName, excludedPackages, mode)
                info.addView(TextView(activity).apply {
                    text = when {
                        app.packageName == selectedPackage -> "Selected${if (blocked) " · not active for capture" else ""}"
                        blocked -> "Not active for capture · change App capture rules"
                        else -> app.packageName
                    }
                    textSize = 11f
                    setTextColor(0xFFA2A4B1.toInt())
                })
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnClickListener {
                    onSelect(app)
                    dialog.dismiss()
                }
                rows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            if (matches.isEmpty()) rows.addView(TextView(activity).apply {
                text = "No installed app matches."
                setPadding(0, dp(12), 0, dp(12))
                setTextColor(0xFFA2A4B1.toInt())
            })
        }
        search.addTextChangedListener(SimpleTextWatcher(::render))
        render()
        dialog.show()
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(0xFF1B1D25.toInt())
            cornerRadius = dp(16).toFloat()
        })
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(0xFFBBA5FA.toInt())
        search.setTextColor(0xFFECECF2.toInt())
        search.setHintTextColor(0xFFA2A4B1.toInt())
        search.backgroundTintList = ColorStateList.valueOf(0xFFBBA5FA.toInt())
    }
}
