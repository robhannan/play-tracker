package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.goals.GoalDecision
import io.github.robhannan.playtracker.core.goals.GoalGroup
import io.github.robhannan.playtracker.core.goals.GoalIcons
import io.github.robhannan.playtracker.core.goals.GoalTemplates
import io.github.robhannan.playtracker.core.goals.GoalText
import io.github.robhannan.playtracker.core.goals.Goals
import io.github.robhannan.playtracker.core.goals.StoredGoal
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant

/** Custom goals (core/goals): the text format, templates, icons, replaying decisions, the story link, `POST /v1/goals` and the game page. Ids are made up. */
class GoalsTest {
    private val key = KeyRef("nintendo", "0100000000000001")
    private val oot = GoalTemplates.suggest("The Legend of Zelda: Ocarina of Time")!!

    private fun stored(vararg ds: Pair<String, GoalDecision>) = ds.mapIndexed { i, (at, d) -> StoredGoal(i + 1L, at, d) }

    @Test fun theOcarinaTemplateAssignsIconsToStoryAndCompletionGoals() {
        val goals = GoalText.parse(oot.text)
        assertEquals(12, goals.size)
        assertEquals(GoalGroup.STORY, goals[0].group); assertEquals("Defeat Ganon and save Hyrule", goals[0].name); assertEquals("story", goals[0].icon)
        assertEquals(11, goals.count { it.group == GoalGroup.FULL })
        assertEquals(
            listOf("heart", "skull", "bean", "upgrade", "fairy", "hole", "scarecrow", "scrub", "chest", "poe", "fishing"),
            goals.drop(1).map { it.icon },
        )
        assertEquals("sell-every-big-poe-soul", goals[10].id)
        assertEquals("Catch the Hylian Loach", goals.last().name)
        assertEquals("fishing", GoalIcons.guess("Fishing Hole", GoalGroup.FULL))
        assertEquals("fishing", GoalIcons.guess("Fishing Pond", GoalGroup.FULL))
        assertEquals("poe", GoalIcons.guess("Ghost Shop", GoalGroup.FULL))
        assertEquals("find-all-pieces-of-heart", goals[1].id)
        assertTrue(goals.all { it.total == null })   // totals are the person's to fill in
        assertEquals(oot.text, GoalText.format(goals))
    }

    @Test fun theTextFormatTakesTotalsIconsCommentsAndRepeatedNames() {
        val g = GoalText.parse("# comment\n\nstory : Beat the last boss\n[chest] Find all Korok seeds / 900\nFind it\nFind it\n")
        assertEquals(listOf("beat-the-last-boss", "find-all-korok-seeds", "find-it", "find-it-2"), g.map { it.id })
        assertEquals(GoalGroup.STORY, g[0].group); assertEquals(900, g[1].total); assertEquals("chest", g[1].icon); assertEquals("star", g[2].icon)
        assertEquals("Story: Beat the last boss\n[chest] Find all Korok seeds / 900\nFind it\nFind it", GoalText.format(g))
        for (bad in listOf("[nope] A", "A / 0", "/ 5", "x".repeat(81))) {
            assertTrue(bad, runCatching { GoalText.parse(bad) }.exceptionOrNull() is InvalidObservation)
        }
        assertTrue(runCatching { GoalText.parse((1..41).joinToString("\n") { "Goal $it" }) }.isFailure)
        assertTrue(GoalTemplates.suggest("Some Other Game") == null)
        assertTrue(GoalIcons.svg("fairy").startsWith("<svg class=\"gi\""))
    }

