package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.SqlCursor
import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.db.SqlOpener
import io.github.robhannan.playtracker.core.db.SqlStatement
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * core's [SqlDb] over SQLite through JDBC (sqlite-jdbc), with Android's meanings, so the queries in core/db run unchanged:
 * - **One writer.** Every write, and everything a thread does inside a transaction, goes through one connection held by a lock. A transaction holds
 *   the lock from its outermost [beginTransaction] to its outermost [endTransaction], so it is the thread's alone, as on Android.
 * - **Readers.** A query outside a transaction takes one of [readers] connections (WAL: it reads the last committed state and never waits for the
 *   writer), so a report render does not queue behind a collect run.
 * - **Nested transactions** join the outer one; it commits only if every level called [setTransactionSuccessful] before its [endTransaction].
 * - **Binding.** [rawQuery] binds its arguments as text (Android's rule; SQLite's column affinity converts them as it did on the SHIELD). [execSQL]
 *   with arguments binds by type: null, whole numbers, fractions, byte arrays, else the value's text.
 * - **Cursors** are read whole when the query runs, so a cursor holds no connection and [SqlCursor.getCount] is the row count. The report's queries
 *   return at most a few thousand rows.
 */
class JdbcSqlDb(private val url: String, private val readers: Int = 2) : SqlDb, AutoCloseable {
    private val lock = ReentrantLock()
    private val writer: Connection = open()
    private val pool = ArrayBlockingQueue<Connection>(readers)
    private var opened = 0

    // Transaction state; only the thread holding [lock] touches it.
    private val levels = ArrayDeque<Boolean>()
    private var failed = false

    init {
        writer.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
    }

    private fun open(): Connection {
        val c = DriverManager.getConnection(url)
        c.createStatement().use { st ->
            st.execute("PRAGMA busy_timeout=5000")
            st.execute("PRAGMA synchronous=NORMAL")
        }
        return c
    }

    private inline fun <T> onWriter(block: (Connection) -> T): T {
        lock.lock()
        try {
            return block(writer)
        } finally {
            lock.unlock()
        }
    }

    private fun inTransaction() = lock.isHeldByCurrentThread && levels.isNotEmpty()

    override fun rawQuery(sql: String, args: Array<String>?): SqlCursor {
        if (inTransaction()) return onWriter { query(it, sql, args) }
        val c = borrow()
        try {
            return query(c, sql, args)
        } finally {
            pool.offer(c)
        }
    }

    private fun borrow(): Connection {
        pool.poll()?.let { return it }
        synchronized(pool) { if (opened < readers) { opened++; return open() } }
        return pool.poll(30, TimeUnit.SECONDS) ?: throw IllegalStateException("no database connection free")
    }

    private fun query(c: Connection, sql: String, args: Array<String>?): SqlCursor =
        c.prepareStatement(sql).use { ps ->
            args?.forEachIndexed { i, a -> ps.setString(i + 1, a) }
            ps.executeQuery().use { rs ->
                val n = rs.metaData.columnCount
                val rows = ArrayList<Array<Any?>>()
                while (rs.next()) rows.add(Array(n) { rs.getObject(it + 1) })
                RowsCursor(rows)
            }
        }

    override fun execSQL(sql: String) {
        onWriter { c -> c.createStatement().use { it.execute(sql) } }
    }

    override fun execSQL(sql: String, args: Array<Any?>) {
        onWriter { c ->
            c.prepareStatement(sql).use { ps ->
                args.forEachIndexed { i, a -> bind(ps, i + 1, a) }
                ps.execute()
            }
        }
    }

    override fun compileStatement(sql: String): SqlStatement = JdbcStatement(sql)

    override fun beginTransaction() {
        lock.lock()
        if (levels.isEmpty()) {
            try {
                writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            } catch (e: Exception) {
                lock.unlock()
                throw e
            }
            failed = false
        }
        levels.push(false)
    }

    override fun setTransactionSuccessful() {
        check(inTransaction()) { "no transaction on this thread" }
        levels.pop(); levels.push(true)
    }

