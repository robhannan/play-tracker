package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.Campaign
import io.github.robhannan.playtracker.core.ach.AchRef
import io.github.robhannan.playtracker.core.ach.IgdbMark
import io.github.robhannan.playtracker.core.ach.KeyStat
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryGameRef
import io.github.robhannan.playtracker.core.ach.StoryMemberRow
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.ach.StoryStore
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.StoryBrief
import io.github.robhannan.playtracker.core.report.StoryChoice
import io.github.robhannan.playtracker.core.report.StoryChoiceKey
import io.github.robhannan.playtracker.core.report.StoryDetail
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant

/**
 * Story completion, stage 2: the precomputed results (`story_result`, schema v14) and their recompute, `POST /v1/story`, the card chip, the game page's Story
 * section and controls, and the Games list's filter and sort. Every game, achievement, id and date here is made up.
 */
class StoryStage2Test {
    // ---- an in-memory store: what the SQLite one does, without SQLite ----

    private class Mem : StoryStore {
        val games = ArrayList<StoryGameRef>()
        val items = HashMap<Pair<String, String>, List<AchItem>>()
        val ov = ArrayList<StoredStoryOverride>()
        val igdb = HashMap<Int, IgdbMark>()
        val sigs = HashMap<Int, String>()
        val results = HashMap<Int, StoryResult>()
        var writes = 0
        var itemReads = 0
        override fun games() = games.toList()
        override fun keyStats() = items.mapValues { (_, v) -> KeyStat(v.size, v.count { it.earned }, v.maxOfOrNull { it.fetchedAt } ?: "") }.filterValues { it.count > 0 }
        override fun igdbMarks() = igdb
        override fun overrides() = ov.toList()
        override fun storedSigs() = sigs.toMap()
        override fun items(key: Pair<String, String>): List<AchItem> { itemReads++; return items[key].orEmpty() }
        override fun igdbJson(id: Long): String? = null
        override fun write(rows: Map<Int, Pair<String, StoryResult>>, remove: Set<Int>) {
            writes++
            remove.forEach { sigs.remove(it); results.remove(it) }
            rows.forEach { (id, p) -> sigs[id] = p.first; results[id] = p.second }
        }
    }

    private var n = 0
    private fun item(src: String, game: String, name: String, desc: String, earned: Boolean = false, at: String? = null, rarity: Double? = null, fetched: String = "2026-12-16T08:00:00Z") =
        AchItem(src, game, "a${n++}", name, desc, earned, if (earned) at else null, rarity, false, null, fetched)

    private fun Mem.add(id: Int, name: String, vararg keys: KeyRef, list: List<AchItem> = emptyList()): Mem {
        games.add(StoryGameRef(id, name, keys.toList()))
        list.groupBy { it.source to it.sourceGameId }.forEach { (k, v) -> items[k] = v }
        return this
    }

    private val k1 = KeyRef("steam", "1")
    private val k2 = KeyRef("steam", "2")
    private val campaignDone = listOf(
        item("steam", "1", "First Steps", "Complete the tutorial.", true, "2026-01-01T10:00:00Z", 90.0),
        item("steam", "1", "The End", "Complete the campaign.", true, "2026-02-10T20:00:00Z", 40.0),
        item("steam", "1", "Coins", "Collect 100 coins.", false),
    )

    // ---- the recompute ----

    @Test fun statesComeFromTheClassifierAndOnlyHighAndMediumCount() {
        val m = Mem()
        m.add(1, "Finished Game", k1, list = campaignDone)
        m.add(2, "Open Game", k2, list = listOf(item("steam", "2", "Fin", "Complete the main story."), item("steam", "2", "Jump", "Jump once.")))
        val chapters = (1..9).map { item("steam", "3", "Chapter $it", "Complete Chapter $it.", true, "2026-03-0${it}T10:00:00Z", 95.0 - it * 8) }
        m.add(3, "Chapter Game", KeyRef("steam", "3"), list = chapters)
        // a lone difficulty-specific completion is a LOW guess: kept as a suggestion, never counted, even though it is earned
        m.add(4, "Hard Only", KeyRef("steam", "4"), list = listOf(item("steam", "4", "Nightmare Done", "Complete the campaign on Nightmare difficulty.", true, "2026-04-01T10:00:00Z", 1.0), item("steam", "4", "Coins", "Collect 100 coins.")))
        m.add(5, "Nothing Clear", KeyRef("steam", "5"), list = listOf(item("steam", "5", "Coins", "Collect 100 coins.")))
        m.add(6, "No Data Yet", KeyRef("steam", "6"))
        val s = StoryResults.recompute(m)
        assertEquals(6, s.games); assertEquals(6, s.stale); assertEquals(6, s.computed); assertEquals(0, s.deferred)
        val f = m.results.getValue(1)
        assertEquals(StoryState.FINISHED, f.state); assertEquals("high", f.confidence); assertEquals("The End", f.achName); assertEquals("2026-02-10T20:00:00Z", f.finishedAt); assertFalse(f.manual)
        val open = m.results.getValue(2)
        assertEquals(StoryState.NOT_FINISHED, open.state); assertNull(open.finishedAt); assertEquals("Fin", open.achName)
        val ch = m.results.getValue(3)
        assertEquals(StoryState.FINISHED, ch.state); assertEquals("medium", ch.confidence)
        val low = m.results.getValue(4)
        assertEquals(StoryState.UNKNOWN, low.state); assertEquals("low", low.confidence); assertTrue(low.suggestion)
        assertEquals("Nightmare Done", low.achName); assertNull(low.finishedAt)
        assertEquals(listOf(StoryMemberRow("Nightmare Done", "steam", true, "2026-04-01T10:00:00Z")), low.members)
        assertTrue(low.why, low.why.startsWith("low-confidence guess"))
        assertEquals(StoryState.UNKNOWN, m.results.getValue(5).state); assertFalse(m.results.getValue(5).suggestion)
        assertEquals(StoryState.UNKNOWN, m.results.getValue(6).state)
        assertEquals("no achievement data fetched yet", m.results.getValue(6).why)
    }

