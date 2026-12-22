package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.android.Db
import io.github.robhannan.playtracker.core.ach.AchItemsPlan
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.ItemCand
import io.github.robhannan.playtracker.core.ach.ItemResult
import io.github.robhannan.playtracker.core.ach.PsnItems
import io.github.robhannan.playtracker.core.ach.SteamItems
import io.github.robhannan.playtracker.core.ach.StoryMemberRow
import io.github.robhannan.playtracker.core.ach.DlcProgress
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.report.AchIcon
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.StoryChoice
import io.github.robhannan.playtracker.core.report.StoryChoiceKey
import io.github.robhannan.playtracker.core.report.StoryDetail
import io.github.robhannan.playtracker.core.report.StoryView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** Achievement icons: address validation, parsing per source, the backfill plan, the migration and the report. Synthetic data only. */
class AchIconsTest {
    private val now = Instant.parse("2026-12-17T12:00:00Z")
    private fun res(name: String) = (javaClass.getResourceAsStream("/ach/$name") ?: error("missing $name")).readBytes().toString(Charsets.UTF_8)
    private class Script(val results: MutableList<HttpResult>) : Http {
        val urls = ArrayList<String>()
        override fun request(req: HttpRequest): HttpResult { urls.add(req.url); return results.removeAt(0) }
    }
    private fun lim(req: Int) = AchLimits(req, 1_000_000, 60_000) { 0L }

    // ---- addresses ----

    @Test fun steamHostsAreMappedToTheAllowedOneAndBareHashesExpanded() {
        val ok = "https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/440/abc.jpg"
        for (h in listOf("cdn.fastly.steamstatic.com", "cdn.cloudflare.steamstatic.com", "steamcdn-a.akamaihd.net", "media.steampowered.com", "cdn.akamai.steamstatic.com"))
            assertEquals(h, ok, ArtUrls.icon("https://$h/steamcommunity/public/images/apps/440/abc.jpg"))
        assertEquals(ok, ArtUrls.icon("http://steamcdn-a.akamaihd.net/steamcommunity/public/images/apps/440/abc.jpg"))
        assertEquals(ok, ArtUrls.icon("abc", "440")); assertEquals(ok, ArtUrls.icon("abc.jpg", "440"))
        assertNull("a bare hash needs an app id", ArtUrls.icon("abc"))
    }

    @Test fun otherHostsAndShapesAreRejected() {
        for (bad in listOf("https://evil.example/a.png", "https://cdn.akamai.steamstatic.com.evil.example/a.png", "javascript:alert(1)", "https://user@cdn.akamai.steamstatic.com/a.jpg",
            "https://cdn.akamai.steamstatic.com/a.jpg?token=x", "", "https://psnobj.prod.dl.playstation.net:8443/a.png", "https://steamcdn-a.akamaihd.net/other/path.jpg"))
            assertNull(bad, ArtUrls.icon(bad, "440"))
        assertEquals("https://psnobj.prod.dl.playstation.net/psnobj/N/a.png", ArtUrls.icon("https://psnobj.prod.dl.playstation.net/psnobj/N/a.png"))
        assertEquals("https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/1", ArtUrls.icon("http://image.xboxlive.com/global/t.425307e0/ach/0/1"))
        for (h in listOf("psnobj.prod.dl.playstation.net", "image-ssl.xboxlive.com")) assertTrue(ArtUrls.CSP_IMG_SRC.contains("https://$h"))
    }

    // ---- sources ----

    @Test fun psnTrophyIconsAreParsed() {
        val items = PsnItems.merge("PPSA1", PsnItems.parsePage(res("psn_defs.json")).trophies, PsnItems.parsePage(res("psn_earned.json")).trophies, now).associateBy { it.achId }
        assertEquals("https://psnobj.prod.dl.playstation.net/psnobj/NPWR00000_00/0000aaaa.png", items.getValue("0").icon)
        assertTrue(items.getValue("1").icon!!.startsWith("https://image.api.playstation.com/trophy/"))
        assertNull(items.getValue("2").icon)
    }