    override fun endTransaction() {
        check(inTransaction()) { "no transaction on this thread" }
        try {
            if (!levels.pop()) failed = true
            if (levels.isEmpty()) {
                val sql = if (failed) "ROLLBACK" else "COMMIT"
                try {
                    writer.createStatement().use { it.execute(sql) }
                } catch (e: Exception) {
                    if (sql == "COMMIT") runCatching { writer.createStatement().use { it.execute("ROLLBACK") } }
                    throw e
                }
            }
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        onWriter { runCatching { it.close() } }
        while (true) { val c = pool.poll() ?: break; runCatching { c.close() } }
    }

    private inner class JdbcStatement(private val sql: String) : SqlStatement {
        private var ps: PreparedStatement? = null
        private val binds = HashMap<Int, Any?>()

        private fun prepared(c: Connection): PreparedStatement {
            val p = ps ?: c.prepareStatement(sql).also { ps = it }
            p.clearParameters()
            binds.forEach { (i, v) -> bind(p, i, v) }
            return p
        }

        override fun bindString(index: Int, value: String) { binds[index] = value }
        override fun bindLong(index: Int, value: Long) { binds[index] = value }
        override fun bindDouble(index: Int, value: Double) { binds[index] = value }
        override fun bindNull(index: Int) { binds[index] = null }
        override fun bindBlob(index: Int, value: ByteArray) { binds[index] = value }
        override fun clearBindings() { binds.clear() }

        override fun executeInsert(): Long = onWriter { c ->
            val changed = prepared(c).executeUpdate()
            if (changed <= 0) -1L else c.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) } }
        }

        override fun executeUpdateDelete(): Int = onWriter { c -> prepared(c).executeUpdate() }

        override fun close() {
            onWriter { runCatching { ps?.close() }; ps = null }
        }
    }

    private companion object {
        fun bind(ps: PreparedStatement, i: Int, a: Any?) {
            when (a) {
                null -> ps.setNull(i, java.sql.Types.NULL)
                is Long -> ps.setLong(i, a)
                is Int -> ps.setLong(i, a.toLong())
                is Short -> ps.setLong(i, a.toLong())
                is Byte -> ps.setLong(i, a.toLong())
                is Boolean -> ps.setLong(i, if (a) 1L else 0L)
                is Double -> ps.setDouble(i, a)
                is Float -> ps.setDouble(i, a.toDouble())
                is ByteArray -> ps.setBytes(i, a)
                else -> ps.setString(i, a.toString())
            }
        }
    }
}

/** Rows read whole; the getters convert between types as SQLite's own column accessors (and so Android's cursor) do. */
private class RowsCursor(private val rows: List<Array<Any?>>) : SqlCursor {
    private var pos = -1

    override fun getCount() = rows.size
    override fun moveToFirst(): Boolean { pos = 0; return rows.isNotEmpty() }
    override fun moveToNext(): Boolean { if (pos < rows.size) pos++; return pos < rows.size }
    private fun v(column: Int): Any? = rows[pos][column]

    override fun isNull(column: Int) = v(column) == null

    override fun getString(column: Int): String? = when (val x = v(column)) {
        null -> null
        is ByteArray -> String(x, Charsets.UTF_8)
        else -> x.toString()
    }

    override fun getInt(column: Int): Int = getLong(column).toInt()

    override fun getLong(column: Int): Long = when (val x = v(column)) {
        null -> 0L
        is Number -> x.toLong()
        is ByteArray -> leadingNumber(String(x, Charsets.UTF_8)).toLong()
        else -> leadingNumber(x.toString()).toLong()
    }

    override fun getDouble(column: Int): Double = when (val x = v(column)) {
        null -> 0.0
        is Number -> x.toDouble()
        is ByteArray -> leadingNumber(String(x, Charsets.UTF_8))
        else -> leadingNumber(x.toString())
    }

    override fun getBlob(column: Int): ByteArray? = when (val x = v(column)) {
        null -> null
        is ByteArray -> x
        else -> x.toString().toByteArray(Charsets.UTF_8)
    }

    override fun close() {}

    private companion object {
        val NUMBER = Regex("^\\s*[+-]?(\\d+\\.?\\d*([eE][+-]?\\d+)?|\\.\\d+([eE][+-]?\\d+)?)")

        /** SQLite's text-to-number rule: the longest leading number, else 0. */
        fun leadingNumber(s: String): Double = NUMBER.find(s)?.value?.trim()?.toDoubleOrNull() ?: 0.0
    }
}

/**
 * The home server's database file. Opening it runs core's schema and migrations ([Db.create], [Db.upgrade]) in one transaction, keyed on SQLite's
 * `user_version` exactly as Android's SQLiteOpenHelper keys them, so a database copied from the SHIELD opens here unchanged. A database newer than
 * this build is refused, as Android refuses a downgrade.
 */
class JdbcOpener(file: File) : SqlOpener {
    private val db: JdbcSqlDb by lazy {
        file.absoluteFile.parentFile?.mkdirs()
        JdbcSqlDb("jdbc:sqlite:${file.absolutePath}").also(::migrate)
    }

    override val readable: SqlDb get() = db
    override val writable: SqlDb get() = db

    private fun migrate(db: JdbcSqlDb) {
        val version = db.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); it.getInt(0) }
        if (version == Db.VERSION) return
        check(version < Db.VERSION) { "the database is version $version, newer than this build (${Db.VERSION})" }
        db.beginTransaction()
        try {
            if (version == 0) Db.create(db) else Db.upgrade(db, version, Db.VERSION)
            db.execSQL("PRAGMA user_version = ${Db.VERSION}")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
