package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.*
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.DbStoryStore
import io.github.robhannan.playtracker.core.db.PhoneIconRows
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.DiscoverStore
import io.github.robhannan.playtracker.core.host.IgdbAsk
import io.github.robhannan.playtracker.core.igdb.Discover
import io.github.robhannan.playtracker.core.igdb.IgdbApi
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import io.github.robhannan.playtracker.core.igdb.IgdbWrite
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.PhoneIcons
import io.github.robhannan.playtracker.core.host.Platform
import io.github.robhannan.playtracker.core.host.Host
import io.github.robhannan.playtracker.core.host.ReceiverSecrets
import io.github.robhannan.playtracker.core.host.ReceiverWrites
import io.github.robhannan.playtracker.core.host.ReportWeb
import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.host.ServerActions
import io.github.robhannan.playtracker.core.host.ServerInfo
import io.github.robhannan.playtracker.core.host.StoryRunner
import io.github.robhannan.playtracker.core.report.*
import io.github.robhannan.playtracker.server.golden.Golden
import io.github.robhannan.playtracker.server.golden.GoldenData
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone

/**
 * The fake secret store, scheduler, outbound client and random bytes of the setup routes (R4e). Every change rewrites [file], which the runner compares
 * with the Rust host's. Only obviously fake values; the clients answer by the fixture value they are sent.
 */
class GoldenFakes(private val file: File, private val now: Instant) {
    // The pairing code needs a token of the real shape; the routes still check the placeholder phone token.
    private val secrets = sortedMapOf(
        SecretStore.PHONE_TOKEN to "0".repeat(64), "psn.refresh" to "fixture-psn-refresh",
        "igdb.token" to "fixture-igdb-token", "igdb.token.expires" to "0",
    )
    private val booked = mutableListOf<JSONObject>()
    private val requests = mutableListOf<JSONObject>()
    private var next = 0
    private var earlyBooked = false
    private var earlyForcesPsn = false

    init { dump() }

    @Synchronized private fun dump() {
        file.writeText(JSONObject().put("secrets", JSONObject(secrets as Map<*, *>)).put("booked", JSONArray(booked)).put("http", JSONArray(requests)).toString())
    }

    val store = object : SecretStore {
        override fun get(key: String): String? = synchronized(this@GoldenFakes) { secrets[key] }
        override fun has(key: String) = get(key) != null
        override fun put(key: String, value: String) = synchronized(this@GoldenFakes) { secrets[key] = value; dump() }
        override fun remove(key: String) = synchronized(this@GoldenFakes) { secrets.remove(key); dump() }
    }

