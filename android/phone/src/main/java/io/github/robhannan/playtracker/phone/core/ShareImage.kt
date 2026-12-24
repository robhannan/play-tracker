package io.github.robhannan.playtracker.phone.core

import java.util.Base64

/**
 * The image the report's game page hands to the app to share or save (its share card, `share-card.ts`): a WebView has no `navigator.share`
 * and ignores `<a download>` of a blob, so the page passes the image's bytes as base64 to the report screen's bridge. Everything that comes
 * from the page is checked here: only a JPEG or PNG, at most [MAX_BYTES], under a file name made of plain characters.
 */
object ShareImage {
    const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_NAME = 60

    class Image(val bytes: ByteArray, val mime: String, val fileName: String)

    /** The image in [base64] named after [name], or null when it is not a JPEG or PNG of a sensible size. */
    fun parse(base64: String?, name: String?): Image? {
        if (base64.isNullOrEmpty() || base64.length > (MAX_BYTES / 3 + 1) * 4) return null
        val bytes = runCatching { Base64.getDecoder().decode(base64) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val (mime, ext) = when {
            bytes.startsWith(JPEG) -> "image/jpeg" to ".jpg"
            bytes.startsWith(PNG) -> "image/png" to ".png"
            else -> return null
        }
        return Image(bytes, mime, baseName(name) + ext)
    }

    /** [name] without its extension, cut to letters, digits, `-` and `_` (runs of anything else become one `-`); "Playd" when nothing is left. */
    fun baseName(name: String?): String {
        val stem = name.orEmpty().substringBeforeLast('.')
        val safe = stem.replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(MAX_NAME).trim('-')
        return safe.ifEmpty { "Playd" }
    }

    /** Whether [fileName] is one [parse] could have made: the share provider serves nothing else. */
    fun isSafeFileName(fileName: String): Boolean = Regex("[A-Za-z0-9_-]{1,$MAX_NAME}\\.(jpg|png)").matches(fileName)

    fun mimeOf(fileName: String): String? = when {
        fileName.endsWith(".jpg") -> "image/jpeg"
        fileName.endsWith(".png") -> "image/png"
        else -> null
    }

    private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
}
