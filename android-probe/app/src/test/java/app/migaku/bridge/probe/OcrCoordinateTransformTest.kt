package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrCoordinateTransformTest {
    @Test
    fun mapsWindowBitmapCoordinatesToScreenCoordinatesWithScaling() {
        val transform = OcrCoordinateTransform(
            screenOriginX = 120,
            screenOriginY = 900,
            bitmapPixelsPerScreenX = 2.0,
            bitmapPixelsPerScreenY = 2.0,
        )

        assertEquals(
            CaptureRect(125, 910, 145, 930),
            transform.bitmapToScreen(10, 20, 50, 60),
        )
    }

    @Test
    fun mapsScreenWindowMasksIntoScreenshotBufferCoordinates() {
        val transform = OcrCoordinateTransform(
            screenOriginX = 120,
            screenOriginY = 900,
            bitmapPixelsPerScreenX = 1.5,
            bitmapPixelsPerScreenY = 2.0,
        )

        assertEquals(
            CaptureRect(15, 20, 45, 60),
            transform.screenToBitmap(CaptureRect(130, 910, 150, 930)),
        )
    }
}
