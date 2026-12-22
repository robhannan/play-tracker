package io.github.robhannan.playtracker.core

import java.io.File

/**
 * A main source file of the Kotlin build, by its path below the package root `io/github/robhannan/playtracker/` (`core/db/Db.kt`, `android/CollectJob.kt`,
 * `core/report/Html.kt`), or null. Tests run with their module as the working directory (`android/core` or `android/app`), or from
 * `android/` in an IDE, and `core/` and `android/` live in different modules, so every module's `src/main/java` is searched.
 */
fun sourceFile(rel: String): File? =
    listOf("src/main/java", "../core/src/main/java", "../app/src/main/java", "core/src/main/java", "app/src/main/java")
        .map { File("$it/io/github/robhannan/playtracker/$rel") }.firstOrNull { it.isFile }

/** The text of [sourceFile]; fails the test when it is missing. */
fun sourceText(rel: String): String = (sourceFile(rel) ?: throw AssertionError("source not found: $rel")).readText()