    @Test fun steamSchemaGivesIconsAndGreyVariantsOnAllowedHostsOnly() {
        val m = SteamItems.parseSchema(res("steam_schema.json"), "4000")
        assertEquals("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111.jpg", m.getValue("ACH_ONE").icon)
        assertEquals("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111_gray.jpg", m.getValue("ACH_ONE").locked)
        assertEquals("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/bbb222.jpg", m.getValue("ACH_TWO").icon)
        assertFalse(m.containsKey("ACH_BAD")); assertFalse(m.containsKey("ACH_NONE"))
        assertTrue(SteamItems.parseSchema("not json", "1").isEmpty())
    }

    @Test fun steamIconFetchCostsOneRequestPerGameAndStopsOnLimits() {
        val http = Script(mutableListOf(HttpResult.Ok(200, res("steam_schema.json"), emptyMap()), HttpResult.Failure(400, ""), HttpResult.Ok(200, res("steam_schema.json"), emptyMap())))
        val limits = lim(2)
        val o = SteamItems.runIcons(http, "KEY", listOf("4000", "5", "6"), limits) { }
        assertEquals(2, o.requests); assertEquals(2, http.urls.size)   // the shared cap ends it
        assertTrue(http.urls[0].contains("GetSchemaForGame/v2/") && http.urls[0].contains("appid=4000"))
        assertEquals(setOf("4000", "5"), o.byApp.keys); assertTrue("a game with no schema is answered with none", o.byApp.getValue("5").isEmpty())
        val rl = SteamItems.runIcons(Script(mutableListOf(HttpResult.RateLimited(3))), "KEY", listOf("1"), lim(5)) { }
        assertTrue(rl.error!!.contains("429") && !rl.error!!.contains("KEY"))
    }

    @Test fun xboxIconsComeFromMediaAssetsOr360ImageIds() {
        val one = XboxDates.parsePage(res("xbox_one.json")).items.associateBy { it.id }
        assertEquals("https://images-eds-ssl.xboxlive.com/image?url=SYNTHETICHASH&format=png", one.getValue("1").icon)
        assertNull(one.getValue("2").icon)
        val x360 = XboxDates.parsePage(res("xbox_360.json"), "1112737760").items.associateBy { it.id }
        assertEquals("https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/1a", x360.getValue("1").icon)   // 26 = 0x1a
        assertNull("imageId 0 is none", x360.getValue("2").icon)
        assertNull("no title id, no address", XboxDates.parsePage(res("xbox_360.json")).items.first().icon)
    }

    // ---- backfill plan ----

    private fun c(src: String, id: String) = ItemCand(src, id, "2026-12-01", 3, 10, if (src == "psn") "NPWR1_00|ps5" else null)
    private fun oldState(vararg keys: String): JSONObject {
        val k = JSONObject()
        for (key in keys) k.put(key, JSONObject().put("s", "ok").put("e", 3).put("lp", "2026-12-01").put("t", now.epochSecond - 100_000))
        return JSONObject().put("k", k)
    }

    @Test fun psnAndXboxBackfillByARefetchTwoGamesAtATimeAfterTheRealWork() {
        val cands = (1..5).map { c("xbox", "x$it") } + c("xbox", "new")
        val st = oldState(*(1..5).map { "xbox:x$it" }.toTypedArray())
        val p = AchItemsPlan.plan(cands, st, "xbox", now, 6)
        assertEquals("the never fetched title first, then up to four icon refetches", listOf("new", "x1", "x2", "x3", "x4"), p.map { it.id })
        // after a fetch the key is marked: it is not picked again, and the backfill moves on and then ends
        var s: JSONObject? = st
        for (round in 1..3) { for (x in AchItemsPlan.plan(cands.filter { it.id != "new" }, s, "xbox", now, 6)) s = AchItemsPlan.record(s, ItemResult(x, "ok"), now) }
        assertTrue(AchItemsPlan.plan(cands.filter { it.id != "new" }, s, "xbox", now, 6).isEmpty())
        assertEquals(0, AchItemsPlan.unfilled(cands.filter { it.id != "new" }, st, "xbox"))
        // the icon backlog books catch-up runs until it is done; a state key with no candidate never counts
        assertEquals(5, AchItemsPlan.iconUnfilled(cands, st, "xbox"))
        assertEquals(0, AchItemsPlan.iconUnfilled(cands, s, "xbox"))
        assertEquals(0, AchItemsPlan.iconUnfilled(emptyList(), st, "xbox"))
    }