    /** 0, 1, 2, … as bytes, shared by every caller in order. */
    val random = object : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) = synchronized(this@GoldenFakes) {
            for (i in bytes.indices) { bytes[i] = next.toByte(); next = (next + 1) and 0xFF }
        }
    }

    @Synchronized fun bookSoon(why: String) { booked += JSONObject().put("soon", why); dump() }

    /** The server Scheduler's booking rule with no early run ever started: a booked run is never run here. */
    @Synchronized fun bookRefresh(console: Refresh.Console): Instant {
        val at = Refresh.runAt(now, null)
        val force = console == Refresh.Console.PS5 || (earlyBooked && earlyForcesPsn)
        earlyBooked = true
        earlyForcesPsn = force
        booked += JSONObject().put("refresh", console.wire).put("run_at", at.iso()).put("force_psn", force)
        dump()
        return at
    }

    val http = object : Http {
        override fun request(req: HttpRequest): HttpResult = synchronized(this@GoldenFakes) {
            requests += JSONObject().put("url", req.url).put("method", req.method).put("headers", JSONObject(req.headers as Map<*, *>))
                .put("body", req.body?.let { String(it, Charsets.UTF_8) } ?: JSONObject.NULL).put("min_spacing_ms", req.minSpacingMs)
                .put("follow_redirects", req.followRedirects).put("timeout_ms", req.timeoutMs ?: JSONObject.NULL)
            dump()
            if (req.url.endsWith("/api/session_token")) {
                val form = String(req.body ?: ByteArray(0), Charsets.UTF_8).split('&')
                    .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                return when (form["session_token_code"]) {
                    "fixture-code-ok" -> HttpResult.Ok(200, """{"session_token":"fixture-nintendo-session-0000000001"}""", emptyMap())
                    "fixture-code-empty" -> HttpResult.Ok(200, "{}", emptyMap())
                    "fixture-code-down" -> HttpResult.NetworkError("UnknownHostException")
                    "fixture-code-busy" -> HttpResult.RateLimited(null)
                    else -> HttpResult.Failure(400, "{}")
                }
            }
            val cookie = req.headers["Cookie"] ?: ""
            when {
                "fixture-ok" in cookie -> HttpResult.Ok(200, """{"access_token":"fixture-access"}""", emptyMap(),
                    listOf("remid=fixture-rotated; Path=/; Secure", "_nx_mpcid=fixture-mpcid; Max-Age=3600"))
                "fixture-blank" in cookie -> HttpResult.Ok(200, """{"access_token":" "}""", emptyMap())
                "fixture-refused" in cookie -> HttpResult.Failure(401, "")
                "fixture-down" in cookie -> HttpResult.NetworkError("SocketTimeoutException")
                "fixture-busy" in cookie -> HttpResult.RateLimited(null)
                else -> HttpResult.Failure(503, "")
            }
        }
    }
}

