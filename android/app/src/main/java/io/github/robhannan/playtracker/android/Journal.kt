package io.github.robhannan.playtracker.android

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The SHIELD's log: logcat (tag PlayTracker), the last lines for the status screen, and files/log.txt (adb shell run-as). The Rust library's lines
 * come here too ([NativeShell.log]), so both sides write one file in one format. Never pass secrets in. Every entry point calls [init].
 */
object FileJournal {
    private const val TAG = "PlayTracker"
    private const val MAX_FILE = 256 * 1024L
    private val recent = ArrayDeque<String>()
    private var file: File? = null
    private val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.UK)

    fun init(context: Context) {
        if (file == null) file = File(context.applicationContext.filesDir, "log.txt")
    }

    @Synchronized
    fun log(msg: String) {
        Log.i(TAG, msg)
        val line = time.format(Date()) + " " + msg
        recent.addLast(line)
        while (recent.size > 40) recent.removeFirst()
        file?.let { f ->
            runCatching {
                if (f.length() > MAX_FILE) f.renameTo(File(f.parentFile, "log.old.txt"))
                f.appendText(line + "\n")
            }
        }
    }

    /** The last lines, read from files/log.txt so the UI process sees what the receiver and job processes logged. */
    @Synchronized
    fun lines(): List<String> {
        val f = file ?: return recent.toList()
        return runCatching {
            java.io.RandomAccessFile(f, "r").use { r ->
                val n = minOf(r.length(), 8192L).toInt()
                r.seek(r.length() - n)
                val b = ByteArray(n); r.readFully(b)
                String(b, Charsets.UTF_8).lines().filter { it.isNotEmpty() }.takeLast(40).let { if (n < r.length()) it.drop(1) else it }
            }
        }.getOrDefault(recent.toList())
    }
}
