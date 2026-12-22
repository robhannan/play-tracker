package io.github.robhannan.playtracker.core.db

/** Opens the database: the SHIELD's SQLiteOpenHelper, or the home server's JDBC connection. Both may return the same [SqlDb]. */
interface SqlOpener {
    val readable: SqlDb
    val writable: SqlDb
}

object Sql {
    /** [s] as an SQL string literal: in single quotes, each single quote doubled. The same as Android's `DatabaseUtils.sqlEscapeString`. */
    fun quote(s: String): String = "'" + s.replace("'", "''") + "'"
}
