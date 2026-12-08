package app.migaku.bridge.probe

import android.content.Context
import org.json.JSONObject

data class AppOcrProfile(
    val confidencePercent: Int,
    val minimumTextHeightDp: Int,
    val groupingPercent: Int,
    val scanSpeedPercent: Int,
    val languageFilterPercent: Int = 50,
)

data class AppOcrOverrides(
    val confidencePercent: Int? = null,
    val minimumTextHeightDp: Int? = null,
    val groupingPercent: Int? = null,
    val scanSpeedPercent: Int? = null,
    val languageFilterPercent: Int? = null,
) {
    fun resolve(global: AppOcrProfile): AppOcrProfile = AppOcrProfile(
        confidencePercent = (confidencePercent ?: global.confidencePercent).coerceIn(0, 100),
        minimumTextHeightDp = (minimumTextHeightDp ?: global.minimumTextHeightDp).coerceIn(0, 60),
        groupingPercent = (groupingPercent ?: global.groupingPercent).coerceIn(0, 100),
        scanSpeedPercent = (scanSpeedPercent ?: global.scanSpeedPercent).coerceIn(0, 100),
        languageFilterPercent = (languageFilterPercent ?: global.languageFilterPercent).coerceIn(0, 100),
    )
}

/** Per-package settings. Null fields inherit the current global setting. */
object AppOcrProfileCodec {
    fun decodeAll(encoded: String?): Map<String, AppOcrOverrides> {
        if (encoded.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(encoded)
            buildMap {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val packageName = keys.next()
                    val value = root.optJSONObject(packageName) ?: continue
                    put(
                        packageName,
                        AppOcrOverrides(
                            confidencePercent = value.optNullableInt("confidence"),
                            minimumTextHeightDp = value.optNullableInt("minimum_text_height_dp"),
                            groupingPercent = value.optNullableInt("grouping"),
                            scanSpeedPercent = value.optNullableInt("scan_speed"),
                            languageFilterPercent = value.optNullableInt("language_filter"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun encodeAll(overrides: Map<String, AppOcrOverrides>): String = JSONObject().apply {
        overrides.toSortedMap().forEach { (packageName, profile) ->
            val values = JSONObject().apply {
                profile.confidencePercent?.let { put("confidence", it.coerceIn(0, 100)) }
                profile.minimumTextHeightDp?.let { put("minimum_text_height_dp", it.coerceIn(0, 60)) }
                profile.groupingPercent?.let { put("grouping", it.coerceIn(0, 100)) }
                profile.scanSpeedPercent?.let { put("scan_speed", it.coerceIn(0, 100)) }
                profile.languageFilterPercent?.let { put("language_filter", it.coerceIn(0, 100)) }
            }
            if (values.length() > 0) put(packageName, values)
        }
    }.toString()

    fun withField(
        current: AppOcrOverrides,
        field: AppOcrField,
        value: Int?,
    ): AppOcrOverrides = when (field) {
        AppOcrField.CONFIDENCE -> current.copy(confidencePercent = value?.coerceIn(0, 100))
        AppOcrField.TEXT_HEIGHT -> current.copy(minimumTextHeightDp = value?.coerceIn(0, 60))
        AppOcrField.GROUPING -> current.copy(groupingPercent = value?.coerceIn(0, 100))
        AppOcrField.SCAN_SPEED -> current.copy(scanSpeedPercent = value?.coerceIn(0, 100))
        AppOcrField.LANGUAGE_FILTER -> current.copy(languageFilterPercent = value?.coerceIn(0, 100))
    }

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key).takeIf { it in 0..100 }
}

enum class AppOcrField { CONFIDENCE, TEXT_HEIGHT, GROUPING, SCAN_SPEED, LANGUAGE_FILTER }

object AppOcrProfileStore {
    const val KEY_PROFILES = "app_ocr_profiles_v1"
    const val KEY_GLOBAL_GROUPING = "grouping_aggressiveness"
    const val KEY_GLOBAL_SCAN_SPEED = "ocr_scan_speed"
    const val KEY_GLOBAL_MIN_TEXT_HEIGHT = "ocr_min_text_height_dp"
    const val KEY_GLOBAL_LANGUAGE_FILTER = "ocr_language_filter_percent"

    fun overrides(context: Context, packageName: String): AppOcrOverrides =
        allOverrides(context)[packageName] ?: AppOcrOverrides()

    fun effective(context: Context, packageName: String): AppOcrProfile {
        val preferences = context.getSharedPreferences("capture_probe", Context.MODE_PRIVATE)
        val global = AppOcrProfile(
            confidencePercent = preferences.getInt(
                OcrAutoDeliveryPolicy.KEY_MIN_LINE_CONFIDENCE_PERCENT,
                OcrAutoDeliveryPolicy.DEFAULT_MIN_LINE_CONFIDENCE_PERCENT,
            ).coerceIn(0, 100),
            minimumTextHeightDp = preferences.getInt(KEY_GLOBAL_MIN_TEXT_HEIGHT, 0).coerceIn(0, 60),
            groupingPercent = preferences.getInt(KEY_GLOBAL_GROUPING, 50).coerceIn(0, 100),
            scanSpeedPercent = preferences.getInt(KEY_GLOBAL_SCAN_SPEED, 50).coerceIn(0, 100),
            languageFilterPercent = preferences.getInt(KEY_GLOBAL_LANGUAGE_FILTER, 50).coerceIn(0, 100),
        )
        return overrides(context, packageName).resolve(global)
    }

    fun setField(context: Context, packageName: String, field: AppOcrField, value: Int?) {
        val preferences = context.getSharedPreferences("capture_probe", Context.MODE_PRIVATE)
        val all = allOverrides(context).toMutableMap()
        val updated = AppOcrProfileCodec.withField(all[packageName] ?: AppOcrOverrides(), field, value)
        if (updated == AppOcrOverrides()) all.remove(packageName) else all[packageName] = updated
        preferences.edit().putString(KEY_PROFILES, AppOcrProfileCodec.encodeAll(all)).apply()
    }

    fun reset(context: Context, packageName: String) {
        val preferences = context.getSharedPreferences("capture_probe", Context.MODE_PRIVATE)
        val all = allOverrides(context).toMutableMap()
        all.remove(packageName)
        preferences.edit().putString(KEY_PROFILES, AppOcrProfileCodec.encodeAll(all)).apply()
    }

    private fun allOverrides(context: Context): Map<String, AppOcrOverrides> =
        AppOcrProfileCodec.decodeAll(
            context.getSharedPreferences("capture_probe", Context.MODE_PRIVATE).getString(KEY_PROFILES, null),
        )
}
