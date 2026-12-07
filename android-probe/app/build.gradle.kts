plugins {
    id("com.android.application")
}

android {
    namespace = "app.migaku.bridge.probe"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.migaku.bridge.probe"
        minSdk = 28
        targetSdk = 36
        versionCode = 13
        versionName = "0.1.12-preview"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }
}

dependencies {
    implementation("app.migaku.bridge:migaku-immersion-shared-core:0.1.0")
    // Unbundled on-device recognizers. Models are managed by Google Play services
    // and installed on demand for the scripts the user actually selects.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-devanagari:16.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-japanese:16.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-korean:16.0.2")
    // Bundled language ID is immediately available offline and is used only as
    // supporting evidence for longer OCR groups the heuristic filter marks ambiguous.
    implementation("com.google.mlkit:language-id:17.0.6")
    // Optional user-imported Tesseract .traineddata models; ML Kit remains the default.
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
