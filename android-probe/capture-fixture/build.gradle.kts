plugins {
    id("com.android.application")
}

android {
    namespace = "app.migaku.bridge.fixture"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.migaku.bridge.fixture"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-fixture"
    }
}
