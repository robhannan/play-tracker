// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

import io.github.robhannan.playtracker.core.Observation
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** A source's id for a game (Steam appid, PSN titleId, Mac bundle id …). All platforms of one Steam appid share one key. */
data class GameKey(val source: String, val sourceGameId: String)

/**
 * What derive knows about one [GameKey]. [exactGroup] links keys the source itself says are one game (PSN `concept.id`, as
 * `psn:concept:<id>`); keys with the same value merge with how = `exact`.
 */
data class GameInfo(val key: GameKey, val name: String?, val firstSeen: String, val exactGroup: String?)

data class GameRow(val id: Int, val name: String)
data class AliasRow(val source: String, val sourceGameId: String, val gameId: Int, val how: String)

class Resolution(val games: List<GameRow>, val aliases: List<AliasRow>, val gameOf: Map<GameKey, Int>)

/**
 * Canonical games (no `android.*`). Rules, in this order of authority:
 *  1. user decisions (`alias` observations, see [parseDecision]) override everything;
 *  2. exact links (same key, which covers Steam deck/mac/steam; `exactGroup`, which covers PS4/PS5 and regional PSN titleIds);
 *  3. equal normalised names ([normalise]), merged automatically and tagged `name`. Nothing fuzzy.
 *
 * Game ids: groups are numbered 1.. in the order of their earliest-seen member (first observation time, then source, then
 * id), so a rebuild over the same observations gives the same ids and new games append.
 */
object Games {
    const val EXACT = "exact"
    const val NAME = "name"
    const val USER = "user"

    // ---- name normalisation ----

    // Keep the original title on the source. Strip only a recognised trailing platform tag,
    // preserving spelling, subtitles and edition names in the display title.
    private const val PC = """PC|Windows(?: PC)?|Win(?:dows)? ?(?:10|11)"""
    private const val PS = """PS4\s*(?:and|&|/)\s*PS5|PS[45]|PlayStation [45]"""
    private const val CONSOLE = """Xbox(?: 360| One| Series X[|/]S)?|$PS|PS3|PlayStation 3|Nintendo Switch(?: 2)?"""
    private const val TAG = """(?:$PC|$CONSOLE|Switch(?: 2)?|Mac|macOS|Linux|Android|iOS)"""
    private val platformSuffix = Regex(
        """(?:\s*(?:\($TAG\)|\[$TAG\])|\s+(?:[-–—:]\s*|for )$TAG|\s+(?:PC|$PS|Xbox 360|Xbox One|Xbox Series X[|/]S))$""",
        RegexOption.IGNORE_CASE,
    )
    private val pcSuffix = Regex("""(?:$PC)[)\]]?$""", RegexOption.IGNORE_CASE)

    /** [title] without a recognised trailing platform tag: the name a merged game shows. */
    fun genericTitle(title: String): String {
        val base = platformSuffix.replace(title, "").trimEnd()
        return base.takeIf { it.any(Char::isLetterOrDigit) } ?: title
    }

    fun pcTitle(title: String?): Boolean {
        val suffix = title?.trimEnd()?.let(platformSuffix::find) ?: return false
        return pcSuffix.containsMatchIn(suffix.value)
    }

