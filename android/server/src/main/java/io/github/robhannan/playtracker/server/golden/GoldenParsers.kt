package io.github.robhannan.playtracker.server.golden

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.ach.PsnItems
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.SteamItems
import io.github.robhannan.playtracker.core.ach.XboxAch
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.art.SgdbMatch
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import io.github.robhannan.playtracker.core.igdb.IgdbRun
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.EaSource
import io.github.robhannan.playtracker.core.sources.NintendoDevicePlays
import io.github.robhannan.playtracker.core.sources.NintendoParse
import io.github.robhannan.playtracker.core.sources.PsnParse
import io.github.robhannan.playtracker.core.sources.SteamParse
import io.github.robhannan.playtracker.core.sources.XboxParse
import io.github.robhannan.playtracker.core.sources.XboxSource
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * `parsers/`: every API fixture in `android/core/src/testFixtures/resources` through its parser, one JSON file per case. Stateful sources (Steam, PSN, Xbox,
 * Nintendo, EA) run twice where a second run means something: the second case's `state_in` is the first one's `state_out`. The other fixtures (IGDB,
 * SteamGridDB, achievements) have no observations or state; their `parsed` value is what the parser returns, with the choice the matcher or picker then makes.
 */
class GoldenParsers(private val fixtures: File, private val out: File) {
    private val t0: Instant = Golden.PARSE_AT
    private val used = sortedSetOf<String>()

    private fun read(rel: String): String { used += rel; return File(fixtures, rel).readText() }

    private fun case(
        source: String, name: String, inputs: List<String>, at: Instant?, stateIn: JSONObject?, parsed: Any?,
        observations: List<Observation> = emptyList(), stateOut: JSONObject? = null, extra: Map<String, Any?> = emptyMap(),
    ) {
        val m = sortedMapOf<String, Any?>(
            "source" to source, "case" to name, "inputs" to inputs, "observed_at" to at?.iso(),
            "state_in" to stateIn?.let { JSONObject(it.toString()) }, "parsed" to parsed,
            "observations" to observations.map(GoldenJson::observation), "state_out" to stateOut,
        )
        m.putAll(extra)
        Golden.writeText(File(out, "$source/$name.json"), GoldenJson.write(m) + "\n")
    }

    fun run() {
        steam(); psn(); xbox(); nintendo(); ea(); igdb(); sgdb(); ach()
        // Every fixture is covered: a new fixture without a case fails the generator, so the corpus can't silently miss one.
        val all = fixtures.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.map { it.relativeTo(fixtures).path.replace('\\', '/') }.toSortedSet()
        val missing = all - used
        require(missing.isEmpty()) { "fixtures without a golden case: $missing" }
    }

    private fun steam() {
        val owned = SteamParse.parseGames(read("steam/owned.json"))
        val (o1, s1) = SteamParse.diff(owned, null, t0, t0.iso())
        case("steam", "01-owned-first-run", listOf("steam/owned.json"), t0, null, owned, o1, s1, mapOf("art_hints" to SteamParse.artHints(owned)))
        val recent = SteamParse.parseGames(read("steam/recent.json"))
        val t1 = t0.plusSeconds(3600)
        val (o2, s2) = SteamParse.diff(recent, s1, t1, null)
        case("steam", "02-recent-after-owned", listOf("steam/recent.json"), t1, s1, recent, o2, s2, mapOf("art_hints" to SteamParse.artHints(recent)))
    }

    private fun psn() {
        val page = PsnParse.parsePage(read("psn/titles.json"))
        val (o1, s1) = PsnParse.diff(page.titles, null, t0)
        case("psn", "01-titles-first-run", listOf("psn/titles.json"), t0, null, page, o1, s1,
            mapOf("art_hints" to PsnParse.artHints(page.titles), "next_offset_from_0" to PsnParse.nextOffset(page, 0)))
        val t1 = t0.plusSeconds(3600)
        val (o2, s2) = PsnParse.diff(page.titles, s1, t1)
        case("psn", "02-titles-unchanged", listOf("psn/titles.json"), t1, s1, page, o2, s2)
    }

