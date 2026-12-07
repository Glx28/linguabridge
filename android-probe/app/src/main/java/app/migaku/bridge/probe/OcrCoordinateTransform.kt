package app.migaku.bridge.probe

import kotlin.math.ceil
import kotlin.math.floor

/** Maps OCR bitmap coordinates to display coordinates, including window-buffer scaling. */
internal data class OcrCoordinateTransform(
    val screenOriginX: Int,
    val screenOriginY: Int,
    val bitmapPixelsPerScreenX: Double,
    val bitmapPixelsPerScreenY: Double,
) {
    init {
        require(bitmapPixelsPerScreenX > 0.0 && bitmapPixelsPerScreenY > 0.0)
    }

    fun bitmapToScreen(left: Int, top: Int, right: Int, bottom: Int): CaptureRect = CaptureRect(
        (screenOriginX + floor(left / bitmapPixelsPerScreenX)).toInt(),
        (screenOriginY + floor(top / bitmapPixelsPerScreenY)).toInt(),
        (screenOriginX + ceil(right / bitmapPixelsPerScreenX)).toInt(),
        (screenOriginY + ceil(bottom / bitmapPixelsPerScreenY)).toInt(),
    )

    fun screenToBitmap(rect: CaptureRect): CaptureRect = CaptureRect(
        floor((rect.left - screenOriginX) * bitmapPixelsPerScreenX).toInt(),
        floor((rect.top - screenOriginY) * bitmapPixelsPerScreenY).toInt(),
        ceil((rect.right - screenOriginX) * bitmapPixelsPerScreenX).toInt(),
        ceil((rect.bottom - screenOriginY) * bitmapPixelsPerScreenY).toInt(),
    )
}
