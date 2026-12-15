package io.github.robhannan.playtracker.android

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.robhannan.playtracker.core.IngestResult
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtJobRow
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import org.json.JSONObject

class RunRow(
    val source: String, val startedAt: String, val finishedAt: String?, val ok: Boolean,
    val error: String?, val count: Int?, val cpuMs: Long?, val rxBytes: Long? = null, val txBytes: Long? = null,
)

/** databases/play.db, schema 4.2. Version 1 is the whole schema; later changes add entries to [MIGRATIONS] (2: test-data cleanup, 3: runs.rx_bytes and tx_bytes, 4: lifetime_totals.at_least, 5: the `art` table, 6: the `achievements` table). */
class Db private constructor(context: Context) : SQLiteOpenHelper(context.applicationContext, "play.db", null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        SCHEMA_V1.forEach(db::execSQL)
        onUpgrade(db, 1, VERSION)  // a fresh database gets the later additive changes too (v2 deletes nothing on an empty db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (v in oldVersion + 1..newVersion) {
            (MIGRATIONS[v] ?: throw IllegalStateException("no migration to $v")).invoke(db)
        }
    }

    /** INSERT OR IGNORE on dedupe_key; reports what was stored and what was already there. */
    fun insertObservations(list: List<Observation>): IngestResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val r = insertIn(db, list)
            db.setTransactionSuccessful()
            return r
        } finally {
            db.endTransaction()
        }
    }

    /** One source's observations and its new state, atomically. */
    fun commitSource(source: String, list: List<Observation>, state: JSONObject): IngestResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val r = insertIn(db, list)
            db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                arrayOf(source, state.toString()),
            )
            db.setTransactionSuccessful()
            return r
        } finally {
            db.endTransaction()
        }
    }

    private fun insertIn(db: SQLiteDatabase, list: List<Observation>): IngestResult {
        var stored = 0
        for (o in list) {
            val cv = ContentValues().apply {
                put("source", o.source)
                put("kind", o.kind.wire)
                put("observed_at", o.observedAt)
                if (o.sourceGameId == null) putNull("source_game_id") else put("source_game_id", o.sourceGameId)
                if (o.title == null) putNull("title") else put("title", o.title)
                if (o.platform == null) putNull("platform") else put("platform", o.platform)
                put("payload", o.payload.toString())
                if (o.dedupeKey == null) putNull("dedupe_key") else put("dedupe_key", o.dedupeKey)
            }
            if (db.insertWithOnConflict("observations", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) stored++
        }
        return IngestResult(stored, list.size - stored)
    }

    fun getState(source: String): JSONObject? =
        readableDatabase.rawQuery("SELECT state FROM source_state WHERE source = ?", arrayOf(source)).use {
            if (it.moveToFirst()) runCatching { JSONObject(it.getString(0)) }.getOrNull() else null
        }

    fun recordRun(source: String, startedAt: String, finishedAt: String, ok: Boolean, error: String?, count: Int?, cpuMs: Long?, rxBytes: Long? = null, txBytes: Long? = null) {
        val cv = ContentValues().apply {
            put("source", source); put("started_at", startedAt); put("finished_at", finishedAt)
            put("ok", if (ok) 1 else 0)
            if (error == null) putNull("error") else put("error", error)
            if (count == null) putNull("count") else put("count", count)
            if (cpuMs == null) putNull("cpu_ms") else put("cpu_ms", cpuMs)
            if (rxBytes == null) putNull("rx_bytes") else put("rx_bytes", rxBytes)
            if (txBytes == null) putNull("tx_bytes") else put("tx_bytes", txBytes)
        }
        writableDatabase.insert("runs", null, cv)
    }

    /** The most recent run of each source. */
    fun lastRuns(): List<RunRow> = readableDatabase.rawQuery(
        "SELECT source, started_at, finished_at, ok, error, count, cpu_ms FROM runs r WHERE rowid = " +
            "(SELECT rowid FROM runs WHERE source = r.source ORDER BY started_at DESC, rowid DESC LIMIT 1) ORDER BY source",
        null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(
                RunRow(
                    c.getString(0), c.getString(1), c.getString(2), c.getInt(3) == 1,
                    c.getString(4), if (c.isNull(5)) null else c.getInt(5), if (c.isNull(6)) null else c.getLong(6),
                ),
            )
        }
    }

    // ---- artwork (the `art` table; see core/art/Art.kt) ----

    /** Records the URLs sources reported. A row whose URL is unchanged is not written at all; a changed URL goes back to pending. */
    fun upsertArtHints(hints: List<ArtHint>) {
        if (hints.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement(
                "INSERT INTO art(source, source_game_id, role, url, shape) VALUES(?, ?, ?, ?, ?) " +
                    "ON CONFLICT(source, source_game_id, role) DO UPDATE SET url = excluded.url, shape = excluded.shape, status = 'pending', tries = 0, next_try = NULL " +
                    "WHERE art.url <> excluded.url",
            ).use { st ->
                for (h in hints) {
                    st.bindString(1, h.source); st.bindString(2, h.sourceGameId); st.bindString(3, h.role.wire); st.bindString(4, h.url); st.bindString(5, h.shape.wire)
                    st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- achievements (the `achievements` table; see core/ach/Ach.kt) ----

    /**
     * Stores achievement rows (an upsert per source key; a row that says the same as the stored one is not written, so the hourly Xbox rows cost no
     * writes while nothing moves) and, in the same transaction, the achievement state rows ([states]: `source_state` name -> JSON, e.g. `ach:steam`).
     */
    fun commitAch(rows: List<AchRow>, states: Map<String, JSONObject> = emptyMap()) {
        if (rows.isEmpty() && states.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (rows.isNotEmpty()) db.compileStatement(
                "INSERT INTO achievements(source, source_game_id, earned, total, points_earned, points_total, completed, last_unlock, detail_json, fetched_at, status) " +
                    "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(source, source_game_id) DO UPDATE SET earned = excluded.earned, total = excluded.total, " +
                    "points_earned = excluded.points_earned, points_total = excluded.points_total, completed = excluded.completed, last_unlock = excluded.last_unlock, " +
                    "detail_json = excluded.detail_json, fetched_at = excluded.fetched_at, status = excluded.status " +
                    "WHERE achievements.earned IS NOT excluded.earned OR achievements.total IS NOT excluded.total OR achievements.points_earned IS NOT excluded.points_earned " +
                    "OR achievements.points_total IS NOT excluded.points_total OR achievements.completed IS NOT excluded.completed OR achievements.last_unlock IS NOT excluded.last_unlock " +
                    "OR achievements.detail_json IS NOT excluded.detail_json OR achievements.status IS NOT excluded.status",
            ).use { st ->
                for (r in rows) {
                    st.clearBindings()
                    st.bindString(1, r.source); st.bindString(2, r.sourceGameId); st.bindLong(3, r.earned.toLong())
                    if (r.total == null) st.bindNull(4) else st.bindLong(4, r.total.toLong())
                    if (r.pointsEarned == null) st.bindNull(5) else st.bindLong(5, r.pointsEarned.toLong())
                    if (r.pointsTotal == null) st.bindNull(6) else st.bindLong(6, r.pointsTotal.toLong())
                    st.bindLong(7, if (r.completed) 1 else 0)
                    if (r.lastUnlock == null) st.bindNull(8) else st.bindString(8, r.lastUnlock)
                    if (r.detail == null) st.bindNull(9) else st.bindString(9, r.detail.toString())
                    st.bindString(10, r.fetchedAt); st.bindString(11, r.status)
                    st.executeInsert()
                }
            }
            for ((name, state) in states) db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state", arrayOf(name, state.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private val LAST_PLAYED = "(SELECT MAX(p.date) FROM play_days p WHERE p.game_id = g.game_id)"

    /** Art rows that are not downloaded, for games the app knows (a hint for a key with no game yet waits), with each game's last played date. */
    fun artToDo(): List<ArtJobRow> = readableDatabase.rawQuery(
        "SELECT a.source, a.source_game_id, a.role, a.url, a.status, a.tries, a.next_try, $LAST_PLAYED FROM art a " +
            "JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id WHERE a.status <> 'ok'",
        null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val role = ArtRole.parse(c.getString(2)) ?: continue
                add(ArtJobRow(c.getString(0), c.getString(1), role, c.getString(3), ArtStatus.parse(c.getString(4)), c.getInt(5), c.getString(6), c.getString(7)))
            }
        }
    }

    /** Stored files with their game's last played date: (file, bytes, lastPlayed). */
    fun artFiles(): List<Triple<String, Long, String?>> = readableDatabase.rawQuery(
        "SELECT a.file, a.bytes, $LAST_PLAYED FROM art a LEFT JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id " +
            "WHERE a.status = 'ok' AND a.file IS NOT NULL",
        null,
    ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getLong(1), c.getString(2))) } }

    fun artStored(r: ArtJobRow, file: String, bytes: Int, w: Int, h: Int, shape: ArtShape, at: String) {
        writableDatabase.execSQL(
            "UPDATE art SET status = 'ok', file = ?, bytes = ?, w = ?, h = ?, shape = ?, fetched_at = ?, tries = 0, next_try = NULL " +
                "WHERE source = ? AND source_game_id = ? AND role = ?",
            arrayOf<Any?>(file, bytes, w, h, shape.wire, at, r.source, r.sourceGameId, r.role.wire),
        )
    }

    fun artFailed(r: ArtJobRow, status: ArtStatus, tries: Int, nextTry: String) {
        writableDatabase.execSQL(
            "UPDATE art SET status = ?, tries = ?, next_try = ? WHERE source = ? AND source_game_id = ? AND role = ?",
            arrayOf<Any?>(status.wire, tries, nextTry, r.source, r.sourceGameId, r.role.wire),
        )
    }

    /** Files deleted to keep the cache under its cap: their rows go back to pending, due again after [nextTry]. */
    fun artEvicted(files: List<String>, nextTry: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (f in files) db.execSQL("UPDATE art SET status = 'pending', file = NULL, bytes = NULL, next_try = ? WHERE file = ?", arrayOf(nextTry, f))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** The stored file name and content type of one downloaded image, or null. */
    fun artFile(source: String, sourceGameId: String, role: ArtRole): String? =
        readableDatabase.rawQuery(
            "SELECT file FROM art WHERE source = ? AND source_game_id = ? AND role = ? AND status = 'ok' AND file IS NOT NULL",
            arrayOf(source, sourceGameId, role.wire),
        ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun deriveSignature(): String = signature(readableDatabase)

    fun readDeriveInput(): List<Observation> = readDeriveInput(readableDatabase)

    /** Drops and refills the derived tables from [result] in one transaction, and keeps [signature] (what it was derived from) with them. */
    fun replaceDerived(result: DeriveResult, signature: String) = replaceDerived(writableDatabase, result, signature)

    fun observationCount(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getLong(0) }

    companion object {
        const val VERSION = 6
        private val DERIVE_KINDS = Derive.KINDS.joinToString(",") { "'${it.wire}'" }

        /** Count and highest id of the observations derive reads: unchanged means a rebuild would give the same tables. */
        fun signature(db: SQLiteDatabase): String =
            db.rawQuery("SELECT COUNT(*), COALESCE(MAX(id), 0) FROM observations WHERE kind IN ($DERIVE_KINDS)", null).use { it.moveToFirst(); "${it.getLong(0)}:${it.getLong(1)}" }

        fun derivedSignature(db: SQLiteDatabase): String? =
            db.rawQuery("SELECT state FROM source_state WHERE source = 'derive'", null).use {
                if (it.moveToFirst()) runCatching { JSONObject(it.getString(0)).optString("sig") }.getOrNull() else null
            }

        /**
         * The observations derive needs (totals, dailies, sessions, alias decisions), in id order. Each row comes back as one string
         * (fields joined with the unit separator U+001F, which JSON text never contains raw): one JNI call a row instead of seven is
         * what makes a year of data read in a second on the SHIELD. An empty id, title or platform reads as null; `dedupe_key` isn't read.
         */
        fun readDeriveInput(db: SQLiteDatabase): List<Observation> =
            db.rawQuery(
                "SELECT source||char(31)||kind||char(31)||observed_at||char(31)||ifnull(source_game_id,'')||char(31)||ifnull(title,'')||char(31)||ifnull(platform,'')||char(31)||payload " +
                    "FROM observations WHERE kind IN ($DERIVE_KINDS) ORDER BY id",
                null,
            ).use { c ->
                val out = ArrayList<Observation>(c.count)
                val kinds = Kind.entries.associateBy { it.wire }
                val same = HashMap<String, String>()  // sources, ids and platforms repeat on many rows: one String object each
                fun share(s: String): String? = if (s.isEmpty()) null else same.getOrPut(s) { s }
                while (c.moveToNext()) {
                    val row = c.getString(0)
                    val cut = IntArray(6)
                    var from = 0
                    var ok = true
                    for (i in 0 until 6) { val at = row.indexOf('\u001F', from); if (at < 0) { ok = false; break }; cut[i] = at; from = at + 1 }
                    if (!ok) continue
                    val kind = kinds[row.substring(cut[0] + 1, cut[1])] ?: continue
                    val payload = try { JSONObject(row.substring(cut[5] + 1)) } catch (e: org.json.JSONException) { continue }
                    out.add(
                        Observation(
                            share(row.substring(0, cut[0]))!!, kind, row.substring(cut[1] + 1, cut[2]), share(row.substring(cut[2] + 1, cut[3])),
                            row.substring(cut[3] + 1, cut[4]).ifEmpty { null }, share(row.substring(cut[4] + 1, cut[5])), payload, null,
                        ),
                    )
                }
                out
            }

        fun replaceDerived(db: SQLiteDatabase, r: DeriveResult, signature: String) {
            db.beginTransaction()
            try {
                for (t in listOf("games", "game_aliases", "play_days", "lifetime_totals")) db.execSQL("DELETE FROM $t")
                db.compileStatement("INSERT INTO games(id, name) VALUES(?, ?)").use { st ->
                    for (g in r.games) { st.bindLong(1, g.id.toLong()); st.bindString(2, g.name); st.executeInsert() }
                }
                db.compileStatement("INSERT INTO game_aliases(source, source_game_id, game_id, how) VALUES(?, ?, ?, ?)").use { st ->
                    for (a in r.aliases) { st.bindString(1, a.source); st.bindString(2, a.sourceGameId); st.bindLong(3, a.gameId.toLong()); st.bindString(4, a.how); st.executeInsert() }
                }
                // The big table goes in as multi-row literal statements: far fewer JNI calls than binding six values a row.
                for (chunk in r.playDays.chunked(200)) {
                    val sql = StringBuilder("INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis) VALUES ")
                    chunk.forEachIndexed { i, d ->
                        if (i > 0) sql.append(',')
                        sql.append('(').append(d.gameId).append(',').append(DatabaseUtils.sqlEscapeString(d.platform)).append(',').append(DatabaseUtils.sqlEscapeString(d.date))
                            .append(',').append(d.minutes).append(',').append(if (d.minutesKnown) 1 else 0).append(',').append(DatabaseUtils.sqlEscapeString(d.basis)).append(')')
                    }
                    db.execSQL(sql.toString())
                }
                db.compileStatement("INSERT INTO lifetime_totals(game_id, platform, minutes, first_played, as_of, at_least) VALUES(?, ?, ?, ?, ?, ?)").use { st ->
                    for (l in r.lifetime) {
                        st.bindLong(1, l.gameId.toLong()); st.bindString(2, l.platform)
                        if (l.minutes == null) st.bindNull(3) else st.bindLong(3, l.minutes.toLong())
                        if (l.firstPlayed == null) st.bindNull(4) else st.bindString(4, l.firstPlayed)
                        st.bindString(5, l.asOf); st.bindLong(6, if (l.atLeast) 1 else 0); st.executeInsert()
                    }
                }
                db.execSQL(
                    "INSERT INTO source_state(source, state) VALUES('derive', ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                    arrayOf(JSONObject().put("sig", signature).toString()),
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        /**
         * Version 2: a one-off exception to "observations are append-only", removing test data that was never real play:
         * everything from the debug-only fake source (a dummy row an hour, plus its runs and state) and the three
         * `wp7-debounce-test:` alias rows posted by hand in WP7. Also forgets the derive signature so the derived tables are rebuilt.
         */
        val MIGRATION_V2_SQL = listOf(
            "DELETE FROM observations WHERE source = 'fake'",
            "DELETE FROM observations WHERE kind = 'alias' AND dedupe_key LIKE 'wp7-debounce-test:%'",
            "DELETE FROM runs WHERE source = 'fake'",
            "DELETE FROM source_state WHERE source IN ('fake', 'derive')",
        )

        /** Version 3: bytes received and sent by the app's uid during each run (additive; null for older runs). */
        val MIGRATION_V3_SQL = listOf(
            "ALTER TABLE runs ADD COLUMN rx_bytes INTEGER",
            "ALTER TABLE runs ADD COLUMN tx_bytes INTEGER",
        )

        /** Version 4: lifetime_totals.at_least (a lower bound, for imports); forgets the derive signature so the derived tables are rebuilt. */
        val MIGRATION_V4_SQL = listOf(
            "ALTER TABLE lifetime_totals ADD COLUMN at_least INTEGER NOT NULL DEFAULT 0",
            "DELETE FROM source_state WHERE source = 'derive'",
        )

        /** Version 5: artwork (4.2 `art`): one row per source key and role (poster, backdrop, logo); not observations, not exported. Additive. */
        val MIGRATION_V5_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS art (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              url TEXT NOT NULL, shape TEXT NOT NULL,
              status TEXT NOT NULL DEFAULT 'pending',
              file TEXT, bytes INTEGER, w INTEGER, h INTEGER, fetched_at TEXT,
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT,
              PRIMARY KEY (source, source_game_id, role)
            )""",
        )

        /**
         * Version 6: achievements and trophies (4.2 `achievements`): one row per source key, `status` 'ok' or 'none' (the game has none). Not observations, not
         * exported (a restore refetches them), not touched by derive. Additive.
         */
        val MIGRATION_V6_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS achievements (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, total INTEGER, points_earned INTEGER, points_total INTEGER,
              completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT, detail_json TEXT,
              fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',
              PRIMARY KEY (source, source_game_id)
            )""",
        )

        val MIGRATIONS: Map<Int, (SQLiteDatabase) -> Unit> = mapOf(
            2 to { db -> MIGRATION_V2_SQL.forEach(db::execSQL) },
            3 to { db -> MIGRATION_V3_SQL.forEach(db::execSQL) },
            4 to { db -> MIGRATION_V4_SQL.forEach(db::execSQL) },
            5 to { db -> MIGRATION_V5_SQL.forEach(db::execSQL) },
            6 to { db -> MIGRATION_V6_SQL.forEach(db::execSQL) },
        )

        val SCHEMA_V1 = listOf(
            """CREATE TABLE observations (
              id          INTEGER PRIMARY KEY,
              source      TEXT NOT NULL,
              kind        TEXT NOT NULL,
              observed_at TEXT NOT NULL,
              source_game_id TEXT,
              title       TEXT,
              platform    TEXT,
              payload     TEXT NOT NULL,
              dedupe_key  TEXT UNIQUE
            )""",
            "CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
            """CREATE TABLE game_aliases (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
              how TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            )""",
            """CREATE TABLE play_days (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
              minutes INTEGER NOT NULL,
              minutes_known INTEGER NOT NULL,
              basis TEXT NOT NULL,
              PRIMARY KEY (game_id, platform, date)
            )""",
            """CREATE TABLE lifetime_totals (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL,
              PRIMARY KEY (game_id, platform)
            )""",
            """CREATE TABLE sessions (
              id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
              basis TEXT NOT NULL
            )""",
            """CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                               error TEXT, count INTEGER, cpu_ms INTEGER)""",
            "CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL)",
        )

        @Volatile private var instance: Db? = null

        fun get(context: Context): Db = instance ?: synchronized(this) { instance ?: Db(context).also { instance = it } }
    }
}