    @Test fun steamBackfillIsOneSchemaRequestPerGameOnceEach() {
        val st = oldState("steam:10", "steam:20", "steam:30", "steam:40", "psn:p")
        assertEquals(listOf("10", "20", "30"), AchItemsPlan.iconPlan(st, "steam", 3))
        assertTrue("steam is not refetched for icons", AchItemsPlan.plan(listOf(c("steam", "10")), st, "steam", now, 6).isEmpty())
        var s: JSONObject? = st
        for (id in listOf("10", "20", "30")) s = AchItemsPlan.markIcons(s, "steam", id)
        assertEquals(listOf("40"), AchItemsPlan.iconPlan(s, "steam", 3))
        // a refetch of the items keeps the mark; a failed one too
        s = AchItemsPlan.record(s, ItemResult(c("steam", "10"), "ok"), now); assertEquals(1, s!!.getJSONObject("k").getJSONObject("steam:10").optInt("ic"))
        s = AchItemsPlan.record(s, ItemResult(c("steam", "20"), "err"), now); assertEquals(1, s!!.getJSONObject("k").getJSONObject("steam:20").optInt("ic"))
        // a first fetch of a new Steam game is not marked: its icons are asked for
        s = AchItemsPlan.record(s, ItemResult(c("steam", "99"), "ok"), now)
        assertTrue("99" in AchItemsPlan.iconPlan(s, "steam", 9))
        // PSN and Xbox fetches carry their icons
        s = AchItemsPlan.record(s, ItemResult(c("psn", "p"), "ok"), now); assertEquals(1, s!!.getJSONObject("k").getJSONObject("psn:p").optInt("ic"))
    }

    // ---- schema ----

    @Test fun migrationAddsTwoNullableColumnsAndTheVersionMoved() {
        assertEquals(19, Db.VERSION)
        assertEquals(listOf("ALTER TABLE ach_items ADD COLUMN icon TEXT", "ALTER TABLE ach_items ADD COLUMN icon_locked TEXT"), Db.MIGRATION_V15_SQL)
        assertTrue(Db.MIGRATIONS[15] != null)
        val db = File("src/main/java/io/github/robhannan/playtracker/android/Db.kt").readText()
        assertTrue("a refetch keeps a stored icon when the new answer has none", db.contains("icon = COALESCE(excluded.icon, ach_items.icon)"))
    }

    // ---- the report ----

    private val steamIcon = "https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111.jpg"
    private val steamGrey = "https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111_gray.jpg"
    private val xboxIcon = "https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/1"
    private fun html(f: (StringBuilder) -> Unit) = StringBuilder().also(f).toString()

    @Test fun anIconIsLazyUndecoratedAndSendsNoReferrer() {
        val h = html { AchIcon.img(it, steamIcon, steamGrey, true) }
        assertTrue(h.contains("src=\"$steamIcon\"") && h.contains("alt=\"\"") && h.contains("loading=\"lazy\"") && h.contains("referrerpolicy=\"no-referrer\"") && h.contains("width=\"28\""))
        assertFalse(h.contains("lk"))
    }

