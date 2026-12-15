package io.github.robhannan.playtracker.android

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.robhannan.playtracker.core.IngestResult
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import org.json.JSONObject

class RunRow(
    val source: String, val startedAt: String, val finishedAt: String?, val ok: Boolean,
    val error: String?, val count: Int?, val cpuMs: Long?, val rxBytes: Long? = null, val txBytes: Long? = null,
)

/** databases/play.db, schema 4.2. Version 1 is the whole schema; later changes add entries to [MIGRATIONS] (2: test-data cleanup, 3: runs.rx_bytes and tx_bytes, 4: lifetime_totals.at_least). */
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

    fun deriveSignature(): String = signature(readableDatabase)

    fun readDeriveInput(): List<Observation> = readDeriveInput(readableDatabase)

    /** Drops and refills the derived tables from [result] in one transaction, and keeps [signature] (what it was derived from) with them. */
    fun replaceDerived(result: DeriveResult, signature: String) = replaceDerived(writableDatabase, result, signature)

    fun observationCount(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getLong(0) }

    companion object {
        const val VERSION = 4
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

        val MIGRATIONS: Map<Int, (SQLiteDatabase) -> Unit> = mapOf(
            2 to { db -> MIGRATION_V2_SQL.forEach(db::execSQL) },
            3 to { db -> MIGRATION_V3_SQL.forEach(db::execSQL) },
            4 to { db -> MIGRATION_V4_SQL.forEach(db::execSQL) },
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
