package io.github.robhannan.playtracker.android

import android.content.Context
import io.github.robhannan.playtracker.core.ArtBlob
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.report.KeyRef
import java.io.File

/** The cached images in `files/art/`. Serving touches a file's modified time (at most hourly) so eviction can drop the least recently shown. */
object ArtStore {
    private const val TOUCH_AFTER_MS = 3_600_000L

    fun dir(c: Context): File = File(c.filesDir, "art").also { it.mkdirs() }

    fun read(c: Context, key: KeyRef, role: ArtRole): ArtBlob? {
        val name = Db.get(c).artFile(key.source, key.sourceGameId, role) ?: return null
        if (name.contains('/') || name.contains("..")) return null
        val f = File(dir(c), name)
        val bytes = try { f.readBytes() } catch (e: java.io.IOException) { return null }
        if (System.currentTimeMillis() - f.lastModified() > TOUCH_AFTER_MS) f.setLastModified(System.currentTimeMillis())
        return ArtBlob(bytes, role.contentType)
    }
}
