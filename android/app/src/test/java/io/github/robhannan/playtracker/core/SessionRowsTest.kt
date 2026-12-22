package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.android.Db
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import io.github.robhannan.playtracker.core.derive.SessionRow
import io.github.robhannan.playtracker.core.derive.SessionSql
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Derive's `exact` rows of the `sessions` table (WP7/WP14): what [Derive] emits from `session` observations, and what [SessionSql] does to a real
 * SQLite table (the Mac's `sqlite3`, with the app's own CREATE statement): derive's rows are replaced, WP8's `unknown_game` / `inferred` rows stay,
 * and the report's query finds the phone's sessions.
 */
class SessionRowsTest {
    private var seq = 0
    private val logs = ArrayList<String>()

    private fun session(src: String, id: String, title: String?, at: String, start: String, end: String?, plat: String = src) =
        Observation(src, Kind.SESSION, at, id, title, plat, JSONObject().put("start", start).put("end", end ?: JSONObject.NULL), "s${seq++}")

    private fun total(src: String, id: String, title: String, plat: String, at: String, minutes: Int) =
        Observation(src, Kind.TOTAL, at, id, title, plat, JSONObject().put("minutes", minutes).put("last_played", at).put("first_played", JSONObject.NULL), "t${seq++}")

    private fun merge(at: String, a: Pair<String, String>, b: Pair<String, String>): Observation {
        fun k(p: Pair<String, String>) = JSONObject().put("source", p.first).put("source_game_id", p.second)
        return Observation("manual", Kind.ALIAS, at, null, null, null, JSONObject().put("action", "merge").put("a", k(a)).put("b", k(b)), "a${seq++}")
    }

    private fun run(list: List<Observation>): DeriveResult = Derive.run(list, { logs.add(it) })
    private fun gameOf(r: DeriveResult, source: String, id: String) = r.aliases.single { it.source == source && it.sourceGameId == id }.gameId

    /** Mac and phone sessions together: an open-then-closed pair, an away split, a backwards one and one still open. */
    private fun mixed() = listOf(
        session("mac", "com.x", "Mac Game", "2026-12-15T19:00:00Z", "2026-12-15T18:00:00Z", "2026-12-15T18:30:00Z"),
        session("mac", "com.x", "Mac Game", "2026-12-15T23:00:00Z", "2026-12-15T22:50:00Z", "2026-12-15T22:40:00Z"),   // ends before it starts
        // the phone sends a session open, then closed (the same start): one row, with the end
        session("android", "com.example.puzzle", "Puzzle", "2026-12-15T20:01:00Z", "2026-12-15T20:00:00Z", null),
        session("android", "com.example.puzzle", "Puzzle", "2026-12-15T20:06:00Z", "2026-12-15T20:00:00Z", "2026-12-15T20:06:00Z"),
        // away split: the phone left the game for five minutes, so two sessions
        session("android", "com.example.racer", "Racer", "2026-12-15T21:20:00Z", "2026-12-15T21:00:00Z", "2026-12-15T21:20:00Z"),
        session("android", "com.example.racer", "Racer", "2026-12-15T21:40:00Z", "2026-12-15T21:25:00Z", "2026-12-15T21:40:00Z"),
        // still open, never closed: not a row (nor play-day minutes) until it is
        session("android", "com.example.idle", "Idle", "2026-12-16T09:01:00Z", "2026-12-16T09:00:00Z", null),
    )

    @Test fun deriveEmitsOneExactRowPerClosedSession() {
        val r = run(mixed())
        val mac = gameOf(r, "mac", "com.x"); val puzzle = gameOf(r, "android", "com.example.puzzle"); val racer = gameOf(r, "android", "com.example.racer")
        assertEquals(
            listOf(
                SessionRow(mac, "mac", "2026-12-15T18:00:00Z", "2026-12-15T18:30:00Z"),
                SessionRow(puzzle, "android", "2026-12-15T20:00:00Z", "2026-12-15T20:06:00Z"),
                SessionRow(racer, "android", "2026-12-15T21:00:00Z", "2026-12-15T21:20:00Z"),
                SessionRow(racer, "android", "2026-12-15T21:25:00Z", "2026-12-15T21:40:00Z"),
            ).sortedWith(compareBy({ it.gameId }, { it.start })),
            r.sessions,
        )
        assertTrue(r.sessions.all { it.basis == "exact" })
        assertEquals(1, logs.count { it.contains("ends before it starts") })
        // the rows agree with the play days they come from
        assertEquals(listOf(30, 6, 35), listOf(mac, puzzle, racer).map { g -> r.playDays.single { it.gameId == g }.minutes })
        // the order of arrival doesn't matter
        assertEquals(r.sessions, run(mixed().reversed()).sessions)
    }

    @Test fun aSessionGetsTheGameItsKeyResolvesTo() {
        val obs = listOf(
            total("steam", "123", "Space Game", "steam", "2026-12-14T10:00:00Z", 600),
            session("mac", "com.space", "SpaceGame.app", "2026-12-15T19:00:00Z", "2026-12-15T18:00:00Z", "2026-12-15T18:45:00Z"),
        )
        val apart = run(obs)
        assertEquals(2, apart.games.size)
        val merged = run(obs + merge("2026-12-15T20:00:00Z", "mac" to "com.space", "steam" to "123"))
        assertEquals(1, merged.games.size)
        assertEquals(listOf(SessionRow(gameOf(merged, "steam", "123"), "mac", "2026-12-15T18:00:00Z", "2026-12-15T18:45:00Z")), merged.sessions)
    }

