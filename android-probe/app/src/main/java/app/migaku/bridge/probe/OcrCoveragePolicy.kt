package app.migaku.bridge.probe

/** Small metadata-only geometry rule for spotting likely image-rendered text gaps. */
internal object OcrCoveragePolicy {
    fun isLargeUnlabeledVisualRegion(
        regionWidth: Int,
        regionHeight: Int,
        windowWidth: Int,
        windowHeight: Int,
        isVisualContainer: Boolean,
        hasMeaningfulAccessibleLabel: Boolean,
    ): Boolean {
        if (!isVisualContainer || hasMeaningfulAccessibleLabel) return false
        if (regionWidth <= 0 || regionHeight <= 0 || windowWidth <= 0 || windowHeight <= 0) return false
        val regionArea = regionWidth.toLong() * regionHeight
        val windowArea = windowWidth.toLong() * windowHeight
        return regionArea * 100 >= windowArea * MIN_REGION_PERCENT
    }

    private const val MIN_REGION_PERCENT = 2L
}
