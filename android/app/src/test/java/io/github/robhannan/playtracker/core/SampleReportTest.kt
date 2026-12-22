package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.HeatPlay
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportFact
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportCandidate
import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportItem
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.DlcProgress
import io.github.robhannan.playtracker.core.ach.StoryMemberRow
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.StoryBrief
import io.github.robhannan.playtracker.core.report.StoryChoice
import io.github.robhannan.playtracker.core.report.StoryChoiceKey
import io.github.robhannan.playtracker.core.report.StoryDetail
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
        requireNotNull(out)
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
        // Imported from the Switch's Play Activity screen: lower bounds ("h+"), one merged by name with Steam, and one with minutes unknown.
        val imp = "import:switch-play-activity"
        val mk8 = g("Mario Kart 8 Deluxe", listOf(k(imp, "title:mario-kart-8-deluxe", "name"), k("nintendo", "0100152000022000", "name")), Triple("switch", 2400, 0))
        val sdv = g("Stardew Valley", listOf(k("steam", "413150"), k(imp, "title:stardew-valley", "name")), Triple("steam", 7100, 0), Triple("switch", 60, 0))
        val vb = g("Virtual Boy – Nintendo Classics", listOf(k(imp, "title:virtual-boy-nintendo-classics")), Triple("switch", null, 0))
        totals.replaceAll { t -> if ((t.gameId == mk8 || t.gameId == sdv && t.platform == "switch" || t.gameId == vb)) t.copy(lifetimeAtLeast = true) else t }
        val plats = listOf("steam", "ps5", "switch", "xbox", "ps4", "switch2", "mac")
        val extras = (1..60).map { n -> g("Sample game ${"%02d".format(n)}", listOf(k("steam", "9${"%05d".format(n)}")),
            Triple(plats[n % plats.size], 30 + n * n * 3, if (n % 4 == 0) 20 + n else 0), last = if (n % 4 == 0) "2026-${"%02d".format(1 + n % 12)}-${"%02d".format(1 + n % 27)}" else null) }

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
        // First played and play-day counts for the Games list's sort, and achievements for its completion filter.
        val withDays = totals.mapIndexed { i, t ->
            t.copy(trackedDays = if (t.trackedMinutes > 0) t.trackedMinutes / 70 + 1 else 0, firstPlayed = if (t.lifetimeMinutes != null) "20${15 + i % 10}-0${1 + i % 9}-1${i % 9}T10:00:00Z" else null)
        }
        fun ar(src: String, n: Int, of: Int) = AchRow(src, "x$n", n, of)
        val ach = mutableMapOf(
            helldivers to listOf(ar("steam", 40, 40), ar("psn", 20, 30)), destiny to listOf(ar("psn", 45, 100)), hades to listOf(ar("steam", 49, 49)),
            astro to listOf(ar("psn", 30, 30)), balatro to listOf(ar("steam", 12, 40)), ck3 to listOf(ar("steam", 100, 100), ar("xbox", 10, 100)),
            forza to listOf(ar("xbox", 0, 50)),
        )
        for (n in 1..20) ach[extras[n - 1]] = listOf(ar("steam", if (n % 3 == 0) 10 else n % 10, 10))
        // Heatmap: the last two weeks come from the days above; before that about three months of made-up days, with gaps and runs of varying length and minutes.
        val daily = HashMap<java.time.LocalDate, Int>()
        for (x in days) daily.merge(java.time.LocalDate.parse(x.date), x.minutes, Int::plus)
        val rnd = java.util.Random(11)
        var day = java.time.LocalDate.parse("2026-03-10")
        while (day.isBefore(java.time.LocalDate.parse("2026-12-07"))) {
            val dec = day.monthValue == 12
            val play = when { day == java.time.LocalDate.parse("2026-12-06") -> false; dec && day.dayOfMonth <= 5 -> true; else -> rnd.nextInt(100) < 62 }
            if (play) daily[day] = if (rnd.nextInt(6) == 0) 0 else 10 + rnd.nextInt(300)
            day = day.plusDays(1)
        }
        // Made-up imported days (Sony data report): before tracking from the window start, and a few on tracked days (which count as tracked).
        val imported = HashMap<java.time.LocalDate, Int>()
        val irnd = java.util.Random(5)
        var iday = java.time.LocalDate.parse("2025-12-20")
        while (iday.isBefore(java.time.LocalDate.parse("2026-03-14"))) {
            if (irnd.nextInt(100) < 38) imported[iday] = 15 + irnd.nextInt(240)
            iday = iday.plusDays(1)
        }
        // Per-game minutes for the heatmap's day texts: the real days above, and made-up games for the made-up days (a game-name table is `games`).
        val dayGames = HashMap<java.time.LocalDate, MutableList<HeatPlay>>()
        for (x in days) dayGames.getOrPut(java.time.LocalDate.parse(x.date)) { ArrayList() }.add(HeatPlay(x.gameId, x.minutes, x.known, platform = x.platform))
        val pool = listOf(helldivers, destiny, hades, astro, balatro, mario, ck3, zelda, celeste, stardew) + extras.take(12)
        val mainPlatform = totals.groupBy { it.gameId }.mapValues { e -> e.value.first().platform }
        val grnd = java.util.Random(23)
        for ((date, m) in daily) if (date !in dayGames) {
            val n = 1 + grnd.nextInt(if (m > 120) 3 else 2)
            val picks = pool.shuffled(grnd).take(n)
            dayGames[date] = picks.mapIndexed { i, gid -> HeatPlay(gid, if (m == 0) 0 else if (i == 0) m - (m / 3) * (n - 1) else m / 3, m != 0, platform = mainPlatform[gid] ?: "") }.toMutableList()
        }
        for ((date, m) in imported) dayGames.getOrPut(date) { ArrayList() }.add(pool[grnd.nextInt(pool.size)].let { gid -> HeatPlay(gid, m, true, true, "ps4") })
        // Time-unknown days: achievements earned or a last-played time, but no play data; some before tracking, some in gaps, a few on a day other games were played.
        val unknown = HashMap<java.time.LocalDate, MutableList<HeatUnk>>()
        val urnd = java.util.Random(31)
        var uday = java.time.LocalDate.parse("2025-12-18")
        while (uday.isBefore(java.time.LocalDate.parse("2026-12-14"))) {
            if (urnd.nextInt(100) < 9) {
                val g1 = pool[urnd.nextInt(pool.size)]
                val l = unknown.getOrPut(uday) { ArrayList() }
                l.add(HeatUnk(g1, if (urnd.nextBoolean()) 1 + urnd.nextInt(5) else 0, urnd.nextBoolean()).let { if (it.achievements == 0 && !it.lastPlayed) it.copy(lastPlayed = true) else it })
                if (urnd.nextInt(4) == 0) l.add(HeatUnk(pool[urnd.nextInt(pool.size)].takeIf { it != g1 } ?: celeste, 1 + urnd.nextInt(3)))
            }
            uday = uday.plusDays(1)
        }
        // Made-up artwork: SteamGridDB icons (made-up addresses on the allow-listed host) for most of the pool, a poster only for a few (the card crops it), nothing for the rest (monogram).
        val art = HashMap<Int, GameArt>()
        // (REPORT_SAMPLE_NOART=1 leaves the artwork out, to compare the page's size with samples written before this data existed.)
        if (System.getenv("REPORT_SAMPLE_NOART") == null) pool.forEachIndexed { i, gid ->
            when (i % 4) {
                0, 1 -> art[gid] = GameArt(icon = ArtRef("https://cdn2.steamgriddb.com/icon/sample-icon-$gid.png", 64, 64))
                2 -> art[gid] = GameArt(poster = ArtRef("https://cdn2.steamgriddb.com/thumb/sample-poster-$gid.jpg", 267, 400))
            }
        }
        // Made-up story answers: finished games (one by hand), not finished, no story, unknown.
        val story = mutableMapOf(
            helldivers to StoryBrief(StoryState.FINISHED, "2026-11-02T19:20:00Z"), destiny to StoryBrief(StoryState.FINISHED, "2014-12-15", true, dlc = listOf(DlcProgress("The Taken King", true, "2015-09-20", null, true), DlcProgress("Rise of Iron", true, "2016-09-25", null, true))), hades to StoryBrief(StoryState.FINISHED, "2026-12-14T21:45:00Z", dlc = listOf(DlcProgress("The Lake House", true, "2026-12-10T21:00:00Z", "Lake House ending", false), DlcProgress("Night Springs", false, null, null, false))),
            astro to StoryBrief(StoryState.FINISHED, "2026-12-01", true), balatro to StoryBrief(StoryState.NO_STORY, null), ck3 to StoryBrief(StoryState.NO_STORY, null, true),
            mario to StoryBrief(StoryState.UNKNOWN, null), zelda to StoryBrief(StoryState.FINISHED, null),
        )
        for (n in 1..20) story[extras[n - 1]] = when (n % 4) { 0 -> StoryBrief(StoryState.FINISHED, "2026-0${1 + n % 9}-1${n % 9}T12:00:00Z"); 1 -> StoryBrief(StoryState.NOT_FINISHED, null); 2 -> StoryBrief(StoryState.UNKNOWN, null); else -> StoryBrief(StoryState.NO_STORY, null) }
        val saved = WantToPlay("Outer Wilds", igdbId = 123, coverId = "co_sample", year = 2019)
        val html = Html.render(ReportData(now, games, days, sessions, withDays, sources, items, art = art, ach = ach, daily = daily, trackedSince = "2026-03-10", importedDaily = imported, dayGames = dayGames, unknownDays = unknown, story = story, wantedGames = listOf(saved)), "sample-csrf", setup = emptyMap())
        File(out).apply { parentFile?.mkdirs(); writeText(html) }
        File(File(out).parentFile, "game-sample-start.html").writeText(GamePage.render(saved.detail(now, null), "sample-csrf"))
        File(File(out).parentFile, "not-found.html").writeText(Html.notFound())
        File(File(out).parentFile, "access.html").writeText(Html.unauthorized())
        File(File(out).parentFile, "ea.html").writeText(Html.eaSignInHelp())
        writeGameSamples(File(out).parentFile ?: File("."), now)
    }

    /** Two detail pages next to the report sample: a rich game (game-sample-1.html) and a sparse one (game-sample-2.html). */
    private fun writeGameSamples(dir: File, now: Instant) {
        fun k(s: String, i: String, how: String = "exact") = ReportKey(s, i, how)
        // Rich: Crusader Kings III on Steam and Xbox PC (both PC labels), the Deck and a Mac, merged by name, months of play, a few exact sessions.
        val days = ArrayList<ReportDay>()
        val rnd = java.util.Random(7)
        var d = java.time.LocalDate.parse("2026-06-08")
        while (!d.isAfter(java.time.LocalDate.parse("2026-12-15"))) {
            val roll = rnd.nextInt(100)
            val plat = when { roll < 22 -> "steam"; roll < 30 -> "pc"; roll < 36 -> "deck"; roll < 40 -> "mac"; else -> null }
            if (plat != null) {
                val unknown = plat == "pc" && rnd.nextInt(3) == 0
                val basis = if (plat == "mac") "sessions" else if (rnd.nextBoolean()) "delta" else "daily"
                days.add(ReportDay(1, plat, d.toString(), if (unknown) 0 else 20 + rnd.nextInt(200), !unknown, basis))
            }
            d = d.plusDays(1)
        }
        val tracked = days.groupBy { it.platform }.mapValues { e -> e.value.sumOf { it.minutes } }
        val totals = listOf(
            ReportTotal(1, "steam", 9000, tracked["steam"] ?: 0, "2019-03-02T18:00:00Z", days.filter { it.platform == "steam" }.maxOf { it.date }, days.filter { it.platform == "steam" }.minOf { it.date }),
            ReportTotal(1, "pc", 1200, tracked["pc"] ?: 0, null, days.filter { it.platform == "pc" }.maxOf { it.date }, days.filter { it.platform == "pc" }.minOf { it.date }),
            ReportTotal(1, "deck", 600, tracked["deck"] ?: 0, null, days.filter { it.platform == "deck" }.maxOf { it.date }, days.filter { it.platform == "deck" }.minOf { it.date }),
            ReportTotal(1, "mac", 0, tracked["mac"] ?: 0, null, days.filter { it.platform == "mac" }.maxOf { it.date }, days.filter { it.platform == "mac" }.minOf { it.date }),
        )
        val sessions = listOf(
            ReportSession(1, "mac", "2026-12-13T20:10:00Z", "2026-12-13T22:05:00Z", "exact"),
            ReportSession(1, "mac", "2026-12-06T14:00:00Z", "2026-12-06T15:20:00Z", "exact"),
            ReportSession(1, "mac", "2026-11-29T19:30:00Z", "2026-11-29T21:00:00Z", "exact"),
            ReportSession(1, "mac", "2026-11-22T10:45:00Z", null, "exact"),
        )
        fun f(src: String, id: String, plat: String, m: Int?, lp: String?, title: String? = null, cat: String? = null, plays: Int? = null, concept: Long? = null) =
            ReportFact(src, id, plat, title, "2026-12-15T20:41:00Z", m, lp, null, cat, plays, concept)
        val facts = listOf(
            f("steam", "1158310", "steam", 9000 + (tracked["steam"] ?: 0), "2026-12-14T21:00:00Z", "Crusader Kings III"), f("steam", "1158310", "deck", 600 + (tracked["deck"] ?: 0), null), f("steam", "1158310", "mac", tracked["mac"] ?: 0, null),
            f("xbox", "1234567", "pc", null, "2026-12-11T18:00:00Z", "Crusader Kings III (PC)"),
            f("mac", "com.paradox.ck3", "mac", null, null),
        )
        val rich = GameDetail(now, ReportGame(1, "Crusader Kings III", listOf(k("steam", "1158310"), k("xbox", "1234567", "name"), k("mac", "com.paradox.ck3", "user"))), totals, days, sessions, 9, facts)
        File(dir, "game-sample-1.html").writeText(GamePage.render(rich, "sample-csrf"))
        // Imported: a lower-bound figure merged by name with Nintendo's own daily history, and one whose minutes the screen did not give.
        val imp = "import:switch-play-activity"
        val mk8 = GameDetail(
            now, ReportGame(3, "Mario Kart 8 Deluxe", listOf(k(imp, "title:mario-kart-8-deluxe", "name"), k("nintendo", "0100152000022000", "name"))),
            listOf(ReportTotal(3, "switch", 2400, 130, null, "2026-12-15", "2026-12-14", true)),
            listOf(ReportDay(3, "switch", "2026-12-15", 90, true, "daily"), ReportDay(3, "switch", "2026-12-14", 40, true, "daily")), emptyList(), 0,
            listOf(ReportFact(imp, "title:mario-kart-8-deluxe", "switch", "Mario Kart 8 Deluxe", "2026-12-15T12:00:00Z", 2400, null, null, null, null, null, true)),
        )
        File(dir, "game-sample-3.html").writeText(GamePage.render(mk8, "sample-csrf"))
        val vb = GameDetail(
            now, ReportGame(4, "Virtual Boy – Nintendo Classics", listOf(k(imp, "title:virtual-boy-nintendo-classics"))),
            listOf(ReportTotal(4, "switch", null, 0, null, null, null, true)), emptyList(), emptyList(), 0,
            listOf(ReportFact(imp, "title:virtual-boy-nintendo-classics", "switch", "Virtual Boy – Nintendo Classics", "2026-12-15T12:00:00Z", null, null, null, null, null, null, true)),
        )
        File(dir, "game-sample-4.html").writeText(GamePage.render(vb, "sample-csrf"))
        // Sparse: a PSN game with lifetime time only, nothing tracked.
        val sparse = GameDetail(
            now, ReportGame(2, "Tearaway Unfolded <Remastered>", listOf(k("psn", "CUSA02062_00"))),
            listOf(ReportTotal(2, "ps4", 540, 0, "2017-09-14T16:20:00Z", null, null)), emptyList(), emptyList(), 0,
            listOf(f("psn", "CUSA02062_00", "ps4", 540, "2019-01-20T15:00:00Z", cat = "ps4_game", plays = 4, concept = 10001234)),
        )
        File(dir, "game-sample-2.html").writeText(GamePage.render(sparse, "sample-csrf"))
        // Story: a finished game with several endings, a game with a low-confidence suggestion, and one not known; each with the controls.
        // Sample icons point at real public Steam / Xbox 360 CDN files (other games' art) only so the screenshot shows the layout; the data is synthetic.
        val st = "https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/440/"
        val x3 = "https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/"
        val choices = listOf(
            StoryChoiceKey("steam", "1158310", listOf(StoryChoice("ENDING_A", "A Crown Of Ash", true, st + "tf_kill_nemesis.jpg", st + "tf_kill_nemesis_bw.jpg"), StoryChoice("ENDING_B", "A Crown Of Oak", false, st + "tf_burn_playersinminimumtime.jpg", st + "tf_burn_playersinminimumtime_bw.jpg"), StoryChoice("ENDING_C", "The Long Peace", false), StoryChoice("COINS", "Pocket Change", true))),
            StoryChoiceKey("xbox", "1234567", listOf(StoryChoice("7", "Complete the campaign", true, x3 + "1"), StoryChoice("8", "Reach the throne", false, x3 + "2"))),
        )
        val keys5 = listOf(k("steam", "1158310"), k("xbox", "1234567", "name"))
        val endings = listOf(StoryMemberRow("A Crown Of Ash", "steam", true, "2026-11-02T19:20:00Z"), StoryMemberRow("A Crown Of Oak", "steam", false, null), StoryMemberRow("The Long Peace", "steam", false, null),
            StoryMemberRow("Complete the campaign", "xbox", true, "2026-10-20T18:00:00Z"), StoryMemberRow("Reach the throne", "xbox", false, null))
        fun storyPage(file: String, r: StoryResult) = File(dir, file).writeText(GamePage.render(GameDetail(now, ReportGame(5, "Crusader Kings III", keys5), totals, days, sessions, 9, facts, story = StoryDetail(r, choices)), "sample-csrf"))
        storyPage("game-sample-5.html", StoryResult(StoryState.FINISHED, "medium", false, "A Crown Of Ash", "2026-11-02T19:20:00Z", endings, false, "several endings"))
        storyPage("game-sample-6.html", StoryResult(StoryState.UNKNOWN, "low", false, "Nightmare Done", null, listOf(StoryMemberRow("Nightmare Done", "steam", true, "2026-04-01T10:00:00Z")), false, "low-confidence guess: only difficulty-specific"))
        // DLC: a finished story with two DLC campaigns, one detected and finished, one set by hand as not finished, plus IGDB name suggestions.
        val dlc = listOf(DlcProgress("Arrival", true, "2014-03-02T20:10:00Z", "A Crown Of Ash", false, endings = listOf("A Crown Of Ash")),
            DlcProgress("Night Springs", false, null, "1/3 episodes", false, endings = listOf("Complete the campaign", "A Crown Of Oak", "Reach the throne")),
            DlcProgress("Lair of the Shadow Broker", false, null, null, true), DlcProgress("Overlord", false, null, null, false))
        File(dir, "game-sample-8.html").writeText(GamePage.render(GameDetail(now, ReportGame(5, "Crusader Kings III", keys5), totals, days, sessions, 9, facts,
            story = StoryDetail(StoryResult(StoryState.FINISHED, "medium", false, "A Crown Of Ash", "2026-11-02T19:20:00Z", emptyList(), false, "", dlc), choices)), "sample-csrf"))
        storyPage("game-sample-7.html", StoryResult(StoryState.NOT_FINISHED, "high", true, null, null, endings.take(2), true, "chosen by hand (all of 2, 1 earned)"))
    }
}
