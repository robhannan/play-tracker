package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.prefs.Pref
import io.github.robhannan.playtracker.core.prefs.PrefDecision
import io.github.robhannan.playtracker.core.prefs.Prefs
import io.github.robhannan.playtracker.core.prefs.StoredPref
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportKey
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.Instant

/** Ratings, favourites and bookmarks stored on the SHIELD (core/prefs): parsing, replay, `POST /v1/prefs` and the game header. Ids are made up. */
class PrefsTest {
    private val key = KeyRef("steam", "1")
    private fun body(pref: String, value: Any) = """{"game":{"source":"steam","source_game_id":"1"},"pref":"$pref","value":$value}"""

    @Test fun bodiesParseAndOutOfRangeValuesAreRefused() {
        assertEquals(PrefDecision(key, Pref.RATING, 4), Prefs.parseBody(body("rating", 4)))
        assertEquals(PrefDecision(key, Pref.FAVOURITE, 0), Prefs.parseBody(body("favourite", 0)))
        assertEquals(PrefDecision(key, Pref.BOOKMARK, 1), Prefs.parseBody(body("bookmark", 1)))
        for (bad in listOf(body("rating", 6), body("rating", -1), body("rating", 2.5), body("favourite", 2), body("rating", "\"3\""), body("stars", 3), "{}", "nope")) {
            try { Prefs.parseBody(bad); throw AssertionError("accepted $bad") } catch (e: InvalidObservation) { }
        }
        assertNull(Prefs.parse(JSONObject(body("rating", 9))))
    }

    @Test fun theObservationIsAManualPrefThatRoundTrips() {
        val d = PrefDecision(key, Pref.RATING, 3)
        val o = Prefs.toObservation(d, Instant.parse("2026-12-18T10:00:00Z")) { "u1" }
        assertEquals("manual", o.source); assertEquals(Kind.PREF, o.kind); assertEquals("pref:u1", o.dedupeKey)
        assertEquals(d, Prefs.parse(o.payload))
        assertEquals(Kind.PREF, Kind.parse("pref"))
        assertFalse(io.github.robhannan.playtracker.core.derive.Derive.KINDS.contains(Kind.PREF))
    }

    @Test fun theLatestDecisionOfEachPrefWinsWhateverTheRowOrder() {
        val other = KeyRef("psn", "X")
        val p = Prefs.current(listOf(
            StoredPref(3, "2026-12-18T10:00:02Z", PrefDecision(key, Pref.RATING, 2)),
            StoredPref(1, "2026-12-18T10:00:00Z", PrefDecision(other, Pref.RATING, 5)),
            StoredPref(2, "2026-12-18T10:00:01Z", PrefDecision(key, Pref.FAVOURITE, 1)),
            StoredPref(4, "2026-12-18T10:00:03Z", PrefDecision(other, Pref.BOOKMARK, 1)),
            StoredPref(5, "2026-12-18T10:00:04Z", PrefDecision(key, Pref.BOOKMARK, 0)),
        ))
        assertEquals(GamePrefs(2, true, false, setOf(Pref.RATING, Pref.FAVOURITE, Pref.BOOKMARK)), p)
        assertEquals(GamePrefs(), Prefs.current(emptyList()))
    }

    // ---- POST /v1/prefs ----

    private val token = "cd".repeat(32)
    private val got = ArrayList<PrefDecision>()
    private val web = WebHooks({ "" }, { 0 }, prefChoice = { if (it.game.sourceGameId == "unknown") throw InvalidObservation("unknown game key"); got.add(it) })

