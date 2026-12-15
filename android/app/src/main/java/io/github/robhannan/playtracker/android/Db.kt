package io.github.robhannan.playtracker.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.robhannan.playtracker.core.IngestResult
import io.github.robhannan.playtracker.core.Observation
import org.json.JSONObject

class RunRow(
    val source: String, val startedAt: String, val finishedAt: String?, val ok: Boolean,
    val error: String?, val count: Int?, val cpuMs: Long?,
)

/** databases/play.db, schema 4.2. Version 1 is the whole schema; later changes add entries to [MIGRATIONS]. */
class Db private constructor(context: Context) : SQLiteOpenHelper(context.applicationContext, "play.db", null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        SCHEMA_V1.forEach(db::execSQL)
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

    fun recordRun(source: String, startedAt: String, finishedAt: String, ok: Boolean, error: String?, count: Int?, cpuMs: Long?) {
        val cv = ContentValues().apply {
            put("source", source); put("started_at", startedAt); put("finished_at", finishedAt)
            put("ok", if (ok) 1 else 0)
            if (error == null) putNull("error") else put("error", error)
            if (count == null) putNull("count") else put("count", count)
            if (cpuMs == null) putNull("cpu_ms") else put("cpu_ms", cpuMs)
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

    fun observationCount(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getLong(0) }

    companion object {
        const val VERSION = 1
        val MIGRATIONS: Map<Int, (SQLiteDatabase) -> Unit> = emptyMap()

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
