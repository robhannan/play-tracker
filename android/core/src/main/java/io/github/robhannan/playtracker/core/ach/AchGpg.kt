// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.iso
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Google Play Games achievements (WP14 part B), as the Mac pushes them to `POST /v1/gpg` (no `android.*`). The credential (an Android master token) stays in
 * the Mac Keychain; `tools/gpg.ts push` fetches and sends this normalised payload (any field may be null; `xp` is a string; only **unlocked** achievements
 * are listed, a game's `total` gives the count):
 *
 * ```
 * {"player_id","gamer_tag","fetched_at",
 *  "games":[{"app_id","package","name","last_played","unlocked","total","icon"}],
 *  "achievements":[{"app_id","package","id","unlocked_at","xp","name","description","icon","rarity"}]}
 * ```
 *
 * Everything is keyed `('android', <package>)`, the key of the phone app's sessions (WP14 part A), so both land on one game. A game or achievement with no usable
 * package (the payload's own, or its game's through `app_id` in the same payload) is skipped and counted, never guessed. `player_id` and `gamer_tag` are not
 * read or stored.
 */
object AchGpg {
    /** The key's source and platform (the phone app's). */
    const val SOURCE = "android"

    /** The `runs` row's source: the Sources card's "Google Play Games". */
    const val RUN_SOURCE = "gpg"

    const val MAX_GAMES = 2000
    const val MAX_ACHIEVEMENTS = 20000

    /** An Android application id: two or more dot-separated segments of letters, digits and `_`, each starting with a letter. */
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    /** Short enough that `gpg:<package>:<time>` stays within [Observation.MAX_KEY] (a restore checks it). */
    private const val MAX_PACKAGE = 200
    private const val MAX_ACH_ID = 128

    /**
     * What a payload holds. [rows] one per game with achievements, [items] the unlocked achievements, [totals] one `total` observation per game with a
     * last-played time (minutes unknown, see [totalObservation]); [games] and [achievements] count what was accepted, [skipped] what was left out (no package,
     * no id or name, a duplicate).
     */
    class Parsed(val rows: List<AchRow>, val items: List<AchItem>, val totals: List<Observation>, val games: Int, val achievements: Int, val skipped: Int)

    fun packageOf(v: Any?): String? = (v as? String)?.trim()?.takeIf { it.length <= MAX_PACKAGE && PACKAGE.matches(it) }

    private fun str(o: JSONObject, k: String): String? = (o.opt(k) as? String)?.takeIf { it.isNotBlank() }

    /** A count given as a number or a numeric string; null otherwise or when negative. */
    private fun count(v: Any?): Int? = when (v) {
        is Number -> v.toDouble().takeIf { !it.isNaN() && it >= 0 && it <= Int.MAX_VALUE }?.toInt()
        is String -> v.trim().toIntOrNull()?.takeIf { it >= 0 }
        else -> null
    }

    /** An ISO time as whole-second UTC (`…Z`), or null when absent or not a time. */
    fun time(v: Any?): String? {
        val s = (v as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try { Instant.parse(s).iso() } catch (e: DateTimeParseException) { null }
    }

    private fun clip(s: String?, n: Int): String? = s?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.length <= n) it else it.take(n) }

    /** Throws [InvalidObservation] (a safe message, no values) for a body that is not the payload or is over the caps. */
    fun parse(body: String, now: Instant): Parsed {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw InvalidObservation("body is not a JSON object") }
        val games = root.opt("games").let { if (it == null || it == JSONObject.NULL) JSONArray() else it as? JSONArray ?: throw InvalidObservation("games must be an array") }
        val achs = root.opt("achievements").let { if (it == null || it == JSONObject.NULL) JSONArray() else it as? JSONArray ?: throw InvalidObservation("achievements must be an array") }
        if (games.length() > MAX_GAMES) throw InvalidObservation("too many games")
        if (achs.length() > MAX_ACHIEVEMENTS) throw InvalidObservation("too many achievements")
        val fetchedAt = time(root.opt("fetched_at")) ?: now.iso()
        val at = now.iso()
        var skipped = 0

        class G(val pkg: String, val name: String?, val lastPlayed: String?, val unlocked: Int?, val total: Int?)
        val byPkg = LinkedHashMap<String, G>()
        val pkgOfApp = HashMap<String, String>()
        for (i in 0 until games.length()) {
            val g = games.opt(i) as? JSONObject
            val pkg = g?.let { packageOf(it.opt("package")) }
            if (g == null || pkg == null || pkg in byPkg) { skipped++; continue }
            byPkg[pkg] = G(pkg, clip(str(g, "name"), Observation.MAX_FIELD), time(g.opt("last_played")), count(g.opt("unlocked")), count(g.opt("total")))
            (g.opt("app_id") as? String ?: (g.opt("app_id") as? Number)?.toLong()?.toString())?.trim()?.takeIf { it.isNotEmpty() }?.let { pkgOfApp.putIfAbsent(it, pkg) }
        }

        val items = LinkedHashMap<Pair<String, String>, AchItem>()
        val xp = HashMap<String, Long>()
        val lastUnlock = HashMap<String, String>()
        for (i in 0 until achs.length()) {
            val a = achs.opt(i) as? JSONObject
            if (a == null) { skipped++; continue }
            val app = (a.opt("app_id") as? String ?: (a.opt("app_id") as? Number)?.toLong()?.toString())?.trim()
            val pkg = packageOf(a.opt("package")) ?: app?.let { pkgOfApp[it] }
            val id = str(a, "id")?.trim()?.takeIf { it.length <= MAX_ACH_ID }
            val name = AchItems.name(a.opt("name") as? String)
            if (pkg == null || id == null || name == null || (pkg to id) in items) { skipped++; continue }
            val unlockedAt = time(a.opt("unlocked_at"))
            items[pkg to id] = AchItem(
                SOURCE, pkg, id, name, AchItems.desc(a.opt("description") as? String), earned = true, earnedAt = unlockedAt,
                rarity = AchItems.percent(a.opt("rarity")), hidden = false, group = null, fetchedAt = at, icon = ArtUrls.icon(a.opt("icon") as? String),
            )
            count(a.opt("xp"))?.let { xp.merge(pkg, it.toLong(), Long::plus) }
            if (unlockedAt != null) lastUnlock.merge(pkg, unlockedAt) { x, y -> maxOf(x, y) }
        }

        val listed = items.keys.groupingBy { it.first }.eachCount()
        val rows = ArrayList<AchRow>()
        val totals = ArrayList<Observation>()
        for (g in byPkg.values) {
            val earned = g.unlocked ?: listed[g.pkg] ?: 0
            val total = g.total?.takeIf { it > 0 && it >= earned }
            if (total != null || earned > 0) {
                val detail = xp[g.pkg]?.let { JSONObject().put("xp", it) }
                rows.add(AchRow(SOURCE, g.pkg, earned, total, lastUnlock = lastUnlock[g.pkg], detail = detail, fetchedAt = at))
            }
            totalObservation(g.pkg, g.name, g.lastPlayed, fetchedAt)?.let(totals::add)
        }
        return Parsed(rows, items.values.toList(), totals, byPkg.size, items.size, skipped)
    }

    /**
     * "Played on [lastPlayed]", how long unknown: a `total` of the phone's series (`android`/`android`) with `minutes` null, exactly as Xbox titles without
     * `MinutesPlayed` (decision 7). Derive takes the first one as a lifetime of unknown minutes (never 0) and a later one with a newer `last_played` as a
     * marker day (0 minutes, `minutes_known` 0, basis `delta`), which the phone's `sessions` days outrank on the same date. No minutes and no known play day
     * are ever made from it. Dedupe key `gpg:<package>:<last_played>`, so a daily push with nothing new stores nothing.
     */
    fun totalObservation(pkg: String, name: String?, lastPlayed: String?, observedAt: String): Observation? {
        if (lastPlayed == null) return null
        return Observation(
            SOURCE, Kind.TOTAL, observedAt, pkg, name, SOURCE,
            JSONObject().put("minutes", JSONObject.NULL).put("last_played", lastPlayed).put("first_played", JSONObject.NULL),
            "gpg:$pkg:$lastPlayed",
        )
    }
}
