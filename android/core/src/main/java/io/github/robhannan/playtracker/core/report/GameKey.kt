// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * The address of a game's detail page: `/game/<source>%7C<source_game_id>`, one of the game's source keys (the same `source|id` pair the
 * report's buttons send), percent-encoded. Derived game ids are 1..n and can shift on a rebuild; a source key does not, and the page
 * resolves it through `game_aliases` to whatever game that key belongs to now. Any key of a game works, so a link made before a merge or
 * split still opens (the game that key is in today).
 */
object GameKey {
    const val ACHIEVEMENTS = "/achievements"
    const val PREFIX = "/game/"
    private const val MAX_PART = 200
    private val SOURCE = Regex("[A-Za-z0-9:_.-]{1,64}")

    /** The key the report links with: the smallest of the game's keys, so the choice does not depend on list order. */
    fun linkKey(g: ReportGame): KeyRef? = g.keys.minWithOrNull(compareBy({ it.source }, { it.sourceGameId }))?.ref

    fun href(k: KeyRef): String = PREFIX + encode(k.source + "|" + k.sourceGameId)

    /** The link of [g]'s page, or null when it has no keys (such a game cannot be opened). */
    fun href(g: ReportGame): String? = linkKey(g)?.let(::href)

    /** Percent-encodes every UTF-8 byte except the RFC 3986 unreserved characters. */
    fun encode(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if ((c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) || (c in '0'.code..'9'.code) || c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code) {
                sb.append(c.toChar())
            } else {
                sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
            }
        }
        return sb.toString()
    }

    /** The key named by a request path (query already removed), or null if it is not a well-formed `/game/<key>`. */
    fun parsePath(path: String): KeyRef? {
        if (!path.startsWith(PREFIX)) return null
        val raw = path.substring(PREFIX.length)
        if (raw.isEmpty() || raw.length > 4 * MAX_PART * 3) return null
        val bytes = java.io.ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '%' -> {
                    if (i + 2 >= raw.length) return null
                    val hi = Character.digit(raw[i + 1], 16)
                    val lo = Character.digit(raw[i + 2], 16)
                    if (hi < 0 || lo < 0) return null
                    bytes.write(hi * 16 + lo)
                    i += 3
                }
                c == '/' || c.code < 0x21 || c.code > 0x7E -> return null   // a second segment, a control or space, or raw non-ASCII
                else -> { bytes.write(c.code); i++ }
            }
        }
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (e: CharacterCodingException) {
            return null
        }
        val bar = text.indexOf('|')
        if (bar <= 0) return null
        val source = text.substring(0, bar)
        val id = text.substring(bar + 1)
        if (!SOURCE.matches(source) || id.isEmpty() || id.length > MAX_PART || id.any { it.isISOControl() }) return null
        return KeyRef(source, id)
    }
}
