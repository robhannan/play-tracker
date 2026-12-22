package io.github.robhannan.playtracker.server.golden

import io.github.robhannan.playtracker.core.LocalZone
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ReceiverLogic
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.DbStoryStore
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.derive.Synthetic
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.Platform
import io.github.robhannan.playtracker.core.report.GameKey
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.Replay
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.report.ServerStatus
import io.github.robhannan.playtracker.core.setup.Setup
import io.github.robhannan.playtracker.server.JdbcOpener
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/**
 * `playd golden <out-dir>` (WP16 R0): writes the golden corpus, what this Kotlin code produces for fixed inputs, for the Rust port to be tested against.
 * Layout, formats and comparison rules are in `rust/golden/README.md`. Everything is fixed: the clock ([NOW], [PARSE_AT]), the zone ([ZONE]), the locale,
 * the receiver token behind the CSRF value ([TOKEN], a made-up placeholder) and the inputs; no network, no secrets store. Only `parsers/`, `derive/` and
 * `pages/` are written (each emptied first, so a case that goes away goes from the corpus too); the hand-written READMEs and R1's `schema/` are left alone.
 */
object Golden {
    /** The report's clock: Friday 18 December 2026, 21:00 in London (UTC in winter). */
    val NOW: Instant = Instant.parse("2026-12-18T21:00:00Z")
    /** The parsers' "now" (`observed_at` of the first run; later runs add an hour or a day). */
    val PARSE_AT: Instant = Instant.parse("2026-12-15T10:00:00Z")
    /** `fetched_at` of the seeded achievement rows. */
    const val SEED_AT = "2026-12-18T20:00:10Z"
    val ZONE: ZoneId = ZoneId.of("Europe/London")
    /** A made-up receiver token, not a secret: the pages' CSRF value is derived from it ([ReceiverLogic.csrfValue]). */
    const val TOKEN = "golden-receiver-token-not-a-secret"
    private val OUTPUTS = listOf("parsers", "derive", "pages")

    /** Settings' stored values for the pages (made up; secrets are shown masked, as Settings does). */
    private val STORED = mapOf(
        Setup.STEAM_ID to "76561190000000001",
        "steam.apikey" to "0123456789abcdef0123456789abcdef",
        "xbox.openxbl" to "golden-openxbl-key-placeholder",
        "igdb.clientid" to "goldenclientid000000",
    )

    /** The hand-made set's game pages: one per kind of game. */
    private val GAME_PAGES = linkedMapOf(
        "game-merged" to KeyRef("steam", "900001"),          // Starfall Odyssey: PS5 + Deck merged by name, primary, imported days
        "game-user-merged" to KeyRef("psn", "CUSA90002_00"),  // Lantern Keep: a user merge, manual story "finished"
        "game-unknown-time" to KeyRef("xbox", "9000006"),     // Iron Harbor: Xbox, minutes unknown
        "game-achievements" to KeyRef("steam", "480"),        // Example Quest: achievements from the Steam fixture
        "game-story" to KeyRef("steam", "900008"),            // Paper Crown: story finished by an achievement
        "game-android" to KeyRef("android", "com.example.puzzlebox"),  // Puzzle Box: phone sessions
        "game-mac" to KeyRef("mac", "com.example.lighthouse"),  // Lighthouse Shift: Mac sessions
        "game-import" to KeyRef("import:play-activity", "title:tide-pool-tales"),  // Tide Pool Tales: an import only
    )

    private val DERIVED = listOf("games", "game_aliases", "play_days", "lifetime_totals", "sessions", "story_result")

