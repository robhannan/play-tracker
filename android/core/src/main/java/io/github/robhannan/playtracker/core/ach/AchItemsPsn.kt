// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.PsnAuth
import io.github.robhannan.playtracker.core.sources.PsnTokenCall
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * PlayStation trophy items (unofficial API, shapes from the community `psn-api` package; no `android.*`). Two reads per trophy set, 1.1 s apart:
 *  - the definitions, `GET https://m.np.playstation.com/api/trophy/v1/npCommunicationIds/{np}/trophyGroups/all/trophies?npServiceName=trophy2|trophy` ->
 *    `{trophies:[{trophyId, trophyHidden, trophyType, trophyName, trophyDetail, trophyGroupId, trophyIconUrl, trophyEarnedRate?}], totalItemCount, nextOffset?}`;
 *  - the earned state, `GET …/v1/users/me/npCommunicationIds/{np}/trophyGroups/all/trophies?npServiceName=…` ->
 *    `{trophies:[{trophyId, trophyHidden, earned, earnedDateTime, trophyType, trophyRare, trophyEarnedRate}]}`.
 * `npServiceName` is `trophy2` for PS5 sets and `trophy` for PS4 (and PS3 / Vita). Merged on `trophyId`: names and details from the definitions (or the earned answer
 * when it carries them), earned and time from the user's answer, rarity from either. Group `default` is the base game; any other group is DLC.
 */
object PsnItems {
    const val BASE = "https://m.np.playstation.com/api/trophy/v1"
    const val GAP_MS = 1100L
    const val MAX_PAGES = 3

    fun serviceName(platform: String?): String = if (platform == "ps5") "trophy2" else "trophy"

    private fun parseTime(s: String?): String? = s?.takeIf { it.isNotEmpty() }?.let { try { Instant.parse(it).iso() } catch (e: DateTimeParseException) { null } }

    /** One answer's trophies, by trophyId, plus the next offset when the answer is paged. Throws [IllegalArgumentException] for a body that is not a trophy list. */
    class Page(val trophies: List<JSONObject>, val nextOffset: Int?)

    fun parsePage(body: String): Page {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not JSON") }
        val arr = root.optJSONArray("trophies") ?: throw IllegalArgumentException("no trophies array")
        val out = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        return Page(out, if (root.has("nextOffset")) root.optInt("nextOffset") else null)
    }

    /** Merges the two answers into items for the set of title key [titleId]. Definitions decide which trophies exist; a trophy only in the earned answer is kept too. */
    fun merge(titleId: String, defs: List<JSONObject>, earned: List<JSONObject>, now: Instant, idPrefix: String = ""): List<AchItem> {
        val byId = LinkedHashMap<Int, JSONObject>()
        defs.forEach { byId[it.optInt("trophyId", -1)] = it }
        val userById = earned.associateBy { it.optInt("trophyId", -1) }
        for ((id, u) in userById) if (id !in byId) byId[id] = u
        val at = now.iso()
        return byId.entries.filter { it.key >= 0 }.map { (id, d) ->
            val u = userById[id]
            val name = AchItems.name(d.optString("trophyName", "")) ?: AchItems.name(u?.optString("trophyName", "")) ?: "Trophy $id"
            val detail = AchItems.desc(d.optString("trophyDetail", "")) ?: AchItems.desc(u?.optString("trophyDetail", ""))
            val done = u?.optBoolean("earned", false) == true
            val grp = d.optString("trophyGroupId", "").takeIf { it.isNotEmpty() && it != "default" }
            val rarity = AchItems.percent(u?.opt("trophyEarnedRate")) ?: AchItems.percent(d.opt("trophyEarnedRate"))
            AchItem("psn", titleId, "$idPrefix$id", name, detail, done, if (done) parseTime(u?.optString("earnedDateTime", "")) else null, rarity,
                d.optBoolean("trophyHidden", false) || u?.optBoolean("trophyHidden", false) == true, grp, at,
                icon = ArtUrls.icon(d.optString("trophyIconUrl", "").ifEmpty { u?.optString("trophyIconUrl", "") }))
        }.sortedBy { it.achId.substringAfterLast(':').toIntOrNull() ?: 0 }
    }

    private sealed class Got {
        class Trophies(val list: List<JSONObject>, val next: Int?) : Got()
        object Missing : Got()
        class Stop(val why: String, val rejected: Boolean = false) : Got()
    }

