package app.migaku.bridge.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExcludedAppSelectionTest {
    private val bridge = "app.linguabridge"

    @Test
    fun migrationPreservesExistingAndUnknownPackagesAndAddsRequiredDefaults() {
        val selected = ExcludedAppSelection.parse("com.example.chat, com.unknown.oldapp", bridge)
        assertTrue("com.example.chat" in selected)
        assertTrue("com.unknown.oldapp" in selected)
        assertTrue(bridge in selected)
        assertTrue(ExcludedAppSelection.MIGAKU_STABLE in selected)
        assertTrue(ExcludedAppSelection.MIGAKU_ALPHA in selected)
    }

    @Test
    fun selfAndMigakuCannotBeRemoved() {
        val selected = ExcludedAppSelection.toggle(emptySet(), setOf(bridge), excluded = false, bridgePackage = bridge)
        val withoutMigaku = ExcludedAppSelection.toggle(selected, setOf(ExcludedAppSelection.MIGAKU_ALPHA), false, bridge)
        assertTrue(bridge in withoutMigaku)
        assertTrue(ExcludedAppSelection.MIGAKU_STABLE in withoutMigaku)
        assertTrue(ExcludedAppSelection.MIGAKU_ALPHA in withoutMigaku)
        assertFalse(ExcludedAppSelection.canChange(setOf(bridge), bridge))
    }

    @Test
    fun normalAppToggleIsImmediateAndRoundTripsThroughCommaSeparatedPreference() {
        val initial = ExcludedAppSelection.parse("com.example.mail", bridge)
        val updated = ExcludedAppSelection.toggle(initial, setOf("com.example.reader"), true, bridge)
        assertTrue("com.example.mail" in updated)
        assertTrue("com.example.reader" in updated)
        val saved = ExcludedAppSelection.serialize(updated, bridge)
        val reloaded = ExcludedAppSelection.parse(saved, bridge)
        assertEquals(updated, reloaded)
        val removed = ExcludedAppSelection.toggle(reloaded, setOf("com.example.mail"), false, bridge)
        assertFalse("com.example.mail" in removed)
        assertTrue("com.example.reader" in removed)
    }
}
