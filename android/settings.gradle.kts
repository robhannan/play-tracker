pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "play-tracker"
// The SHIELD app (a Kotlin shell over the Rust library in rust/crates/playd-android) and the phone app. The logic, report and
// home server are the Rust workspace in rust/ (WP16).
include(":app")
include(":phone")
