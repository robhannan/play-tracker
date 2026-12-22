package io.github.robhannan.playtracker.core.db;

import java.io.Closeable;

/** A compiled statement ({@link SqlDb#compileStatement}), as Android's {@code SQLiteStatement}. Bind indexes start at 1. */
public interface SqlStatement extends Closeable {
    void bindString(int index, String value);

    void bindLong(int index, long value);

    void bindDouble(int index, double value);

    void bindNull(int index);

    void bindBlob(int index, byte[] value);

    void clearBindings();

    /** Runs an INSERT: the new row's id, or -1 when no row was inserted (for example INSERT OR IGNORE that hit a conflict). */
    long executeInsert();

    /** Runs an UPDATE or DELETE: the number of rows changed. */
    int executeUpdateDelete();

    @Override
    void close();
}
