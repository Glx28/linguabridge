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
}
