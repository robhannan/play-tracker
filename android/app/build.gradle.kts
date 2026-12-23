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

// Where cargoAndroid (below) puts the library: <dir>/arm64-v8a/libplayd_android.so.
val rustJniLibs = layout.buildDirectory.dir("rustJniLibs")

android {
    namespace = "io.github.robhannan.playtracker"
    compileSdk = 36
    // The NDK that compiles and links the Rust library (WP16 R8); AGP installs it on a machine that lacks it.
    ndkVersion = "30.0.16248370"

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

    // The SHIELD is arm64 (aarch64-linux-android); the library is built for that ABI only.
    defaultConfig { ndk { abiFilters += "arm64-v8a" } }
    sourceSets["main"].jniLibs.directories.add(rustJniLibs.get().asFile.path)
}

// The logic, report, receiver and database are the Rust workspace's (WP16 R8; :core stays for the Kotlin :server until after R7): cargoAndroid
// builds rust/crates/playd-android for aarch64-linux-android with the NDK (rust/crates/playd-android/build-android.sh) into build/rustJniLibs,
// which the APK packs as lib/arm64-v8a/libplayd_android.so. Cargo decides what to rebuild; an unchanged tree takes about a second.
val cargoAndroid by tasks.registering(Exec::class) {
    description = "Builds the Rust library (libplayd_android.so) for the SHIELD"
    val repo = rootProject.projectDir.parentFile
    val ndk = androidComponents.sdkComponents.ndkDirectory
    inputs.files(fileTree(repo.resolve("rust")) { exclude("target/**", "golden/**") })
    inputs.files(fileTree(repo.resolve("android/core/src/main/ts")), repo.resolve("android/core/package-lock.json"), fileTree(repo.resolve("brand")))
    inputs.files(file("src/main/res/values/colors.xml"), file("src/main/res/values-night/colors.xml"))
    outputs.dir(rustJniLibs)
    // Cargo from the PATH, else rustup's usual place (a Gradle daemon started outside a login shell may not have ~/.cargo/bin).
    val home = System.getProperty("user.home")
    val cargoBin = listOf(System.getenv("CARGO_HOME")?.let { "$it/bin" }, "$home/.cargo/bin").filterNotNull().firstOrNull { File(it, "cargo").canExecute() }
    if (cargoBin != null) environment("PATH", cargoBin + File.pathSeparator + System.getenv("PATH"))
    doFirst { environment("ANDROID_NDK_HOME", ndk.get().asFile.path) }
    commandLine(repo.resolve("rust/crates/playd-android/build-android.sh").path, rustJniLibs.get().asFile.path)
}
tasks.named("preBuild") { dependsOn(cargoAndroid) }

dependencies {
    // No libraries and no :core: the shell talks to the Rust library through Native.kt (JNI).
}