    fun run(out: File, fixtures: File) {
        require(fixtures.isDirectory) { "fixtures not found: $fixtures" }
        Locale.setDefault(Locale.UK)
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE))
        LocalZone.current = ZONE
        Journal.sink = {}
        Platform.elapsed = { 0L }
        out.mkdirs()
        for (d in OUTPUTS) File(out, d).deleteRecursively()

        GoldenParsers(fixtures, File(out, "parsers")).run()
        val tmp = Files.createTempDirectory("playd-golden").toFile()
        try {
            synthetic(File(out, "derive/synthetic"), tmp)
            handmade(File(out, "derive/handmade"), File(out, "pages"), tmp, fixtures)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** The benchmark data set, smaller than the bench's year so the corpus stays a few hundred KB: the parameters are in `params.json`. */
    private fun synthetic(dir: File, tmp: File) {
        val params = mapOf("seed" to 7L, "games" to 40L, "played" to 8L, "start" to "2026-01-01T00:00:00Z", "days" to 120L)
        val obs = Synthetic.year(seed = 7, games = 40, played = 8, start = Instant.parse("2026-01-01T00:00:00Z"), days = 120)
        writeText(File(dir, "params.json"), GoldenJson.write(params) + "\n")
        val db = build(File(tmp, "synthetic.db"), obs) {}
        writeSet(dir, obs, db.writableDatabase)
        (db.writableDatabase as AutoCloseable).close()
    }

    internal fun status(db: Db) = ServerStatus(
        listOf("http://192.168.1.20:8473"), Instant.parse("2026-12-18T20:00:00Z"), Instant.parse("2026-12-18T21:00:00Z"),
        db.observationCount(), 1_048_576L, listOf("2026-12-18 20:00:17 derive: 13 games", "2026-12-18 20:00:18 collect run done"), ZONE, false, ZONE,
    )

    internal fun shown() = Setup.SHOWN_KEYS.sorted().associateWith { Setup.shown(it, STORED[it]) }

    internal fun handmadeDb(file: File, obs: List<Observation>, fixtures: File): Db {
        val steam = SteamAch.parse(200, File(fixtures, "ach/steam_player.json").readText(), "480", SEED_AT) as SteamAch.Reply.Ok
        return build(file, obs) { db ->
            db.commitAch(GoldenData.achievements(steam.items))
            db.commitAchItems(steam.items + GoldenData.paperCrownItems())
            db.upsertArtHints(GoldenData.artHints())
            for (r in GoldenData.RUNS) db.recordRun(r[0] as String, r[1] as String, r[2] as String, r[3] as Boolean, r[4] as String?, r[5] as Int?, r[6] as Long)
        }
    }

    private fun handmade(dir: File, pages: File, tmp: File, fixtures: File) {
        val obs = GoldenData.observations()
        val db = handmadeDb(File(tmp, "handmade.db"), obs, fixtures)
        val sql = db.writableDatabase
        writeSet(dir, obs, sql)
        for (t in listOf("achievements", "ach_items", "art", "runs")) writeText(File(dir, "seed/$t.jsonl"), GoldenJson.lines(rows(sql, t)))

        val csrf = ReceiverLogic.csrfValue(TOKEN)
        val setup = shown()
        val data = ReportQueries.load(sql, NOW, listOf("steam", "psn", "xbox", "nintendo", "derive"))
        val server = status(db)
        writeText(File(pages, "report.html"), Html.render(data, csrf, ZONE, setup, null))
        writeText(File(pages, "report-server.html"), Html.render(data, csrf, ZONE, setup, server))
        for ((name, key) in GAME_PAGES) {
            val detail = ReportQueries.loadGame(sql, NOW, key) ?: error("no game for $key")
            writeText(File(pages, "$name.html"), GamePage.render(detail, csrf, ZONE))
        }
        val year = Replay.defaultYear(NOW, ZONE)
        val input = ReportQueries.loadReplay(sql, NOW, year)
        writeText(File(pages, "replay.html"), ReplayPage.render(Replay.compute(input, ZONE), input, ZONE))

        val context = sortedMapOf<String, Any?>(
            "now" to NOW.toString(), "zone" to ZONE.id, "locale" to "en-GB", "receiver_token" to TOKEN, "csrf" to csrf,
            "data_set" to "derive/handmade (observations.jsonl, then seed/*.jsonl)",
            "expected_sources" to listOf("steam", "psn", "xbox", "nintendo", "derive"),
            "setup" to setup, "replay_year" to year.toLong(),
            "server_status" to mapOf(
                "urls" to server.urls, "last_run" to server.lastRun, "next_run" to server.nextRun, "observations" to server.observations,
                "db_bytes" to server.dbBytes, "log" to server.log, "zone" to server.zone, "zone_from_settings" to server.zoneFromSettings, "default_zone" to server.defaultZone,
            ),
            "pages" to linkedMapOf<String, Any?>(
                "report.html" to mapOf("route" to "/", "server" to false),
                "report-server.html" to mapOf("route" to "/", "server" to true, "note" to "the home server's report: Settings includes This server"),
                "replay.html" to mapOf("route" to "/replay", "year" to year.toLong()),
            ).also { m -> GAME_PAGES.forEach { (n, k) -> m["$n.html"] = mapOf("route" to GameKey.href(k), "key" to mapOf("source" to k.source, "source_game_id" to k.sourceGameId)) } },
        )
        writeText(File(pages, "context.json"), GoldenJson.write(context) + "\n")
        (sql as AutoCloseable).close()
    }

    /** A fresh database (the current schema) with [obs] and [seed], derived and story-classified as the server does after a collect run. */
    private fun build(file: File, obs: List<Observation>, seed: (Db) -> Unit): Db {
        val db = Db(JdbcOpener(file))
        val r = db.insertObservations(obs)
        check(r.stored == obs.size) { "only ${r.stored} of ${obs.size} observations stored" }
        seed(db)
        DeriveRunner.rebuild(db.writableDatabase, force = true) ?: error("derive did nothing")
        StoryResults.recompute(DbStoryStore(db.writableDatabase), { 0L }, null, null)
        return db
    }

    private fun writeSet(dir: File, obs: List<Observation>, db: SqlDb) {
        writeText(File(dir, "observations.jsonl"), GoldenJson.lines(obs.map(GoldenJson::observation)))
        for (t in DERIVED) writeText(File(dir, "$t.jsonl"), GoldenJson.lines(rows(db, t, if (t == "sessions") "WHERE basis = 'exact'" else "")))
    }

    /** Every row of [table] as column -> value (SQLite's own types), sorted by all columns in order. */
    fun rows(db: SqlDb, table: String, where: String = ""): List<Map<String, Any?>> {
        val cols = db.rawQuery("PRAGMA table_info($table)", null).use { c -> buildList { if (c.moveToFirst()) do add(c.getString(1)) while (c.moveToNext()) } }
        val select = cols.joinToString(", ") { "typeof($it), $it" }
        val order = (1..cols.size).joinToString(", ") { (it * 2).toString() }
        return db.rawQuery("SELECT $select FROM $table $where ORDER BY $order", null).use { c ->
            buildList {
                if (c.moveToFirst()) do {
                    add(cols.indices.associate { i ->
                        cols[i] to when (val type = c.getString(i * 2)) {
                            "null" -> null
                            "integer" -> c.getLong(i * 2 + 1)
                            "real" -> c.getDouble(i * 2 + 1)
                            "text" -> c.getString(i * 2 + 1)
                            else -> error("$table.${cols[i]}: $type values are not written to the corpus")
                        }
                    })
                } while (c.moveToNext())
            }
        }
    }

    /** Writes UTF-8 with `\n` line ends, making the directories. */
    fun writeText(f: File, text: String) {
        f.parentFile.mkdirs()
        f.writeText(text, Charsets.UTF_8)
    }

    /** The fixtures directory when none is given: the repo's, from `android/` or the repo root. */
    fun defaultFixtures(): File = listOf("core/src/testFixtures/resources", "android/core/src/testFixtures/resources", "../core/src/testFixtures/resources")
        .map { File(it) }.firstOrNull { it.isDirectory } ?: File("core/src/testFixtures/resources")
}
