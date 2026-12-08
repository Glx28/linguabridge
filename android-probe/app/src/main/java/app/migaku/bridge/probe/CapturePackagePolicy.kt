package app.migaku.bridge.probe

/** Package-level exclusions for bridge, Migaku, Android UI, and common keyboards. */
internal object CapturePackagePolicy {
    private val systemSurfacePackages = setOf(
        "com.android.systemui",
        "com.android.inputmethod.latin",
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
    )
    private val migakuPackages = setOf("com.migaku.android", "com.migaku.android.alpha")

    fun isExcluded(
        packageName: String,
        bridgePackage: String,
        configured: Set<String>,
        mode: AppCaptureListMode = AppCaptureListMode.BLACKLIST,
    ): Boolean {
        if (packageName == bridgePackage || packageName in migakuPackages || packageName in systemSurfacePackages) return true
        return when (mode) {
            AppCaptureListMode.BLACKLIST -> packageName in configured
            AppCaptureListMode.WHITELIST -> packageName !in configured
        }
    }
}

/** In blacklist mode selected apps are blocked; in whitelist mode selected apps are captured. */
internal enum class AppCaptureListMode(val preferenceValue: String) {
    BLACKLIST("blacklist"),
    WHITELIST("whitelist");

    companion object {
        fun fromPreference(value: String?): AppCaptureListMode =
            entries.firstOrNull { it.preferenceValue == value } ?: BLACKLIST
    }
}