    /** As [XboxSource.collect]: plan, then a stats answer per pick (the fixtures in turn), then the diff. */
    private fun xbox() {
        val body = read("xbox/titlehistory.json")
        val titles = XboxParse.parseTitles(body)
        val stats = listOf("xbox/stats.json", "xbox/stats-none.json")
        fun run(name: String, at: Instant, state: JSONObject?, answers: List<String>) {
            val picks = XboxParse.plan(titles, state, XboxSource.MAX_STATS)
            val fetched = LinkedHashMap<String, Int?>()
            val asked = ArrayList<List<String>>()
            picks.forEachIndexed { i, t ->
                val f = answers[i % answers.size]
                fetched[t.id] = XboxParse.parseMinutes(read(f))
                asked += listOf(t.id, f)
            }
            val (o, s) = XboxParse.diff(titles, fetched, state, at)
            case("xbox", name, listOf("xbox/titlehistory.json") + answers, at, state, titles, o, s, mapOf(
                "xuid" to XboxParse.parseXuid(body), "stats_answers" to asked, "fetched" to fetched,
                "art_hints" to XboxParse.artHints(titles), "ach_rows" to XboxAch.rows(titles, at),
            ))
            if (state == null) run("02-second-run", at.plusSeconds(3600), s, listOf("xbox/stats.json"))
        }
        run("01-first-run", t0, null, stats)
    }

    private fun nintendo() {
        val plays = NintendoParse.parseDaily(read("nintendo/daily.json"))
        val devices = listOf(NintendoDevicePlays(NintendoParse.platformOf("P01"), plays))
        val (o1, s1) = NintendoParse.diff(devices, null, t0)
        case("nintendo", "01-daily-first-run", listOf("nintendo/daily.json"), t0, null, devices, o1, s1, mapOf("art_hints" to NintendoParse.artHints(devices)))
        val t1 = t0.plusSeconds(3600)
        val (o2, s2) = NintendoParse.diff(devices, s1, t1)
        case("nintendo", "02-daily-unchanged", listOf("nintendo/daily.json"), t1, s1, devices, o2, s2)
    }

    /** EA's parsing lives in [EaSource.collect]: it runs against the fixtures in order, as the unit test does (made-up cookie jar, no real sign-in). */
    private fun ea() {
        val jar = """{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"""
        val secrets = object : Secrets {
            var value: String? = jar
            override fun get(key: String) = if (key == EaSource.KEY) value else null
            override fun put(key: String, value: String) { this.value = value }
        }
        fun run(name: String, at: Instant, state: JSONObject?, files: List<String>, cookies: List<String> = emptyList()): JSONObject {
            val answers = files.mapIndexed { i, f -> HttpResult.Ok(200, read(f), emptyMap(), if (i == 0) cookies else emptyList()) }
            var n = 0
            val http = object : Http { override fun request(req: HttpRequest): HttpResult = answers[n++] }
            val (o, s) = EaSource().collect(SourceContext(http, secrets, {}, { at }), state)
            case("ea", name, files, at, state, null, o, s, mapOf("cookie_jar_after" to JSONObject(secrets.value!!)))
            return s
        }
        val s1 = run("01-first-run", t0, null, listOf("ea/token.json", "ea/library.json", "ea/recent.json"), listOf("remid=REM2; Max-Age=100"))
        val s2 = run("02-hour-later", t0.plusSeconds(3600), s1, listOf("ea/token.json", "ea/recent-later.json"))
        run("03-day-later", t0.plusSeconds(24 * 3600), s2, listOf("ea/token.json", "ea/library.json", "ea/recent-later.json"))
        // Answers that stop a run: the parsed library is empty, and the source says why (the message is what the report shows).
        for ((name, files) in listOf("04-login-required" to listOf("ea/login-required.json"), "05-unauthenticated" to listOf("ea/token.json", "ea/unauthenticated.json"))) {
            val answers = files.map { HttpResult.Ok(200, read(it), emptyMap()) }
            var n = 0
            val http = object : Http { override fun request(req: HttpRequest): HttpResult = answers[n++] }
            val error = runCatching { EaSource().collect(SourceContext(http, secrets, {}, { t0 }), null) }.exceptionOrNull()
            case("ea", name, files, t0, null, null, extra = mapOf("error" to error?.message))
        }
    }