    /**
     * The key two names must share to merge by name; null when nothing is left to compare. Steps: drop ™ ® ©, fold accents and
     * width variants, lower-case, "&" becomes "and", apostrophes vanish, every other non-letter/digit is a space; then trailing
     * platform and edition phrases ([SUFFIXES]) are stripped repeatedly. Anything else stays, so "X" and "X Remastered" (or
     * "X 2", "X: Subtitle") never merge, while "X Remastered" and "X Remastered" (equal names anyway) do.
     */
    fun normalise(name: String?): String? {
        if (name == null) return null
        var s = MARKS.replace(genericTitle(name.trim()), "")
        s = COMBINING.replace(Normalizer.normalize(s, Normalizer.Form.NFKD), "")
        s = APOSTROPHES.replace(s.lowercase(Locale.ROOT).replace("&", " and "), "")
        val tokens = s.split(SEPARATORS).filter { it.isNotEmpty() }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            for (suffix in SUFFIXES) {
                if (tokens.size > suffix.size && tokens.subList(tokens.size - suffix.size, tokens.size) == suffix) {
                    repeat(suffix.size) { tokens.removeAt(tokens.size - 1) }
                    if (tokens.size > 1 && tokens.last() == "for") tokens.removeAt(tokens.size - 1)
                    changed = true
                    break
                }
            }
        }
        return tokens.joinToString(" ").ifEmpty { null }
    }

    private val MARKS = Regex("[\u2122\u00AE\u00A9\u2120]")
    private val COMBINING = Regex("\\p{M}+")
    private val APOSTROPHES = Regex("['\u2018\u2019\u02BC`]")
    private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

    private val SUFFIXES: List<List<String>> = listOf(
        "ps4 and ps5 edition", "ps4 and ps5 version", "ps4 and ps5", "ps4 ps5 edition", "ps4 ps5",
        "digital deluxe edition", "nintendo switch 2 edition", "nintendo switch edition", "switch 2 edition", "switch edition",
        "deluxe edition", "standard edition", "digital edition", "premium edition", "ultimate edition",
        "ps5 edition", "ps4 edition", "ps5 version", "ps4 version", "playstation 5", "playstation 4", "ps5", "ps4",
    ).map { it.split(' ') }.sortedByDescending { it.size }

    /**
     * The name [g] merges by. The EA app tags its original releases with their year ("Mass Effect 2 (2010)") to set them apart
     * from remasters it sells, so for EA games that tag is dropped and they meet the same game from other platforms. Only for
     * EA: elsewhere a year tag is what tells a remake from the original ("DOOM (1993)" against "DOOM"), so it must stay.
     */
    internal fun matchName(g: GameInfo): String? =
        if (g.key.source == EA) g.name?.let { EA_YEAR.replace(it, "").ifBlank { it } } else g.name

    private const val EA = "ea"
    private val EA_YEAR = Regex("""\s*\((?:19|20)\d\d\)\s*$""")

    // ---- user decisions ----

    /**
     * An `alias` observation's payload: `{"action": "merge"|"split", "a": {"source", "source_game_id"}, "b": {...}}`.
     * `merge` needs a and b (join their games; confirming a name merge is a merge of the two keys); `split` needs a only (detach
     * a from every automatic and earlier user link; it becomes a game of its own). `reset` (added in WP9) needs a only: forget every
     * earlier user decision about a (merges, splits and primary), so the automatic rules apply to it again. `primary` needs a only:
     * the game a belongs to takes its name from a instead of from its earliest-seen key; it changes no grouping, and among the keys
     * of one game the latest primary decision wins. Null when it isn't one of these.
     */
    class Decision(val merge: Boolean, val a: GameKey, val b: GameKey?, val reset: Boolean = false, val primary: Boolean = false)

    fun parseDecision(p: JSONObject): Decision? {
        fun key(o: Any?): GameKey? {
            val j = o as? JSONObject ?: return null
            val s = j.opt("source") as? String
            val id = j.opt("source_game_id") as? String
            return if (s.isNullOrEmpty() || id.isNullOrEmpty()) null else GameKey(s, id)
        }
        val a = key(p.opt("a")) ?: return null
        return when (p.opt("action")) {
            "merge" -> key(p.opt("b"))?.takeIf { it != a }?.let { Decision(true, a, it) }
            "split" -> Decision(false, a, null)
            "reset" -> Decision(false, a, null, reset = true)
            "primary" -> Decision(false, a, null, primary = true)
            else -> null
        }
    }

    // ---- grouping ----

    private class UnionFind(n: Int) {
        private val parent = IntArray(n) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; var c = x; while (parent[c] != r) { val nx = parent[c]; parent[c] = r; c = nx }; return r }
        fun union(a: Int, b: Int) { val ra = find(a); val rb = find(b); if (ra != rb) { if (ra < rb) parent[rb] = ra else parent[ra] = rb } }
    }

    /** [aliasObservations] are `alias` observations in any order; they are applied by observed_at, so the latest word wins. */
    fun resolve(infos: List<GameInfo>, aliasObservations: List<Observation>, log: (String) -> Unit = {}): Resolution {
        val sorted = infos.sortedWith(compareBy({ it.firstSeen }, { it.key.source }, { it.key.sourceGameId }))
        val index = HashMap<GameKey, Int>(sorted.size * 2)
        sorted.forEachIndexed { i, g -> index[g.key] = i }

        // User decisions in time order (ties by payload text so the result never depends on input order).
        val edges = LinkedHashSet<Pair<Int, Int>>()
        val detached = HashSet<Int>()
        val primaryAt = HashMap<Int, Int>()   // key index -> position of its latest primary decision
        val decisions = aliasObservations.sortedWith(compareBy({ it.observedAt }, { it.payload.toString() }))
        for ((n, o) in decisions.withIndex()) {
            val d = parseDecision(o.payload)
            if (d == null) { log("alias ignored: unrecognised payload"); continue }
            val a = index[d.a]
            val b = d.b?.let { index[it] }
            if (a == null || (d.merge && b == null)) { log("alias ignored: unknown game"); continue }
            if (d.merge) edges.add(minOf(a, b!!) to maxOf(a, b))
            else if (d.primary) primaryAt[a] = n
            else if (d.reset) { edges.removeAll { it.first == a || it.second == a }; detached.remove(a); primaryAt.remove(a) }
            else { edges.removeAll { it.first == a || it.second == a }; detached.add(a) }
        }
        val userKeys = HashSet<Int>().apply { edges.forEach { add(it.first); add(it.second) }; addAll(detached) }

        val exact = UnionFind(sorted.size)
        val all = UnionFind(sorted.size)
        val byGroup = HashMap<String, Int>()
        val byName = HashMap<String, Int>()
        sorted.forEachIndexed { i, g ->
            if (i in detached) return@forEachIndexed
            g.exactGroup?.let { gr -> byGroup[gr]?.let { exact.union(it, i); all.union(it, i) } ?: run { byGroup[gr] = i } }
            normalise(matchName(g))?.let { n -> byName[n]?.let { all.union(it, i) } ?: run { byName[n] = i } }
        }
        for ((a, b) in edges) all.union(a, b)

        // Number the groups by their smallest member index (the earliest seen).
        val gameIdOfRoot = HashMap<Int, Int>()
        val firstOfGroup = ArrayList<Int>()
        val gameIds = IntArray(sorted.size)
        for (i in sorted.indices) {
            val r = all.find(i)
            val id = gameIdOfRoot.getOrPut(r) { firstOfGroup.add(i); firstOfGroup.size }
            gameIds[i] = id
        }
        val names = arrayOfNulls<String>(firstOfGroup.size + 1)
        fun nameOf(i: Int) = sorted[i].name?.trim()?.let { if (i in detached) it else genericTitle(it) }?.ifEmpty { null }
        for (i in sorted.indices) {
            val n = nameOf(i)
            if (names[gameIds[i]] == null && n != null) names[gameIds[i]] = n
        }
        // A primary decision names its game: the latest one among the game's keys whose key has a name.
        val primaryOf = HashMap<Int, Pair<Int, String>>()
        for ((i, at) in primaryAt) {
            val n = nameOf(i) ?: continue
            val g = gameIds[i]
            if ((primaryOf[g]?.first ?: -1) < at) primaryOf[g] = at to n
        }
        for ((g, p) in primaryOf) names[g] = p.second
        val games = firstOfGroup.mapIndexed { n, first -> GameRow(n + 1, names[n + 1] ?: sorted[first].key.sourceGameId) }
        val aliases = sorted.mapIndexed { i, g ->
            val first = firstOfGroup[gameIds[i] - 1]
            val how = when {
                i in userKeys -> USER
                exact.find(i) == exact.find(first) -> EXACT
                else -> NAME
            }
            AliasRow(g.key.source, g.key.sourceGameId, gameIds[i], how)
        }.sortedWith(compareBy({ it.source }, { it.sourceGameId }))
        return Resolution(games, aliases, sorted.indices.associate { sorted[it].key to gameIds[it] })
    }
}