/** Test-only socket adapter for the real ReceiverLogic and SQLite renderers, with fakes for the scheduler, secrets store and HTTP client. */
fun main(args: Array<String>) {
    Locale.setDefault(Locale.UK)
    TimeZone.setDefault(TimeZone.getTimeZone(Golden.ZONE))
    LocalZone.current = Golden.ZONE
    Journal.sink = {}
    Platform.elapsed = { 0L }
    val mode = args[0]
    val home = mode != "shield"
    val dir = File(args[1])
    check(dir.listFiles()?.isEmpty() == true)
    val seed = File(dir, "handmade.db")
    val original = Golden.handmadeDb(seed, GoldenData.observations(), Golden.defaultFixtures())
    // Discover's shelves as the collection job would leave them, from the invented catalogue answers (R4d).
    val catalogue = JSONObject(File("rust/golden/api/catalogue.json").readText())
    val games = catalogue.getJSONArray("games")
    val day = LocalDate.ofInstant(Golden.NOW, ZoneOffset.UTC)
    DiscoverStore.refresh(original, day) { endpoint, _ ->
        when (endpoint) { "games" -> games.toString(); "popularity_primitives" -> catalogue.getJSONArray("chart").toString(); else -> null }
    }
    if (mode == "saved") {
        original.insertObservations(listOf(
            WantToPlay("Harbour Lights", igdbId = 42).observation(Golden.NOW, "fixture-want"),
            PlayedChoice(43, "Lunar Field", true, platforms = setOf(8)).observation(Golden.NOW, "fixture-played"),
        ))
    }
    // Fail inside real transactions, after earlier statements have succeeded.
    original.writableDatabase.execSQL("CREATE TRIGGER fail_row BEFORE INSERT ON observations " +
        "WHEN NEW.dedupe_key = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
    original.writableDatabase.execSQL("CREATE TRIGGER fail_item BEFORE INSERT ON ach_items " +
        "WHEN NEW.ach_id = 'fixture-failure' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
    // R4d: a completion of IGDB game 1009 fails after its played row was inserted in the same save.
    original.writableDatabase.execSQL("CREATE TRIGGER fail_story BEFORE INSERT ON observations " +
        "WHEN NEW.kind = 'story' AND NEW.payload LIKE '%\"1009\"%' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
    (original.writableDatabase as AutoCloseable).close()
    seed.copyTo(File(dir, "rust.db"))
    val db = Db(JdbcOpener(seed.copyTo(File(dir, "kotlin.db")))) { Golden.NOW }
    val sql = db.readableDatabase
    val now = Golden.NOW
    val queued = java.util.concurrent.atomic.AtomicBoolean()
    val writes = ReceiverWrites(db, { now }) { queued.set(true) }
    DeriveRunner.clock = { now }
    val fakes = GoldenFakes(File(dir, "kotlin.fakes.json"), now)
    val secretWrites = ReceiverSecrets(fakes.store, db, { fakes.http }, { now }) { fakes.bookSoon(it) }
    val setup = ReportWeb.setupActions(fakes.store, fakes.http, { now }, fakes.random) { fakes.bookSoon(it) }
    val info = if (home) object : ServerInfo {
        override val urls = Golden.status(db).urls
        override fun lastRun() = null
        override fun nextRun() = null
        override fun dbBytes() = 0L
        override fun log() = emptyList<String>()
        override val defaultZone = Golden.ZONE
    } else null
    val host = object : Host {
        override val db = db
        override val secrets: SecretStore = fakes.store
        override val filesDir = dir
        override val debug = false
        override val buildSteamId = ""
        override fun bookSoon(why: String) = fakes.bookSoon(why)
        override fun bookRefresh(console: Refresh.Console) = fakes.bookRefresh(console)
        override fun reencodeIcon(bytes: ByteArray): ByteArray? = null
        override val signInByCode = home
        override val server = info
    }
    // Report decisions run derive and story inside the request, as in production. Ids are numbered per process.
    val ids = java.util.concurrent.atomic.AtomicLong()
    val decisions = ReportWeb.Decisions(db, { now }, { "fixture-${ids.incrementAndGet()}" },
        { DeriveRunner.runNow(db, clock = { now }) }, { StoryRunner.forGame(db, it) })
    // List writes share the decisions' id counter, as the Rust host's one new_id does.
    val newId = { "fixture-${ids.incrementAndGet()}" }
    // IgdbPhase.ask without the network: a query naming "busy" is refused, "offline" fails, "garbled" is not JSON, "nothing" is empty.
    // Every answer leads with a game named after the query's hash, so a different query shows in the results.
    val igdb = object : IgdbAsk {
        override fun <T> ask(endpoint: String, query: String, parse: (String) -> T?): T {
            if ("\"busy\"" in query) throw InvalidObservation("IGDB is busy. Try again shortly.")
            val hits = JSONArray().put(JSONObject().put("id", 990001).put("name", "Query ${query.hashCode()}")
                .put("cover", JSONObject().put("image_id", "co990001")).put("platforms", JSONArray(listOf(6, 48, 130, 167))).put("game_type", 0))
            for (i in 0 until games.length()) hits.put(games.get(i))
            val body = when {
                "\"offline\"" in query -> null
                "\"garbled\"" in query -> "{"
                "\"nothing\"" in query -> "[]"
                endpoint == "games" -> hits.toString()
                endpoint == "multiquery" -> JSONArray(Regex("query games \"([a-z0-9]+)\"").findAll(query)
                    .map { JSONObject().put("name", it.groupValues[1]).put("result", hits) }.toList()).toString()
                else -> null
            }
            return body?.let(parse) ?: throw InvalidObservation("IGDB is unavailable. Try again later.")
        }
    }
    // IgdbPhase.fetchSaved's cache write without the network: fixture details, or a cached miss.
    val savedDetails = { requested: List<Long> ->
        db.commitIgdb(Db.igdbMetaMissing(sql, requested).map { id ->
            val g = (0 until games.length()).map { games.getJSONObject(it) }.firstOrNull { it.optLong("id") == id }
            if (g == null) IgdbWrite.Meta(id, "{}", null, null, now.iso())
            else IgdbMeta.trim(g, null).let { IgdbWrite.Meta(id, it.toString(), IgdbMeta.genresColumn(it), IgdbMeta.releasedColumn(it), now.iso(), IgdbMeta.coverId(g)) }
        })
    }
    // SgdbPhase.artOptions without the network: the matched key, then the fixture images.
    val artOptions = { id: Long, role: ArtRole ->
        val game = db.artworkGame(id) ?: throw InvalidObservation("Reload the game to check its artwork match.")
        SgdbPick.options(game.match!!.sgdbId!!, role, SgdbParse.images(catalogue.getJSONObject("sgdb").toString())!!)
    }
    val hooks = WebHooks(
        now = { now },
        page = { csrf ->
            val data = ReportQueries.load(sql, now, listOf("steam", "psn", "xbox", "nintendo", "derive"))
            Html.render(data, csrf, Golden.ZONE, Golden.shown(), if (home) Golden.status(db) else null)
        },
        resolve = decisions::resolve,
        artChoice = decisions::art,
        storyChoice = decisions::story,
        goalChoice = decisions::goal,
        prefChoice = decisions::pref,
        game = { key, csrf ->
            ReportWeb.gamePage(sql, key, csrf, { now },
                { Db.savedIgdbDetail(sql, it) }, { entry, url -> db.savedArt(entry, url).second })
        },
        achievements = { key -> ReportQueries.loadGame(sql, now, key)?.let { AchView.page(it) } },
        replay = { year ->
            val input = ReportQueries.loadReplay(sql, now, year ?: Replay.defaultYear(now))
            ReplayPage.render(Replay.compute(input), input)
        },
        replayCover = { id ->
            val art = ReportQueries.loadArt(sql, id)[id]
            val url = (art?.poster ?: art?.backdrop)?.src
            if (url?.endsWith("/480/library_600x900.jpg") == true)
                Response(200, "", "image/jpeg", listOf("X-Content-Type-Options" to "nosniff"), stream = { it.write(byteArrayOf(0, -1, 42)) })
            else null
        },
        readIcon = { PhoneIconRows.read(sql, it) },
        storeIcon = { pkg, bytes -> PhoneIcons.store(sql, pkg, bytes, Icons::reencode) },
        gameSearch = { term ->
            DiscoverStore.search(sql, igdb.ask("games", IgdbApi.search(term, covers = true, details = true), Discover::searchResults).take(10))
        },
        wantSearch = { term -> igdb.ask("games", IgdbApi.search(term, covers = true, details = false), IgdbParse::search).take(10) },
        continueChoice = { db.storeContinue(it, now, newId) },
        wantChoice = { db.storeWant(it, now, newId) },
        wantMove = { db.moveWant(it, now, newId) },
        discover = { DiscoverStore.report(db, it, true, day, now, newId) },
        bulkPlayed = { DiscoverStore.bulk(db, it, igdb, savedDetails, now, newId) },
        artOptions = artOptions,
        setup = { setup.save(it) },
        nintendoSignIn = { setup.nintendo(it) },
        server = info?.let { i -> { body -> ServerActions.handle(host, i, body, now, fakes.random) } },
    )
    ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
        println(server.localPort)
        kotlin.concurrent.thread(isDaemon = true) {
            while (readLine() == "drain") {
                val pending = queued.getAndSet(false)
                if (pending) {
                    DeriveRunner.rebuild(sql)?.let {
                        db.recordRun("derive", now.iso(), now.iso(), true, null, it.playDays, 0L)
                    }
                    StoryResults.recompute(DbStoryStore(sql), { 0L }, null, null)
                }
                println(if (pending) "derived" else "idle")
            }
        }
        while (true) server.accept().use { socket ->
            socket.soTimeout = 10_000
            val response = ReceiverLogic.handle(
                socket.getInputStream().buffered(), { Golden.TOKEN.takeUnless { mode == "unprovisioned" } },
                sink = writes::insert,
                export = { since, limit -> Export.page(db, since, limit) },
                gpg = writes::storeGpg,
                web = hooks,
                phoneToken = { "golden-phone-placeholder" },
                refresh = fakes::bookRefresh, eaSession = secretWrites::storeEaSession,
                signIn = if (home) { code -> secretWrites.signIn(code, "127.0.0.1") } else null,
            )
            if (!response.isNone) response.writeTo(socket.getOutputStream())
        }
    }
}
