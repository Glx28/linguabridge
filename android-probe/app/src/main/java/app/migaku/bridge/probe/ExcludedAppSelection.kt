package app.migaku.bridge.probe

/** Pure preference rules used by the installed-app selector and legacy package-list migration. */
internal object ExcludedAppSelection {
    const val MIGAKU_STABLE = "com.migaku.android"
    const val MIGAKU_ALPHA = "com.migaku.android.alpha"

    fun requiredPackages(bridgePackage: String): Set<String> = setOf(
        bridgePackage,
        MIGAKU_STABLE,
        MIGAKU_ALPHA,
    )

    fun normalize(packages: Iterable<String>, bridgePackage: String): Set<String> =
        packages.asSequence().map(String::trim).filter(String::isNotEmpty).toSet() + requiredPackages(bridgePackage)

    fun parse(stored: String?, bridgePackage: String): Set<String> =
        normalize(stored.orEmpty().split(','), bridgePackage)

    fun serialize(packages: Iterable<String>, bridgePackage: String): String =
        normalize(packages, bridgePackage).sorted().joinToString(",")

    fun canChange(packages: Set<String>, bridgePackage: String): Boolean =
        packages.none { it in requiredPackages(bridgePackage) }

    /** Returns a new complete set. Required self/Migaku exclusions cannot be toggled off. */
    fun toggle(
        current: Iterable<String>,
        packages: Set<String>,
        excluded: Boolean,
        bridgePackage: String,
    ): Set<String> {
        val result = normalize(current, bridgePackage).toMutableSet()
        if (packages.any { it in requiredPackages(bridgePackage) }) return result
        if (excluded) result += packages else result -= packages
        return normalize(result, bridgePackage)
    }
}
