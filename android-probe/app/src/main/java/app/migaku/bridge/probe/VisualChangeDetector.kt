package app.migaku.bridge.probe

/** Cheap frame fingerprint used to avoid rerunning OCR on a visually unchanged source pane. */
internal class VisualChangeDetector(
    private val pixelDeltaThreshold: Int = 10,
    private val changedPixelFractionThreshold: Double = 0.0015,
) {
    private var previousGeometry: String? = null
    private var previousWidth = 0
    private var previousHeight = 0
    private var previousLuminance: ByteArray? = null
    var lastChangedFraction: Double = 1.0
        private set

    init {
        require(pixelDeltaThreshold in 0..255)
        require(changedPixelFractionThreshold in 0.0..1.0)
    }

    /**
     * [argb] is a small, caller-produced thumbnail, not a retained screenshot.
     * The accepted frame becomes the reference; skipped frames do not, so gradual
     * animation eventually accumulates enough change to trigger a recognition pass.
     */
    fun shouldProcess(geometry: String, width: Int, height: Int, argb: IntArray): Boolean {
        require(width > 0 && height > 0 && argb.size == width * height)
        val luminance = ByteArray(argb.size) { index ->
            val color = argb[index]
            val red = color ushr 16 and 0xff
            val green = color ushr 8 and 0xff
            val blue = color and 0xff
            ((red * 77 + green * 150 + blue * 29) ushr 8).toByte()
        }
        val previous = previousLuminance
        val geometryChanged = previous == null || geometry != previousGeometry || width != previousWidth || height != previousHeight
        lastChangedFraction = if (geometryChanged) 1.0 else changedFraction(previous!!, luminance)
        val changed = geometryChanged || lastChangedFraction >= changedPixelFractionThreshold
        if (changed) {
            previousGeometry = geometry
            previousWidth = width
            previousHeight = height
            previousLuminance = luminance
        }
        return changed
    }

    fun reset() {
        previousGeometry = null
        previousWidth = 0
        previousHeight = 0
        previousLuminance = null
        lastChangedFraction = 1.0
    }

    companion object {
        /** Downscale without squashing tall phone panes into a square. */
        fun thumbnailSize(sourceWidth: Int, sourceHeight: Int, longestEdge: Int): Pair<Int, Int> {
            require(sourceWidth > 0 && sourceHeight > 0 && longestEdge > 0)
            val scale = longestEdge.toDouble() / maxOf(sourceWidth, sourceHeight)
            return (sourceWidth * scale).toInt().coerceAtLeast(1) to
                (sourceHeight * scale).toInt().coerceAtLeast(1)
        }
    }

    private fun changedFraction(previous: ByteArray, current: ByteArray): Double {
        if (previous.size != current.size) return 1.0
        var changed = 0
        for (index in current.indices) {
            val before = previous[index].toInt() and 0xff
            val after = current[index].toInt() and 0xff
            if (kotlin.math.abs(after - before) > pixelDeltaThreshold) changed++
        }
        return changed.toDouble() / current.size
    }
}
