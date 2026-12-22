package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.host.Host
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.Platform
import io.github.robhannan.playtracker.core.host.ServerInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO

/** core's [Host] on the home server: the JDBC database and key-file secrets in the data directory, the [Scheduler] for bookings, ImageIO for icons. */
class ServerHost(
    override val filesDir: File,
    override val secrets: FileSecrets,
    override val debug: Boolean,
    private val scheduler: () -> Scheduler,
    /** `PLAYD_URL`'s addresses ([io.github.robhannan.playtracker.core.report.ServerPanel.baseUrls]). */
    private val urls: List<String> = emptyList(),
) : Host {
    override val db: Db = Db(JdbcOpener(File(filesDir, "play.db")))

    /** No build-time Steam ID on a server: Settings holds it. */
    override val buildSteamId: String = ""

    override fun bookSoon(why: String) = scheduler().bookSoon(why)

    override fun bookRefresh(console: Refresh.Console): Instant = scheduler().bookRefresh(console)

    override fun reencodeIcon(bytes: ByteArray): ByteArray? = Icons.reencode(bytes)

    /** No status screen to scan a link from: `playd setup-code` and the report's sign-in page. */
    override val signInByCode: Boolean = true

    /** Settings' "This server" part: the address, the runs, the database's size and the recent log. */
    override val server: ServerInfo = object : ServerInfo {
        override val urls = this@ServerHost.urls
        override fun lastRun() = scheduler().lastRun()
        override fun nextRun() = scheduler().nextRun()
        override fun dbBytes() = listOf("play.db", "play.db-wal").sumOf { File(filesDir, it).length() }
        override fun log() = StdoutJournal.recent()
        override val defaultZone: java.time.ZoneId = java.time.ZoneId.systemDefault()
    }
}

object Icons {
    /** The SHIELD's check (android/AndroidHost.kt) with ImageIO: a 144×144 PNG, decoded and written again as PNG; anything else is null. */
    fun reencode(bytes: ByteArray): ByteArray? = runCatching {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                if (!reader.formatName.equals("png", ignoreCase = true)) return null
                reader.input = input
                if (reader.getWidth(0) != 144 || reader.getHeight(0) != 144) return null
                val image = reader.read(0)
                val out = ByteArrayOutputStream()
                if (!ImageIO.write(image, "png", out)) return null
                out.toByteArray()
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()
}

/** The log on a server: standard output (what `docker logs` shows), one timestamped line each. Never pass secrets in. */
object StdoutJournal {
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.systemDefault())

    /** The last [KEEP] lines, for Settings. */
    private val recent = ArrayDeque<String>()
    const val KEEP = 40

    @Synchronized
    fun log(msg: String) {
        val line = "${time.format(Instant.now())} $msg"
        println(line)
        System.out.flush()
        recent.addLast(line)
        while (recent.size > KEEP) recent.removeFirst()
    }

    /** The recent lines, oldest first. */
    @Synchronized
    fun recent(): List<String> = recent.toList()

    fun install() {
        Journal.sink = ::log
    }
}

/** The run meters (section 3) on a JVM: this process's CPU time, and on Linux the network namespace's bytes (in a container, the container's). */
object ServerPlatform {
    fun install() {
        val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        if (os != null) Platform.cpu = { os.processCpuTime / 1_000_000L }
        if (netBytes(0) >= 0) {
            Platform.rx = { netBytes(0) }
            Platform.tx = { netBytes(8) }
        }
    }

    /**
     * Bytes over every interface but loopback from /proc/self/net/dev: field [field] after the name (0 received, 8 sent); -1 where there is no such
     * file (not Linux). Like the SHIELD's per-app counter, it includes the receiver's own traffic.
     */
    fun netBytes(field: Int): Long = runCatching {
        File("/proc/self/net/dev").readLines().drop(2).sumOf { line ->
            val name = line.substringBefore(':').trim()
            if (name == "lo") 0L else line.substringAfter(':').trim().split(Regex("\\s+"))[field].toLong()
        }
    }.getOrDefault(-1L)
}