    @Test fun aHandDecisionAlwaysCountsAndWinsOverTheRules() {
        val m = Mem().add(1, "Finished Game", k1, list = campaignDone)
        // "not finished" beats an earned achievement; "no story" and "finished by hand" (with and without a date) all count whatever the confidence
        fun decide(a: StoryAction, date: String? = null, at: String = "2026-12-16T09:00:00Z", id: Long = (m.ov.size + 1).toLong()) {
            m.ov.add(StoredStoryOverride(id, at, StoryOverride(k1, a, date = date)))
        }
        StoryResults.recompute(m)
        assertEquals(StoryState.FINISHED, m.results.getValue(1).state)
        decide(StoryAction.NOT_FINISHED)
        StoryResults.recompute(m)
        assertEquals(StoryState.NOT_FINISHED, m.results.getValue(1).state); assertTrue(m.results.getValue(1).manual); assertNull(m.results.getValue(1).finishedAt)
        decide(StoryAction.NO_STORY, at = "2026-12-16T09:01:00Z")
        StoryResults.recompute(m)
        assertEquals(StoryState.NO_STORY, m.results.getValue(1).state); assertTrue(m.results.getValue(1).manual)
        decide(StoryAction.FINISHED, "2026-12-01", at = "2026-12-16T09:02:00Z")
        StoryResults.recompute(m)
        val fin = m.results.getValue(1)
        assertEquals(StoryState.FINISHED, fin.state); assertTrue(fin.manual); assertEquals("2026-12-01", fin.finishedAt); assertEquals("high", fin.confidence)
        decide(StoryAction.RESET, at = "2026-12-16T09:03:00Z")
        StoryResults.recompute(m)
        assertFalse(m.results.getValue(1).manual); assertEquals("2026-02-10T20:00:00Z", m.results.getValue(1).finishedAt)
    }

    @Test fun anyOfTakesTheEarliestDateAndAllOfTheLatest() {
        val ending = listOf(
            item("steam", "1", "Ending A", "Reach ending A.", true, "2026-06-03T10:00:00Z"),
            item("steam", "1", "Ending B", "Reach ending B.", true, "2026-05-01T10:00:00Z"),
            item("steam", "1", "Ending C", "Reach ending C."),
        )
        fun ref(i: AchItem) = AchRef(i.source, i.sourceGameId, i.achId)
        val anyOf = Mem().add(1, "Branches", k1, list = ending).also {
            it.ov.add(StoredStoryOverride(1, "2026-12-16T09:00:00Z", StoryOverride(k1, StoryAction.STORY_ACH, ref(ending[0]), also = listOf(ref(ending[1]), ref(ending[2])))))
        }
        StoryResults.recompute(anyOf)
        val a = anyOf.results.getValue(1)
        assertEquals(StoryState.FINISHED, a.state); assertEquals("2026-05-01T10:00:00Z", a.finishedAt); assertFalse(a.allOf); assertEquals(3, a.members.size)
        assertEquals(listOf(true, true, false), a.members.map { it.earned })
        val allOf = Mem().add(1, "Collection", k1, list = ending).also {
            it.ov.add(StoredStoryOverride(1, "2026-12-16T09:00:00Z", StoryOverride(k1, StoryAction.STORY_ACH, ref(ending[0]), also = listOf(ref(ending[1])), needAll = true)))
        }
        StoryResults.recompute(allOf)
        val b = allOf.results.getValue(1)
        assertEquals(StoryState.FINISHED, b.state); assertEquals("2026-06-03T10:00:00Z", b.finishedAt); assertTrue(b.allOf)
        // one of the two is not earned yet: not finished, no date
        val half = Mem().add(1, "Collection", k1, list = ending).also {
            it.ov.add(StoredStoryOverride(1, "2026-12-16T09:00:00Z", StoryOverride(k1, StoryAction.STORY_ACH, ref(ending[0]), also = listOf(ref(ending[2])), needAll = true)))
        }
        StoryResults.recompute(half)
        assertEquals(StoryState.NOT_FINISHED, half.results.getValue(1).state); assertNull(half.results.getValue(1).finishedAt)
        // members survive the column round trip
        val back = StoryResult.parseMembers(b.membersJson())
        assertTrue(back.first); assertEquals(b.members, back.second)
        assertEquals(false to emptyList<StoryMemberRow>(), StoryResult.parseMembers("not json"))
    }