    @Test fun progressReplaysByTimeKeepsProgressAcrossListEditsAndAClearStartsOver() {
        val list = GoalDecision.SetList(key, GoalText.parse(oot.text))
        val hearts = "find-all-pieces-of-heart"
        val s = Goals.sheet(stored(
            "2026-12-17T10:00:00Z" to list,
            "2026-12-17T15:56:00Z" to GoalDecision.Progress(key, hearts, true, at = "2026-12-17T15:55:00Z"),
            "2026-12-17T15:57:00Z" to GoalDecision.Progress(key, "lift-the-curse-of-the-gold-skulltula", false, count = 57, total = 100),
            "2026-12-17T15:58:00Z" to GoalDecision.Progress(key, "plant-every-magic-bean", false, count = 10, total = 10),
        ))!!
        assertEquals(2, s.done); assertFalse(s.complete)
        val h = s.goals.first { it.def.id == hearts }
        assertTrue(h.done); assertEquals("2026-12-17T15:55:00Z", h.at)
        val sk = s.goals.first { it.def.id == "lift-the-curse-of-the-gold-skulltula" }
        assertEquals(57, sk.count); assertEquals(100, sk.total); assertFalse(sk.done)
        assertEquals("2026-12-17T15:58:00Z", s.goals.first { it.def.id == "plant-every-magic-bean" }.at)   // reached its total: done at the decision's time

        // an edited list keeps the progress of goals whose names stay
        val edited = GoalDecision.SetList(key, GoalText.parse("Story: Defeat Ganon and save Hyrule\nFind all Pieces of Heart / 36"))
        val s2 = Goals.sheet(stored("2026-12-17T10:00:00Z" to list, "2026-12-17T11:00:00Z" to GoalDecision.Progress(key, hearts, true), "2026-12-17T12:00:00Z" to edited))!!
        assertEquals(2, s2.goals.size); assertTrue(s2.goals[1].done); assertEquals(36, s2.goals[1].total)

        assertNull(Goals.sheet(stored("2026-12-17T10:00:00Z" to list, "2026-12-17T11:00:00Z" to GoalDecision.Clear(key))))
        val again = Goals.sheet(stored("2026-12-17T10:00:00Z" to list, "2026-12-17T11:00:00Z" to GoalDecision.Progress(key, hearts, true),
            "2026-12-17T12:00:00Z" to GoalDecision.Clear(key), "2026-12-17T13:00:00Z" to list))!!
        assertEquals(0, again.done)
        // undone
        val un = Goals.sheet(stored("2026-12-17T10:00:00Z" to list, "2026-12-17T11:00:00Z" to GoalDecision.Progress(key, hearts, true), "2026-12-17T12:00:00Z" to GoalDecision.Progress(key, hearts, false)))!!
        assertEquals(0, un.done)
    }

    @Test fun theStoryGoalDrivesTheStoryDecisionAndAFinishedListIsA100PercentList() {
        val list = GoalDecision.SetList(key, GoalText.parse("Story: Defeat Ganon\nFind all Pieces of Heart"))
        val open = Goals.sheet(stored("2026-12-17T10:00:00Z" to list))!!
        assertEquals(StoryOverride(key, StoryAction.NOT_FINISHED), Goals.storyDecision(open, key))
        // 23:30 UTC on 17 June is 18 June in London (summer time)
        val done = Goals.sheet(stored("2026-06-17T10:00:00Z" to list, "2026-06-17T23:40:00Z" to GoalDecision.Progress(key, "defeat-ganon", true, at = "2026-06-17T23:30:00Z")))!!
        val want = Goals.storyDecision(done, key)!!
        assertEquals(StoryAction.FINISHED, want.action); assertEquals("2026-06-18", want.date)
        assertFalse(Goals.storyDiffers(want, StoryOverride(key, StoryAction.FINISHED, date = "2026-06-18")))
        assertTrue(Goals.storyDiffers(want, StoryOverride(key, StoryAction.NOT_FINISHED)))
        assertTrue(Goals.storyDiffers(want, null))
        assertNull(Goals.storyDecision(Goals.sheet(stored("2026-12-17T10:00:00Z" to GoalDecision.SetList(key, GoalText.parse("Find things"))))!!, key))
        assertTrue(Goals.touchesStory(GoalDecision.Progress(key, "defeat-ganon", true), open))
        assertFalse(Goals.touchesStory(GoalDecision.Progress(key, "find-all-pieces-of-heart", true), open))

        val row = Goals.achRow(open, KeyRef("game", "1"))
        assertEquals(Goals.SOURCE, row.source); assertEquals(0, row.earned); assertEquals(2, row.total); assertFalse(row.completed)
        val all = Goals.sheet(stored("2026-06-17T10:00:00Z" to list, "2026-06-17T11:00:00Z" to GoalDecision.Progress(key, "defeat-ganon", true),
            "2026-06-17T12:00:00Z" to GoalDecision.Progress(key, "find-all-pieces-of-heart", true)))!!
        assertTrue(all.complete); assertTrue(AchView.perfect(listOf(Goals.achRow(all, KeyRef("game", "1")))))
    }