    private fun post(headers: Map<String, String>, text: String, w: WebHooks? = web): Response {
        val b = text.toByteArray()
        val raw = ("POST /v1/prefs HTTP/1.1\r\nHost: 192.168.1.40:8473\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "Content-Length: ${b.size}\r\n\r\n").toByteArray() + b
        return ReceiverLogic.handle(ByteArrayInputStream(raw), { token }, { IngestResult(0, 0) }, w)
    }

    @Test fun thePrefsRouteHasTheGoalsRoutesAuthAndPassesErrorsOn() {
        val cookie = mapOf("Cookie" to "${ReceiverLogic.COOKIE}=${ReceiverLogic.sessionValue(token)}", "Origin" to "http://192.168.1.40:8473", "X-CSRF" to ReceiverLogic.csrfValue(token))
        assertEquals(200, post(cookie, body("rating", 4)).status)
        assertEquals(200, post(mapOf("Authorization" to "Bearer $token"), body("favourite", 1)).status)
        assertEquals(2, got.size)
        assertEquals(401, post(emptyMap(), body("rating", 4)).status)
        assertEquals(403, post(cookie + mapOf("X-CSRF" to "wrong"), body("rating", 4)).status)
        assertEquals(403, post(cookie - "Origin", body("rating", 4)).status)
        assertEquals(400, post(cookie, body("rating", 7)).status)
        val r = post(cookie, body("rating", 4).replace("\"1\"", "\"unknown\""))
        assertEquals(400, r.status); assertTrue(r.body.contains("unknown game key"))
        assertEquals(404, post(cookie, body("rating", 4), WebHooks({ "" }, { 0 })).status)
        val correction = PrefDecision(key, "steam", setOf(12, 49))
        assertEquals(200, post(cookie, correction.payload().toString()).status)
        assertEquals(400, post(cookie, body("platform", 12)).status)
        assertEquals(3, got.size)
        assertEquals(correction, got.last())
    }

    // ---- the game header ----

    private fun page(prefs: GamePrefs) = GamePage.render(
        GameDetail(Instant.parse("2026-12-18T12:00:00Z"), ReportGame(1, "Game", listOf(ReportKey("steam", "1", "exact"))), emptyList(), emptyList(), emptyList(), 0, emptyList(), prefs = prefs),
        "c",
    )

    @Test fun historicalGameUsesItsPlayedKeyForRatingsAndFavouritesWithoutPlatformControls() {
        val entry = PlayedChoice(7, "Game", true)
        val now = Instant.parse("2026-12-18T12:00:00Z")
        fun decision(pref: Pref, value: Int, id: Long): StoredPref {
            val choice = PrefDecision(entry.pageKey, pref, value)
            val row = Prefs.toObservation(Prefs.parseBody(choice.payload().toString()), now)
            return StoredPref(id, row.observedAt, requireNotNull(Prefs.parse(row.payload)))
        }
        val saved = listOf(decision(Pref.RATING, 4, 1), decision(Pref.FAVOURITE, 1, 2))
        fun render(rows: List<StoredPref>) = GamePage.render(entry.detail(now, null, Prefs.current(rows)), "c")
        val html = render(saved)
        val names = html.substringAfter("""data-key="played|7" data-saved="""").substringBefore('"')
        assertEquals(setOf("rating", "favourite"), names.split(" ").toSet())
        assertEquals(4, Regex("""data-pref="rating"[^>]*aria-pressed="true"""").findAll(html).count())
        assertTrue(html.contains("""data-pref="favourite" value="1" aria-label="Favourite" title="Favourite" aria-pressed="true""""))
        assertTrue(html.contains("""class="toast" role="status""""))
        assertFalse(html.contains("""class="more""""))
        assertFalse(html.contains("""data-pref="bookmark""""))
        val cleared = render(saved + decision(Pref.RATING, 0, 3) + decision(Pref.FAVOURITE, 0, 4))
        assertFalse(Regex("""data-pref="[^"]+"[^>]*aria-pressed="true"""").containsMatchIn(cleared))
    }

    @Test fun theHeaderShowsTheStoredChoicesAndPostsChangesToTheShield() {
        val html = page(GamePrefs(3, true, false, setOf(Pref.RATING, Pref.FAVOURITE)))
        for (n in 1..5) assertTrue(html.contains("""data-pref="rating" value="$n" aria-label="Rate $n out of 5" title="Rate $n out of 5" aria-pressed="${n <= 3}""""))
        assertTrue(html.contains("""data-pref="favourite" value="1" aria-label="Favourite" title="Favourite" aria-pressed="true""""))
        assertTrue(html.contains("""data-pref="bookmark" value="1" aria-label="Bookmark" title="Bookmark" aria-pressed="false""""))
        assertTrue(html.contains("""data-key="steam|1" data-saved="rating favourite""""))
        assertTrue(html.contains("\"/v1/prefs\""))
        // the script is built from src/main/ts/game-header.ts with its types stripped
        assertTrue(Regex("document\\.querySelector\\s*\\(\"\\.gamehead\"\\)").containsMatchIn(html))
        assertFalse(html.contains("type PrefName") || html.contains(": PrefName") || html.contains("<HTMLElement>"))
        assertFalse(html.contains("this browser"))
        // the only note is an error toast outside the header, never a line under the game's description; a save shows in the buttons alone
        assertTrue(html.contains("""</section></div><div class="toast" role="status" aria-live="polite"></div>"""))
        assertFalse(html.contains("class=\"feedback\""))
        assertTrue(scriptHas(html, "toast(\"Couldn't save. \"") && html.contains("@media(prefers-reduced-motion:reduce){.toast"))
        assertFalse(html.contains("Added to favourites") || html.contains("out of 5\"+"))
        assertFalse(html.contains("localStorage.setItem"))
        val empty = page(GamePrefs())
        assertTrue(empty.contains("data-saved=\"\""))
        assertFalse(Regex("data-pref=\"[a-z]+\"[^>]*aria-pressed=\"true\"").containsMatchIn(empty))
    }
}
