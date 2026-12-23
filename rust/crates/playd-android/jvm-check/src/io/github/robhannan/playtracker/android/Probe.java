package io.github.robhannan.playtracker.android;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Drives the library through its real JNI entry points on a JVM (run with -Xcheck:jni): Kotlin-to-Rust calls with byte arrays and nulls,
 * Rust-to-Kotlin callbacks from the VM's own thread and from threads Rust starts (receiver requests, a collect run's sources), text outside
 * the BMP both ways, an exception thrown in a callback, and the receiver's start and stop. Fails with an exception and exit code 1.
 */
public final class Probe {
    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static String http(int port, String req) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            OutputStream o = s.getOutputStream();
            o.write(b(req));
            o.flush();
            InputStream in = s.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public static void run(String dir, String corpusDb) throws Exception {
        // A data directory whose name is outside the BMP: paths cross Kotlin to Rust as UTF-8.
        Path root = Path.of(dir, "jni-\uD83C\uDFAE");
        Path files = root.resolve("files"), dbs = root.resolve("databases");
        Files.createDirectories(files.resolve("inbox"));
        Files.createDirectories(dbs);
        Files.copy(Path.of(corpusDb), dbs.resolve("play.db"), StandardCopyOption.REPLACE_EXISTING);
        String token = "0".repeat(64);
        NativeShell shell = new NativeShell();
        shell.secrets.put("receiver.token", token);
        shell.secrets.put("phone.token", "1".repeat(64));

        check(Native.init(shell, b(files.toString()), b(dbs.resolve("play.db").toString()), b("76561190000000001"), false, b("Dalvik/2.1.0 (Linux; U; Android 11; probe)")), "init");
        check(Native.init(shell, b(files.toString()), b(dbs.resolve("play.db").toString()), b(""), false, b("")), "a second init is a no-op");

        // Inbox: Rust reads the file and hands the value (outside the BMP) to secretPut; a callback that throws is a failed put, not a crash.
        Files.write(files.resolve("inbox/emoji.key"), b("\uD83C\uDFAE pad\n"));
        Files.write(files.resolve("inbox/fail.me"), b("x"));
        Files.write(files.resolve("inbox/throw.me"), b("x"));
        check(Native.ingestInbox() == 1, "one stored");
        check("\uD83C\uDFAE pad".equals(shell.secrets.get("emoji.key")), "a value outside the BMP arrives whole: " + shell.secrets.get("emoji.key"));
        check(shell.log.contains("inbox: could not store fail.me (IllegalStateException); plaintext deleted anyway"), "put's class name");
        check(shell.log.contains("inbox: could not store throw.me (Exception); plaintext deleted anyway"), "a thrown exception is cleared");

        int port;
        try (ServerSocket free = new ServerSocket(0)) { port = free.getLocalPort(); }
        check(Native.startReceiver(port), "receiver");
        check(Native.startReceiver(port), "already listening");
        Native.deriveNow();
        check(http(port, "GET /v1/health HTTP/1.1\r\nHost: x\r\n\r\n").endsWith("{\"ok\":true}"), "health");
        // A receiver thread (started by Rust) reads the token through secretGet: it attaches to the VM and detaches when it ends.
        for (int i = 0; i < 20; i++) {
            String r = http(port, "GET /?t=" + token + " HTTP/1.1\r\nHost: x\r\n\r\n");
            check(r.startsWith("HTTP/1.1 303"), "token link " + i);
        }
        String body = "{\"console\":\"ps5\"}";
        String r = http(port, "POST /v1/refresh HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length() + "\r\n\r\n" + body);
        check(r.startsWith("HTTP/1.1 200"), "refresh: " + r);
        check(shell.calls.contains("refresh ps5 180000 true"), "bookRefresh " + shell.calls);
        check(shell.threads.keySet().stream().anyMatch(t -> !t.equals(Thread.currentThread().getName())), "callbacks came from Rust's threads " + shell.threads);

        // A collect run on this thread; its sources run on threads Rust starts and call back (secrets, traffic, log).
        check(Native.collect(false, 1, false), "collect");
        Native.stopCollect();
        check(shell.log.stream().anyMatch(l -> l.startsWith("steam: ")), "the run's log lines " + shell.log);

        String status = new String(Native.statusJson(1766400000000L, 3600000L, 900000L), StandardCharsets.UTF_8);
        check(status.contains("\"observations\":4") || status.contains("\"observations\":3"), status);
        check(status.contains("\"next_from\":\"11:25\""), status);
        String qr = new String(Native.qrJson(b("report"), b("192.168.1.40")), StandardCharsets.UTF_8);
        check(qr.contains("\"rows\":[\"#######"), qr);
        check(new String(Native.qrJson(b("pair"), null), StandardCharsets.UTF_8).equals("{\"error\":\"address\"}"), "a null byte[] is None");

        Native.stopReceiver();
        Thread.sleep(200);
        try (ServerSocket again = new ServerSocket(port)) { check(again.isBound(), "port free after stop"); }
        check(Native.startReceiver(port), "listens again");
        check(http(port, "GET /v1/health HTTP/1.1\r\nHost: x\r\n\r\n").endsWith("{\"ok\":true}"), "health again");
        Native.stopReceiver();
        System.gc();
        for (String l : shell.log) check(!l.contains(token), "no token in the log");
        System.out.println("jni check: ok (" + shell.log.size() + " log lines, callbacks on " + shell.threads.size() + " threads)");
    }
}
