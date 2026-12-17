package io.github.robhannan.playtracker.android

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.ach.AchBudget
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.AchItems
import io.github.robhannan.playtracker.core.ach.AchItemsPlan
import io.github.robhannan.playtracker.core.ach.ItemCand
import io.github.robhannan.playtracker.core.ach.ItemResult
import io.github.robhannan.playtracker.core.ach.PsnItems
import io.github.robhannan.playtracker.core.ach.PsnItemsAuth
import io.github.robhannan.playtracker.core.ach.SteamItems
import io.github.robhannan.playtracker.core.ach.Story
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.AchOutcome
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.PsnAch
import io.github.robhannan.playtracker.core.ach.PsnHandoff
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.ach.XboxHandoff
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Instant

/**
 * The achievements phase of the hourly job: after the sources (their play data is committed) and before derive and artwork, so what it receives is
 * counted in the run's network total before artwork looks at what is left. Each provider is independent and its failure only ends its own part:
 *  - Steam: [SteamAch.plan] picks at most [AchBudget.steamRequests] games (seed, then only games whose play changed, plus one re-check).
 *  - PlayStation trophy summaries: only on a run that fetched the titles list (every 3 h or forced); it reuses that run's access token ([PsnHandoff]).
 *    PSN trophy items run on any hourly run: with that token on a titles run, otherwise with one refresh-token request ([PsnItemsAuth]) when work is pending.
 * Xbox: its achievement counts come with the title history (stored by the job after the Xbox commit); this phase adds, for Xbox titles of unknown play
 * time with earned achievements, the first/last unlock and unlock days ([XboxDates], table `ach_dates`): at most [XboxDates.MAX_REQUESTS] requests, only
 * with 20 or more of the hourly 150 left.
 * Stage 1 of story completion adds per-achievement items (`ach_items`, see core/ach/AchItems.kt): Steam from the same request as the summary or its own (shared
 * request cap), the Steam rarity list for games with a story candidate, PSN trophy definitions and earned state on runs that hold the PSN token, and Xbox
 * lists through the same fetch as the unlock dates (a title is never fetched twice).
 * Recorded as an `achievements` row in `runs` (count = rows written). Nothing here touches observations.
 */
