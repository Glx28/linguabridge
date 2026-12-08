package app.migaku.bridge.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePackagePolicyTest {
    @Test
    fun excludesBridgeMigakuSystemUiAndCommonImePackages() {
        val bridge = "app.migaku.bridge.probe"
        val configured = setOf("com.example.private")
        for (packageName in listOf(
            bridge,
            "com.migaku.android",
            "com.migaku.android.alpha",
            "com.android.systemui",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.example.private",
        )) assertTrue(packageName, CapturePackagePolicy.isExcluded(packageName, bridge, configured))

        assertFalse(CapturePackagePolicy.isExcluded("com.example.reader", bridge, configured))
    }

    @Test
    fun blacklistCapturesEverythingExceptSelectedAppsAndHardExclusions() {
        val bridge = "app.migaku.bridge.probe"
        val selected = setOf(bridge, ExcludedAppSelection.MIGAKU_STABLE, "com.example.blocked")
        assertFalse(CapturePackagePolicy.isExcluded("com.example.reader", bridge, selected, AppCaptureListMode.BLACKLIST))
        assertTrue(CapturePackagePolicy.isExcluded("com.example.blocked", bridge, selected, AppCaptureListMode.BLACKLIST))
        assertTrue(CapturePackagePolicy.isExcluded("com.migaku.android", bridge, selected, AppCaptureListMode.BLACKLIST))
    }

    @Test
    fun whitelistCapturesOnlySelectedAppsButStillHardExcludesSensitiveSurfaces() {
        val bridge = "app.migaku.bridge.probe"
        val selected = setOf(bridge, ExcludedAppSelection.MIGAKU_STABLE, "com.example.reader")
        assertFalse(CapturePackagePolicy.isExcluded("com.example.reader", bridge, selected, AppCaptureListMode.WHITELIST))
        assertTrue(CapturePackagePolicy.isExcluded("com.example.other", bridge, selected, AppCaptureListMode.WHITELIST))
        assertTrue(CapturePackagePolicy.isExcluded(bridge, bridge, selected, AppCaptureListMode.WHITELIST))
        assertTrue(CapturePackagePolicy.isExcluded("com.migaku.android", bridge, selected, AppCaptureListMode.WHITELIST))
        assertTrue(CapturePackagePolicy.isExcluded("com.android.systemui", bridge, selected, AppCaptureListMode.WHITELIST))
    }

    @Test
    fun unknownOrMissingModePreferencePreservesLegacyBlacklistBehavior() {
        assertTrue(CapturePackagePolicy.isExcluded(
            "com.example.blocked",
            "app.migaku.bridge.probe",
            setOf("com.example.blocked"),
            AppCaptureListMode.fromPreference(null),
        ))
        assertFalse(CapturePackagePolicy.isExcluded(
            "com.example.reader",
            "app.migaku.bridge.probe",
            emptySet(),
            AppCaptureListMode.fromPreference("unexpected"),
        ))
    }
}
