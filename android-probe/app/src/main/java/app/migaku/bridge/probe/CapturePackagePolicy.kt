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

    fun isExcluded(packageName: String, bridgePackage: String, configured: Set<String>): Boolean =
        packageName == bridgePackage || packageName in migakuPackages ||
            packageName in systemSurfacePackages || packageName in configured
}
