package app.migaku.bridge.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrCoveragePolicyTest {
    @Test
    fun supplementalCoverageRequiresLargeUnlabeledVisualNode() {
        assertTrue(
            OcrCoveragePolicy.isLargeUnlabeledVisualRegion(
                regionWidth = 400,
                regionHeight = 300,
                windowWidth = 1_000,
                windowHeight = 1_000,
                isVisualContainer = true,
                hasMeaningfulAccessibleLabel = false,
            ),
        )
        assertFalse(
            OcrCoveragePolicy.isLargeUnlabeledVisualRegion(
                regionWidth = 100,
                regionHeight = 100,
                windowWidth = 1_000,
                windowHeight = 1_000,
                isVisualContainer = true,
                hasMeaningfulAccessibleLabel = false,
            ),
        )
        assertFalse(
            OcrCoveragePolicy.isLargeUnlabeledVisualRegion(
                regionWidth = 800,
                regionHeight = 800,
                windowWidth = 1_000,
                windowHeight = 1_000,
                isVisualContainer = true,
                hasMeaningfulAccessibleLabel = true,
            ),
        )
        assertFalse(
            OcrCoveragePolicy.isLargeUnlabeledVisualRegion(
                regionWidth = 800,
                regionHeight = 800,
                windowWidth = 1_000,
                windowHeight = 1_000,
                isVisualContainer = false,
                hasMeaningfulAccessibleLabel = false,
            ),
        )
    }
}
