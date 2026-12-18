import javax.xml.parsers.DocumentBuilderFactory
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

        // Inline the same SVG as the brand asset so the report can style it without a network request.
        for ((field, file) in listOf("PLAYD_LOGO" to "playd", "PLAYD_TROPHY" to "playd-trophy", "PLAYD_COMPLETED" to "playd-completed", "PLAYD_COLLECTION" to "playd-collection", "PLAYD_DLC" to "playd-dlc", "PLAYD_REPLAY" to "playd-replay")) {
            val svg = providers.fileContents(rootProject.layout.projectDirectory.file("../brand/$file.svg")).asText.get()
            buildConfigField("String", field, groovy.json.JsonOutput.toJson(svg.trim()))
        }

        // The report follows the browser's colour scheme independently of the TV's night mode.
        for ((mode, dir) in mapOf("LIGHT" to "values", "DARK" to "values-night")) {
            val xml = providers.fileContents(layout.projectDirectory.file("src/main/res/$dir/colors.xml")).asBytes.get()
            val colors = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(xml.inputStream()).getElementsByTagName("color")
            for (i in 0 until colors.length) {
                val color = colors.item(i)
                val name = color.attributes.getNamedItem("name").nodeValue
                if (name.startsWith("report_")) {
                    val key = name.removePrefix("report_").uppercase()
                    buildConfigField("String", "${mode}_$key", "\"${color.textContent}\"")
                }
            }
        }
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