    @Test fun bodiesAreValidatedAndStoredAsManualGoalObservations() {
        val g = """"game":{"source":"nintendo","source_game_id":"0100000000000001"}"""
        val l = Goals.parseBody("""{$g,"action":"list","text":"Story: Beat it\nFind all / 10"}""") as GoalDecision.SetList
        assertEquals(2, l.goals.size)
        val p = Goals.parseBody("""{$g,"action":"progress","goal":"find-all","done":true,"count":10,"at":"2026-12-17T15:55:30.123Z"}""") as GoalDecision.Progress
        assertEquals("2026-12-17T15:55:30Z", p.at); assertEquals(10, p.count)
        assertNull((Goals.parseBody("""{$g,"action":"progress","goal":"find-all","done":false,"at":"2026-12-17T15:55:00Z"}""") as GoalDecision.Progress).at)
        for (bad in listOf("nope", "{}", """{$g,"action":"burn"}""", """{$g,"action":"list","goals":[]}""", """{$g,"action":"progress","goal":"Bad Id"}""",
            """{$g,"action":"progress","goal":"a","count":-1}""", """{$g,"action":"progress","goal":"a","count":1.5}""", """{$g,"action":"progress","goal":"a","at":"yesterday","done":true}""",
            """{"action":"clear"}""")) {
            assertTrue(bad, runCatching { Goals.parseBody(bad) }.exceptionOrNull() is InvalidObservation)
        }
        val o = Goals.toObservation(l, Instant.parse("2026-12-17T16:00:00Z")) { "u1" }
        assertEquals("manual", o.source); assertEquals(Kind.GOAL, o.kind); assertEquals("goal:u1", o.dedupeKey)
        assertEquals(l, Goals.parse(o.payload))   // round trip through the stored payload
        assertEquals(p, Goals.parse(p.payload()))
        assertEquals(Kind.GOAL, Kind.parse("goal"))
    }

    @Test fun aGoalCanBeDoneAtAnUnknownTime() {
        val g = """"game":{"source":"nintendo","source_game_id":"1"}"""
        val p = Goals.parseBody("""{$g,"action":"progress","goal":"plant-every-magic-bean","done":true,"time_unknown":true,"at":"2026-12-17T11:00:00Z"}""") as GoalDecision.Progress
        assertTrue(p.timeUnknown); assertNull(p.at)
        assertEquals(p, Goals.parse(p.payload()))
        assertFalse((Goals.parseBody("""{$g,"action":"progress","goal":"a","done":false,"time_unknown":true}""") as GoalDecision.Progress).timeUnknown)
        val list = GoalDecision.SetList(key, GoalText.parse("Story: Defeat Ganon\nPlant every Magic Bean"))
        val s = Goals.sheet(stored("2026-12-17T10:00:00Z" to list,
            "2026-12-17T16:00:00Z" to GoalDecision.Progress(key, "plant-every-magic-bean", true, timeUnknown = true),
            "2026-12-17T16:01:00Z" to GoalDecision.Progress(key, "defeat-ganon", true, timeUnknown = true)))!!
        assertTrue(s.complete); assertTrue(s.goals.all { it.at == null })
        assertEquals(StoryOverride(key, StoryAction.FINISHED, date = null), Goals.storyDecision(s, key))
        val html = GamePage.render(detail(listOf("2026-12-17T10:00:00Z" to ootList,
            "2026-12-17T16:00:00Z" to GoalDecision.Progress(key, "plant-every-magic-bean", true, timeUnknown = true))), "c")
        assertTrue(html.contains("Plant every Magic Bean</span><b class=\"gv\"><span class=\"ok\">&#10003;</span> <span class=\"gt\">done, date not known</span>"))
        assertTrue(html.contains("<input type=\"checkbox\" name=\"unk\" checked> Time not known"))
    }

    // ---- POST /v1/goals ----

    private val token = "cd".repeat(32)
    private val got = ArrayList<GoalDecision>()
    private val web = WebHooks({ "" }, { 0 }, goalChoice = { if (it is GoalDecision.Progress && it.goal == "unknown") throw InvalidObservation("unknown goal"); got.add(it) })

