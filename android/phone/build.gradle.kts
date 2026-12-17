plugins {
    alias(libs.plugins.android.application)
}

// The Android phone app (WP14 part A): reads the phone's usage events, turns game time into sessions and sends them to the SHIELD's receiver.
// Same toolchain as :app, no third-party libraries; org.json and JUnit only for the unit tests on the Mac.
android {
    namespace = "io.github.robhannan.playtracker.phone"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.robhannan.playtracker.phone"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
