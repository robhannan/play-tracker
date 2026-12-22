package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Favicon
import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.ArtRow
import io.github.robhannan.playtracker.core.report.Fmt
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.Hero
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.PlatformIcons
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** The header banner (last played game, its art, caption, icons) and the relative "Updated" time. */
class HeroTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private val zone = io.github.robhannan.playtracker.core.derive.Totals.LONDON
    private val hero = ArtRef("https://cdn2.steamgriddb.com/hero_thumb/aaa.jpg", 849, 274)
    private val poster = ArtRef("https://cdn2.steamgriddb.com/thumb/bbb.jpg", 267, 400)
    private val logo = ArtRef("https://cdn2.steamgriddb.com/logo_thumb/ccc.png", 500, 150)

    private fun g(id: Int, name: String) = ReportGame(id, name, listOf(ReportKey("steam", "$id", "exact")))
    private fun data(
        games: List<ReportGame>, days: List<ReportDay> = emptyList(), totals: List<ReportTotal> = emptyList(), sessions: List<ReportSession> = emptyList(),
        art: Map<Int, GameArt> = emptyMap(), sources: List<ReportSource> = emptyList(), seenAt: Map<Pair<Int, String>, Instant> = emptyMap(),
    ) = ReportData(now, games, days, sessions, totals, sources, emptyList(), art, seenAt = seenAt)
    private fun total(id: Int, p: String, last: String?) = ReportTotal(id, p, null, 10, null, last, null)

    // ---- which game ----

    @Test fun trackedDayBeatsAnOlderLastPlayed() {
        val d = data(listOf(g(1, "A"), g(2, "B")), days = listOf(ReportDay(2, "ps5", "2026-12-15", 30, true)), totals = listOf(total(1, "steam", "2026-12-10")))
        assertEquals(2, Hero.lastPlayed(d, zone)!!.game.id)
        assertEquals("ps5", Hero.lastPlayed(d, zone)!!.platform)
    }

    @Test fun tiesGoBySessionThenMinutesThenId() {
        val games = listOf(g(1, "A"), g(2, "B"), g(3, "C"))
        val days = listOf(ReportDay(1, "steam", "2026-12-15", 90, true), ReportDay(2, "ps5", "2026-12-15", 20, true), ReportDay(3, "steam", "2026-12-15", 90, true))
        // no sessions: most minutes, then the lower id
        assertEquals(1, Hero.lastPlayed(data(games, days), zone)!!.game.id)
        // a later session start decides first
        val s = listOf(ReportSession(2, "ps5", "2026-12-15T21:00:00Z", null, "exact"), ReportSession(1, "steam", "2026-12-15T10:00:00Z", "2026-12-15T11:30:00Z", "exact"))
        assertEquals(2, Hero.lastPlayed(data(games, days, sessions = s), zone)!!.game.id)
    }

    @Test fun aDayWithoutSessionsTiesByWhenItsPlayWasSeen() {
        // Zelda on the Switch 2 (Nintendo: minutes per day, no sessions) and Pokémon on the phone (a session), both on the 16th
        val games = listOf(g(1, "Zelda"), g(2, "Pokémon"))
        val days = listOf(ReportDay(1, "switch2", "2026-12-16", 30, true, "daily"), ReportDay(2, "android", "2026-12-16", 12, true, "sessions"))
        val phone = listOf(ReportSession(2, "android", "2026-12-16T11:58:00Z", "2026-12-16T12:10:00Z", "exact"))
        fun pick(seen: String?) = Hero.lastPlayed(data(games, days, sessions = phone, seenAt = seen?.let { mapOf((1 to "switch2") to Instant.parse(it)) } ?: emptyMap()), zone)!!.game.name
        assertEquals("Zelda", pick("2026-12-16T15:04:00Z"))       // Zelda's minutes grew after the phone session ended
        assertEquals("Zelda", pick("2026-12-17T00:20:00Z"))       // late play, seen just after midnight
        assertEquals("Pokémon", pick("2026-12-16T10:04:00Z"))     // Zelda in the morning, then the phone
        assertEquals("Pokémon", pick("2026-12-16T12:05:00Z"))     // seen before the session ended
        assertEquals("Pokémon", pick(null))                       // never seen: a session still wins, as before
        assertEquals("Pokémon", pick("2026-12-18T09:00:00Z"))     // seen two days later: not about this day
    }

    @Test fun aSessionsLatestMomentIsItsEnd() {
        val games = listOf(g(1, "A"), g(2, "B"))
        val days = listOf(ReportDay(1, "mac", "2026-12-15", 120, true), ReportDay(2, "android", "2026-12-15", 10, true))
        // A started first but ran past B's short session
        val s = listOf(ReportSession(1, "mac", "2026-12-15T10:00:00Z", "2026-12-15T13:00:00Z", "exact"), ReportSession(2, "android", "2026-12-15T11:00:00Z", "2026-12-15T11:10:00Z", "exact"))
        assertEquals(1, Hero.lastPlayed(data(games, days, sessions = s), zone)!!.game.id)
    }

    @Test fun noDaysFallsBackToTotalsAndNothingMeansNoBanner() {
        val d = data(listOf(g(1, "A"), g(2, "B")), totals = listOf(total(1, "steam", "2026-12-01"), total(2, "mac", "2026-12-09"), total(2, "steam", null)))
        val p = Hero.lastPlayed(d, zone)!!
        assertEquals(2, p.game.id); assertEquals("mac", p.platform)
        assertNull(Hero.lastPlayed(data(emptyList()), zone))
        assertNull(Hero.lastPlayed(data(listOf(g(1, "A")), totals = listOf(total(1, "steam", null))), zone))
        val html = Html.render(data(emptyList()), "c")
        assertFalse(html.contains("<a class=\"hbcap\"")); assertTrue(html.contains("<header><div><h1><svg role=\"img\" aria-label=\"Playd\""))
    }

    // ---- which image ----

    private fun row(role: ArtRole, origin: ArtOrigin, url: String, shape: ArtShape) = ArtRow("steam", "1", role, origin, url, shape, 0, 0)

    @Test fun bannerImageOrder() {
        val sg = row(ArtRole.BACKDROP, ArtOrigin.SGDB, hero.src, ArtShape.LANDSCAPE)
        val plat = row(ArtRole.BACKDROP, ArtOrigin.PLATFORM, "https://cdn.cloudflare.steamstatic.com/steam/apps/1/header.jpg", ArtShape.LANDSCAPE)
        val pos = row(ArtRole.POSTER, ArtOrigin.PLATFORM, "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg", ArtShape.PORTRAIT)
        val m = listOf(io.github.robhannan.playtracker.core.report.SgdbMatchInfo("steam", "1", io.github.robhannan.playtracker.core.art.ArtStatus.OK, 5, "A"))
        assertEquals(hero.src, Hero.image(ArtPick.choose(listOf(sg, plat, pos), m))!!.first.src)
        assertTrue(Hero.image(ArtPick.choose(listOf(plat, pos), m))!!.first.src.contains("header.jpg"))
        val p = Hero.image(ArtPick.choose(listOf(pos)))!!
        assertTrue("poster stands in, blurred", p.second && p.first.src.contains("library_600x900"))
        assertNull(Hero.image(ArtPick.choose(emptyList())))
        assertNull(Hero.image(null))
    }

    // ---- markup ----

    private fun page(name: String = "Portal 2", art: GameArt? = GameArt(poster, hero, logo), platform: String = "steam", extra: List<ReportGame> = emptyList()): String {
        val games = listOf(g(1, name)) + extra
        return Html.render(data(games, days = listOf(ReportDay(1, platform, "2026-12-15", 30, true)), art = if (art == null) emptyMap() else mapOf(1 to art)), "c")
    }

    @Test fun bannerMarkup() {
        val html = page()
        val img = Regex("<img class=\"hbimg\"[^>]*>").find(html)!!.value
        assertTrue(img, img.contains("src=\"${hero.src}\"") && img.contains("alt=\"\"") && img.contains("aria-hidden=\"true\"") && img.contains("loading=\"eager\"") &&
            img.contains("fetchpriority=\"high\"") && img.contains("decoding=\"async\"") && img.contains("referrerpolicy=\"no-referrer\"") && img.contains("onerror=\"this.remove()\""))
        val cap = Regex("<a class=\"hbcap\" href=\"([^\"]+)\">.*?</a>").find(html)!!
        assertTrue(cap.groupValues[1].startsWith("/game/"))
        val c = cap.value
        assertTrue(c, c.contains("Last played") && c.contains("aria-label=\"PC\"") && c.contains("<title>PC</title>") && c.contains("yesterday"))
        assertTrue("logo with the name as alt and the logo fallback", c.contains("class=\"hblogo\"") && c.contains("alt=\"Portal 2\"") && c.contains("onerror=\"var h=this.parentNode;h.className='';h.textContent=this.alt\""))
        assertTrue("the title and nav sit on the banner", html.contains("<header class=\"hb\">") && html.indexOf("<h1><svg role=\"img\" aria-label=\"Playd\"") > html.indexOf("hbimg"))
        assertEquals("still exactly one script", 1, Regex("<script").findAll(html).count())
    }

    @Test fun noLogoShowsTheEscapedNameAndPosterOnlyIsBlurred() {
        val html = page(name = "<b>Tom & \"Jerry\"</b>", art = GameArt(poster = poster))
        assertTrue(html.contains("class=\"hbimg pz\""))
        assertTrue(html.contains("<span class=\"hbn\">&lt;b&gt;Tom &amp; &quot;Jerry&quot;&lt;/b&gt;</span>"))
        assertFalse(html.contains("<b>Tom"))
    }

    @Test fun noArtMeansThePlainHeader() {
        val html = page(art = null)
        assertFalse(html.contains("class=\"hb\"")); assertFalse(html.contains("<a class=\"hbcap\"")); assertTrue(html.contains("<header><div><h1><svg role=\"img\" aria-label=\"Playd\""))
        assertFalse(page(art = GameArt()).contains("<a class=\"hbcap\""))
    }

    @Test fun pcLabelNamesTheSourceWhenBothExist() {
        val d = data(listOf(g(1, "A")), days = listOf(ReportDay(1, "pc", "2026-12-15", 30, true), ReportDay(1, "steam", "2026-12-01", 30, true)), art = mapOf(1 to GameArt(backdrop = hero)))
        assertTrue(Html.render(d, "c").contains("aria-label=\"PC (Xbox)\""))
    }

    @Test fun cspAndImageHostsUnchanged() {
        val html = page()
        for (m in Regex("""src="(https?://[^"]+)"""").findAll(html)) assertNotNull(m.groupValues[1], ArtUrls.normalize(m.groupValues[1]))
        assertFalse(html.replace(Favicon.LINK, "").contains("<link ") || html.contains("url(http") || html.contains("@import"))
    }

    // ---- icons ----

    @Test fun everyPlatformIdHasItsOwnColourInBothThemesAndInReplay() {
        for (p in PlatformIcons.IDS) {
            val rules = Regex("""\.$p\{--pf:(#[0-9a-f]{6});--pt:""").findAll(Html.CSS).map { it.groupValues[1] }.toList()
            assertEquals("$p: one dark and one light colour", 2, rules.size)
            assertTrue(p, io.github.robhannan.playtracker.core.report.ReplayPage.colour(p) != io.github.robhannan.playtracker.core.report.ReplayPage.colour("unknown"))
        }
    }

    @Test fun everyPlatformIdHasAnIcon() {
        val ids = listOf("ps5", "ps4", "switch2", "switch", "xbox", "mac", "deck", "pc", "steam", "ea", "android")
        for (p in ids) {
            assertTrue("$p labelled", Fmt.platform(p) != p)
            val s = PlatformIcons.svg(p, Fmt.platform(p))
            assertTrue(p, s.startsWith("<svg") && s.contains("fill=\"currentColor\"") && s.contains("role=\"img\"") && s.contains("aria-label=\"${Fmt.platform(p)}\"") && Regex(" d=\"[^\"]{40,}\"").containsMatchIn(s))
        }
        assertEquals(ids.toSet(), PlatformIcons.IDS.toSet())
        assertEquals("", PlatformIcons.svg("nope", "x"))
        assertTrue(PlatformIcons.svg("ps5", "<x>").contains("aria-label=\"&lt;x&gt;\""))
    }

    @Test fun chipsUseOneSpritePerPage() {
        val sprite = PlatformIcons.sprite()
        for (p in PlatformIcons.IDS) {
            assertTrue(p, sprite.contains("<symbol id=\"pi-$p\""))
            assertEquals("<svg class=\"ci${if (p == "switch2") " pw" else ""}\" aria-hidden=\"true\" focusable=\"false\"><use href=\"#pi-$p\"/></svg>", PlatformIcons.use(p))
        }
        assertEquals("", PlatformIcons.use("nope"))
        val html = Html.render(data(listOf(g(1, "Portal 2")), days = listOf(ReportDay(1, "steam", "2026-12-15", 30, true))), "c")
        assertEquals(1, Regex("<symbol id=\"pi-steam\"").findAll(html).count())
        assertTrue(html.contains("<span class=\"chip steam\">" + PlatformIcons.use("steam")))
    }

    // ---- Updated ----

    @Test fun agoBoundaries() {
        fun ago(secs: Long) = Fmt.ago(now.minusSeconds(secs), now)
        assertEquals("just now", ago(0)); assertEquals("just now", ago(59)); assertEquals("just now", ago(-30))
        assertEquals("1 minute ago", ago(60)); assertEquals("1 minute ago", ago(119)); assertEquals("2 minutes ago", ago(120)); assertEquals("59 minutes ago", ago(3599))
        assertEquals("1 hour ago", ago(3600)); assertEquals("2 hours ago", ago(7200)); assertEquals("23 hours ago", ago(86399))
        assertEquals("yesterday", ago(86400)); assertEquals("yesterday", ago(172799)); assertEquals("2 days ago", ago(172800)); assertEquals("3 days ago", ago(3 * 86400L + 5))
    }

    @Test fun updatedUsesTheLastSuccessfulRun() {
        val src = listOf(
            ReportSource("steam", "2026-12-16T11:55:00Z", "2026-12-16T11:59:00Z", false, "boom", 0), ReportSource("psn", "2026-12-16T09:00:00Z", "2026-12-16T09:00:00Z", true, null, 1),
            ReportSource("xbox", null, null, null, null, null),
        )
        val html = Html.render(data(emptyList(), sources = src), "c")
        assertTrue(html, html.contains("Updated <time id=\"upd\" datetime=\"2026-12-16T11:55:00Z\" title=\"Wed 16 Dec 11:55 (Europe/London)\">5 minutes ago</time>"))
        assertTrue("script refreshes it from the datetime attribute", scriptHas(html, "byId('upd')") && scriptHas(html, "setInterval"))
        assertEquals(1, Regex("<script").findAll(html).count())
        assertTrue(Html.render(data(emptyList()), "c").contains("No data collected yet"))
    }
}