    /**
     * Fetches the items of [picks] (PSN keys: titleId, [ItemCand.extra] = `npCommunicationId[,npCommunicationId…]|platform`, one id per trophy set of the title) with the bearer [access] token of the run that fetched the
     * play list, within [limits] (each pick costs 2 requests, more when an answer is paged). A 404 for one set is `err`; a 401/403, 429 or a network error ends the run.
     */
    fun run(http: Http, access: String, picks: List<ItemCand>, limits: AchLimits, now: Instant, sleep: (Long) -> Unit = { Thread.sleep(it) }): ItemsOutcome {
        val items = ArrayList<AchItem>(); val results = ArrayList<ItemResult>(); val notes = ArrayList<String>()
        var error: String? = null
        var calls = 0
        fun get(path: String): Got {
            if (calls++ > 0) sleep(GAP_MS)
            val req = HttpRequest(BASE + path, headers = mapOf("Authorization" to "Bearer $access", "Content-Type" to "application/json"), timeoutMs = 10_000)
            return when (val r = http.request(req)) {
                is HttpResult.Ok -> { limits.spent(r.body.length); try { parsePage(r.body).let { Got.Trophies(it.trophies, it.nextOffset) } } catch (e: IllegalArgumentException) { Got.Stop("psn trophy items response not understood") } }
                is HttpResult.Failure -> { limits.spent(r.body.length); when (r.status) { 404 -> Got.Missing; 401, 403 -> Got.Stop("psn trophy items rejected (HTTP ${r.status})", true); else -> Got.Stop("psn trophy items HTTP ${r.status}") } }
                is HttpResult.RateLimited -> { limits.spent(0); Got.Stop("psn trophy items rate limited (429)") }
                is HttpResult.NetworkError -> { limits.spent(0); Got.Stop("psn trophy items network error (${r.what})") }
            }
        }
        fun all(path: String): Got {
            val acc = ArrayList<JSONObject>()
            var offset = 0
            for (page in 0 until MAX_PAGES) {
                if (page > 0 && !limits.allows()) break
                val sep = if (path.contains('?')) "&" else "?"
                when (val g = get(if (offset == 0) path else "$path${sep}offset=$offset")) {
                    is Got.Trophies -> { acc.addAll(g.list); val n = g.next; if (n == null || n <= offset) return Got.Trophies(acc, null); offset = n }
                    else -> return g
                }
            }
            return Got.Trophies(acc, null)
        }
        for (c in picks) {
            // 2 requests per set; a title with several sets is only started when they all fit (the first pick of a run always goes ahead)
            if (!limits.allows() || limits.requests + 2 > limits.maxRequests || (limits.requests > 0 && limits.requests + 2 * c.setCount > limits.maxRequests)) { notes.add("budget reached"); break }
            val nps = c.npSets
            if (nps.isEmpty()) continue
            val svc = serviceName(c.extra!!.substringAfter('|', ""))
            val q = "?npServiceName=${URLEncoder.encode(svc, "UTF-8")}"
            // every set of the title; the title's items are stored only when all its sets were read (a failed one is retried as a whole)
            val list = ArrayList<AchItem>()
            var missing = false
            var stopped = false
            for ((idx, np) in nps.withIndex()) {
                val enp = URLEncoder.encode(np, "UTF-8")
                val defs = all("/npCommunicationIds/$enp/trophyGroups/all/trophies$q")
                if (defs is Got.Stop) { error = defs.why; stopped = true; break }
                if (defs is Got.Missing) { missing = true; break }
                val earned = all("/users/me/npCommunicationIds/$enp/trophyGroups/all/trophies$q")
                if (earned is Got.Stop) { error = earned.why; stopped = true; break }
                if (earned is Got.Missing) { missing = true; break }
                // trophy ids repeat from 1 in every set: the first set keeps the plain id, the others are "<npCommunicationId>:<trophyId>"
                list.addAll(merge(c.id, (defs as Got.Trophies).list, (earned as Got.Trophies).list, now, if (idx == 0) "" else "$np:"))
            }
            if (stopped) break
            if (missing) { results.add(ItemResult(c, "err")); notes.add("trophy set not found"); continue }
            items.addAll(list)
            results.add(if (list.isEmpty()) ItemResult(c, "none") else ItemResult(c, "ok", Story.hasCandidate(list)))
        }
        return ItemsOutcome(items, results, limits.requests, limits.bytes, error, notes)
    }
}

