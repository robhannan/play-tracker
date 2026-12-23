// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.Response
import io.github.robhannan.playtracker.core.art.ArtUrls
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Only for explicit PNG exports. Some art hosts allow display but not canvas access.
 * Stream the game's stored raster image without caching it or decoding it on the SHIELD. */
object ReplayCover {
    private const val LIMIT = 5 * 1024 * 1024

    /** Test seam (WP16 R5c's differential): opens the connection for a normalised address (always https). */
    @Volatile var connect: (String) -> java.net.HttpURLConnection = { URL(it).openConnection() as HttpsURLConnection }

    fun get(src: String?): Response? {
        val url = ArtUrls.normalize(src) ?: return null
        val conn = connect(url)
        var streaming = false
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            if (conn.responseCode != 200 || conn.contentLengthLong > LIMIT) return null
            val type = conn.contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type == null || type !in listOf("image/png", "image/jpeg", "image/webp", "image/avif", "image/gif")) return null
            val input = conn.inputStream
            streaming = true
            return Response(200, "", type, listOf("X-Content-Type-Options" to "nosniff"), stream = { out ->
                try {
                    input.use {
                        val buffer = ByteArray(16384)
                        var left = LIMIT
                        while (left > 0) {
                            val count = it.read(buffer, 0, minOf(left, buffer.size))
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            left -= count
                        }
                    }
                } finally { conn.disconnect() }
            })
        } catch (_: IOException) {
            return null
        } finally {
            if (!streaming) conn.disconnect()
        }
    }
}