    @Test fun lockedUsesTheGreyVariantOrGreysTheIconAndMissingKeepsTheSpace() {
        assertTrue(html { AchIcon.img(it, steamIcon, steamGrey, false) }.let { it.contains(steamGrey) && !it.contains("lk\"") })
        assertTrue(html { AchIcon.img(it, xboxIcon, null, false) }.let { it.contains(xboxIcon) && it.contains("class=\"ai lk\"") })
        val none = html { AchIcon.img(it, null, null, false) }
        assertTrue(none.contains("class=\"ai ph\"") && !none.contains("<img"))
        assertTrue("a stored address that is not allowed is not emitted", !html { AchIcon.img(it, "https://evil.example/x.png", null, true) }.contains("<img"))
        assertTrue(AchIcon.CSS.contains("grayscale") && StoryView.CSS.contains(".ai.lk"))
    }

    private fun m(name: String, src: String, e: Boolean, at: String? = null) = StoryMemberRow(name, src, e, at)

    @Test fun groupsAreByPlatformEarnedFirstThenSourceOrderAndAlphabetical() {
        val g = StoryView.groups(listOf(
            m("Zed", "xbox", false), m("All or Nothing", "xbox", true, "2012-04-18T10:00:00Z"), m("Eureka!", "steam", true, "2013-01-02T10:00:00Z"),
            m("beta", "steam", false), m("Alpha", "steam", false), m("Gamma", "psn", false),
        ))
        assertEquals(listOf("xbox", "steam", "psn"), g.map { it.source })   // xbox earned in 2012, steam in 2013, psn not earned
        assertEquals(listOf("All or Nothing", "Zed"), g[0].members.map { it.name })
        assertEquals(listOf("Alpha", "beta", "Eureka!"), g[1].members.map { it.name })
        val none = StoryView.groups(listOf(m("b", "xbox", false), m("a", "psn", false), m("c", "steam", false)))
        assertEquals(listOf("steam", "psn", "xbox"), none.map { it.source })
        // earned with an unknown time sorts after dated earned groups
        assertEquals(listOf("steam", "xbox"), StoryView.groups(listOf(m("x", "xbox", true, null), m("s", "steam", true, "2020-01-01T00:00:00Z"))).map { it.source })
    }

    private fun page(members: List<StoryMemberRow>, choices: List<StoryChoiceKey>): String {
        val r = StoryResult(StoryState.FINISHED, "high", false, members.first().name, "2012-04-18T10:00:00Z", members, false, "")
        val d = GameDetail(now, ReportGame(1, "Synthetic", listOf(ReportKey("steam", "1", "exact"), ReportKey("xbox", "2", "exact"))), emptyList(), emptyList(), emptyList(), 0, emptyList(), story = StoryDetail(r, choices))
        val h = GamePage.render(d, "csrf")
        val i = h.indexOf("<section id=\"story\">")
        return h.substring(i, h.indexOf("</section>", i))
    }

    private val choices = listOf(
        StoryChoiceKey("steam", "1", listOf(StoryChoice("A", "Eureka!", true, steamIcon, steamGrey), StoryChoice("B", "Locked End", false, steamIcon, steamGrey))),
        StoryChoiceKey("xbox", "2", listOf(StoryChoice("1", "All or Nothing", true, xboxIcon), StoryChoice("2", "No Art", false))),
    )

    @Test fun aMultiPlatformEndingListHasOneHeadingPerPlatformAndNoPlatformNameAfterEachRow() {
        val s = page(listOf(m("All or Nothing", "xbox", true, "2012-04-18T10:00:00Z"), m("No Art", "xbox", false), m("Eureka!", "steam", true, "2013-01-02T10:00:00Z"), m("Locked End", "steam", false)), choices)
        assertEquals(2, Regex("class=\"sth small\"").findAll(s).count())
        assertTrue(s.indexOf("Xbox</span></p>") in 0 until s.indexOf("Steam</span></p>"))   // xbox earned first
        assertEquals(2, Regex("<ul class=\"kvs stm\">").findAll(s).count())
        assertFalse("no platform name after a name", s.contains("All or Nothing <span class=\"muted\">") || s.contains("Eureka! <span class=\"muted\">"))
        assertTrue(s.indexOf("All or Nothing") < s.indexOf("No Art"))
        assertTrue(s.contains("src=\"$xboxIcon\"") && s.contains("src=\"$steamIcon\"") && s.contains("src=\"$steamGrey\""))   // earned icon, earned icon, grey for the locked one
        assertEquals("one placeholder for the item with no icon", 1, Regex("class=\"ai ph\"").findAll(s).count())
        assertTrue(s.contains("<b>18 Apr 2012</b>") && s.contains("<b>not earned</b>"))
    }

