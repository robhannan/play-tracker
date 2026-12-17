package io.github.robhannan.playtracker.phone.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** core/ must stay testable on the Mac: no `android.*` imports (the glue is in android/). */
class CoreIsPlainKotlinTest {
    @Test fun coreHasNoAndroidImports() {
        val dir = File("src/main/java/io/github/robhannan/playtracker/phone/core")
        val files = dir.listFiles { f -> f.name.endsWith(".kt") }.orEmpty()
        assertTrue("core sources found", files.size >= 6)
        for (f in files) assertTrue(f.name, f.readLines().none { it.startsWith("import android.") || it.startsWith("import androidx.") })
    }
}
