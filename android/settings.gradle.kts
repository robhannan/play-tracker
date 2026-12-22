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
include(":core")
include(":server")
// The Docker image builds only the home server (-Pplayd.serverOnly=true): without the Android modules no Android SDK is needed.
if (providers.gradleProperty("playd.serverOnly").orNull != "true") {
    include(":app")
    include(":phone")
}
