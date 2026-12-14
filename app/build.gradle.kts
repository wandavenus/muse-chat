// Reference only: the APK is built with tools/build_manual.py (no Gradle),
// same as the muse-multi-account UI framework this app is adapted from.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.musechat.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.musechat.app"
        minSdk = 28
        targetSdk = 34
        versionCode = 6
        versionName = "1.5"
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
