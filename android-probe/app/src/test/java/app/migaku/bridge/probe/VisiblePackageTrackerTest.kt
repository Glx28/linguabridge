package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisiblePackageTrackerTest {
    @Test
    fun switchingToExcludedWindowClosesPreviouslyVisibleApplication() {
        val tracker = VisiblePackageTracker()
        assertNull(tracker.observe("com.example.reader", hasVisibleText = true))

        // The service calls clear() when the active root belongs to Migaku,
        // the bridge itself, or another configured excluded application.
        assertEquals("com.example.reader", tracker.clear())
        assertNull(tracker.clear())
    }

    @Test
    fun emptyAndChangedSnapshotsCloseOnlyThePreviousVisiblePackage() {
        val tracker = VisiblePackageTracker()
        assertNull(tracker.observe("com.example.reader", hasVisibleText = true))
        assertEquals("com.example.reader", tracker.observe("com.example.chat", hasVisibleText = true))
        assertEquals("com.example.chat", tracker.observe("com.example.chat", hasVisibleText = false))
        assertNull(tracker.observe("com.example.chat", hasVisibleText = false))
    }
}
