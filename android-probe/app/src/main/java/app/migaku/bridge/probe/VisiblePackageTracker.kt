package app.migaku.bridge.probe

/** Tracks which application's visible snapshot must be closed on a source change. */
internal class VisiblePackageTracker {
    private var visiblePackage: String? = null

    /**
     * Return the previously visible package when the new observation replaces
     * it or contains no visible text. Empty snapshots are not kept as active.
     */
    fun observe(packageName: String, hasVisibleText: Boolean): String? {
        val previous = visiblePackage?.takeIf { it != packageName || !hasVisibleText }
        visiblePackage = packageName.takeIf { hasVisibleText }
        return previous
    }

    /** Clear tracked visibility and return the package that needs an empty snapshot. */
    fun clear(): String? = visiblePackage.also { visiblePackage = null }
}
