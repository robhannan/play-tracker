package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportCandidate
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportItem
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Writes a sample page from made-up data (no real play history) when the environment variable REPORT_SAMPLE_OUT names a file, so the
 * page can be looked at in a browser at phone and desktop widths, light and dark. Otherwise it does nothing.
 */
class SampleReportTest {
    @Test fun writeSamplePage() {
        val out = System.getenv("REPORT_SAMPLE_OUT")
        assumeTrue(out != null)
        val now = Instant.parse("2026-12-15T21:10:00Z")  // Tuesday evening
        var id = 0
        val games = ArrayList<ReportGame>()
        val totals = ArrayList<ReportTotal>()
        val days = ArrayList<ReportDay>()
        fun g(name: String, keys: List<ReportKey>, vararg t: Triple<String, Int?, Int>, last: String? = null): Int {
            val gid = ++id
            games.add(ReportGame(gid, name, keys))
            for ((p, life, tracked) in t) totals.add(ReportTotal(gid, p, life, tracked, null, if (tracked > 0) last else null, if (tracked > 0) "2026-11-20" else null))
            return gid
        }
        fun k(s: String, i: String, how: String = "exact") = ReportKey(s, i, how)
        val helldivers = g("HELLDIVERS™", listOf(k("steam", "553850"), k("psn", "CUSA00219_00", "name"), k("psn", "PPSA01230_00", "name")),
            Triple("steam", 3100, 130), Triple("ps5", 5400, 240), last = "2026-12-14")
        val destiny = g("Destiny 2", listOf(k("steam", "1085660"), k("psn", "CUSA16900_00", "name"), k("psn", "CUSA16901_00", "name"), k("psn", "PPSA05001_00", "name")),
            Triple("steam", 42000, 0), Triple("ps4", 8000, 0), Triple("ps5", 6000, 95), last = "2026-12-08")
        val hades = g("Hades II", listOf(k("steam", "1145350")), Triple("steam", 900, 410), Triple("deck", 600, 285), last = "2026-12-15")
        val astro = g("Astro Bot", listOf(k("psn", "PPSA01325_00")), Triple("ps5", 1500, 340), last = "2026-12-15")
        val balatro = g("Balatro", listOf(k("steam", "2379780"), k("mac", "com.playstack.balatro", "user")), Triple("steam", 2200, 120), Triple("mac", 300, 75), last = "2026-12-13")
        val mario = g("Mario Kart World", listOf(k("nintendo", "0100152000022000")), Triple("switch2", null, 520), last = "2026-12-12")
        val forza = g("Forza Horizon 5", listOf(k("xbox", "1879711")), Triple("xbox", null, 0), last = "2026-12-11")
        val ck3 = g("Crusader Kings III", listOf(k("steam", "1158310"), k("xbox", "1234567", "name")), Triple("steam", 9000, 150), Triple("pc", 1200, 60), last = "2026-12-14")
        val stardew = g("Stardew Valley", listOf(k("steam", "413150")), Triple("steam", 7100, 0))
        val zelda = g("Breath of the Wild", listOf(k("nintendo", "01007EF00011E000")), Triple("switch", null, 300), last = "2026-12-10")
        val celeste = g("Celeste", listOf(k("steam", "504230")), Triple("steam", 1200, 0))
        val extras = (1..60).map { n -> g("Sample game ${"%02d".format(n)}", listOf(k("steam", "9${"%05d".format(n)}")), Triple("steam", 30 + n * 17, 0)) }

        fun d(gid: Int, p: String, date: String, m: Int, known: Boolean = true) = days.add(ReportDay(gid, p, date, m, known))
        // last week Mon 7 to Sun 13 Dec
        d(hades, "steam", "2026-12-07", 95); d(helldivers, "ps5", "2026-12-08", 120); d(destiny, "ps5", "2026-12-08", 95)
        d(astro, "ps5", "2026-12-09", 75); d(hades, "deck", "2026-12-10", 85); d(forza, "xbox", "2026-12-11", 0, false)
        d(mario, "switch2", "2026-12-12", 140); d(hades, "steam", "2026-12-12", 40); d(balatro, "steam", "2026-12-13", 120); d(balatro, "mac", "2026-12-13", 75)
        // this week Mon 14 to Tue 15 Dec
        d(helldivers, "steam", "2026-12-14", 130); d(helldivers, "ps5", "2026-12-14", 60); d(hades, "steam", "2026-12-14", 85)
        d(ck3, "steam", "2026-12-14", 150); d(ck3, "pc", "2026-12-14", 60)
        d(destiny, "ps4", "2026-12-14", 70); d(zelda, "switch", "2026-12-15", 55)
        d(astro, "ps5", "2026-12-15", 265); d(hades, "deck", "2026-12-15", 200)
        val sessions = listOf(
            ReportSession(hades, "deck", "2026-12-15T19:05:00Z", "2026-12-15T20:25:00Z", "exact"),
            ReportSession(hades, "deck", "2026-12-15T12:10:00Z", "2026-12-15T13:30:00Z", "exact"),
            ReportSession(astro, "ps5", "2026-12-15T17:40:00Z", "2026-12-15T21:05:00Z", "inferred"),
        )
        val sources = listOf(
            ReportSource("mac", "2026-12-15T20:55:00Z", "2026-12-15T20:55:00Z", true, null, 2),
            ReportSource("nintendo", null, null, null, null, null),
            ReportSource("psn", "2026-12-13T10:40:00Z", "2026-12-15T20:41:00Z", false, "PSN needs a new NPSSO", null),
            ReportSource("steam", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", true, null, 1),
            ReportSource("xbox", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", false, "xbox.openxbl not set", null),
        )
        val items = listOf(
            ReportItem("ps5", "2026-12-14T19:20:00Z", "2026-12-14T21:30:00Z", listOf(
                ReportCandidate("Astro Bot", KeyRef("psn", "PPSA01325_00")), ReportCandidate("HELLDIVERS™", KeyRef("psn", "PPSA01230_00")),
            )),
        )
        val html = Html.render(ReportData(now, games, days, sessions, totals, sources, items), "sample-csrf")
        File(out).apply { parentFile?.mkdirs(); writeText(html) }
    }
}
