package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.*
import io.github.robhannan.playtracker.core.igdb.*
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class DiscoverTest {
    private val day = LocalDate.parse("2026-12-19")
    private val now = day.atStartOfDay(ZoneOffset.UTC).toInstant()
    private val liked = Taste(IgdbMeta.parse("""{"n":"Portal <2>","g":["Puzzle"],"sim":[[7,"Test"]],"dev":["A studio"]}""")!!, GamePrefs(rating = 5))
    private val games = """[
        {"id":7,"name":"Test <script>","platforms":[6,41],"genres":[{"name":"Puzzle"}],"cover":{"image_id":"co7"},"screenshots":[{"image_id":"sc7"}],"summary":"Test & play"},
        {"id":8,"name":"Next","platforms":[6],"first_release_date":${now.epochSecond + 86400},"cover":{"image_id":"../bad"}},
        {"id":9,"name":"Released","platforms":[6],"first_release_date":${now.epochSecond},"rating":85,"rating_count":35,"involved_companies":[{"developer":true,"company":{"name":"A studio"}}]},
        {"id":10,"name":"Console only","platforms":[167]}]"""
    private val chart = """[{"game_id":9},{"game_id":7},{"game_id":8}]"""
    @Test fun toolbarSearchLinksCollectionEntriesAndPreviewsOtherEditions() {
        val hits = Discover.searchResults(games)!!
        val tracked = KeyRef("steam", "12")
        val saved = WantToPlay("Console only", igdbId = 10)
        val library = mapOf(8L to tracked, 9L to PlayedChoice(9, "Released", true).pageKey, 10L to saved.pageKey)
        val html = DiscoverView.search(hits, library, emptyMap())
        assertTrue(html.contains("""href="/game/steam%7C12""""))
        assertTrue(html.contains("""href="/game/played%7C9""""))
        assertTrue(html.contains(GameKey.href(saved.pageKey)))
        assertFalse(html.contains("search-pick-8"))
        assertTrue(html.contains("""data-open="7""""))
        assertTrue(html.contains("""id="search-pick-7""""))
        assertTrue(html.contains("Test &lt;script&gt;"))
        assertTrue(html.contains("Test &amp; play"))
        assertTrue(html.contains("sc7.jpg"))
        assertTrue(html.contains("""data-act="played" data-page="/game/played%7C7" data-played="7""""))
        assertFalse(html.contains("../bad"))
        val unmatched = mapOf("next" to listOf(tracked))
        assertTrue(DiscoverView.search(hits, emptyMap(), unmatched).contains("/game/steam%7C12"))
        assertFalse(DiscoverView.search(hits + hits[1].copy(id = 11), emptyMap(), unmatched).contains("/game/steam%7C12"))
        val ambiguous = mapOf("next" to listOf(tracked, KeyRef("steam", "13")))
        assertFalse(DiscoverView.search(hits, emptyMap(), ambiguous).contains("/game/steam%7C12"))
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            java.io.File(path).parentFile.resolve("search-response.json").writeText(JSONObject().put("html", html).toString())
        }
    }

    private fun cache() = JSONObject().also { cache ->
        Discover.refresh(cache, day, setOf(6), listOf(liked)) { endpoint, query ->
            assertFalse(query.contains("Portal"))
            if (endpoint == "games") {
                assertTrue(query.contains("platforms = (6)"))
                games
            } else chart
        }
    }

    @Test fun refreshResumesWithoutReplacingSuccessfulBatchesAndTrimsHistory() {
        val cache = cache()
        assertEquals(day.toString(), cache.getString("day"))
        Discover.refresh(cache, day, setOf(6), listOf(liked)) { _, _ -> error("already fetched") }
        val tomorrow = day.plusDays(1)
        Discover.refresh(cache, tomorrow, setOf(6), listOf(liked)) { endpoint, _ -> if (endpoint == "games") null else chart }
        assertEquals(day.toString(), cache.getString("day"))
        assertEquals(3, Discover.games(cache, setOf(6)).size)
        Discover.refresh(cache, tomorrow, setOf(6), listOf(liked)) { endpoint, _ -> assertEquals("games", endpoint); games }
        assertEquals(tomorrow.toString(), cache.getString("day"))
        Discover.refresh(cache, day.plusDays(33), setOf(6), emptyList()) { _, _ -> null }
        assertTrue(Discover.ranks(cache, day).isEmpty())
    }

    @Test fun ratingsChangeRecommendationsOfflineAndPlatformsAreFiltered() {
        val cards = Discover.games(cache(), setOf(6))
        assertEquals(setOf(7L,8L,9L), cards.map { it.id }.toSet())
        assertEquals(7L, Discover.rank(cards, listOf(liked)).first().game.id)
        assertEquals(7L, Discover.rank(cards, listOf(liked.copy(prefs = GamePrefs(rating = 1)))).last().game.id)
        assertNull(cards.single { it.id == 8L }.cover)
        assertEquals(10L, Discover.games(cache(), setOf(167)).single().id)
        for (card in cards) assertEquals(card.choice, WantToPlay.parseBody(card.choice.payload().toString()))
    }

    @Test fun platformChoicesIncludeOlderReleasesAndSurviveRestoreAndClearing() {
        val card = Discover.games(cache(), setOf(6)).single { it.id == 7L }
        assertEquals(listOf(6), card.platforms)
        assertEquals(listOf(6, 41), card.releases)
        val original = PlayedChoice(7, "Adventure", true, "co7")
        val old = original.observation(now)
        old.payload.remove("platforms")
        assertEquals(original, PlayedChoice.entries(listOf(old))[7L])
        val ids = PlayedChoice.platforms(JSONObject("""{"platforms":[41,130,41]}"""))
        assertEquals(setOf(41, 130), ids)
        val edited = original.copy(platforms = ids)
        val save = edited.observation(now.plusSeconds(1))
        val rows = Observation.parseRestore(Observation.toJsonArray(listOf(save, old)).toString())
        assertEquals(edited, PlayedChoice.entries(rows)[7L])
        assertNull(save.platform)
        assertEquals(original, PlayedChoice.entries(rows + original.observation(now.plusSeconds(2)))[7L])
        for (bad in listOf("null", "true", "[999999]", "[-999]", "[6.5]", "[\"41\"]")) {
            assertThrows(InvalidObservation::class.java) { PlayedChoice.platforms(JSONObject("{\"platforms\":$bad}")) }
        }
    }

    @Test fun pickerGroupsEveryPlatformOnceInLaunchOrder() {
        val groups = PlayedPlatforms.dialog().split("<legend>").drop(1).associate { section ->
            section.substringBefore("</legend>") to Regex("""value="(-?\d+)"""").findAll(section).map { it.groupValues[1].toInt() }.toList()
        }
        assertEquals(PlayedPlatforms.ids.sorted(), groups.values.flatten().sorted())
        assertEquals(listOf("Nintendo", "PlayStation", "Sega", "Xbox", "Computers", "Mobile"), groups.keys.toList())
        assertEquals(listOf(18, 33, 19, 4, 22, 24, 21, 20, 5, 37, 41, 137, 130, 508), groups["Nintendo"])
        assertEquals(listOf(7, 8, 38, 9, 46, 48, 167), groups["PlayStation"])
        assertEquals(listOf(29, 35, 23), groups["Sega"])
        assertEquals(listOf(11, 12, 49, 169), groups["Xbox"])
    }

    @Test fun pickerUsesTheNintendoWordmarkAndAnAccessibleSeriesLabel() {
        val dialog = PlayedPlatforms.dialog()
        val n64 = dialog.substringAfter("""value="4" """).substringBefore("</button>")
        assertTrue(n64.contains("""aria-label="N64"""") && n64.contains("system-logo wordmark"))
        val ps = dialog.substringAfter("""value="7" """).substringBefore("</button>")
        assertTrue(ps.contains("""aria-label="PlayStation"""") && ps.contains("/platforms/7.png"))
        assertFalse(ps.contains("PS1"))
        val series = dialog.substringAfter("""value="169" """).substringBefore("</button>")
        assertTrue(series.contains("""aria-label="Xbox Series X|S""""))
        assertTrue(series.contains("/platforms/169.png") && series.contains("system-logo wordmark"))
    }

    @Test fun onlyLinuxAndXboxPcNeedSeparateTextLabels() {
        assertEquals(setOf(3, -3), PlayedPlatforms.ids.filterNot { "system-logo wordmark" in PlayedPlatforms.icon(it) }.toSet())
    }

    @Test fun genericXboxIsReadOnlyForExistingEntries() {
        val entry = PlayedChoice(7, "Adventure", true, platforms = setOf(-4))
        val row = entry.observation(now)
        assertEquals(entry, PlayedChoice.entries(listOf(row))[7L])
        assertEquals(setOf("xbox"), PlayedPlatforms.filters(entry.platforms))
        assertTrue(buildString { PlayedPlatforms.labels(this, entry.platforms) }.contains(">Xbox</span>"))
        assertThrows(InvalidObservation::class.java) { PlayedChoice.platforms(row.payload) }
    }

    @Test fun everyTrackedPlatformHasAPersistableChoice() {
        val local = PlayedPlatforms.ids - IgdbPlatforms.NAMES.keys
        val entry = PlayedChoice(7, "Adventure", true, platforms = local)
        val rows = Observation.parseRestore(Observation.toJsonArray(listOf(entry.observation(now))).toString())
        assertEquals(entry, PlayedChoice.entries(rows)[7L])
        assertEquals(setOf("steam", "deck", "pc", "ea"), PlayedPlatforms.filters(local))
        assertTrue(PlayedPlatforms.filters(PlayedPlatforms.ids).containsAll(io.github.robhannan.playtracker.core.report.PlatformIcons.IDS))
        assertEquals("6 -1 -3 -2", PlayedPlatforms.suggestions(listOf(6)))
        assertEquals("12", PlayedPlatforms.suggestions(listOf(12)))
        assertEquals("41", PlayedPlatforms.suggestions(listOf(41)))
    }

    @Test fun sharedPlatformsUseTheSameCardMarksAndDetailLogos() {
        for ((id, key) in mapOf(130 to "switch", 508 to "switch2", 167 to "ps5", 48 to "ps4", 34 to "android", 14 to "mac")) {
            val manual = buildString { PlayedPlatforms.cardMarks(this, setOf(id)) }
            val tracked = buildString { PlayedPlatforms.cardMark(this, key, IgdbPlatforms.NAMES.getValue(id)) }
            assertTrue(key, manual.contains(tracked))
            val labels = buildString { PlayedPlatforms.labels(this, setOf(id)) }
            val link = buildString { PlayedPlatforms.trackedLogos(this, listOf(key)) }
            assertEquals("""<a class="devices" href="#platforms">$labels</a>""", link)
            assertTrue(link.contains("/platforms/$id.svg"))
        }
        val handhelds = buildString { PlayedPlatforms.cardMarks(this, setOf(33, 37)) }
        assertTrue(handhelds.contains("""title="Game Boy"><svg""") && handhelds.contains("""title="3DS"><svg"""))
        val unknown = buildString { PlayedPlatforms.trackedLogos(this, listOf("<other>")) }
        assertTrue(unknown.contains("&lt;other&gt;") && !unknown.contains("<other>"))
    }

    @Test fun libraryIconsCoverEveryChoiceAndDistinguishXboxGenerations() {
        val ids = PlayedPlatforms.storedIds
        val sprite = PlatformIcons.sprite() + LibraryIcons.sprite(ids)
        val marks = ids.associateWith { id ->
            val card = buildString { PlayedPlatforms.cardMarks(this, setOf(id)) }
            assertTrue(card, card.contains("aria-label=") && card.contains("<svg"))
            val symbol = card.substringAfter("""<use href="#""").substringBefore('"')
            assertTrue(card, sprite.contains("""<symbol id="$symbol""""))
            symbol
        }
        assertEquals(4, listOf(11, 12, 49, 169).map { marks.getValue(it) }.distinct().size)
        assertNotEquals(marks.getValue(11), marks.getValue(-4))
        assertTrue(LibraryIcons.sprite(setOf(130, 508)).isEmpty())
    }

    @Test fun platformIconsAndFiltersUseExactConsolesWithoutAddingPlaytime() {
        val entry = PlayedChoice(7, "Adventure", true, platforms = setOf(41, 130, 4, 12))
        val report = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            playedGames = listOf(entry, PlayedChoice(8, "Other", true))), "test")
        val games = report.substringAfter("""<section id="games">""").substringBefore("</section>")
        assertTrue(games.contains("""data-u="1" data-p="igdb-41 switch igdb-4 igdb-12 xbox""""))
        assertTrue(games.contains("""<option value="igdb-41">Wii U</option>"""))
        assertTrue(games.contains("""<option value="igdb-12">Xbox 360</option>"""))
        assertTrue(games.contains("""href="#pi-switch""""))
        assertTrue(games.contains("""href="#lib-41""""))
        assertTrue(report.contains("""<symbol id="lib-41""""))
        assertFalse(games.contains("system-logo"))
        assertFalse(games.contains("data-t="))
        val detail = GamePage.render(entry.detail(now, null), "test")
        assertTrue(detail.contains("""data-selected="41 130 4 12""""))
        val header = detail.substringAfter("""id="edit-played"""").substringBefore("</button>")
        assertTrue(header.contains("/platforms/130.svg") && header.contains("/platforms/41.svg"))
        for (id in IgdbPlatforms.NAMES.keys) {
            assertTrue(detail.contains("""type="button" value="$id" aria-pressed="false""""))
            assertTrue(PlayedPlatforms.icon(id).isNotEmpty())
        }
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            val dir = java.io.File(path).parentFile
            dir.resolve("consoles.html").writeText(detail)
            dir.resolve("console-games.html").writeText(report)
        }
    }

    @Test fun historicalPlaySurvivesRestoreAndCanBeUndoneWithoutTrackedTime() {
        val mark = PlayedChoice(7, "Test <script>", true, "co7")
        val row = mark.observation(now)
        assertNull(row.platform)
        assertNull(row.sourceGameId)
        assertFalse(row.kind in io.github.robhannan.playtracker.core.derive.Derive.KINDS)
        assertThrows(InvalidObservation::class.java) { row.copy(source = "mac").validateForReceiver() }
        val restored = Observation.parseRestore(Observation.toJsonArray(listOf(row)).toString())
        val played = PlayedChoice.entries(restored)
        assertEquals(mapOf(7L to mark), played)
        val undo = mark.copy(played = false).observation(now.plusSeconds(1))
        assertTrue(PlayedChoice.entries(listOf(undo) + restored).isEmpty())
    }

    @Test fun historicalCompletionSurvivesRestoreWithOptionalDateAndCanBeUndone() {
        val entry = PlayedChoice(7, "A game", true)
        fun decision(id: Long, action: StoryAction, date: String? = null): StoredStoryOverride {
            val choice = StoryOverride(entry.pageKey, action, date = date)
            val row = StoryOverrides.toObservation(StoryOverrides.parseBody(choice.payload().toString()), now.plusSeconds(id))
            val restored = Observation.parseRestore(Observation.toJsonArray(listOf(row)).toString()).single()
            return StoredStoryOverride(id, restored.observedAt, requireNotNull(StoryOverrides.parse(restored.payload)))
        }
        val initial = GamePage.render(entry.detail(now, null), "test")
        assertTrue(initial.contains("""data-game="played|7""""))
        assertTrue(initial.contains("""id="finish-date" hidden"""))
        assertTrue(initial.contains("""class="finish-actions">"""))
        assertTrue(initial.contains("""data-act="storyfin">Mark as completed"""))
        assertFalse(initial.contains("""data-act="storyreset""""))
        val first = decision(1, StoryAction.FINISHED)
        val undated = PlayedChoice.completions(listOf(first)).getValue(entry.pageKey)
        assertEquals(StoryState.FINISHED, undated.state)
        assertNull(undated.finishedAt)
        val updated = decision(2, StoryAction.FINISHED, "2017-03-12")
        val result = PlayedChoice.completions(listOf(updated, first)).getValue(entry.pageKey)
        assertEquals("2017-03-12", result.finishedAt)
        val detail = GamePage.render(entry.detail(now, null, completion = result), "test")
        assertTrue(detail.contains("""class="seal" href="#story""""))
        assertTrue(detail.contains("""class="finish-actions" hidden"""))
        assertTrue(detail.contains("""<time datetime="2017-03-12">"""))
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            val dir = java.io.File(path).parentFile
            dir.resolve("played.html").writeText(initial)
            dir.resolve("completed.html").writeText(detail)
        }
        assertTrue(detail.contains("""id="stdate" value="2017-03-12""""))
        assertTrue(detail.contains("""data-act="storyreset">Undo completion"""))
        assertFalse(detail.contains("""data-act="perfect""""))
        assertTrue(PlayedChoice.completions(listOf(decision(3, StoryAction.RESET), first, updated)).isEmpty())
    }

    @Test fun historicalCompletionCountsOnceInHomeAndGamesWithoutAddingTimeOrTrophies() {
        val entry = PlayedChoice(7, "A game", true)
        val finished = StoryBrief(StoryState.FINISHED, "2017-03-12", manual = true)
        fun report(tracked: Boolean): String {
            val games = if (tracked) listOf(ReportGame(1, "New name", emptyList())) else emptyList()
            return Html.render(ReportData(now, games, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                art = if (tracked) mapOf(1 to GameArt(igdbId = 7)) else emptyMap(),
                story = if (tracked) mapOf(1 to finished) else emptyMap(),
                playedGames = listOf(entry), playedCompletions = mapOf(entry.pageKey to finished)), "test")
        }
        for (tracked in listOf(false, true)) {
            val html = report(tracked)
            assertTrue(html.substringAfter("""class="stat completed"""").substringBefore("</a>").contains("<strong>1</strong>"))
            assertTrue(html.contains("0 at 100%"))
            val list = html.substringAfter("""<section id="games">""").substringBefore("</section>")
            assertTrue(list.contains("""id="gw""""))
            assertTrue(list.contains("""data-w="f" data-e="2017-03-12""""))
            assertTrue(list.contains("Finished the story on"))
            assertEquals(!tracked, list.contains("""data-u="1""""))
            assertFalse(list.contains("data-perfect="))
        }
    }

    @Test fun historicalGamesAreSearchableWithUnknownTimeAndYieldToPlatformRecords() {
        val entry = PlayedChoice(7, "Past <Game>", true, "co7")
        fun render(games: List<ReportGame>, art: Map<Int, GameArt> = emptyMap()) = Html.render(
            ReportData(now, games, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
                art = art, playedGames = listOf(entry)), "test")
        val report = render(emptyList())
        val games = report.substringAfter("""<section id="games">""").substringBefore("</section>")
        assertTrue(games.contains("""<span>1 game</span>"""))
        assertTrue(games.contains("""data-n="past &lt;game&gt;" data-u="1""""))
        assertTrue(games.contains("co7.jpg"))
        val href = GameKey.href(entry.pageKey)
        assertEquals(entry.pageKey, GameKey.parsePath(href))
        assertTrue(games.contains("""<a class="gl" href="$href">Past &lt;Game&gt;</a>"""))
        val detail = GamePage.render(entry.detail(now, IgdbDetail(null, liked.info)), "test")
        assertTrue(detail.contains("Played · Time unknown"))
        assertTrue(detail.contains("co7.jpg"))
        assertTrue(detail.contains("""id="about""""))
        assertFalse(detail.contains("""data-act="want""""))
        assertFalse(detail.contains("""id="platforms""""))
        assertTrue(GamePage.render(entry.detail(now, null), "test").contains("Search IGDB"))
        assertTrue(games.contains("Time unknown"))
        assertTrue(report.contains("""aria-label="Search games""""))
        val platform = ReportGame(1, " Past  <Game> ", emptyList())
        assertFalse(render(listOf(platform)).contains("""href="$href""""))
        assertFalse(render(listOf(platform.copy(name = "Another title")), mapOf(1 to GameArt(igdbId = 7))).contains("""href="$href""""))
        assertTrue(render(listOf(platform), mapOf(1 to GameArt(igdbId = 8))).contains("""href="$href""""))
    }

    @Test fun playedPicksLeaveEveryShelfAndRemainSeparateFromDismissalsAfterRefresh() {
        val cache = cache()
        val cards = Discover.games(cache, setOf(6))
        val played = mapOf(7L to "Test <script>")
        val hidden = JSONObject().put("8", "Next")
        for (games in listOf(cards.filterNot { it.id == 8L }, emptyList())) {
            val html = DiscoverView.render(cache, games, listOf(liked), hidden, day, true, played)
            assertTrue(html.contains("Played <span>1</span>"))
            assertTrue(html.contains("""data-unplay="7" aria-label="Unmark Test &lt;script&gt;""""))
            assertTrue(html.contains("""data-restore="8""""))
            assertFalse(html.contains("""data-open="7""""))
            assertFalse(html.contains("""id="pick-7""""))
            assertFalse(html.contains("<script>"))
        }
        val restored = DiscoverView.render(cache, cards, listOf(liked), JSONObject(), day, true)
        assertTrue(restored.contains("""data-page="/game/played%7C7" data-played="7">Played</button>"""))
        assertTrue(restored.contains("""data-played="9">Played</button>"""))
    }

    @Test fun dismissedTitlesHaveAccessibleRestoreActionsAndAnAccurateCount() {
        val hidden = JSONObject().put("7", "Test <script>").put("8", "Next")
        val html = DiscoverView.render(JSONObject(), emptyList(), emptyList(), hidden, day, true)
        assertTrue(html.contains("Not interested <span>2</span>"))
        assertTrue(html.contains("""data-restore="7" aria-label="Restore Test &lt;script&gt;""""))
        assertTrue(html.contains("""data-restore="8" aria-label="Restore Next""""))
        assertFalse(html.contains("<script>"))
    }

    @Test fun viewEscapesMetadataShowsRealRankChangesAndUsesTheExistingSaveAction() {
        val cache = cache()
        val cards = Discover.games(cache, setOf(6))
        fun render() = DiscoverView.render(cache, cards, listOf(liked), JSONObject(), day, true)
        val firstDay = render()
        assertTrue(firstDay.contains("Popular now"))
        assertTrue(firstDay.contains("""data-period="0""""))
        assertFalse(firstDay.contains("chart-period"))
        assertFalse(firstDay.contains("Rising ·"))
        cache.getJSONObject("history").put(day.minusDays(7).toString(), org.json.JSONArray("[7,8,9]"))
        val html = render()
        assertTrue(html.contains("""id="chart-period""""))
        assertTrue(html.contains("Popular now</option>"))
        for (page in listOf(firstDay, html)) {
            val heading = page.substringAfter("<h3>Trending games").substringBefore("""<div class="discover-chart"""")
            assertTrue(heading.contains("""<small class="muted">Excludes games you’ve played or marked “Not interested”."""))
        }
        for (part in listOf("↑ 2", "Rising · 7 days", "Test &lt;script&gt;", "Portal &lt;2&gt;", "New releases", "Coming soon",
            "Hidden gems", "From developers you love", "sc7.jpg", "data-act=\"want\"", "data-dismiss=\"7\"")) assertTrue(part, html.contains(part))
        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("../bad"))
        val report = Html.render(ReportData(now, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), "test")
        val dock = report.substringAfter("""<nav class="dock" """).substringBefore("</nav>")
        assertTrue(dock.indexOf("#overview") < dock.indexOf("#discover") && dock.indexOf("#discover") < dock.indexOf("#games"))
        assertTrue(report.contains("/v1/discover"))
        assertFalse(report.contains("""id="played-picker""""))
        System.getenv("REPORT_SAMPLE_OUT")?.let { path ->
            val dir = java.io.File(path).parentFile
            dir.resolve("discover-report.html").writeText(report)
            dir.resolve("discover-response.json").writeText(JSONObject().put("html", html).toString())
        }
    }

    @Test fun heroCarouselShowsOneDistinctGamePerCategoryWithTheTopPickFirst() {
        val cache = cache()
        val cards = Discover.games(cache, setOf(6))
        val html = DiscoverView.render(cache, cards, listOf(liked), JSONObject(), day, true)
        val hero = html.substringAfter("""<div class="spotlights"""").substringBefore("<h3>New releases")
        val slides = hero.split("""<article class="spotlight"""").drop(1)
        assertEquals(listOf("Top pick for you", "Trending now", "Coming soon"), slides.map { it.substringAfter("✦ ").substringBefore("</strong>") })
        assertEquals(listOf("7", "9", "8"), slides.map { it.substringAfter("data-open=\"").substringBefore("\"") })
        assertTrue(slides[0].startsWith(">"))
        assertTrue(slides.drop(1).all { it.startsWith(" hidden>") })
        assertTrue(slides[1].contains("#1 on IGDB right now"))
        assertTrue(hero.contains("""aria-label="3 of 3 · Coming soon""""))
        assertTrue(hero.contains("""<div class="spotlight-dots" hidden>"""))
        // The opening slide stays off the shelves; the others keep their shelf spots.
        assertTrue(html.contains("""class="pick-cover" aria-hidden="true">"""))
        assertTrue(html.contains("""onerror="this.remove()""""))
        val shelves = html.split("""<div class="discover-strip">""").drop(1).map { it.substringBefore("</div>") }
        assertFalse(shelves.any { it.contains("""data-open="7"""") })
        assertTrue(shelves.any { it.contains("""data-open="8"""") })
        val single = DiscoverView.render(JSONObject(), cards.filter { it.id == 7L }, listOf(liked), JSONObject(), day, true)
        assertFalse(single.contains("spotlights"))
        assertTrue(single.contains("Top pick for you"))
    }
}
