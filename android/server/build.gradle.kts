import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Playd on a home server (WP15): core's receiver, collect run and report on a JVM, over SQLite through JDBC. The "no third-party libraries" rule is
// the SHIELD's; this module may use exactly two, pinned in libs.versions.toml: sqlite-jdbc and org.json (Android has its own org.json).
// `./gradlew :server:installDist` puts a runnable copy in build/install/server (bin/playd serve | token | setup-code | secret …).
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

application {
    applicationName = "playd"
    mainClass.set("io.github.robhannan.playtracker.server.MainKt")
    // The server budget (docs/PLAN.md, WP15): a small heap, the serial collector and small thread stacks; headless for the phone-icon check (ImageIO).
    applicationDefaultJvmArgs = listOf("-Xmx64m", "-XX:+UseSerialGC", "-Xss512k", "-Djava.awt.headless=true")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.json)
    implementation(libs.sqlite.jdbc)
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":core")))
}

// The golden corpus for the Rust port (WP16 R0): `./gradlew :server:golden` rewrites rust/golden/{parsers,derive,pages} from the fixtures; CI runs it and
// fails when git sees a difference (rust/golden/README.md).
tasks.register<JavaExec>("golden") {
    description = "Writes the golden corpus to rust/golden."
    group = "verification"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set(application.mainClass)
    val out = rootProject.file("../rust/golden")
    val fixtures = project(":core").file("src/testFixtures/resources")
    args("golden", out.path, "--fixtures", fixtures.path)
    jvmArgs("-Duser.timezone=Europe/London", "-Duser.language=en", "-Duser.country=GB", "-Dfile.encoding=UTF-8")
    workingDir = rootDir
}

// The API script launches the test JVM directly so it owns the process and its lifetime.
tasks.register("apiClasspath") {
    val runtime = sourceSets["test"].runtimeClasspath
    dependsOn(runtime)
    doLast { println(runtime.asPath) }
}
