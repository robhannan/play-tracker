package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.StoryCoverage
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The entry point of `tools/story-coverage`: does nothing unless STORY_COVERAGE_IN (a JSON file the tool built from a pulled database, outside the repo) is set.
 * Writes the report to STORY_COVERAGE_OUT (also outside the repo); the tool prints it to the terminal and deletes both files.
 */
class StoryCoverageRunTest {
    @Test fun run() {
        val inp = System.getenv("STORY_COVERAGE_IN")
        assumeTrue(inp != null && File(inp).exists())
        val out = System.getenv("STORY_COVERAGE_OUT") ?: error("STORY_COVERAGE_OUT is not set")
        File(out).writeText(StoryCoverage.report(JSONObject(File(inp!!).readText())))
    }
}
