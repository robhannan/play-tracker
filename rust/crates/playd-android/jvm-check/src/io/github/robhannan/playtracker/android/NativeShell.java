package io.github.robhannan.playtracker.android;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A stand-in for android/app's NativeShell.kt: the same methods and descriptors, an in-memory store, and a record of the calls. */
public final class NativeShell {
    final Map<String, String> secrets = new ConcurrentHashMap<>();
    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    final Map<String, String> threads = new ConcurrentHashMap<>();

    private static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    private void seen(String what) { threads.put(Thread.currentThread().getName(), what); }

    public byte[] secretGet(byte[] key) { seen("secretGet"); String v = secrets.get(text(key)); return v == null ? null : v.getBytes(StandardCharsets.UTF_8); }
    public byte[] secretPut(byte[] key, byte[] value) {
        String k = text(key);
        if (k.equals("fail.me")) return "IllegalStateException".getBytes(StandardCharsets.UTF_8);
        if (k.equals("throw.me")) throw new IllegalStateException("thrown inside a callback");
        secrets.put(k, text(value));
        return null;
    }
    public void secretRemove(byte[] key) { secrets.remove(text(key)); }
    public boolean secretHas(byte[] key) { seen("secretHas"); return secrets.containsKey(text(key)); }
    public void bookSoon(byte[] why) { calls.add("soon " + text(why)); }
    public boolean bookRefresh(byte[] console, long delayMs, long atMs, boolean ps5) { seen("bookRefresh"); calls.add("refresh " + text(console) + " " + delayMs + " " + ps5); return true; }
    public void catchUp(int waiting, byte[] what, int runningJob) { calls.add("catch-up " + waiting + " " + (what == null ? "null" : text(what)) + " " + runningJob); }
    public void log(byte[] msg) { log.add(text(msg)); }
    public long traffic(boolean sent) { seen("traffic"); return sent ? 1000L : 2000L; }
    public byte[] reencodeIcon(byte[] png) { return null; }
}
