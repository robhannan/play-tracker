import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// SteamID64 is not a secret but is personal: it comes from android/local.properties (gitignored) or
// ~/.gradle/gradle.properties as playtracker.steamId, never from the repo. Empty disables the Steam source.
val steamId: String = run {
    val lp = Properties().apply { rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) } }
    (lp.getProperty("playtracker.steamId") ?: providers.gradleProperty("playtracker.steamId").orNull ?: "").trim()
}

android {
    namespace = "io.github.robhannan.playtracker"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.robhannan.playtracker"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "STEAM_ID", "\"${steamId.filter { it.isDigit() }}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // core/: the logic, report and receiver, shared with the home server (WP15). The brand SVGs, report colours and page scripts are built there.
    implementation(project(":core"))
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
