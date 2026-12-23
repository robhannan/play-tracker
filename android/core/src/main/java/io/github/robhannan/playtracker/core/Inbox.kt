// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core

/**
 * The inbox file format: `files/inbox/<key>` holds the plaintext value pushed by tools/push-secret; the app encrypts it
 * to `files/secrets/<key>.enc` and deletes the file. Rules live here so they are tested on the Mac, and so
 * tools/push-secret can apply the same key check.
 */
object Inbox {
    const val MAX_VALUE_BYTES = 16 * 1024
    private val KEY = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

    /** Lowercase letters, digits, dot, dash, underscore; starts alphanumeric; 1 to 64 chars; no `..`; no trailing dot. */
    fun isValidKey(name: String): Boolean = KEY.matches(name) && !name.contains("..") && !name.endsWith(".")

    /** A file still being written by push-secret (dot-prefixed temp name). Leave it alone. */
    fun isInProgress(name: String): Boolean = name.startsWith(".")

    /**
     * Bytes pushed on stdin to the secret's value: UTF-8, one trailing newline (`\n` or `\r\n`) removed because
     * `echo value | push-secret` adds it, nothing else trimmed. Null when empty, too big or not valid UTF-8.
     */
    fun parseValue(bytes: ByteArray): String? {
        var end = bytes.size
        if (end > 0 && bytes[end - 1] == '\n'.code.toByte()) {
            end--
            if (end > 0 && bytes[end - 1] == '\r'.code.toByte()) end--
        }
        if (end == 0 || end > MAX_VALUE_BYTES) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes, 0, end)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    class Plan(val ingest: List<String>, val discard: List<String>, val skip: List<String>)

    /** Splits directory entries into ones to ingest, ones to delete unread (bad names), and ones to leave (in progress). */
    fun plan(names: List<String>): Plan {
        val ingest = mutableListOf<String>()
        val discard = mutableListOf<String>()
        val skip = mutableListOf<String>()
        for (n in names.sorted()) when {
            isInProgress(n) -> skip += n
            isValidKey(n) -> ingest += n
            else -> discard += n
        }
        return Plan(ingest, discard, skip)
    }
}
