package io.github.robhannan.playtracker.server.golden

import io.github.robhannan.playtracker.core.Observation
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Modifier
import java.time.Instant
import java.time.LocalDate

/**
 * The golden corpus's JSON (WP16 R0): one canonical text for a value, whatever map order org.json used, so the files are the same bytes on every run and
 * machine. Objects have their keys sorted, numbers are written as Kotlin prints them, and strings escape only what JSON requires (plus U+2028/9), so
 * non-ASCII text stays readable. Readers compare the files parsed (README), not as text.
 */
object GoldenJson {
    /** [v] as canonical JSON: [indent] spaces a level, or one line when 0. */
    fun write(v: Any?, indent: Int = 2): String = StringBuilder().also { emit(it, plain(v), indent, 0) }.toString()

    /** One line per value: JSON Lines. */
    fun lines(rows: List<Any?>): String = rows.joinToString("") { write(it, 0) + "\n" }

    /** An observation in the receiver's wire shape ([Observation.toJson]). */
    fun observation(o: Observation): Map<String, Any?> = plain(o.toJson()) as Map<String, Any?>

    /**
     * [v] as plain maps, lists, strings, numbers, booleans and nulls. org.json values are unwrapped, enums become their name, times their ISO text, and other
     * objects (the parsers' data classes) become a map of their fields, read by reflection: Kotlin property names, declaration order irrelevant (keys are sorted).
     * Static, synthetic and `$`-named fields (lazy delegates, companions) are left out. A Kotlin `object` gives `{"object": "<simple name>"}`.
     */
    fun plain(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is String, is Boolean -> v
        is Int, is Long, is Short, is Byte -> (v as Number).toLong()
        is Double, is Float -> (v as Number).toDouble()
        is java.math.BigDecimal, is java.math.BigInteger -> v
        is Char -> v.toString()
        is Enum<*> -> v.name
        is Instant, is LocalDate, is java.time.ZoneId -> v.toString()
        is JSONObject -> v.keys().asSequence().associateWith { plain(v.opt(it)) }.toSortedMap()
        is JSONArray -> (0 until v.length()).map { plain(v.opt(it)) }
        is Map<*, *> -> v.entries.associate { it.key.toString() to plain(it.value) }.toSortedMap()
        is Pair<*, *> -> listOf(plain(v.first), plain(v.second))
        is Triple<*, *, *> -> listOf(plain(v.first), plain(v.second), plain(v.third))
        is Iterable<*> -> v.map { plain(it) }
        is Array<*> -> v.map { plain(it) }
        is IntArray -> v.map { it.toLong() }
        is LongArray -> v.toList()
        is ByteArray -> throw IllegalArgumentException("bytes are not written to the corpus")
        else -> fields(v)
    }

    private fun fields(v: Any): Any {
        val cls = v.javaClass
        val instance = runCatching { cls.getDeclaredField("INSTANCE") }.getOrNull()
        if (instance != null && Modifier.isStatic(instance.modifiers)) return mapOf("object" to cls.simpleName)
        val out = sortedMapOf<String, Any?>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.isSynthetic || f.name.contains('$')) continue
                f.isAccessible = true
                out.putIfAbsent(f.name, plain(f.get(v)))
            }
            c = c.superclass
        }
        return out
    }

    private fun emit(sb: StringBuilder, v: Any?, indent: Int, depth: Int) {
        when (v) {
            null -> sb.append("null")
            is String -> str(sb, v)
            is Boolean -> sb.append(v)
            is Long -> sb.append(v)
            is Double -> {
                require(v.isFinite()) { "not a JSON number: $v" }
                sb.append(if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() + ".0" else v.toString())
            }
            is Number -> sb.append(v.toString())
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                v.entries.sortedBy { it.key as String }.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    nl(sb, indent, depth + 1)
                    str(sb, e.key as String); sb.append(if (indent > 0) ": " else ":")
                    emit(sb, e.value, indent, depth + 1)
                }
                nl(sb, indent, depth); sb.append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append('[')
                v.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    nl(sb, indent, depth + 1)
                    emit(sb, e, indent, depth + 1)
                }
                nl(sb, indent, depth); sb.append(']')
            }
            else -> throw IllegalArgumentException("not plain: ${v.javaClass}")
        }
    }

    private fun nl(sb: StringBuilder, indent: Int, depth: Int) {
        if (indent == 0) return
        sb.append('\n')
        repeat(indent * depth) { sb.append(' ') }
    }

    private fun str(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) when {
            ch == '"' -> sb.append("\\\"")
            ch == '\\' -> sb.append("\\\\")
            ch == '\n' -> sb.append("\\n")
            ch == '\r' -> sb.append("\\r")
            ch == '\t' -> sb.append("\\t")
            ch.code < 0x20 || ch == '\u2028' || ch == '\u2029' -> sb.append("\\u").append("%04x".format(ch.code))
            else -> sb.append(ch)
        }
        sb.append('"')
    }
}
