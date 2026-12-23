// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.iso
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

/**
 * Steam achievements (official Web API, no `android.*`): `ISteamUserStats/GetPlayerAchievements/v1?key&steamid&appid&format=json` ->
 * `{"playerstats":{"steamID":"…","gameName":"…","achievements":[{"apiname":"ACH_X","achieved":1,"unlocktime":1700000000}, …],"success":true}}`.
 * The list holds every achievement of the game with `achieved` 0 or 1, so the total is the list size and no schema call is needed (names are not wanted).
 * A game without achievements answers HTTP 400 `{"playerstats":{"error":"Requested app has no stats","success":false}}` (or `success:true` with no list);
 * a profile whose game details are private answers 403 `Profile is not public`.
 *
 * What is asked (decision 2026-12-15: after the first seeding only games played since the last look): [plan]. State (`source_state` row [STATE]):
 * `{"g": {"<appid>": {"s": "ok"|"none"|"err", "m": playMinutesAtFetch, "lp": lastPlayedAtFetch, "t": fetchedEpoch, "r": 1?, "f": failures?}}}`.
 * "Dirty" = the game's play state (the Steam source's own `games` state) differs from what it was when the entry was written, so there is nothing to
 * remember between runs and a run that ran out of requests simply picks the rest up next time.
 */
object SteamAch {
    const val SOURCE = "steam"
    const val STATE = "ach:steam"
    /** A key that keeps failing for another reason (not "no stats") is left alone after this many tries, until the game's play changes. */
    const val MAX_FAILURES = 3
    const val GAP_MS = 250L

    sealed class Reply {
        class Ok(val earned: Int, val total: Int, val lastUnlock: Long?, val items: List<AchItem> = emptyList()) : Reply()
        object NoStats : Reply()
        object Private : Reply()
        class Failed(val status: Int) : Reply()
    }

