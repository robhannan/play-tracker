// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

/**
 * The SQL that keeps derive's rows of the `sessions` table (4.2) in step, kept here (no `android.*`) so the Mac tests run the very same
 * statements against a real SQLite. Derive owns only the rows of basis `exact`; WP8's `inferred` and `unknown_game` rows are written by
 * WP8 from TV intervals and assignments, not from derive's input, so a rebuild must leave them alone.
 */
object SessionSql {
    /** Clears derive's rows only. */
    const val DELETE_DERIVED = "DELETE FROM sessions WHERE basis = '${SessionRow.EXACT}'"

    /** What the report reads for its session list ([io.github.robhannan.playtracker.core.db.ReportQueries]); `?` is the earliest start, a date or time. */
    const val REPORT_SELECT = "SELECT game_id, platform, start, end, basis FROM sessions WHERE game_id IS NOT NULL AND start >= ?"

    /** Multi-row literal INSERTs of [rows], [chunk] rows a statement (like `play_days`: far fewer JNI calls than binding each value). */
    fun inserts(rows: List<SessionRow>, chunk: Int = 200): List<String> = rows.chunked(chunk).map { part ->
        val sql = StringBuilder("INSERT INTO sessions(game_id, platform, start, end, basis) VALUES ")
        part.forEachIndexed { i, s ->
            if (i > 0) sql.append(',')
            sql.append('(').append(s.gameId).append(',').append(quote(s.platform)).append(',').append(quote(s.start))
                .append(',').append(quote(s.end)).append(',').append(quote(s.basis)).append(')')
        }
        sql.toString()
    }

    /** An SQL string literal (what `DatabaseUtils.sqlEscapeString` does: single quotes doubled). */
    fun quote(s: String): String = "'" + s.replace("'", "''") + "'"
}