    private fun post(headers: Map<String, String>, text: String, w: WebHooks? = web): Response {
        val b = text.toByteArray()
        val raw = ("POST /v1/goals HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "Content-Length: ${b.size}\r\n\r\n").toByteArray() + b
        return ReceiverLogic.handle(ByteArrayInputStream(raw), { token }, { IngestResult(0, 0) }, w)
    }

    @Test fun theGoalsRouteHasTheStoryRoutesAuthAndPassesErrorsOn() {
        val body = """{"game":{"source":"nintendo","source_game_id":"1"},"action":"progress","goal":"find-all","done":true}"""
        val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}", "Origin" to "http://192.168.1.40:8473", "X-CSRF" to ReceiverLogic.csrfValue(token))
        assertEquals(200, post(cookie, body).status)
        assertEquals(200, post(mapOf("Authorization" to "Bearer $token"), body).status)
        assertEquals(2, got.size)
        assertEquals(401, post(emptyMap(), body).status)
        assertEquals(403, post(cookie + mapOf("X-CSRF" to "wrong"), body).status)
        assertEquals(400, post(cookie, "{}").status)
        val r = post(cookie, body.replace("find-all", "unknown"))
        assertEquals(400, r.status); assertTrue(r.body.contains("unknown goal"))
        assertEquals(404, post(cookie, body, WebHooks({ "" }, { 0 })).status)
        assertEquals(2, got.size)
    }

    // ---- the game page ----

    private fun detail(sheetAt: List<Pair<String, GoalDecision>>, ach: List<AchRow> = emptyList()): GameDetail {
        val s = Goals.sheet(stored(*sheetAt.toTypedArray()))
        val rows = ach + listOfNotNull(s?.let { Goals.achRow(it, KeyRef("game", "1")) })
        return GameDetail(Instant.parse("2026-12-17T16:10:00Z"), ReportGame(1, "The Legend of Zelda: Ocarina of Time", listOf(ReportKey(key.source, key.sourceGameId, "exact"))),
            emptyList(), emptyList(), emptyList(), 0, emptyList(), ach = rows, goals = s)
    }

    private val ootList = GoalDecision.SetList(key, GoalText.parse(oot.text))
    private val ootProgress = listOf(
        "2026-12-17T10:00:00Z" to ootList,
        "2026-12-17T15:56:00Z" to GoalDecision.Progress(key, "find-all-pieces-of-heart", true, at = "2026-12-17T15:55:00Z"),
        "2026-12-17T15:57:00Z" to GoalDecision.Progress(key, "lift-the-curse-of-the-gold-skulltula", false, count = 57, total = 100),
    )

    @Test fun theGamePageShowsTheGoalsWithIconsTimesAndEditorsAndHidesTheRepeatedStorySection() {
        val html = GamePage.render(detail(ootProgress), "c")
        assertTrue(html.contains("<section id=\"goals\"><h2>Goals <span class=\"sub\">1 of 12 done</span>"))
        assertTrue(html.contains("<p class=\"gsh\">Story</p>")); assertTrue(html.contains("<p class=\"gsh\">100%</p>"))
        assertTrue(html.contains("Find all Pieces of Heart</span><b class=\"gv\"><span class=\"ok\">&#10003;</span> <span class=\"gt\">17 Dec 2026, 15:55</span>"))
        assertTrue(html.contains("Lift the Curse of the Gold Skulltula</span><b class=\"gv\">57/100</b>"))
        assertTrue(html.contains("name=\"at\" value=\"2026-12-17T15:55\""))
        assertTrue(html.contains("data-act=\"goalsave\"")); assertTrue(html.contains("data-goal=\"find-all-pieces-of-heart\""))
        assertFalse(html.contains("<section id=\"story\""))
        assertFalse("goals are not an achievement card", html.contains("<section id=\"achievements\""))
        assertTrue(html.contains("<small>Goals</small>"))
        assertTrue(html.contains("<textarea id=\"gltext\"")); assertTrue(html.contains("Save goals")); assertTrue(html.contains("data-act=\"goalclear\""))
        assertTrue(html.contains("Edit goals</a>"))
    }

    @Test fun aGameWithoutGoalsOffersTheMatchingTemplate() {
        val html = GamePage.render(detail(emptyList()), "c")
        assertFalse(html.contains("<section id=\"goals\""))
        assertTrue(html.contains(">Story: Defeat Ganon and save Hyrule\nFind all Pieces of Heart"))
        assertTrue(html.contains("Track these goals")); assertFalse(html.contains("data-act=\"goalclear\""))
        assertTrue(html.contains("Track goals</a>"))
    }

    /** With REPORT_GOALS_SAMPLE_DIR set, writes a sample game page with goals. */
    @Test fun writeGoalsSample() {
        val out = System.getenv("REPORT_GOALS_SAMPLE_DIR")
        assumeTrue(out != null)
        File(out!!).apply { mkdirs() }.resolve("game-goals.html").writeText(GamePage.render(detail(ootProgress), "c"))
    }
}
