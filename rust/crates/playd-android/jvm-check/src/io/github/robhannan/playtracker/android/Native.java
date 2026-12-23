package io.github.robhannan.playtracker.android;

/** The same native methods as android/app's Native.kt (static, same names and descriptors), loaded from the desktop build of the library. */
final class Native {
    static { System.load(System.getProperty("playd.lib")); }

    static native boolean init(NativeShell shell, byte[] filesDir, byte[] dbPath, byte[] buildSteamId, boolean debug, byte[] userAgent);
    static native boolean startReceiver(int port);
    static native void stopReceiver();
    static native void deriveNow();
    static native int ingestInbox();
    static native boolean collect(boolean refreshPsn, int jobId, boolean early);
    static native void stopCollect();
    static native byte[] statusJson(long lastStart, long intervalMs, long flexMs);
    static native byte[] qrJson(byte[] kind, byte[] lan);
}