    /** Reads a response. [status] is the HTTP status (the error answers are 4xx with a JSON body that still says why). */
    fun parse(status: Int, body: String, appId: String? = null, at: String = ""): Reply {
        val ps = try { JSONObject(body).optJSONObject("playerstats") } catch (e: JSONException) { null }
        val err = ps?.optString("error", "").orEmpty()
        if (err.contains("no stats", ignoreCase = true)) return Reply.NoStats
        if (err.contains("not public", ignoreCase = true)) return Reply.Private
        if (status !in 200..299 || ps == null) return Reply.Failed(status)
        if (ps.optBoolean("success", true) == false) return Reply.Failed(status)
        val arr = ps.optJSONArray("achievements") ?: return Reply.NoStats
        if (arr.length() == 0) return Reply.NoStats
        var earned = 0
        var last = 0L
        val items = ArrayList<AchItem>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val done = a.optInt("achieved", 0) == 1
            if (done) {
                earned++
                last = maxOf(last, a.optLong("unlocktime", 0L))
            }
            if (appId != null) {
                val id = a.optString("apiname", "").ifEmpty { continue }
                val desc = AchItems.desc(a.optString("description", ""))
                val t = a.optLong("unlocktime", 0L)
                // Steam leaves the description empty for a hidden achievement until it is earned.
                items.add(AchItem(SOURCE, appId, id, AchItems.name(a.optString("name", "")) ?: id, desc, done, if (done && t > 0) Instant.ofEpochSecond(t).iso() else null, null, desc == null, null, at))
            }
        }
        return Reply.Ok(earned, arr.length(), last.takeIf { it > 0 }, items)
    }

    private class Play(val appid: Long, val minutes: Int, val lp: Long)

    private fun plays(playState: JSONObject?): List<Play> {
        val g = playState?.optJSONObject("games") ?: return emptyList()
        return g.keys().asSequence().mapNotNull { k ->
            val id = k.toLongOrNull() ?: return@mapNotNull null
            val p = g.optJSONObject(k) ?: return@mapNotNull null
            Play(id, p.optInt("steam", 0) + p.optInt("deck", 0) + p.optInt("mac", 0), p.optLong("lp", 0L))
        }.toList()
    }

    /**
     * Which games to ask about this run, at most [max], in this order: (1) games flagged `r` for one re-check (played last time; an offline Deck session
     * can sync late), (2) dirty games (play changed since their entry), (3) games whose last try failed, under [MAX_FAILURES], (4) the seed: games with
     * play that were never asked, most recently played first. Games with no play are never asked. A game with a "none" entry is asked again only when
     * dirty, so a game without achievements costs one request ever.
     */
    fun plan(playState: JSONObject?, state: JSONObject?, max: Int): List<Long> {
        val g = state?.optJSONObject("g")
        val byId = plays(playState).filter { it.minutes > 0 }.associateBy { it.appid }
        val newestFirst = compareByDescending<Play> { it.lp }.thenByDescending { it.minutes }.thenBy { it.appid }
        val recheck = ArrayList<Play>(); val dirty = ArrayList<Play>(); val retry = ArrayList<Play>(); val seed = ArrayList<Play>()
        for (p in byId.values) {
            val e = g?.optJSONObject(p.appid.toString())
            when {
                e == null -> seed.add(p)
                e.optInt("m", -1) != p.minutes || e.optLong("lp", -1L) != p.lp -> dirty.add(p)
                e.optInt("r", 0) == 1 -> recheck.add(p)
                e.optString("s") == "err" && e.optInt("f", 0) < MAX_FAILURES -> retry.add(p)
            }
        }
        return (recheck.sortedWith(newestFirst) + dirty.sortedWith(newestFirst) + retry.sortedWith(newestFirst) + seed.sortedWith(newestFirst)).map { it.appid }.take(max)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** `l=english` makes the same answer carry each achievement's name and description (the item fetch of stage 1 of story completion). */
    fun playerUrl(key: String, steamId: String, appId: Long) =
        "https://api.steampowered.com/ISteamUserStats/GetPlayerAchievements/v1/?key=${enc(key)}&steamid=${enc(steamId)}&appid=$appId&l=english&format=json"

    /**
     * Fetches for [plan] within [limits]. Returns rows (status `ok` or `none`) and the new state; [AchOutcome.error] names why it stopped early when that
     * was a problem (private profile, rate limit, network), never a key or URL. [sleep] spaces the requests ([GAP_MS]).
     */
    fun run(
        http: Http, key: String, steamId: String, playState: JSONObject?, state: JSONObject?, limits: AchLimits, now: Instant,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): AchOutcome {
        val picks = plan(playState, state, limits.maxRequests)
        val next = JSONObject(state?.toString() ?: "{}")
        val g = next.optJSONObject("g") ?: JSONObject().also { next.put("g", it) }
        val play = plays(playState).associateBy { it.appid }
        val rows = ArrayList<AchRow>()
        val items = ArrayList<AchItem>()
        var error: String? = null
        val notes = ArrayList<String>()
        for (id in picks) {
            if (!limits.allows()) { notes.add("budget reached"); break }
            val p = play[id] ?: continue
            if (limits.requests > 0) sleep(GAP_MS)
            val url = playerUrl(key, steamId, id)
            val res = http.request(HttpRequest(url, timeoutMs = 8_000))
            val old = g.optJSONObject(id.toString())
            val dirty = old != null && (old.optInt("m", -1) != p.minutes || old.optLong("lp", -1L) != p.lp)
            val reply: AchReply = when (res) {
                is HttpResult.Ok -> { limits.spent(res.body.length); AchReply.Got(parse(res.status, res.body, id.toString(), now.iso())) }
                is HttpResult.Failure -> { limits.spent(res.body.length); AchReply.Got(parse(res.status, res.body)) }
                is HttpResult.RateLimited -> { limits.spent(0); AchReply.Stop("steam achievements rate limited (429)") }
                is HttpResult.NetworkError -> { limits.spent(0); AchReply.Stop("steam achievements network error (${res.what})") }
            }
            if (reply is AchReply.Stop) { error = reply.why; break }
            val at = now.iso()
            fun entry(s: String) = JSONObject().put("s", s).put("m", p.minutes).put("lp", p.lp).put("t", now.epochSecond).also { if (dirty && s != "err") it.put("r", 1) }
            when (val r = (reply as AchReply.Got).r) {
                is Reply.Ok -> {
                    g.put(id.toString(), entry("ok"))
                    rows.add(AchRow(SOURCE, id.toString(), r.earned, r.total, null, null, r.lastUnlock?.let { Instant.ofEpochSecond(it).iso() }, null, at))
                    items.addAll(r.items)
                }
                Reply.NoStats -> {
                    g.put(id.toString(), entry("none"))
                    rows.add(AchRow(SOURCE, id.toString(), 0, 0, null, null, null, null, at, AchStatus.NONE))
                }
                Reply.Private -> { error = "steam achievements: profile game details are private"; break }
                is Reply.Failed -> {
                    val f = (old?.optInt("f", 0) ?: 0) + 1
                    g.put(id.toString(), entry("err").put("f", f))
                    notes.add("HTTP ${r.status} for one game")
                }
            }
        }
        return AchOutcome(rows, next, limits.requests, limits.bytes, error, notes, items)
    }

    private sealed class AchReply {
        class Got(val r: Reply) : AchReply()
        class Stop(val why: String) : AchReply()
    }
}