    private fun igdb() {
        case("igdb", "token", listOf("igdb/token.json"), t0, null, IgdbRun.parseToken(read("igdb/token.json"), t0)?.let { listOf("<access token>", it.second) },
            extra = mapOf("note" to "the token value is replaced: only its expiry is golden"))
        for (f in listOf("ext_psn", "ext_steam", "ext_x360")) case("igdb", f, listOf("igdb/$f.json"), null, null, IgdbParse.external(read("igdb/$f.json")))
        case("igdb", "games", listOf("igdb/games.json"), null, null, IgdbParse.games(read("igdb/games.json")))
        case("igdb", "search_oot", listOf("igdb/search_oot.json"), null, null, IgdbParse.search(read("igdb/search_oot.json")))
        case("igdb", "slug", listOf("igdb/slug.json"), null, null, IgdbParse.slug(read("igdb/slug.json")))
        case("igdb", "ttb", listOf("igdb/ttb.json"), null, null, IgdbParse.timeToBeat(read("igdb/ttb.json")))
    }

    private fun sgdb() {
        case("sgdb", "game-portal2", listOf("sgdb/game-portal2.json"), null, null, SgdbParse.game(read("sgdb/game-portal2.json")))
        case("sgdb", "notfound", listOf("sgdb/notfound.json"), null, null, SgdbParse.game(read("sgdb/notfound.json")))
        val searches = linkedMapOf("portal2" to "Portal 2", "astro" to "Astro Bot", "hades" to "HADES™", "totk" to "The Legend of Zelda: Tears of the Kingdom", "none" to "Portal 2")
        for ((f, name) in searches) {
            val found = SgdbParse.search(read("sgdb/search-$f.json"))
            case("sgdb", "search-$f", listOf("sgdb/search-$f.json"), null, null, found, extra = mapOf("choose" to mapOf("name" to name, "result" to SgdbMatch.choose(name, null, found.orEmpty()))))
        }
        for (game in listOf("portal2", "astro", "totk")) for (kind in listOf("grids", "heroes", "logos", "icons")) {
            val rel = "sgdb/$kind-$game.json"
            if (!File(fixtures, rel).isFile) continue
            val images = SgdbParse.images(read(rel))
            val pick = images?.let { when (kind) { "grids" -> SgdbPick.poster(it); "heroes" -> SgdbPick.backdrop(it); "logos" -> SgdbPick.logo(it); else -> SgdbPick.icon(it) } }
            case("sgdb", "$kind-$game", listOf(rel), null, null, images, extra = mapOf("pick" to pick))
        }
    }

    private fun ach() {
        val steam = SteamAch.parse(200, read("ach/steam_player.json"), "480", t0.iso())
        case("ach", "steam_player", listOf("ach/steam_player.json"), t0, null, mapOf("reply" to steam.javaClass.simpleName, "value" to steam))
        case("ach", "steam_percent", listOf("ach/steam_percent.json"), null, null, SteamItems.parsePercentages(read("ach/steam_percent.json")))
        case("ach", "steam_schema", listOf("ach/steam_schema.json"), null, null, SteamItems.parseSchema(read("ach/steam_schema.json"), "4000"))
        val defs = PsnItems.parsePage(read("ach/psn_defs.json"))
        val earned = PsnItems.parsePage(read("ach/psn_earned.json"))
        case("ach", "psn_trophies", listOf("ach/psn_defs.json", "ach/psn_earned.json"), t0, null,
            mapOf("defs" to defs, "earned" to earned, "merged" to PsnItems.merge("PPSA1", defs.trophies, earned.trophies, t0)))
        for ((f, id) in listOf("xbox_one" to "1", "xbox_360" to "2")) {
            val p = XboxDates.parsePage(read("ach/$f.json"))
            case("ach", f, listOf("ach/$f.json"), t0, null, mapOf("page" to p, "items" to p.items.map { it.toAchItem(id, t0.iso()) }))
        }
    }
}