/**
 * Trophy items on a run that did not fetch the PSN titles list (so there is no [PsnHandoff]): the planner reads the trophy set ids from the stored summaries
 * (`achievements.detail_json` carries `np` and `plat`, written by [PsnAch]), and the access token comes from one small refresh-token request, made only when
 * there is pending work and PSN auth is not known to be broken. Nothing here needs `android.*`.
 */
object PsnItemsAuth {
    /** `source_state` row: `{"rej": iso time}` when Sony rejected the stored refresh token for this phase. Cleared by being older than the psn row's `titles_at`. */
    const val STATE = "ach:psnauth"

    /** Pending PSN work without a handoff: keys with a stored trophy set id (a key without one could never be fetched and would be picked forever). */
    fun plan(cands: List<ItemCand>, itemState: JSONObject?, now: Instant, maxGames: Int): List<ItemCand> =
        AchItemsPlan.plan(cands.filter { it.source != "psn" || !it.extra?.substringBefore('|').isNullOrEmpty() }, itemState, "psn", now, maxGames)

    /**
     * Why no token may be asked for now, or null when it may. [lastPsnOk]/[lastPsnError]: the PSN source's last run (null when it never ran). The source records
     * "PSN needs a new NPSSO" as a failed run; its next success (and the next titles fetch, which also tries the NPSSO) lifts it. A refresh token that Sony
     * rejected here, or that is known to be expired, is left alone until the psn row has a newer successful titles fetch.
     */
    fun blockedReason(lastPsnOk: Boolean?, lastPsnError: String?, hasRefresh: Boolean, psnState: JSONObject?, authState: JSONObject?, now: Instant): String? {
        if (lastPsnOk == false && lastPsnError == PsnAuth.NEEDS_NPSSO) return "psn needs a new NPSSO"
        if (!hasRefresh) return "no refresh token"
        val exp = psnState?.optString("refresh_exp", "")?.ifEmpty { null }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (PsnAuth.plan(now, null, exp, true, false).isEmpty()) return "refresh token expired"
        val rej = authState?.optString("rej", "")?.ifEmpty { null }
        if (rej != null && rej > (psnState?.optString("titles_at", "") ?: "")) return "refresh token rejected"
        return null
    }

    /** [access] is null when not obtained; [rotatedRefreshExp] is set when Sony issued a new refresh token (already stored through the secrets); [rejected]: the refresh grant was refused. */
    class Token(val access: String?, val rotatedRefreshExp: String?, val rejected: Boolean, val error: String?) {
        override fun toString() = "PsnItemsAuth.Token(${if (access != null) "access" else "none"})"   // never the token
    }

    /**
     * One refresh-token request (the same call as the PSN source's), then [gapMs] of quiet so the first trophy request is at least a second later. A rotated refresh
     * token is stored under [REFRESH_KEY] exactly as the source does. Never logs or returns a token in an error.
     */
    fun fetch(http: Http, secrets: Secrets, refresh: String, now: Instant, sleep: (Long) -> Unit = { Thread.sleep(it) }): Token {
        val r = PsnTokenCall.interpret(http.request(PsnTokenCall.request(PsnTokenCall.refreshBody(refresh))))
        return when (r) {
            is PsnTokenCall.Reply.Tokens -> {
                var exp: String? = null
                r.tokens.refresh?.let {
                    secrets.put(REFRESH_KEY, it)
                    exp = r.tokens.refreshExpiresInSeconds?.let { s -> now.plusSeconds(s).iso() }
                }
                sleep(PsnItems.GAP_MS)
                Token(r.tokens.access, exp, false, null)
            }
            PsnTokenCall.Reply.Rejected -> Token(null, null, true, "psn token refresh rejected")
            PsnTokenCall.Reply.NotUnderstood -> Token(null, null, false, "psn token response not understood")
            is PsnTokenCall.Reply.Failed -> Token(null, null, false, when (val f = r.result) {
                is HttpResult.RateLimited -> "psn token refresh rate limited (429)"
                is HttpResult.Failure -> "psn token refresh HTTP ${f.status}"
                is HttpResult.NetworkError -> "psn token refresh network error (${f.what})"
                is HttpResult.Ok -> "psn token refresh unexpected response"
            })
        }
    }

    const val REFRESH_KEY = PsnAuth.REFRESH_KEY
}
