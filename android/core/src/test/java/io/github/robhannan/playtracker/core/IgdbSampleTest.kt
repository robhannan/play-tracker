package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbParse
import io.github.robhannan.playtracker.core.art.SgdbPick
import io.github.robhannan.playtracker.core.art.SgdbStored
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.report.IgdbMatchInfo
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.SgdbAttention
import io.github.robhannan.playtracker.core.report.SgdbInfo
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * With REPORT_SAMPLE_OUT set (a file path; its directory is used), writes `igdb-report.html` and `igdb-game-*.html`: made-up play data, the real SteamGridDB art addresses of
 * three games, IGDB details from the trimmed real answers in test resources (Portal 2, Astro Bot) and made-up details for the rest, so the About section, the Games list's
 * genre filter and release sort, and the warning badge can be looked at in a browser. Otherwise does nothing.
 */
class IgdbSampleTest {
    private fun res(n: String) = javaClass.getResource("/igdb/$n")!!.readText()
    private fun sg(n: String) = javaClass.getResource("/sgdb/$n")!!.readText()
    private fun ref(s: SgdbStored) = ArtRef(s.url, s.width, s.height)

    private fun art(slug: String, id: Long, name: String): GameArt {
        fun pick(role: ArtRole, f: String): ArtRef? = SgdbPick.pick(role, SgdbParse.images(sg("$f-$slug.json"))!!)?.let(::ref)
        return GameArt(pick(ArtRole.POSTER, "grids"), pick(ArtRole.BACKDROP, "heroes"), pick(ArtRole.LOGO, "logos"), SgdbInfo(id, name, false))
    }

    private fun real(id: Long): String {
        val g = IgdbParse.games(res("games.json"))!!.first { it.optLong("id") == id }
        return IgdbMeta.trim(g, IgdbParse.timeToBeat(res("ttb.json"))!![id]).toString()
    }

    private val tears = """{"v":1,"n":"The Legend of Zelda: Tears of the Kingdom","s":"An epic adventure to save Hyrule awaits as Link is given new powers to fuse, ascend and build on a landscape that now reaches from the sky to the depths below. This made-up sample summary is deliberately long enough to be clamped on the page so that the More toggle can be looked at in both widths: it keeps going with a few more sentences about exploring, crafting vehicles and uncovering what lies beneath, and a few more words after that.","r":1683849600,"rd":[[130,1683849600],[508,1749081600]],"g":["Adventure","Role-playing (RPG)"],"t":["Action","Fantasy","Open world"],"m":["Single player"],"pp":["Third person"],"dev":["Nintendo EPD"],"pub":["Nintendo"],"fr":["The Legend of Zelda"],"ar":96,"arc":120,"ur":89,"urc":5400,"u":"https://www.igdb.com/games/the-legend-of-zelda-tears-of-the-kingdom","wo":"https://www.zelda.com/tears-of-the-kingdom/","ww":"https://en.wikipedia.org/wiki/The_Legend_of_Zelda:_Tears_of_the_Kingdom","yt":[["abcdefghijk","Announcement Trailer"]],"sim":[[1,"Breath of the Wild"],[2,"Hollow Knight"]],"dlc":[[3,"Expansion Pass"]],"ttb":{"h":216000,"n":378000,"c":684000,"k":420}}"""