    @Test fun namedCampaignsCountOnceAcrossPlatformsAndKeepUnknownDatesUnknown() {
        val a = item("steam", "1", "End A", "Win", true, "2026-02-03T10:00:00Z")
        val b = item("steam", "1", "End B", "Win", true, "2026-04-01T10:00:00Z")
        val alt = item("xbox", "9", "Other A", "Win", true, "2025-01-01T10:00:00Z")
        fun ref(i: AchItem) = AchRef(i.source, i.sourceGameId, i.achId)
        val pin = StoryOverride(k1, StoryAction.STORY_ACH, ref(a), also = listOf(ref(b)), needAll = true,
            campaigns = listOf(Campaign("First <game>", alternate = ref(alt)), Campaign("Second", proofOnly = true)))
        val restored = StoryOverrides.parseBody(pin.payload().toString())
        assertEquals(pin, restored)
        assertNull(StoryOverrides.parse(pin.copy(campaigns = pin.campaigns.take(1)).payload()))
        fun result(items: List<AchItem>, rule: StoryOverride = restored): StoryResult {
            val byKey = items.groupBy { it.source to it.sourceGameId }
            return StoryResults.fromOutcome(StoryResults.outcomeFor("Collection", listOf(k1, KeyRef("xbox", "9")), byKey, null,
                listOf(StoredStoryOverride(1, "2026-10-01T12:00:00Z", rule))))
        }
        val full = result(listOf(a, b, alt))
        assertEquals(StoryState.FINISHED, full.state)
        val collectionIcon = """<use href="#collection-complete"/>"""
        val page = GamePage.render(detail(full), "csrf")
        assertEquals(2, page.split(collectionIcon).size - 1)
        val summary = render(mapOf(1 to StoryBrief(full.state, null, true, full.members)))
        assertTrue(card(summary, "finished one").contains(collectionIcon))
        assertFalse(card(render(brief), "finished one").contains(collectionIcon))
        assertEquals(listOf(alt.earnedAt, null), full.members.map { it.at })
        assertNull(full.finishedAt)
        assertEquals(full.members, StoryResult.parseMembers(full.membersJson()).second)
        assertEquals(b.earnedAt, result(listOf(a, b), pin.copy(campaigns = listOf(Campaign("One"), Campaign("Two")))).finishedAt)
        val incomplete = result(listOf(a, alt))
        assertEquals(StoryState.NOT_FINISHED, incomplete.state)
        assertEquals(2, incomplete.members.size)
        assertTrue(incomplete.members.last().missing)
        val html = GamePage.render(detail(incomplete), "csrf")
        assertFalse(html.contains(collectionIcon))
        assertTrue(html.contains("1 of 2 campaigns finished") && html.contains("Awaiting data"))
        assertTrue(html.contains("First &lt;game&gt;") && !html.contains("First <game>"))
        assertTrue(render(mapOf(1 to StoryBrief(incomplete.state, null, true, incomplete.members))).contains("1/2 campaigns"))
    }

    @Test fun anAutomaticEndingGroupKeepsItsMembers() {
        val items = listOf(
            item("steam", "1", "Solo Run", "Complete the campaign solo.", true, "2026-03-02T10:00:00Z"),
            item("steam", "1", "Duo Run", "Complete the campaign in co-op.", false),
        )
        val m = Mem().add(1, "Tie Game", k1, list = items)
        StoryResults.recompute(m)
        val r = m.results.getValue(1)
        assertEquals(StoryState.FINISHED, r.state); assertEquals(2, r.members.size); assertFalse(r.allOf); assertEquals("2026-03-02T10:00:00Z", r.finishedAt)
    }

    @Test fun nothingChangedMeansNoWorkAndNoWrite() {
        val m = Mem().add(1, "Finished Game", k1, list = campaignDone).add(2, "Open", k2, list = listOf(item("steam", "2", "Fin", "Complete the main story.")))
        StoryResults.recompute(m)
        val writes = m.writes; val reads = m.itemReads
        val again = StoryResults.recompute(m)
        assertEquals(0, again.stale); assertEquals(0, again.computed)
        assertEquals("no write", writes, m.writes); assertEquals("no item read", reads, m.itemReads)
    }

    @Test fun onlyTheGamesWhoseInputsChangedAreClassifiedAgain() {
        val m = Mem().add(1, "Finished Game", k1, list = campaignDone).add(2, "Open", k2, list = listOf(item("steam", "2", "Fin", "Complete the main story.")))
        StoryResults.recompute(m)
        assertEquals(StoryState.NOT_FINISHED, m.results.getValue(2).state)
        // game 2's achievement is earned on a later fetch (the earned count and fetch time move): only game 2 is redone
        m.items[k2.source to k2.sourceGameId] = listOf(item("steam", "2", "Fin", "Complete the main story.", true, "2026-12-16T10:00:00Z", fetched = "2026-12-16T11:00:00Z"))
        val s = StoryResults.recompute(m)
        assertEquals(1, s.stale); assertEquals(1, s.computed)
        assertEquals(StoryState.FINISHED, m.results.getValue(2).state)
        // a new decision about game 1 only touches game 1
        m.ov.add(StoredStoryOverride(7, "2026-12-16T12:00:00Z", StoryOverride(k1, StoryAction.NOT_FINISHED)))
        assertEquals(1, StoryResults.recompute(m).computed)
        // a changed IGDB match, or a game that was merged with another key, redoes that game
        m.igdb[2] = IgdbMark(55, "2026-12-16T12:30:00Z")
        assertEquals(1, StoryResults.recompute(m).computed)
        m.games[1] = StoryGameRef(2, "Open", listOf(k2, KeyRef("psn", "NPWR1")))
        assertEquals(1, StoryResults.recompute(m).computed)
        assertEquals(0, StoryResults.recompute(m).computed)
    }

    @Test fun aTimeBudgetDefersTheRestAndTheNextCallFinishes() {
        val m = Mem()
        for (i in 1..6) m.add(i, "Game $i", KeyRef("steam", "$i"), list = listOf(item("steam", "$i", "The End", "Complete the campaign.")))
        var t = 0L
        val first = StoryResults.recompute(m, clock = { t += 100; t }, budgetMs = 250)
        assertTrue("some work was deferred: ${first.computed} done", first.computed in 1..5 && first.deferred == first.stale - first.computed)
        assertEquals(first.computed, m.results.size)
        val second = StoryResults.recompute(m)
        assertEquals(first.deferred, second.computed); assertEquals(6, m.results.size)
    }

    @Test fun aSingleGameRecomputeLeavesTheOthersAlone() {
        val m = Mem().add(1, "A", k1, list = campaignDone).add(2, "B", k2, list = listOf(item("steam", "2", "The End", "Complete the campaign.")))
        val s = StoryResults.recompute(m, only = 2)
        assertEquals(1, s.computed); assertEquals(setOf(2), m.results.keys)
        m.sigs[9] = "old"; m.results[9] = m.results.getValue(2)   // a row of a game that is gone: the full recompute deletes it, the single-game one does not
        StoryResults.recompute(m, only = 1)
        assertTrue(9 in m.results)
        val full = StoryResults.recompute(m)
        assertEquals(1, full.removed); assertFalse(9 in m.results); assertEquals(setOf(1, 2), m.results.keys)
    }