    @Test fun aSinglePlatformListStaysFlatWithItsPlatformNameAndIcons() {
        val s = page(listOf(m("Locked End", "steam", false), m("Eureka!", "steam", true, "2013-01-02T10:00:00Z")), choices)
        assertFalse(s.contains("class=\"sth small\""))
        assertEquals(1, Regex("<ul class=\"kvs stm\">").findAll(s).count())
        assertTrue(s.indexOf("Eureka!") < s.indexOf("Locked End") && s.contains("<span class=\"muted\">Steam</span>"))
        assertTrue(s.contains("<img class=\"ai\" src=\"$steamIcon\"") && s.contains("src=\"$steamGrey\""))
    }

    @Test fun theSameTrophyOnTwoEditionsIsShownOnce() {
        val t = "2018-02-18T17:23:23Z"
        val twice = listOf(m("Ended the war machine threat", "psn", true, t), m("Ended the war machine threat", "psn", true, t))
        assertEquals(1, StoryView.distinct(twice).size)
        assertEquals("a different unlock time is another achievement", 2, StoryView.distinct(twice + m("Ended the war machine threat", "psn", true, "2019-01-01T00:00:00Z")).size)
        val s = page(twice, listOf(StoryChoiceKey("psn", "CUSA1", listOf(StoryChoice("51", "Ended the war machine threat", true)))))
        assertEquals(1, Regex("Ended the war machine threat").findAll(s).count())
        assertFalse("one row is not a list", s.contains("any one of these"))
    }

    private fun detailWith(r: StoryResult) = GameDetail(now, ReportGame(1, "Synthetic", listOf(ReportKey("steam", "1", "exact"), ReportKey("xbox", "2", "exact"))),
        emptyList(), emptyList(), emptyList(), 0, emptyList(), story = StoryDetail(r, choices))

