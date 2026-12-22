package io.github.robhannan.playtracker.android

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.SqlCursor
import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.db.SqlOpener
import io.github.robhannan.playtracker.core.db.SqlStatement
import java.io.File

/** core's [SqlDb] over Android's SQLite: every call goes straight to the platform, so meanings (binding, nesting, -1 on no insert) are Android's. */
class AndroidSqlDb(val raw: SQLiteDatabase) : SqlDb {
    override fun rawQuery(sql: String, args: Array<String>?): SqlCursor = AndroidCursor(raw.rawQuery(sql, args))
    override fun execSQL(sql: String) = raw.execSQL(sql)
    override fun execSQL(sql: String, args: Array<Any?>) = raw.execSQL(sql, args)
    override fun compileStatement(sql: String): SqlStatement = AndroidStatement(raw.compileStatement(sql))
    override fun beginTransaction() = raw.beginTransaction()
    override fun setTransactionSuccessful() = raw.setTransactionSuccessful()
    override fun endTransaction() = raw.endTransaction()
}

private class AndroidCursor(private val c: Cursor) : SqlCursor {
    override fun getCount() = c.count
    override fun moveToFirst() = c.moveToFirst()
    override fun moveToNext() = c.moveToNext()
    override fun isNull(column: Int) = c.isNull(column)
    override fun getString(column: Int): String? = c.getString(column)
    override fun getInt(column: Int) = c.getInt(column)
    override fun getLong(column: Int) = c.getLong(column)
    override fun getDouble(column: Int) = c.getDouble(column)
    override fun getBlob(column: Int): ByteArray? = c.getBlob(column)
    override fun close() = c.close()
}

private class AndroidStatement(private val s: SQLiteStatement) : SqlStatement {
    override fun bindString(index: Int, value: String) = s.bindString(index, value)
    override fun bindLong(index: Int, value: Long) = s.bindLong(index, value)
    override fun bindDouble(index: Int, value: Double) = s.bindDouble(index, value)
    override fun bindNull(index: Int) = s.bindNull(index)
    override fun bindBlob(index: Int, value: ByteArray) = s.bindBlob(index, value)
    override fun clearBindings() = s.clearBindings()
    override fun executeInsert() = s.executeInsert()
    override fun executeUpdateDelete() = s.executeUpdateDelete()
    override fun close() = s.close()
}

/**
 * databases/play.db in the app's private storage. Opening runs core's schema and migrations ([Db.create], [Db.upgrade]); the one Android-only
 * step is version 7's: images were no longer downloaded, so the cache directory of versions 5 and 6 goes (one cheap delete, nothing to do when absent).
 */
private class AndroidDbOpener(context: Context) : SQLiteOpenHelper(context.applicationContext, "play.db", null, Db.VERSION), SqlOpener {
    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) = Db.create(wrap(db))

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Db.upgrade(wrap(db), oldVersion, newVersion)
        if (oldVersion < 7) runCatching { File(appContext.filesDir, "art").deleteRecursively() }
    }

    @Volatile private var wrapped: AndroidSqlDb? = null
    private fun wrap(db: SQLiteDatabase): AndroidSqlDb = wrapped?.takeIf { it.raw === db } ?: AndroidSqlDb(db).also { wrapped = it }

    override val readable: SqlDb get() = wrap(readableDatabase)
    override val writable: SqlDb get() = wrap(writableDatabase)
}

private object AndroidDb {
    @Volatile var instance: Db? = null
}

/** The app's one [Db], opened on first use. */
fun Db.Companion.get(context: Context): Db =
    AndroidDb.instance ?: synchronized(AndroidDb) { AndroidDb.instance ?: Db(AndroidDbOpener(context)).also { AndroidDb.instance = it } }