    @Test fun timesAreNormalisedToWholeSecondUtc() {
        val r = run(listOf(session("mac", "com.x", "X", "2026-12-15T19:00:00Z", "2026-12-15T18:00:00.250Z", "2026-12-15T18:30:00.900Z")))
        assertEquals(SessionRow(1, "mac", "2026-12-15T18:00:00Z", "2026-12-15T18:30:00Z"), r.sessions.single())
    }

    @Test fun quotesAreEscaped() {
        assertEquals("'it''s'", SessionSql.quote("it's"))
        assertEquals(listOf("INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (1,'mac','a','b','exact'),(2,'android','c','d','exact')"),
            SessionSql.inserts(listOf(SessionRow(1, "mac", "a", "b"), SessionRow(2, "android", "c", "d"))))
        assertEquals(3, SessionSql.inserts(List(5) { SessionRow(it, "mac", "a", "b") }, chunk = 2).size)
        assertTrue(SessionSql.inserts(emptyList()).isEmpty())
    }

    @Test fun version16OnlyForgetsTheDeriveSignature() {
        assertEquals(19, Db.VERSION)
        assertEquals(listOf("DELETE FROM source_state WHERE source = 'derive'"), Db.MIGRATION_V16_SQL)
        assertTrue(Db.MIGRATIONS.containsKey(16))
    }

    // ---- against a real SQLite: the app's CREATE TABLE, derive's statements, the report's query ----

    private fun sqlite(db: File, sql: String): List<String> {
        val p = ProcessBuilder("sqlite3", "-bail", "-separator", "|", db.path).redirectErrorStream(true).start()
        p.outputStream.use { it.write(sql.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals("sqlite3 failed: $out", 0, p.waitFor())
        return out.lines().filter { it.isNotEmpty() }
    }

    private fun sqliteAvailable() = runCatching { ProcessBuilder("sqlite3", "-version").start().waitFor() == 0 }.getOrDefault(false)

    /** What [io.github.robhannan.playtracker.android.Db.replaceDerived] does to `sessions`, in one transaction. */
    private fun replaceSql(r: DeriveResult) = "BEGIN;\n${SessionSql.DELETE_DERIVED};\n" + SessionSql.inserts(r.sessions).joinToString("") { "$it;\n" } + "COMMIT;\n"

    @Test fun aRebuildReplacesDerivedRowsAndKeepsWp8Rows() {
        assumeTrue("sqlite3 not on PATH", sqliteAvailable())
        val db = File.createTempFile("sessions", ".db").apply { delete(); deleteOnExit() }
        val create = Db.SCHEMA_V1.single { it.trimStart().startsWith("CREATE TABLE sessions") }
        sqlite(db, "$create;\n" +
            // WP8's rows (not from observations) and a stale derived row from an earlier rebuild
            "INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (NULL,'ps5','2026-12-14T18:00:00Z','2026-12-14T19:00:00Z','unknown_game');\n" +
            "INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (7,'ps5','2026-12-14T20:00:00Z','2026-12-14T21:00:00Z','inferred');\n" +
            "INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (9,'mac','2026-12-01T10:00:00Z','2026-12-01T11:00:00Z','exact');\n")

        val phone = Observation.parseArray(PhoneFixtures.PHONE_BATCH, forReceiver = true)
        val r = run(phone + mixed())
        sqlite(db, replaceSql(r))
        sqlite(db, replaceSql(r))  // a second rebuild gives the same table, not doubles

        val rows = sqlite(db, "SELECT ifnull(game_id,''), platform, start, ifnull(end,''), basis FROM sessions ORDER BY basis, start, platform;")
        val exact = r.sessions.sortedWith(compareBy({ it.start }, { it.platform })).map { "${it.gameId}|${it.platform}|${it.start}|${it.end}|exact" }
        assertEquals(4, exact.size)
        assertEquals(
            exact +
                "7|ps5|2026-12-14T20:00:00Z|2026-12-14T21:00:00Z|inferred" + "|ps5|2026-12-14T18:00:00Z|2026-12-14T19:00:00Z|unknown_game",
            rows,
        )
        assertTrue(rows.none { it.startsWith("9|") })  // the stale derived row went

        // The report's session list (ReportQueries.loadSessions) now has the phone's sessions, with their games.
        val report = sqlite(db, SessionSql.REPORT_SELECT.replace("?", SessionSql.quote("2026-12-01")) + " ORDER BY start;")
        val racer = gameOf(r, "android", "com.example.racer")
        assertTrue(report.contains("$racer|android|2026-12-15T21:00:00Z|2026-12-15T21:30:00Z|exact"))
        assertTrue(report.none { it.endsWith("|unknown_game") })  // no game: the list leaves it to the unknown-game section
    }
}
