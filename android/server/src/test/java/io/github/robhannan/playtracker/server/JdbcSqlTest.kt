package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.derive.Synthetic
import io.github.robhannan.playtracker.core.host.DeriveRunner
import io.github.robhannan.playtracker.core.report.Html
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JdbcSqlTest {
    private val dir: File = Files.createTempDirectory("playd-sql").toFile()
    private val opened = mutableListOf<JdbcSqlDb>()

    @After fun cleanUp() {
        opened.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun raw(): JdbcSqlDb = JdbcSqlDb("jdbc:sqlite:${File(dir, "t.db").path}").also { opened += it }

    private fun JdbcSqlDb.count(table: String = "t"): Long = rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getLong(0) }

    @Test fun nestedTransactionsCommitOnlyWhenEveryLevelSucceeds() {
        val db = raw()
        db.execSQL("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
        db.beginTransaction()
        db.execSQL("INSERT INTO t (v) VALUES ('a')")
        db.beginTransaction(); db.execSQL("INSERT INTO t (v) VALUES ('b')"); db.setTransactionSuccessful(); db.endTransaction()
        db.setTransactionSuccessful(); db.endTransaction()
        assertEquals(2, db.count())

        db.beginTransaction()
        db.execSQL("INSERT INTO t (v) VALUES ('c')")
        db.beginTransaction(); db.execSQL("INSERT INTO t (v) VALUES ('d')"); db.endTransaction()   // inner level not marked: the whole goes
        db.setTransactionSuccessful(); db.endTransaction()
        assertEquals(2, db.count())

        db.beginTransaction(); db.execSQL("INSERT INTO t (v) VALUES ('e')"); db.endTransaction()
        assertEquals(2, db.count())
    }

    @Test fun executeInsertIsTheRowIdOrMinusOneWhenNothingWasInserted() {
        val db = raw()
        db.execSQL("CREATE TABLE t (id INTEGER PRIMARY KEY, k TEXT UNIQUE)")
        db.compileStatement("INSERT OR IGNORE INTO t (k) VALUES (?)").use { st ->
            st.bindString(1, "x"); assertEquals(1L, st.executeInsert())
            st.bindString(1, "y"); assertEquals(2L, st.executeInsert())
            st.bindString(1, "x"); assertEquals(-1L, st.executeInsert())
        }
        db.compileStatement("DELETE FROM t WHERE k = ?").use { st -> st.bindString(1, "y"); assertEquals(1, st.executeUpdateDelete()) }
    }

    @Test fun queryArgumentsBindAsTextAndAffinityConvertsThemAsOnAndroid() {
        val db = raw()
        db.execSQL("CREATE TABLE t (n INTEGER, r REAL, s TEXT, b BLOB)")
        db.execSQL("INSERT INTO t VALUES (?, ?, ?, ?)", arrayOf<Any?>(42L, 1.5, "7", byteArrayOf(1, 2)))
        db.execSQL("INSERT INTO t VALUES (?, ?, ?, ?)", arrayOf<Any?>(3_000_000_000L, null, true, null))
        // "42" compares equal to the INTEGER column because of its affinity, as with Android's string-only rawQuery arguments.
        db.rawQuery("SELECT n, r, s, b FROM t WHERE n = ?", arrayOf("42")).use { c ->
            assertEquals(1, c.count); assertTrue(c.moveToFirst())
            assertEquals(42, c.getInt(0)); assertEquals("42", c.getString(0)); assertEquals(1.5, c.getDouble(1), 0.0); assertEquals("1.5", c.getString(1))
            assertEquals(7L, c.getLong(2)); assertArrayEquals(byteArrayOf(1, 2), c.getBlob(3)); assertFalse(c.moveToNext())
        }
        db.rawQuery("SELECT n, r, s FROM t WHERE n > ?", arrayOf("100")).use { c ->
            assertTrue(c.moveToFirst()); assertEquals(3_000_000_000L, c.getLong(0)); assertTrue(c.isNull(1)); assertNull(c.getString(1)); assertEquals(0.0, c.getDouble(1), 0.0)
            assertEquals("1", c.getString(2))   // a Boolean binds as 1, as on Android
        }
        db.rawQuery("SELECT 1 WHERE 0", null).use { c -> assertEquals(0, c.count); assertFalse(c.moveToFirst()) }
    }

    @Test fun aReaderSeesOnlyCommittedRowsAndDoesNotWaitForTheWriter() {
        val db = raw()
        db.execSQL("CREATE TABLE t (v TEXT)")
        db.execSQL("INSERT INTO t VALUES ('committed')")
        val inTx = CountDownLatch(1); val done = CountDownLatch(1)
        val writer = Thread {
            db.beginTransaction()
            try {
                db.execSQL("INSERT INTO t VALUES ('pending')")
                assertEquals("the writing thread sees its own row", 2, db.count())
                inTx.countDown()
                done.await(10, TimeUnit.SECONDS)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        writer.start()
        assertTrue(inTx.await(10, TimeUnit.SECONDS))
        assertEquals("another thread reads the committed state, without blocking", 1, db.count())
        done.countDown(); writer.join(10_000)
        assertEquals(2, db.count())
    }

    @Test fun aFailingTransactionReleasesTheWriter() {
        val db = raw()
        db.execSQL("CREATE TABLE t (k TEXT UNIQUE)")
        db.beginTransaction()
        try {
            db.execSQL("INSERT INTO t VALUES ('a')")
            db.execSQL("INSERT INTO t VALUES ('a')")
            fail("the duplicate should throw")
        } catch (e: Exception) {
        } finally { db.endTransaction() }
        val t = Thread { db.execSQL("INSERT INTO t VALUES ('b')") }
        t.start(); t.join(10_000)
        assertFalse("another thread can write afterwards", t.isAlive)
        db.rawQuery("SELECT k FROM t", null).use { c -> assertEquals(1, c.count); c.moveToFirst(); assertEquals("b", c.getString(0)) }
    }

    @Test fun aNewDatabaseGetsEverySchemaVersionAndOpensAgainUnchanged() {
        val f = File(dir, "play.db")
        val db = Db(JdbcOpener(f))
        val r = db.readableDatabase
        r.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); assertEquals(Db.VERSION, it.getInt(0)) }
        val tables = r.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        for (t in listOf("observations", "runs", "games", "play_days", "lifetime_totals", "igdb_meta", "igdb_game", "story_result", "android_icons"))
            assertTrue("$t exists", t in tables)
        r.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); assertEquals("wal", it.getString(0)) }
        (r as JdbcSqlDb).close()
        Db(JdbcOpener(f)).readableDatabase.also { opened += it as JdbcSqlDb }.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); assertEquals(Db.VERSION, it.getInt(0)) }
    }

    @Test fun aVersionOneDatabaseIsUpgradedThroughEveryMigration() {
        val f = File(dir, "old.db")
        JdbcSqlDb("jdbc:sqlite:${f.path}").use { old ->
            Db.SCHEMA_V1.forEach(old::execSQL)
            old.execSQL("PRAGMA user_version = 1")
        }
        val db = Db(JdbcOpener(f))
        db.readableDatabase.also { opened += it as JdbcSqlDb }.rawQuery("PRAGMA user_version", null).use { it.moveToFirst(); assertEquals(Db.VERSION, it.getInt(0)) }
    }

    @Test fun aNewerDatabaseIsRefused() {
        val f = File(dir, "new.db")
        JdbcSqlDb("jdbc:sqlite:${f.path}").use { it.execSQL("PRAGMA user_version = ${Db.VERSION + 1}") }
        try {
            Db(JdbcOpener(f)).readableDatabase
            fail("a newer database must not open")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("newer"))
        }
    }

    @Test fun aSyntheticYearStoresDerivesAndRendersOnRealSqlite() {
        val db = Db(JdbcOpener(File(dir, "year.db")))
        val obs = Synthetic.year(played = 12)
        val first = db.insertObservations(obs)
        assertEquals(obs.size, first.stored)
        val again = db.insertObservations(obs.take(10))
        assertEquals("the dedupe key ignores what is already stored", 0, again.stored)
        assertEquals(10, again.duplicates)

        val w = db.writableDatabase.also { opened += it as JdbcSqlDb }
        val stats = DeriveRunner.rebuild(w, force = true)
        assertNotNull(stats)
        assertTrue(stats!!.games > 0 && stats.playDays > 0)
        assertNull("nothing changed: no second rebuild", DeriveRunner.rebuild(w))

        val data = ReportQueries.load(db.readableDatabase, Instant.parse("2026-12-15T12:00:00Z"), listOf("steam", "psn"))
        assertEquals(stats.games, data.games.size)
        val html = Html.render(data, "test")
        assertTrue(html.length > 10_000 && html.contains("</html>"))
    }
}
