plugins {
    alias(libs.plugins.android.application)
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
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
