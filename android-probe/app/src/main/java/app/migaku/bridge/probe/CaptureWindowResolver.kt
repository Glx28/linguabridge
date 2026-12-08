package app.migaku.bridge.probe

/** Accessibility window geometry used to OCR only the active source app's visible pane. */
internal data class CaptureRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun isValid(): Boolean = width > 0 && height > 0
    fun intersects(other: CaptureRect): Boolean = left < other.right && right > other.left && top < other.bottom && bottom > other.top
}

internal data class CaptureWindowInfo(
    val packageName: String?,
    val bounds: CaptureRect,
    val applicationWindow: Boolean,
    val layer: Int,
    val windowId: Int? = null,
)

internal data class CaptureWindowRegion(
    val bounds: CaptureRect,
    val masks: List<CaptureRect>,
    /** Available only when the package has one unambiguous application window. */
    val windowId: Int? = null,
)

internal object CaptureWindowResolver {
    fun resolve(activePackage: String, windows: List<CaptureWindowInfo>): CaptureWindowRegion? {
        val sourceWindows = windows.filter {
            it.applicationWindow && it.packageName == activePackage && it.bounds.isValid()
        }
        if (sourceWindows.isEmpty()) return null
        val sourceBounds = CaptureRect(
            sourceWindows.minOf { it.bounds.left },
            sourceWindows.minOf { it.bounds.top },
            sourceWindows.maxOf { it.bounds.right },
            sourceWindows.maxOf { it.bounds.bottom },
        )
        val masks = windows.asSequence()
            .filter { other ->
                other.packageName != activePackage && other.bounds.isValid() &&
                    sourceWindows.any { source ->
                        source.bounds.intersects(other.bounds) && other.layer >= source.layer
                    }
            }
            .map { it.bounds }
            .distinct()
            .toList()
        return CaptureWindowRegion(
            sourceBounds,
            masks,
            windowId = sourceWindows.singleOrNull()?.windowId,
        )
    }

    /** Coarse visibility test to avoid reading an app window completely covered by another app. */
    fun hasVisibleArea(region: CaptureWindowRegion): Boolean {
        val bounds = region.bounds
        if (!bounds.isValid()) return false
        for (row in 0..4) for (column in 0..4) {
            val x = bounds.left + (bounds.width * (column + .5) / 5).toInt()
            val y = bounds.top + (bounds.height * (row + .5) / 5).toInt()
            if (region.masks.none { x >= it.left && x < it.right && y >= it.top && y < it.bottom }) return true
        }
        return false
    }

    /** Accessibility nodes must not contribute text hidden by an overlapping window. */
    fun isFullyVisible(bounds: CaptureRect, region: CaptureWindowRegion?): Boolean {
        if (!bounds.isValid()) return false
        if (region == null) return true
        val source = region.bounds
        if (bounds.left < source.left || bounds.top < source.top ||
            bounds.right > source.right || bounds.bottom > source.bottom
        ) return false
        return region.masks.none(bounds::intersects)
    }

    fun isWithinClip(bounds: CaptureRect, clip: CaptureRect?): Boolean = clip == null ||
        bounds.left >= clip.left && bounds.top >= clip.top &&
        bounds.right <= clip.right && bounds.bottom <= clip.bottom

    /** Reject OCR results when a pane moved, resized, changed identity, or gained an overlay. */
    fun sameCaptureGeometry(first: CaptureWindowRegion, second: CaptureWindowRegion?): Boolean =
        second != null &&
            first.bounds == second.bounds &&
            first.windowId == second.windowId &&
            first.masks.toSet() == second.masks.toSet()
}