    @Test fun writeIgdbSamples() {
        val out = System.getenv("REPORT_SAMPLE_OUT")
        assumeTrue(out != null)
        val dir = File(out!!).absoluteFile.parentFile.apply { mkdirs() }
        val names = listOf("Portal 2", "Astro Bot", "The Legend of Zelda: Tears of the Kingdom", "Human: Fall Flat", "Hades II", "Obscure Game")
        val keys = listOf("steam" to "620", "psn" to "PPSA21567_00", "nintendo" to "0100F2C0115B6000", "steam" to "477160", "steam" to "1145350", "steam" to "999999")
        val plats = listOf("steam", "ps5", "switch2", "steam", "steam", "steam")
        val infos = listOf(IgdbMeta.parse(real(72)), IgdbMeta.parse(real(303811)), IgdbMeta.parse(tears), IgdbMeta.parse("""{"v":1,"n":"Human: Fall Flat","g":["Platform","Puzzle"],"r":1468800000,"ar":78,"arc":30}"""), null, null)
        val sgArt = mapOf(1 to art("portal2", 17830, "Portal 2"), 2 to art("astro", 5454475, "Astro Bot"), 3 to art("totk", 5303117, "The Legend of Zelda: Tears of the Kingdom"))
        val attention = mapOf(5 to GameArt(attention = SgdbAttention.IGDB_AMBIGUOUS), 6 to GameArt(attention = SgdbAttention.BOTH))
        val artMap = sgArt + attention
        val briefs = infos.withIndex().filter { it.value != null }.associate { (i, v) ->
            val j = org.json.JSONObject(when (i) { 0 -> real(72); 1 -> real(303811); 2 -> tears; else -> """{"g":["Platform","Puzzle"],"r":1468800000}""" })
            (i + 1) to IgdbMeta.brief(IgdbMeta.genresColumn(j), IgdbMeta.releasedColumn(j))
        }
        val now = Instant.parse("2026-12-15T21:10:00Z")
        val games = names.mapIndexed { i, n -> ReportGame(i + 1, n, listOf(ReportKey(keys[i].first, keys[i].second, "exact"))) }
        val totals = names.mapIndexed { i, _ -> ReportTotal(i + 1, plats[i], 300 + i * 200, 60 + i * 20, null, "2026-12-1${i % 5}", "2026-12-01") }
        val days = listOf(ReportDay(1, "steam", "2026-12-15", 120, true), ReportDay(2, "ps5", "2026-12-15", 85, true), ReportDay(3, "switch2", "2026-12-14", 45, true), ReportDay(4, "steam", "2026-12-14", 60, true))
        val sources = listOf(ReportSource("steam", "2026-12-15T20:41:00Z", "2026-12-15T20:41:00Z", true, null, 1), ReportSource("igdb", "2026-12-15T20:41:00Z", "2026-12-15T20:41:05Z", true, null, 12))
        File(dir, "igdb-report.html").writeText(Html.render(ReportData(now, games, days, emptyList(), totals, sources, emptyList(), artMap, igdb = briefs), "sample-csrf"))

        val library = mapOf(477160L to KeyRef("steam", "477160"))   // "Human: Fall Flat" is in the library: Portal 2's similar-games list links to it
        fun detail(i: Int, igdb: IgdbDetail?, art: GameArt? = artMap[i + 1]) = GameDetail(
            Instant.parse("2026-12-16T12:00:00Z"), games[i], totals.filter { it.gameId == i + 1 }, days.filter { it.gameId == i + 1 }, emptyList(), 0, emptyList(), art, igdb = igdb,
        )
        fun mi(i: Int, id: Long?, how: String) = IgdbMatchInfo(keys[i].first, keys[i].second, if (id != null) ArtStatus.OK else ArtStatus.NONE, id, null, how)
        File(dir, "igdb-game-portal2.html").writeText(GamePage.render(detail(0, IgdbDetail(mi(0, 72, "steam"), infos[0], library)), "sample-csrf"))
        File(dir, "igdb-game-astro.html").writeText(GamePage.render(detail(1, IgdbDetail(mi(1, 303811, "psn"), infos[1])), "sample-csrf"))
        File(dir, "igdb-game-zelda.html").writeText(GamePage.render(detail(2, IgdbDetail(mi(2, 119388, "exact"), infos[2])), "sample-csrf"))
        File(dir, "igdb-game-ambiguous.html").writeText(GamePage.render(detail(4, IgdbDetail(mi(4, null, "ambiguous"), null)), "sample-csrf"))
        File(dir, "igdb-game-none.html").writeText(GamePage.render(detail(5, null), "sample-csrf"))
    }
}