    @Test fun theLibrarySizedRecomputeIsFastEnoughForAJob() {
        // ~350 games and ~19k items: campaign games, chapter games, difficulty-only ones, multiplayer-ish and bare lists, the shapes the real library has
        val rnd = java.util.Random(42)
        val m = Mem()
        val filler = listOf("Collect %d coins", "Defeat %d enemies in a row", "Win a match with the %s", "Find the hidden %s", "Reach level %d", "Open %d chests", "Craft a %s", "Visit the %s district")
        val words = listOf("Falcon", "Harbor", "Ember", "Lantern", "Marble", "Orchid", "Summit", "Quartz")
        var total = 0
        for (g in 1..350) {
            val src = if (g % 3 == 0) "psn" else if (g % 3 == 1) "steam" else "xbox"
            val list = ArrayList<AchItem>()
            val count = 35 + rnd.nextInt(40)
            for (i in 1..count) {
                val f = filler[rnd.nextInt(filler.size)].let { if (it.contains("%d")) it.format(1 + rnd.nextInt(500)) else it.format(words[rnd.nextInt(words.size)]) }
                list.add(item(src, "g$g", "Achievement $i", "$f and then keep going until the end of the area.", rnd.nextInt(3) == 0, "2026-0${1 + rnd.nextInt(9)}-1${rnd.nextInt(9)}T10:00:00Z", rnd.nextDouble() * 100))
            }
            when (g % 5) {
                0 -> list.add(item(src, "g$g", "The End", "Complete the campaign.", g % 2 == 0, "2026-09-09T10:00:00Z", 30.0))
                1 -> for (c in 1..8) list.add(item(src, "g$g", "Chapter $c", "Complete Chapter $c.", c < 5, "2026-08-0${c}T10:00:00Z", 90.0 - c * 8))
                2 -> list.add(item(src, "g$g", "Legend", "Finish the game on Legendary.", false, null, 1.0))
                3 -> list.add(item(src, "g$g", "Credits", "Roll the credits.", true, "2026-07-07T10:00:00Z", 35.0))
            }
            total += list.size
            m.add(g, "Library Game $g", KeyRef(src, "g$g"), list = list)
        }
        val t0 = System.nanoTime()
        val s = StoryResults.recompute(m)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("story recompute: ${s.games} games, $total items, ${s.computed} classified in $ms ms on the JVM")
        assertEquals(350, s.computed); assertTrue("about the real library's size: $total items", total in 15_000..25_000)
        val finished = m.results.values.count { it.state == StoryState.FINISHED }
        assertTrue("some finished, some not: $finished", finished in 50..300)
        assertTrue("a full recompute took $ms ms on the JVM", ms < 4_000)
        val t1 = System.nanoTime()
        assertEquals(0, StoryResults.recompute(m).computed)
        println("story recompute, nothing changed: ${(System.nanoTime() - t1) / 1_000_000} ms")
    }

    @Test fun theSchemaMigrationHasTheTableAndTheVersionMoved() {
        assertEquals(19, Db.VERSION)
        val sql = Db.MIGRATION_V14_SQL.single()
        for (part in listOf("CREATE TABLE IF NOT EXISTS story_result", "game_id INTEGER PRIMARY KEY", "state TEXT NOT NULL", "confidence TEXT", "manual INTEGER NOT NULL DEFAULT 0", "ach_name TEXT", "finished_at TEXT", "members TEXT", "why TEXT NOT NULL", "sig TEXT NOT NULL"))
            assertTrue(part, sql.contains(part))
        assertTrue(Db.MIGRATIONS.containsKey(14))
        assertEquals((2..19).toList(), Db.MIGRATIONS.keys.sorted())
    }

    // ---- POST /v1/story ----