object AchPhase {
    /**
     * [rxSoFar]: bytes the job's sources already received; [wallLeftMs]: what is left of the job's 60 s. Returns the number of games still waiting for their
     * first item fetch that a run can reach (PSN only when its auth is not known to be broken, Xbox only when its hourly quota allowed items this run).
     */
    fun run(c: Context, http: Http, secrets: Secrets, psn: PsnHandoff?, xbox: XboxHandoff?, rxSoFar: Long, wallLeftMs: Long, now: Instant = Instant.now()): Int {
        val db = Db.get(c)
        val budget = AchBudget()
        val clock = { SystemClock.elapsedRealtime() }
        val started = clock()
        val bytesLeft = budget.left(rxSoFar)
        val steamKey = secrets.get("steam.apikey")?.trim().orEmpty()
        val steamOn = steamKey.isNotEmpty() && BuildConfig.STEAM_ID.isNotEmpty()
        val steamPlan = if (steamOn) SteamAch.plan(db.getState("steam"), db.getState(SteamAch.STATE), budget.steamRequests) else emptyList()
        val xboxKey = if (xbox != null) secrets.get("xbox.openxbl")?.trim().orEmpty() else ""
        val xboxPicks = if (xbox != null && xboxKey.isNotEmpty()) XboxDates.plan(xbox.titles, db.getState("xbox"), db.achDatesStored(), xbox.remaining, now, budget.xboxItemRequests) else emptyList()
        // Items (stage 1 of story completion): what each key still needs, by the plan in core/ach/AchItems.kt.
        val cands = db.achItemCands()
        val candByKey = cands.associateBy { it.key }
        var itemState: JSONObject? = db.getState(AchItemsPlan.STATE)
        val steamItemPicks = if (steamOn) AchItemsPlan.plan(cands, itemState, "steam", now, budget.steamRequests) else emptyList()
        val steamRarityPicks = if (steamOn) AchItemsPlan.rarityPlan(itemState, "steam", 3) else emptyList()
        // PSN items: with the run's handoff (titles fetched) as before; without it, from the stored trophy set ids and one small refresh-token request, only when
        // something is pending and PSN auth is not known to be broken.
        var psnItemPicks = if (psn != null) AchItemsPlan.plan(cands, itemState, "psn", now, budget.psnItemRequests / 2)
            else PsnItemsAuth.plan(cands, itemState, now, budget.psnItemRequests / 2)
        var psnRefresh = ""
        var psnBlocked = false
        if (psn == null && psnItemPicks.isNotEmpty()) {
            psnRefresh = secrets.get(PsnItemsAuth.REFRESH_KEY)?.trim().orEmpty()
            val last = db.lastRuns().firstOrNull { it.source == "psn" }
            val why = PsnItemsAuth.blockedReason(last?.ok, last?.error, psnRefresh.isNotEmpty(), db.getState("psn"), db.getState(PsnItemsAuth.STATE), now)
            if (why != null) { Journal.log("psn trophy items: ${psnItemPicks.size} game(s) waiting, no token request ($why)"); psnItemPicks = emptyList(); psnBlocked = true }
        }
        val xboxOk = xbox != null && xboxKey.isNotEmpty() && xbox.remaining != null && xbox.remaining >= XboxDates.MIN_REMAINING
        val xboxTitleIds = xbox?.titles?.map { it.id }?.toSet().orEmpty()
        val xboxItemPicks = if (xboxOk) AchItemsPlan.plan(cands.filter { it.id in xboxTitleIds }, itemState, "xbox", now, budget.xboxItemRequests) else emptyList()
        fun backlog(): Int = (if (steamOn) AchItemsPlan.unfilled(cands, itemState, "steam") else 0) +
            (if (!psnBlocked) AchItemsPlan.unfilled(cands, itemState, "psn") else 0) +
            (if (xboxOk) AchItemsPlan.unfilled(cands.filter { it.id in xboxTitleIds }, itemState, "xbox") else 0) +
            // the icon backfill also keeps the 10-minute catch-up runs going until it is done (same reachability rules as above)
            (if (steamOn) AchItemsPlan.iconUnfilled(cands, itemState, "steam") else 0) +
            (if (!psnBlocked) AchItemsPlan.iconUnfilled(cands, itemState, "psn") else 0) +
            (if (xboxOk) AchItemsPlan.iconUnfilled(cands.filter { it.id in xboxTitleIds }, itemState, "xbox") else 0)
        val steamIconPicks = if (steamOn) AchItemsPlan.iconPlan(itemState, "steam", AchItemsPlan.ICON_SCHEMA_MAX) else emptyList()
        if (steamPlan.isEmpty() && steamIconPicks.isEmpty() && psn == null && psnItemPicks.isEmpty() && xboxPicks.isEmpty() && steamItemPicks.isEmpty() && steamRarityPicks.isEmpty() && xboxItemPicks.isEmpty()) return 0   // nothing to ask this run: no request, no run row

        val uid = Process.myUid()
        val startedAt = Instant.now()
        val cpu0 = Process.getElapsedCpuTime()
        val rx0 = TrafficStats.getUidRxBytes(uid)
        val tx0 = TrafficStats.getUidTxBytes(uid)
        val rows = ArrayList<AchRow>()
        val items = ArrayList<AchItem>()
        val states = LinkedHashMap<String, JSONObject>()
        val errors = ArrayList<String>()
        var spent = 0L
        val iconCommits = ArrayList<Pair<String, Map<String, Pair<String?, String?>>>>()
        var dateRows = 0
        val deadline = started + minOf(36_000L, wallLeftMs - 8_000L)   // a request already started may still take its own timeout

        fun left() = deadline - clock() - 8_000L
        fun take(name: String, o: AchOutcome, state: String) {
            rows.addAll(o.rows)
            o.state?.let { states[state] = it }
            o.error?.let { errors.add(it) }
            spent += o.bytes
            Journal.log("$name: ${o.requests} request(s), ${o.rows.size} row(s), ${o.bytes} bytes${o.error?.let { ", stopped: $it" } ?: ""}${if (o.notes.isEmpty()) "" else " (" + o.notes.joinToString("; ") + ")"}")
        }
        fun noteItems(name: String, o: io.github.robhannan.playtracker.core.ach.ItemsOutcome, via: String? = null) {
            items.addAll(o.items)
            for (r in o.results) itemState = AchItemsPlan.record(itemState, r, now)
            o.error?.let { errors.add(it) }
            spent += o.bytes
            Journal.log("$name: ${o.requests} request(s), ${o.items.size} item(s) of ${o.results.size} game(s), ${o.bytes} bytes${o.error?.let { ", stopped: $it" } ?: ""}${if (o.notes.isEmpty()) "" else " (" + o.notes.joinToString("; ") + ")"}${via?.let { " ($it)" } ?: ""}")
        }

        // Steam: one request cap for the summary fetch, the item fill and the rarity lists.
        if ((steamPlan.isNotEmpty() || steamItemPicks.isNotEmpty() || steamRarityPicks.isNotEmpty() || steamIconPicks.isNotEmpty()) && left() > 3_000L && bytesLeft > 0) {
            val limits = AchLimits(budget.steamRequests, minOf(budget.steamBytes, bytesLeft), minOf(budget.steamMs, left()), clock)
            if (steamPlan.isNotEmpty()) {
                runCatching { SteamAch.run(http, steamKey, BuildConfig.STEAM_ID, db.getState("steam"), db.getState(SteamAch.STATE), limits, now) }
                    .onSuccess { o ->
                        take("steam achievements", o, SteamAch.STATE)
                        items.addAll(o.items)
                        // the summary request already carried the items: record them as fetched
                        val bySummary = o.rows.filter { it.status == "ok" }.associateBy { it.sourceGameId }
                        for ((id, row) in bySummary) {
                            val old = candByKey["steam:$id"]
                            val mine = o.items.filter { it.sourceGameId == id }
                            val cand = ItemCand("steam", id, old?.lastPlayed, row.earned, row.total, null)
                            itemState = AchItemsPlan.record(itemState, ItemResult(cand, if (mine.isEmpty()) "none" else "ok", Story.hasCandidate(mine)), now)
                        }
                    }
                    .onFailure { errors.add("steam achievements: ${it.javaClass.simpleName}") }
            }
            val fetchedNow = items.filter { it.source == "steam" }.map { it.sourceGameId }.toSet()
            val reserve = minOf(2, steamRarityPicks.size)
            val itemPicks = steamItemPicks.filter { it.id !in fetchedNow }.take(maxOf(0, limits.maxRequests - limits.requests - reserve))
            if (itemPicks.isNotEmpty()) {
                runCatching { SteamItems.run(http, steamKey, BuildConfig.STEAM_ID, itemPicks, limits, now) }
                    .onSuccess { noteItems("steam items", it) }
                    .onFailure { errors.add("steam items: ${it.javaClass.simpleName}") }
            }
            val wanted = AchItemsPlan.rarityPlan(itemState, "steam", 3)
            if (wanted.isNotEmpty() && limits.allows()) {
                runCatching { SteamItems.runRarity(http, wanted, limits) }
                    .onSuccess { o ->
                        spent += o.bytes
                        o.error?.let { errors.add(it) }
                        for ((id, m) in o.byApp) {
                            itemState = AchItemsPlan.markRarity(itemState, "steam", id)
                            runCatching { db.commitRarity("steam", id, m, itemState) }.onFailure { errors.add("rarity not stored: ${it.javaClass.simpleName}") }
                        }
                        Journal.log("steam rarity: ${o.requests} request(s), ${o.byApp.size} game(s), ${o.bytes} bytes")
                    }
                    .onFailure { errors.add("steam rarity: ${it.javaClass.simpleName}") }
            }
            // Icons (one schema request per game, only for games whose items have none; asked once per game). Stored after the items, which a fresh fetch only writes below.
            val iconWanted = AchItemsPlan.iconPlan(itemState, "steam", AchItemsPlan.ICON_SCHEMA_MAX)
            if (iconWanted.isNotEmpty() && limits.allows()) {
                runCatching { SteamItems.runIcons(http, steamKey, iconWanted, limits) }
                    .onSuccess { o ->
                        spent += o.bytes
                        o.error?.let { errors.add(it) }
                        for ((id, m) in o.byApp) {
                            itemState = AchItemsPlan.markIcons(itemState, "steam", id)
                            iconCommits.add(id to m.mapValues { it.value.icon to it.value.locked })
                        }
                        Journal.log("steam icons: ${o.requests} request(s) in total this phase, ${o.byApp.size} game(s), ${o.bytes} bytes")
                    }
                    .onFailure { errors.add("steam icons: ${it.javaClass.simpleName}") }
            }
        }
        if (psn != null && left() > 3_000L && bytesLeft - spent > 0) {
            val limits = AchLimits(budget.psnRequests, minOf(budget.psnBytes, bytesLeft - spent), minOf(budget.psnMs, left()), clock)
            runCatching { PsnAch.run(PsnAch.HttpApi(http, psn.access), psn.titles, db.getState(PsnAch.STATE), now, limits) }
                .onSuccess { take("psn trophies", it, PsnAch.STATE) }
                .onFailure { errors.add("psn trophies: ${it.javaClass.simpleName}") }
        }
        if (psnItemPicks.isNotEmpty() && left() > 6_000L && bytesLeft - spent > 0) {
            var access = psn?.access
            var how = "titles run"
            if (access == null) {
                // One auth request, the same refresh grant as the PSN source; a rotated refresh token is stored the same way.
                how = "refresh"
                runCatching { PsnItemsAuth.fetch(http, secrets, psnRefresh, now) }
                    .onSuccess { t ->
                        access = t.access
                        t.rotatedRefreshExp?.let { exp -> db.getState("psn")?.let { st -> runCatching { db.putState("psn", st.put("refresh_exp", exp)) } } }
                        if (t.rejected) runCatching { db.putState(PsnItemsAuth.STATE, JSONObject().put("rej", now.iso())) }
                        t.error?.let { errors.add(it); Journal.log("psn trophy items: $it") }
                    }
                    .onFailure { errors.add("psn token refresh: ${it.javaClass.simpleName}") }
            }
            val token = access
            if (token != null) {
                val limits = AchLimits(budget.psnItemRequests, minOf(budget.psnItemBytes, bytesLeft - spent), minOf(budget.psnItemMs, left()), clock)
                runCatching { PsnItems.run(http, token, psnItemPicks, limits, now) }
                    .onSuccess { noteItems("psn trophy items", it, "token via $how") }
                    .onFailure { errors.add("psn trophy items: ${it.javaClass.simpleName}") }
            }
        }
        // Xbox: one fetch per title serves both the unlock dates (unknown-time titles) and the items.
        var xboxItemCount = 0
        if (xbox != null && xboxOk && (xboxPicks.isNotEmpty() || xboxItemPicks.isNotEmpty()) && left() > 8_000L && bytesLeft - spent > 0) {
            val byId = xbox.titles.associateBy { it.id }
            val picks = (xboxPicks + xboxItemPicks.mapNotNull { byId[it.id] }).distinctBy { it.id }.take(budget.xboxItemRequests)
            val noDates = picks.map { it.id }.toSet() - xboxPicks.map { it.id }.toSet()
            val limits = AchLimits(budget.xboxItemRequests, minOf(budget.xboxItemBytes, bytesLeft - spent), minOf(budget.xboxItemMs, left()), clock)
            runCatching { XboxDates.run(http, xboxKey, xbox.xuid, picks, limits, xbox.remaining, now, noDates = noDates) }
                .onSuccess { o ->
                    spent += o.bytes
                    o.error?.let { errors.add(it) }
                    runCatching { db.commitAchDates(o.rows) }.onFailure { errors.add("achievement dates not stored: ${it.javaClass.simpleName}") }
                    dateRows = o.rows.size
                    val at = now.iso()
                    for ((id, list) in o.items) {
                        val mine = list.map { AchItem("xbox", id, it.id, it.name, it.description, it.earned, it.time?.iso(), it.rarity, it.hidden, null, at, it.icon) }
                        items.addAll(mine); xboxItemCount += mine.size
                        val cand = candByKey["xbox:$id"] ?: ItemCand("xbox", id, null, byId[id]?.ach?.current ?: 0, byId[id]?.ach?.total)
                        itemState = AchItemsPlan.record(itemState, ItemResult(cand, if (mine.isEmpty()) "none" else "ok", Story.hasCandidate(mine)), now)
                    }
                    for (id in o.failed) candByKey["xbox:$id"]?.let { itemState = AchItemsPlan.record(itemState, ItemResult(it, "err"), now) }
                    Journal.log("xbox achievement dates and items: ${o.requests} request(s), ${o.rows.size} date row(s), ${o.items.size} title(s), ${o.bytes} bytes, ${o.remaining ?: "?"} requests left this hour${o.error?.let { ", stopped: $it" } ?: ""}${if (o.notes.isEmpty()) "" else " (" + o.notes.joinToString("; ") + ")"}")
                }
                .onFailure { errors.add("xbox achievement dates: ${it.javaClass.simpleName}") }
        }
        runCatching { db.commitAch(rows, states) }.onFailure { errors.add("achievements not stored: ${it.javaClass.simpleName}") }
        runCatching { db.commitAchItems(items, itemState?.let { mapOf(AchItemsPlan.STATE to it) } ?: emptyMap()) }.onFailure { errors.add("achievement items not stored: ${it.javaClass.simpleName}") }
        for ((id, m) in iconCommits) runCatching { db.commitIcons("steam", id, m, itemState) }.onFailure { errors.add("icons not stored: ${it.javaClass.simpleName}") }
        val cpu = Process.getElapsedCpuTime() - cpu0
        db.recordRun(
            "achievements", startedAt.iso(), Instant.now().iso(), errors.isEmpty(), errors.joinToString("; ").ifEmpty { null }, rows.size + dateRows + items.size, cpu,
            byteDelta(rx0, TrafficStats.getUidRxBytes(uid)), byteDelta(tx0, TrafficStats.getUidTxBytes(uid)),
        )
        // A run that stored nothing new and erred is not worth a quick repeat: the hourly run (and the per-game retry wait) takes it from there.
        return if (items.isEmpty() && errors.isNotEmpty()) 0 else backlog()
    }
}
