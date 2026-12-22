package io.github.robhannan.playtracker.core.db;

import java.io.Closeable;

/** The rows of {@link SqlDb#rawQuery}, read as Android's {@code Cursor} reads them. Starts before the first row. */
public interface SqlCursor extends Closeable {
    int getCount();

    boolean moveToFirst();

    boolean moveToNext();

    boolean isNull(int column);

    /** The column as text, or null for SQL NULL. */
    String getString(int column);

    int getInt(int column);

    long getLong(int column);

    double getDouble(int column);

    byte[] getBlob(int column);

    @Override
    void close();
}
