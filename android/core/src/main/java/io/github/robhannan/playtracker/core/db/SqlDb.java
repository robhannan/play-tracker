package io.github.robhannan.playtracker.core.db;

/**
 * An open SQLite database, as the queries in core/ use it (WP15 step 2). The names and meanings are Android's {@code SQLiteDatabase}, so the same
 * SQL runs on the SHIELD ({@code android/AndroidSql.kt}) and, later, on the home server over JDBC. It is Java on purpose: Kotlin then sees the
 * results with platform types, exactly as it sees Android's, so code that read {@code Cursor.getString} as non-null keeps compiling unchanged.
 *
 * <p>Transactions nest as on Android: an inner {@code beginTransaction} joins the outer one, and the whole transaction commits only if every level
 * called {@link #setTransactionSuccessful()} before its {@link #endTransaction()}.
 */
public interface SqlDb {
    /** Runs a query; {@code args} bind the {@code ?} placeholders as strings (Android's rule), or null for none. Close the cursor ({@code use}). */
    SqlCursor rawQuery(String sql, String[] args);

    /** Runs one statement that returns no rows. */
    void execSQL(String sql);

    /** Runs one statement with bound arguments: null, a whole number (long), a fractional one (double), a byte[] (blob), else the value's text. */
    void execSQL(String sql, Object[] args);

    /** A reusable statement; close it ({@code use}). */
    SqlStatement compileStatement(String sql);

    void beginTransaction();

    void setTransactionSuccessful();

    void endTransaction();
}