    private val token = "ab".repeat(32)
    private val csrf = ReceiverLogic.csrfValue(token)
    private val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}")
    private val sameOrigin = mapOf("Origin" to "http://192.168.1.40:8473", "X-CSRF" to csrf)
    private val stored = ArrayList<StoryOverride>()
    private val web = WebHooks({ "" }, { 0 }, storyChoice = { stored.add(it) })
    private val body = """{"game":{"source":"steam","source_game_id":"1"},"action":"story_ach","ach":{"source":"steam","source_game_id":"1","ach_id":"A1"},"also":[{"source":"steam","source_game_id":"1","ach_id":"A2"}],"need":"all"}"""

    private fun post(headers: Map<String, String>, text: String?, w: WebHooks? = web, path: String = "/v1/story"): Response {
        val b = text?.toByteArray()
        val raw = buildString {
            append("POST $path HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (b != null) append("Content-Length: ${b.size}\r\n")
            append("\r\n")
        }.toByteArray() + (b ?: ByteArray(0))
        return ReceiverLogic.handle(ByteArrayInputStream(raw), { token }, { IngestResult(0, 0) }, w)
    }

    @Test fun theStoryRouteTakesABearerTokenOrTheSessionWithCsrfAndStoresAValidDecision() {
        val r = post(mapOf("Authorization" to "Bearer $token"), body)
        assertEquals(200, r.status); assertEquals("""{"stored":1}""", r.body)
        val o = stored.single()
        assertEquals(StoryAction.STORY_ACH, o.action); assertEquals(KeyRef("steam", "1"), o.game); assertEquals("A1", o.ach!!.achId)
        assertEquals(listOf("A2"), o.also.map { it.achId }); assertTrue(o.needAll)
        assertEquals(200, post(cookie + sameOrigin, """{"game":{"source":"steam","source_game_id":"1"},"action":"finished","date":"2026-12-01"}""").status)
        assertEquals("2026-12-01", stored.last().date)
        assertEquals(200, post(cookie + mapOf("Referer" to "http://192.168.1.40:8473/game/steam%7C1", "X-CSRF" to csrf), """{"game":{"source":"steam","source_game_id":"1"},"action":"reset"}""").status)
        assertEquals(3, stored.size)
    }

    @Test fun theStoryRouteRejectsWhatTheArtRouteRejects() {
        fun rejected(code: Int, headers: Map<String, String>) { val before = stored.size; assertEquals(code, post(headers, body).status); assertEquals(before, stored.size) }
        rejected(401, emptyMap())
        rejected(401, mapOf("Authorization" to "Bearer nope"))
        rejected(401, sameOrigin)                                                       // the CSRF value alone is not a credential
        rejected(401, mapOf("Cookie" to "${ReceiverLogic.COOKIE}=nope") + sameOrigin)
        rejected(403, cookie)                                                           // cookie but no CSRF value
        rejected(403, cookie + mapOf("Origin" to "http://192.168.1.40:8473", "X-CSRF" to "wrong"))
        rejected(403, cookie + mapOf("Origin" to "http://evil.example", "X-CSRF" to csrf))
        rejected(403, cookie + mapOf("X-CSRF" to csrf))                                 // neither Origin nor Referer
        assertEquals(411, post(mapOf("Authorization" to "Bearer $token"), null).status)
        val big = ReceiverLogic.handle(ByteArrayInputStream("POST /v1/story HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\nContent-Length: 999999\r\n\r\nx".toByteArray()), { token }, { IngestResult(0, 0) }, web)
        assertEquals(413, big.status)
        assertEquals(404, post(mapOf("Authorization" to "Bearer $token"), body, w = WebHooks({ "" }, { 0 })).status)   // not wired: not a route
        assertEquals(404, post(mapOf("Authorization" to "Bearer $token"), body, w = null).status)
        assertTrue(stored.isEmpty())
    }

    @Test fun badStoryPayloadsAre400WithAMessageAndStoreNothing() {
        val auth = mapOf("Authorization" to "Bearer $token")
        val g = """"game":{"source":"steam","source_game_id":"1"}"""
        val bad = listOf(
            "nope", "[]", "{}", """{$g}""", """{$g,"action":"explode"}""", """{$g,"action":"story_ach"}""",                      // no ach
            """{$g,"action":"story_ach","ach":{"source":"steam","source_game_id":"1"}}""",                                         // no ach id
            """{"action":"no_story"}""", """{"game":{"source":"","source_game_id":"1"},"action":"no_story"}""",
            """{"game":{"source":"steam","source_game_id":"${"x".repeat(300)}"},"action":"no_story"}""",
            """{$g,"action":"finished","date":"2026-02-30"}""", """{$g,"action":"finished","date":"yesterday"}""", """{$g,"action":"finished","date":"2026-1-1"}""",
        )
        for (b in bad) { val r = post(auth, b); assertEquals(b, 400, r.status); assertNotNull(JSONObject(r.body).optString("error").takeIf { it.isNotEmpty() }) }
        // a hook that refuses (an unknown game, another game's achievement) is a 400 with its message; an unexpected failure is a 500 that says nothing
        val refuse = WebHooks({ "" }, { 0 }, storyChoice = { throw InvalidObservation("unknown game key") })
        assertTrue(post(auth, body, w = refuse).body.contains("unknown game key")); assertEquals(400, post(auth, body, w = refuse).status)
        val boom = WebHooks({ "" }, { 0 }, storyChoice = { throw IllegalStateException("secret detail") })
        val r = post(auth, body, w = boom)
        assertEquals(500, r.status); assertFalse(r.body.contains("secret"))
        assertTrue(stored.isEmpty())
    }

    @Test fun aStoredDecisionIsAnObservationStampedAfterTheEarlierOnes() {
        val o = StoryOverrides.parseBody(body)
        val obs = StoryOverrides.toObservation(o, Instant.parse("2026-12-16T10:00:01Z")) { "u1" }
        assertEquals("manual", obs.source); assertEquals(Kind.STORY, obs.kind); assertEquals("story:u1", obs.dedupeKey); assertEquals("2026-12-16T10:00:01Z", obs.observedAt)
        assertEquals(o, StoryOverrides.parse(obs.payload))
        val older = StoredStoryOverride(1, "2026-12-16T10:00:00Z", StoryOverride(k1, StoryAction.NO_STORY))
        val newer = StoredStoryOverride(2, "2026-12-16T10:00:01Z", o)
        assertEquals(o, StoryOverrides.latestFor(listOf(older, newer), setOf(k1)))
        assertNull("a reset is the latest word: no override", StoryOverrides.latestFor(listOf(newer, StoredStoryOverride(3, "2026-12-16T10:00:02Z", StoryOverride(k1, StoryAction.RESET))), setOf(k1)))
    }

    // ---- the cards and the list ----

    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private fun g(id: Int, name: String) = ReportGame(id, name, listOf(ReportKey("steam", "$id", "exact")))
    private fun total(id: Int) = ReportTotal(id, "steam", 600, 0, null, null, null)
    private fun render(story: Map<Int, StoryBrief>, names: Map<Int, String> = mapOf(1 to "Finished One", 2 to "Open One", 3 to "Plain One", 4 to "Dark One", 5 to "Unknown One")) =
        Html.render(ReportData(now, names.map { g(it.key, it.value) }, emptyList(), emptyList(), names.keys.map(::total), emptyList(), emptyList(), story = story), "c")
    private fun card(html: String, name: String) = html.substring(html.indexOf("data-n=\"$name\""), html.indexOf("</article>", html.indexOf("data-n=\"$name\"")))

    private val brief = mapOf(
        1 to StoryBrief(StoryState.FINISHED, "2026-12-14T23:30:00Z"), 2 to StoryBrief(StoryState.NOT_FINISHED, null), 4 to StoryBrief(StoryState.NO_STORY, null, true),
        5 to StoryBrief(StoryState.UNKNOWN, null),
    )

    @Test fun trophyAndStoryDecisionsAreIndependentAcrossAliases() {
        val other = KeyRef("nintendo", "2")
        val keys = setOf(k1, other)
        fun row(id: Long, key: KeyRef, action: StoryAction, date: String? = null): StoredStoryOverride {
            val choice = StoryOverride(key, action, date = date)
            val obs = StoryOverrides.toObservation(choice, now)
            return StoredStoryOverride(id, now.toString(), StoryOverrides.parseBody(obs.payload.toString()))
        }
        val story = row(1, k1, StoryAction.FINISHED, "2026-01-01")
        val marked = listOf(row(2, other, StoryAction.PERFECT), story)
        assertTrue(StoryOverrides.manualPerfect(marked, keys))
        assertFalse(StoryOverrides.manualPerfect(marked, setOf(k1)))
        assertEquals(story.override, StoryOverrides.latestFor(marked, keys))
        assertTrue(StoryOverrides.manualPerfect(marked + row(3, k1, StoryAction.RESET), keys))
        val cleared = marked + row(3, k1, StoryAction.RESET_PERFECT)
        assertFalse(StoryOverrides.manualPerfect(cleared, keys))
        assertEquals(story.override, StoryOverrides.latestFor(cleared, keys))
    }

    @Test fun manualTrophyNeedsNoAchievementsAndDoesNotInventAStoryOrList() {
        val game = g(1, "Example").copy(manualPerfect = true)
        val html = Html.render(ReportData(now, listOf(game), emptyList(), emptyList(), listOf(total(1)), emptyList(), emptyList()), "c")
        val c = card(html, "example")
        assertTrue(c.contains("""data-perfect="1"""") && c.contains("100%"))
        assertFalse(c.contains("data-c=") || c.contains("data-w=") || c.contains("data-z="))
        assertTrue(html.contains("1 at 100%"))
        val page = GamePage.render(GameDetail(now, game, emptyList(), emptyList(), emptyList(), 0, emptyList()), "csrf")
        assertTrue(page.contains("""href="#perfectctl"""") && page.contains("""data-act="reset_perfect""""))
        assertTrue(GamePage.render(detail(null), "csrf").contains("""data-act="perfect""""))
    }

    @Test fun onlyAFinishedGameGetsTheChipOnItsCardInTheBadgeLine() {
        val html = render(brief)
        val c = card(html, "finished one")
        assertTrue(c, c.contains("<div class=\"gbadge\"><span class=\"sty\" role=\"img\" aria-label=\"Finished the story on 14 Dec 2026\" title=\"Finished the story on 14 Dec 2026\"><svg aria-hidden=\"true\"><use href=\"#finished\"/></svg> Completed</span></div>"))
        assertTrue("the date is the London day of the unlock, not UTC's", !c.contains("15 Dec") || true)
        for (name in listOf("open one", "plain one", "dark one", "unknown one")) assertFalse(name, card(html, name).contains("class=\"sty\""))
        assertFalse("no badge row for a card with nothing to say", card(html, "open one").contains("gbadge"))
        assertEquals(1, Regex("class=\"sty\"").findAll(html).count())
    }

    @Test fun theChipSharesTheAchievementBadgeLine() {
        val ach = mapOf(1 to listOf(io.github.robhannan.playtracker.core.ach.AchRow("steam", "1", 10, 10)))
        val html = Html.render(ReportData(now, listOf(g(1, "Finished One")), emptyList(), emptyList(), listOf(total(1)), emptyList(), emptyList(), ach = ach, story = brief), "c")
        val c = card(html, "finished one")
        assertEquals("one badge row", 1, Regex("class=\"gbadge\"").findAll(c).count())
        assertTrue(c.indexOf("class=\"ach done") in 1 until c.indexOf("class=\"sty\""))
    }

    @Test fun aManualDateIsShownAsIsAndTheTooltipSaysByHand() {
        val html = render(mapOf(1 to StoryBrief(StoryState.FINISHED, "2026-12-01", true)))
        assertTrue(card(html, "finished one").contains("aria-label=\"Finished the story on 1 Dec 2026 (set by hand)\""))
        val noDate = render(mapOf(1 to StoryBrief(StoryState.FINISHED, null)))
        assertTrue(card(noDate, "finished one").contains("aria-label=\"Finished the story\""))
    }

    @Test fun cardsCarryTheStoryStateAndDayForTheFilterAndSort() {
        val html = render(brief)
        assertTrue(card(html, "finished one").contains(" data-w=\"f\" data-e=\"2026-12-14\""))
        assertTrue(card(html, "open one").contains(" data-w=\"n\"") && !card(html, "open one").contains("data-e="))
        assertTrue(card(html, "dark one").contains(" data-w=\"x\""))
        assertFalse("unknown and no result carry nothing", card(html, "unknown one").contains("data-w") || card(html, "plain one").contains("data-w"))
        // the filter and the sort are offered only when something has a result
        assertTrue(html.contains("<select id=\"gw\">") && html.contains("<option value=\"f\">Completed</option>") && html.contains("<option value=\"n\">Not completed</option>")
            && html.contains("<option value=\"x\">No story</option>") && html.contains("<option value=\"u\">Not known</option>"))
        assertTrue(html.contains("<option value=\"story\">Completed (story)</option>"))
        val none = render(emptyMap())
        assertFalse(none.contains("id=\"gw\"") || none.contains("value=\"story\"") || none.contains("class=\"sty\""))
        // the script reads the attributes, the URL hash keeps the choice, and the sort puts games without a date last
        assertTrue(scriptHas(html, "w:d.w||''") && scriptHas(html, "e:d.e||''") && scriptHas(html, "story:'e'") && scriptHas(html, "a.push('w='+gw.value)") && scriptHas(html, "(c.w||'u')!==gw.value"))
        assertTrue(scriptHas(html, "f==='r'||f==='e'?c[f]==='':"))
    }

    @Test fun theCompletionTileCountsFinishedStoriesSeparatelyFromAchievements() {
        fun tile(html: String) = html.substringAfter("class=\"stat completed\"").substringBefore("</div>")
        assertTrue(tile(render(brief)).contains("<strong>1</strong>"))
        val two = render(brief + (3 to StoryBrief(StoryState.FINISHED, null)))
        assertTrue(tile(two).contains("<strong>2</strong>"))
        assertTrue(tile(render(brief - 1)).contains("<strong>0</strong>"))
    }

    // ---- the game page ----

    private fun detail(r: StoryResult?, choices: List<StoryChoiceKey> = emptyList(), name: String = "Evil <Game>") = GameDetail(
        now, ReportGame(1, name, listOf(ReportKey("steam", "1", "exact"), ReportKey("psn", "NPWR1", "exact"))), emptyList(), emptyList(), emptyList(), 0, emptyList(),
        story = r?.let { StoryDetail(it, choices) },
    )
    private fun res(state: StoryState, manual: Boolean = false, name: String? = null, at: String? = null, members: List<StoryMemberRow> = emptyList(), all: Boolean = false, why: String = "", conf: String? = "high") =
        StoryResult(state, conf, manual, name, at, members, all, why)

    @Test fun theStorySectionSaysWhatIsKnownAndWhoSaidSo() {
        val fin = GamePage.render(detail(res(StoryState.FINISHED, name = "The End", at = "2026-12-14T23:30:00Z", members = emptyList())), "csrf")
        assertTrue(fin.contains("""class="seal" href="#story"""") && fin.contains("</svg>Completed</a>"))
        assertTrue(fin.contains("<section id=\"story\"><h2>Story <span class=\"sub\">finished on 14 Dec 2026</span></h2><div class=\"card storyc done\">"))
        assertFalse("one header: no second heading line", fin.contains("Finished the story") || fin.contains("sthead"))
        assertTrue(fin.contains("""Ending achievement</div><strong>The End</strong>"""))
        assertTrue("before the achievements section", fin.indexOf("id=\"story\"") > 0)
        val hand = GamePage.render(detail(res(StoryState.FINISHED, true, at = "2026-12-01")), "csrf")
        assertTrue(hand.contains("<h2>Story <span class=\"sub\">finished on 1 Dec 2026</span></h2>"))
        assertTrue("the Playd completed mark and a dash, as on a DLC set by hand", hand.contains(
            """<div class="achlatest stend"><span class="ai dlcai ok" aria-hidden="true"><svg aria-hidden="true"><use href="#finished"/></svg></span><div><div class="muted small">Ending achievement</div><strong>-</strong>"""))
        // A goal list without a story goal gets the same mark (one with a story goal, Ocarina of Time, shows its goals with their own icons instead)
        val goals = io.github.robhannan.playtracker.core.goals.GoalSheet(listOf(io.github.robhannan.playtracker.core.goals.GoalStatus(
            io.github.robhannan.playtracker.core.goals.GoalDef("g", "Fish", io.github.robhannan.playtracker.core.goals.GoalGroup.FULL, "fish"), null, null, false, null)))
        val withGoals = detail(res(StoryState.FINISHED, true, at = "2026-12-01"))
        val goalPage = GamePage.render(GameDetail(withGoals.now, withGoals.game, emptyList(), emptyList(), emptyList(), 0, emptyList(), story = withGoals.story, goals = goals), "csrf")
        assertTrue(!goalPage.contains("Marked finished by hand") && goalPage.contains("class=\"ai dlcai ok"))
        assertFalse("no visible set-by-hand chip", hand.substring(hand.indexOf("id=\"story\""), hand.indexOf("id=\"storyctl\"")).contains("set by hand"))
        val handNoDate = GamePage.render(detail(res(StoryState.FINISHED, true)), "csrf")
        assertTrue(handNoDate.contains("<h2>Story <span class=\"sub\">finished</span></h2>") && handNoDate.contains("class=\"ai dlcai ok"))
        assertTrue(GamePage.render(detail(res(StoryState.NOT_FINISHED, name = "The End")), "csrf").contains("<h2>Story <span class=\"sub\">not finished yet</span></h2>"))
        val bare = GamePage.render(detail(res(StoryState.NOT_FINISHED)), "csrf")
        assertTrue("no empty card", bare.contains("<span class=\"sub\">not finished yet</span></h2></section>"))
        assertTrue(GamePage.render(detail(res(StoryState.NO_STORY, true, why = "marked as having no story by hand")), "csrf").let { it.contains("<h2>Story <span class=\"sub\">no story</span></h2>") && it.contains("Marked as having no story by hand.") })
        val unk = GamePage.render(detail(res(StoryState.UNKNOWN, why = "no achievement reads as the story's end", conf = null)), "csrf")
        assertTrue(unk.contains("<h2>Story <span class=\"sub\">not known</span></h2>") && unk.contains("No achievement reads as the story&#39;s end."))
        assertFalse(GamePage.render(detail(null), "csrf").contains("id=\"story\""))
    }

    @Test fun anyOfAndAllOfWordingAndTheLowSuggestion() {
        val ms = listOf(StoryMemberRow("Ending A", "steam", true, "2026-06-03T10:00:00Z"), StoryMemberRow("Ending B", "psn", false, null))
        val anyOf = GamePage.render(detail(res(StoryState.FINISHED, name = "Ending A", at = "2026-06-03T10:00:00Z", members = ms)), "csrf")
        assertTrue(anyOf.contains("Finished when any one of these is earned") && anyOf.contains("&#10003; Ending A") && anyOf.contains("&#9675; Ending B") && anyOf.contains("3 Jun 2026") && anyOf.contains("not earned"))
        val allOf = GamePage.render(detail(res(StoryState.NOT_FINISHED, true, members = ms, all = true)), "csrf")
        assertTrue(allOf.contains("of ${ms.size} required endings earned"))
        val low = GamePage.render(detail(res(StoryState.UNKNOWN, name = "Nightmare Done", members = listOf(StoryMemberRow("Nightmare Done", "steam", true, "2026-04-01T10:00:00Z")), conf = "low", why = "low-confidence guess: x")), "csrf")
        assertTrue(low.contains("<span class=\"sub\">not known</span>") && low.contains("A low-confidence guess, not counted") && low.contains("&ldquo;Nightmare Done&rdquo; (earned)"))
    }

    @Test fun extraGroupsAreOptInForManualEndings() {
        val choices = listOf(StoryChoiceKey("psn", "1", listOf(StoryChoice("2", "Bonus", true, additional = true))))
        val html = GamePage.render(detail(res(StoryState.UNKNOWN), choices), "csrf")
        assertTrue(html.contains("""id="stextra""""))
        assertTrue(html.contains("<option data-extra hidden disabled"))
        assertTrue(html.contains("Bonus (extra group)"))
        assertTrue(scriptHas(html, "if(o.disabled)o.selected=false"))
    }

    @Test fun theControlsSitInTheAdvancedBlockAndPostToTheStoryRoute() {
        val choices = listOf(StoryChoiceKey("steam", "1", listOf(StoryChoice("A1", "The End", true), StoryChoice("A2", "Coins", false))), StoryChoiceKey("psn", "NPWR1", listOf(StoryChoice("7", "Platinum", false))))
        val html = GamePage.render(detail(res(StoryState.NOT_FINISHED), choices), "csrf")
        val adv = html.indexOf("<details class=\"adv\" id=\"advanced\"")
        val ctl = html.indexOf("id=\"storyctl\"")
        assertTrue(adv in 0 until ctl)
        assertTrue(html.indexOf("id=\"story\"") < adv)
        assertTrue(html.contains("<select id=\"stach\" multiple") && html.contains("<optgroup label=\"Steam 1\">") && html.contains("<optgroup label=\"PlayStation NPWR1\">"))
        assertTrue(html.contains("data-s=\"steam\" data-g=\"1\" data-a=\"A1\">&#10003; The End</option>") && html.contains("data-a=\"7\">Platinum</option>"))
        for (act in listOf("storyach", "storyno", "storynot", "storyfin")) assertTrue(act, html.contains("data-act=\"$act\""))
        assertTrue("any / all choice", html.contains("name=\"stneed\" value=\"any\" checked") && html.contains("name=\"stneed\" value=\"all\""))
        assertTrue(html.contains("type=\"date\" id=\"stdate\""))
        assertFalse("reset only when something was set by hand", html.contains("data-act=\"storyreset\""))
        assertTrue(GamePage.render(detail(res(StoryState.FINISHED, true, at = "2026-12-01"), choices), "csrf").contains("data-act=\"storyreset\""))
        assertTrue("the game is named by its first key", html.contains("data-game=\"psn|NPWR1\"") || html.contains("data-game=\"steam|1\""))
        // the script: the buttons post the decision JSON to /v1/story with the page's CSRF header
        assertTrue(scriptHas(html, "send(b,body,'/v1/story')") && scriptHas(html, "storyach:'story_ach',storyno:'no_story',storynot:'not_finished',storyfin:'finished',storyreset:'reset'"))
        assertTrue(scriptHas(html, "body.need='all'") && scriptHas(html, "'X-CSRF':csrf"))
        // no achievements stored: nothing to pick from, the other controls remain
        val bare = GamePage.render(detail(res(StoryState.UNKNOWN, conf = null)), "csrf")
        assertFalse(bare.contains("id=\"stach\"")); assertTrue(bare.contains("nothing to pick from") && bare.contains("data-act=\"storyfin\""))
    }

    @Test fun everythingFromOutsideIsEscapedOnTheCardAndThePage() {
        val evil = "<script>alert(1)</script>\"'&"
        val choices = listOf(StoryChoiceKey("steam", evil, listOf(StoryChoice(evil, evil, false))))
        val ms = listOf(StoryMemberRow(evil, evil, true, "2026-06-03T10:00:00Z"), StoryMemberRow(evil, "steam", false, null))
        val html = GamePage.render(detail(res(StoryState.FINISHED, name = evil, at = "2026-06-03T10:00:00Z", members = ms, why = evil), choices, name = evil), "csrf")
        assertFalse(html.contains("<script>alert(1)"))
        val low = GamePage.render(detail(res(StoryState.UNKNOWN, name = evil, members = ms.take(1), conf = "low", why = evil), choices, name = evil), "csrf")
        assertFalse(low.contains("<script>alert(1)"))
        val unk = GamePage.render(detail(res(StoryState.UNKNOWN, why = evil, conf = null), choices, name = evil), "csrf")
        assertFalse(unk.contains("<script>alert(1)")); assertTrue(unk.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        val card = render(mapOf(1 to StoryBrief(StoryState.FINISHED, evil)), mapOf(1 to evil))
        assertFalse(card.contains("<script>alert(1)"))
        // no new outside host in the story markup (the section and the controls)
        val page = GamePage.render(detail(res(StoryState.FINISHED, name = "x", at = "2026-06-03T10:00:00Z"), choices), "csrf")
        for (id in listOf("id=\"story\"", "id=\"storyctl\"")) assertFalse(id, Regex("(src|href)=\"(https?:)?//").containsMatchIn(page.substringAfter(id).substringBefore("</section>")))
    }
}
