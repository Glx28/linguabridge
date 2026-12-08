package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureWindowResolverTest {
    @Test
    fun selectsOnlyActiveApplicationPaneAndMasksOverlappingOtherWindows() {
        val region = CaptureWindowResolver.resolve("com.example.feed", listOf(
            CaptureWindowInfo("com.example.feed", CaptureRect(0, 100, 500, 900), true, 4),
            CaptureWindowInfo("com.migaku.android.alpha", CaptureRect(500, 100, 1000, 900), true, 3),
            CaptureWindowInfo("com.migaku.android.alpha", CaptureRect(40, 200, 250, 400), false, 5),
            CaptureWindowInfo("com.example.overlay", CaptureRect(600, 200, 800, 350), false, 6),
        ))
        assertEquals(CaptureRect(0, 100, 500, 900), region?.bounds)
        assertEquals(listOf(CaptureRect(40, 200, 250, 400)), region?.masks)
    }

    @Test
    fun refusesFullScreenOcrWhenActiveApplicationBoundsAreUnavailable() {
        assertNull(CaptureWindowResolver.resolve("com.example.feed", listOf(
            CaptureWindowInfo("com.migaku.android.alpha", CaptureRect(0, 0, 1000, 900), true, 3),
            CaptureWindowInfo(null, CaptureRect(0, 0, 1000, 900), false, 1),
        )))
    }

    @Test
    fun returnsScreenshotWindowIdOnlyWhenPackageWindowIsUnambiguous() {
        val unique = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(20, 100, 520, 900), true, 4, windowId = 42),
        ))
        assertEquals(42, unique?.windowId)

        val ambiguous = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(20, 100, 520, 900), true, 4, windowId = 42),
            CaptureWindowInfo("feed", CaptureRect(20, 100, 520, 900), true, 5, windowId = 43),
        ))
        assertNull(ambiguous?.windowId)
    }

    @Test
    fun detectsWindowGeometryChangesBeforeAcceptingOcrResults() {
        val requested = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 100, 500, 900), true, 4, windowId = 42),
            CaptureWindowInfo("overlay", CaptureRect(0, 100, 80, 160), false, 5),
        ))!!
        val sameGeometryDifferentEnumerationOrder = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("overlay", CaptureRect(0, 100, 80, 160), false, 5),
            CaptureWindowInfo("feed", CaptureRect(0, 100, 500, 900), true, 4, windowId = 42),
        ))!!
        val resized = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 100, 500, 700), true, 4, windowId = 42),
            CaptureWindowInfo("overlay", CaptureRect(0, 100, 80, 160), false, 5),
        ))!!

        assertEquals(true, CaptureWindowResolver.sameCaptureGeometry(requested, sameGeometryDifferentEnumerationOrder))
        assertEquals(false, CaptureWindowResolver.sameCaptureGeometry(requested, resized))
        assertEquals(false, CaptureWindowResolver.sameCaptureGeometry(requested, null))
    }

    @Test
    fun rejectsOcrResultWhenSensitiveFieldMaskMoves() {
        val requested = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 100, 500, 900), true, 4, windowId = 42),
        ))!!.copy(masks = listOf(CaptureRect(10, 800, 490, 895)))
        val current = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 100, 500, 900), true, 4, windowId = 42),
        ))!!.copy(masks = listOf(CaptureRect(10, 760, 490, 855)))

        assertEquals(false, CaptureWindowResolver.sameCaptureGeometry(requested, current))
    }

    @Test
    fun ignoresWindowsBehindSourceButRejectsACompletelyCoveredSourcePane() {
        val source = CaptureWindowInfo("feed", CaptureRect(0, 0, 100, 100), true, 3)
        val behind = CaptureWindowResolver.resolve("feed", listOf(
            source,
            CaptureWindowInfo("old-app", CaptureRect(0, 0, 100, 100), true, 1),
        ))
        assertEquals(emptyList<CaptureRect>(), behind?.masks)
        assertEquals(true, CaptureWindowResolver.hasVisibleArea(requireNotNull(behind)))

        val covered = CaptureWindowResolver.resolve("feed", listOf(
            source,
            CaptureWindowInfo("com.migaku.android.alpha", CaptureRect(0, 0, 100, 100), true, 4),
        ))
        assertEquals(false, CaptureWindowResolver.hasVisibleArea(requireNotNull(covered)))
    }

    @Test
    fun masksOverlapAgainstEachSourceWindowLayerIncludingAmbiguousEqualLayers() {
        val region = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 0, 500, 900), true, 2),
            CaptureWindowInfo("feed", CaptureRect(10, 10, 200, 200), true, 8),
            CaptureWindowInfo("com.migaku.android.alpha", CaptureRect(250, 0, 500, 900), true, 3),
            CaptureWindowInfo("overlay", CaptureRect(0, 0, 50, 100), false, 2),
        ))
        assertEquals(
            listOf(CaptureRect(250, 0, 500, 900), CaptureRect(0, 0, 50, 100)),
            region?.masks,
        )
    }

    @Test
    fun accessibilityTextMustBeWhollyInsideVisiblePaneAndOutsideFloatingTuningWindow() {
        val region = CaptureWindowResolver.resolve("feed", listOf(
            CaptureWindowInfo("feed", CaptureRect(0, 100, 1000, 1800), true, 2),
            CaptureWindowInfo("app.migaku.bridge.probe", CaptureRect(150, 400, 900, 1200), true, 3),
        ))!!

        assertEquals(true, CaptureWindowResolver.isFullyVisible(CaptureRect(20, 200, 120, 250), region))
        assertEquals(false, CaptureWindowResolver.isFullyVisible(CaptureRect(250, 500, 500, 560), region))
        assertEquals(false, CaptureWindowResolver.isFullyVisible(CaptureRect(950, 1700, 1010, 1750), region))
        assertEquals(false, CaptureWindowResolver.isFullyVisible(CaptureRect(20, 200, 120, 250), region.copy(masks = emptyList()).copy(
            bounds = CaptureRect(40, 100, 1000, 1800),
        )))
        val scrollViewport = CaptureRect(0, 300, 1000, 1000)
        assertEquals(true, CaptureWindowResolver.isWithinClip(CaptureRect(10, 400, 200, 450), scrollViewport))
        assertEquals(false, CaptureWindowResolver.isWithinClip(CaptureRect(10, 950, 200, 1040), scrollViewport))
    }
}