    @Test fun aSingleEndingStoredByNameAloneFindsItsIcon() {
        // One ending is stored as its name with no member rows (Alan Wake 2's "The Story Come True")
        val r = StoryResult(StoryState.FINISHED, "high", false, "Eureka!", "2013-01-02T10:00:00Z", emptyList(), false, "")
        val h = GamePage.render(detailWith(r), "csrf")
        assertTrue(h.contains("""<div class="achlatest stend"><img class="ai" src="$steamIcon""""))
        assertTrue(h.contains("Ending achievement</div><strong>Eureka!</strong>"))
        val open = GamePage.render(detailWith(r.copy(state = StoryState.NOT_FINISHED, achName = "Locked End", finishedAt = null)), "csrf")
        assertTrue(open.contains("""<img class="ai" src="$steamGrey"""") && open.contains("not earned yet"))
    }

    @Test fun dlcRowsShowTheirEndingAchievements() {
        val dlc = listOf(
            DlcProgress("Night Springs", true, "2024-06-12T20:00:00Z", "2/2 episodes", false, endings = listOf("Eureka!", "All or Nothing")),
            DlcProgress("The Lake House", true, "2024-11-01T20:00:00Z", "Eureka!", false, endings = listOf("Eureka!")),
            DlcProgress("By Hand", true, null, null, true),
        )
        val r = StoryResult(StoryState.FINISHED, "high", false, "Eureka!", "2013-01-02T10:00:00Z", emptyList(), false, "", dlc)
        val h = GamePage.render(detailWith(r), "csrf")
        val sec = h.substring(h.indexOf("<section id=\"dlc\">"), h.indexOf("</section>", h.indexOf("<section id=\"dlc\">")))
        assertTrue(sec.contains("""<li><span class="an"><img class="ai" src="$steamIcon""""))
        assertTrue("an anthology shows the Playd DLC mark beside it", sec.contains("""<li class="eps"><span class="an"><span class="ai dlcai ok" aria-hidden="true"><svg aria-hidden="true"><use href="#dlc-mark"/></svg></span><span><span class="dtk">"""))
        assertTrue("an anthology's episodes each get a line: icon beside name", sec.contains("""<span class="dlceps"><small class="muted"><span class="nai"><img class="ai" src="$steamIcon""""))
        assertTrue(sec.contains("""</span>Eureka!</small><small class="muted"><span class="nai"><img class="ai" src="$xboxIcon""""))
        assertTrue(sec.contains("""</span>All or Nothing</small></span>"""))
        assertTrue("a row set by hand shows the Playd DLC mark and a dash", sec.contains("""<li><span class="an"><span class="ai dlcai ok" aria-hidden="true"><svg aria-hidden="true"><use href="#dlc-mark"/></svg></span><span><span class="dtk"><svg aria-hidden="true"><use href="#finished"/></svg><span class="vh">Finished: </span></span>By Hand<small class="muted">-</small>"""))
        assertFalse(sec.contains("set by hand"))
        val open = GamePage.render(detailWith(r.copy(dlc = listOf(DlcProgress("Part 3", false, null, null, false)))), "csrf")
        assertTrue("an add-on with no ending yet: the grey DLC mark, an aligned circle and a dash", open.contains(
            """<li><span class="an"><span class="ai dlcai" aria-hidden="true"><svg aria-hidden="true"><use href="#dlc-mark"/></svg></span><span><span class="dtk open" aria-hidden="true">&#9675;</span>Part 3<small class="muted">-</small>"""))
        assertFalse("the Playd mark, not a plain tick", sec.contains("&#10003;"))
        // IGDB box art takes the DLC mark's place: whole at 3:4, grey until finished; a row with its own achievement keeps that
        val covers = mapOf("By Hand" to "co1abc", "Part 3" to "co3def", "The Lake House" to "co9zzz")
        val withArt = StringBuilder().also { StoryView.dlcSection(it, StoryDetail(r.copy(dlc = dlc + DlcProgress("Part 3", false, null, null, false)), choices), java.time.ZoneOffset.UTC, covers) }.toString()
        assertTrue(withArt.contains("""<li><span class="an"><img class="ai dcov" src="https://images.igdb.com/igdb/image/upload/t_cover_small/co1abc.jpg" width="30" height="40" alt=""""))
        assertTrue(withArt.contains("""<img class="ai dcov lk" src="https://images.igdb.com/igdb/image/upload/t_cover_small/co3def.jpg""""))
        assertTrue("a cover also replaces an ending's icon, which moves beside its name", withArt.contains(
            """<img class="ai dcov" src="https://images.igdb.com/igdb/image/upload/t_cover_small/co9zzz.jpg" width="30" height="40" alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onerror="${AchIcon.ON_ERROR}"><span><span class="dtk"><svg aria-hidden="true"><use href="#finished"/></svg><span class="vh">Finished: </span></span>The Lake House<small class="muted"><span class="nai"><img class="ai" src="$steamIcon""""))
        assertTrue(withArt.contains("""</span>Eureka!</small>"""))
        assertTrue("no cover: the ending's icon keeps the slot and the note is plain", sec.contains("""The Lake House<small class="muted">Eureka!</small>"""))
        assertTrue("no cover: the DLC mark stays", withArt.contains("""<span class="ai dlcai ok" aria-hidden="true">"""))
    }

    @Test fun theSingleEndingLineShowsItsIcon() {
        val s = page(listOf(m("Eureka!", "steam", true, "2013-01-02T10:00:00Z")), choices)
        assertTrue(s.contains("""<div class="achlatest stend"><img class="ai" src="$steamIcon""""))
        assertTrue(s.contains("Ending achievement · Steam</div><strong>Eureka!</strong>"))
    }
}
