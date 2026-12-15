package io.github.robhannan.playtracker.android

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The log: logcat (tag PlayTracker), the last lines for the status screen, and files/log.txt (adb shell run-as). Never pass secrets in. */
object Journal {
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

    @Synchronized
    fun lines(): List<String> = recent.toList()
}
