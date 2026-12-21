package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.sources.EaSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.time.Instant

class EaSourceTest {
    private fun fixture(n: String) = javaClass.getResource("/ea/$n")!!.readText()
    private fun ok(n: String, cookies: List<String> = emptyList()) = HttpResult.Ok(200, fixture(n), emptyMap(), cookies)
    private fun me(n: String) = JSONObject(fixture(n)).getJSONObject("data").getJSONObject("me")
    private val t0 = Instant.parse("2026-12-15T10:00:00Z")
    private val jar = """{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"""

    private class Script(val results: List<HttpResult>) : Http {
        val reqs = ArrayList<HttpRequest>()
        override fun request(req: HttpRequest): HttpResult { reqs.add(req); return results[reqs.size - 1] }
        fun query(i: Int) = URLDecoder.decode(reqs[i].url.substringAfter("?query="), "UTF-8")
    }
    private class Store(var value: String?) : Secrets {
        var puts = 0
        override fun get(key: String) = if (key == EaSource.KEY) value else null
        override fun put(key: String, value: String) { assertEquals(EaSource.KEY, key); this.value = value; puts++ }
    }

    @Test fun libraryKeepsEaBaseGamesOnceAndLeavesOutSteamCopiesAndExtras() {
        val games = EaSource.parseLibrary(me("library.json"))
        assertEquals(
            mapOf(
                "star-wars-jedi-fallen-order" to "STAR WARS Jedi: Fallen Order",
                "unravel-two" to "Unravel Two",
                "mass-effect-legendary-edition" to "Mass Effect Legendary Edition",
            ),
            games,
        )
    }

    @Test fun recentDropsUnaskedRowsPlaceholderDatesAndRowsThatSayNothing() {
        val rows = EaSource.parseRecent(me("recent.json"), setOf("star-wars-jedi-fallen-order", "unravel-two", "mass-effect-legendary-edition"))
        assertEquals(listOf("star-wars-jedi-fallen-order", "mass-effect-legendary-edition"), rows.map { it.slug })
        assertEquals(210, rows[0].minutes); assertEquals("2025-04-22T18:44:17Z", rows[0].lastPlayed)
        assertEquals(0, rows[1].minutes); assertEquals("2024-01-02T03:04:05Z", rows[1].lastPlayed)
    }

    @Test fun cookieHeaderNeedsSidOrRemidAndRejectsOddValues() {
        assertEquals("sid=a; remid=b; _nx_mpcid=c", EaSource.cookieHeader(JSONObject("""{"_nx_mpcid":"c","remid":"b","sid":"a","other":"x"}""")))
        assertEquals("remid=b", EaSource.cookieHeader(JSONObject("""{"remid":"b"}""")))
        assertNull(EaSource.cookieHeader(JSONObject("""{"_nx_mpcid":"c"}""")))
        assertNull(EaSource.cookieHeader(JSONObject("""{"sid":"a\r\nX-Evil: 1"}""")))
        assertNull(EaSource.cookieHeader(JSONObject("""{"sid":"a; remid=z"}""")))
    }

    @Test fun setCookiesRotateOnlyOurCookiesAndIgnoreDeletions() {
        val next = EaSource.applySetCookies(
            JSONObject(jar),
            listOf(
                "remid=REM2; Domain=.ea.com; Path=/; Secure; HttpOnly; Max-Age=31536000",
                "sid=; Path=/",
                "_nx_mpcid=gone; Max-Age=0",
                "sid=gone; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
                "tracking=abc",
            ),
            t0,
        )
        assertEquals("""{"sid":"SID1","remid":"REM2","_nx_mpcid":"MP1"}""".let(::JSONObject).toString(), next.toString())
    }

    @Test fun firstRunSavesRotatedCookiesThenEmitsTotalsAndSkipsUnchangedLater() {
        val store = Store(jar)
        val http = Script(listOf(ok("token.json", listOf("remid=REM2; Max-Age=100")), ok("library.json"), ok("recent.json")))
        var now = t0
        val ctx = SourceContext(http, store, {}, { now })
        val (o1, s1) = EaSource().collect(ctx, null)

        assertEquals(EaSource.AUTH_URL, http.reqs[0].url)
        assertEquals("sid=SID1; remid=REM1; _nx_mpcid=MP1", http.reqs[0].headers["Cookie"])
        assertFalse(http.reqs[0].followRedirects)
        assertEquals("REM2", JSONObject(store.value!!).getString("remid")); assertEquals(1, store.puts)
        assertEquals("Bearer FAKE-ACCESS-TOKEN", http.reqs[1].headers["Authorization"])
        assertTrue(http.query(1).contains("ea:ownedGameProducts(storefronts:[EA]") && http.query(1).contains("steam:ownedGameProducts(storefronts:[STEAM]"))
        assertTrue(http.query(2).contains("recentGames(gameSlugs:[\"star-wars-jedi-fallen-order\",\"unravel-two\",\"mass-effect-legendary-edition\"])"))
        assertTrue(http.reqs.all { it.minSpacingMs >= 1000 })

        assertEquals(listOf("star-wars-jedi-fallen-order", "mass-effect-legendary-edition"), o1.map { it.sourceGameId })
        val jedi = o1[0]
        assertEquals("ea", jedi.source); assertEquals("ea", jedi.platform); assertEquals(Kind.TOTAL, jedi.kind)
        assertEquals("STAR WARS Jedi: Fallen Order", jedi.title); assertEquals(t0.iso(), jedi.observedAt)
        assertEquals(210, jedi.payload.getInt("minutes")); assertEquals("2025-04-22T18:44:17Z", jedi.payload.getString("last_played"))
        assertEquals("ea:star-wars-jedi-fallen-order:210", jedi.dedupeKey)
        assertEquals(t0.iso(), s1.getString("owned_at"))
        assertFalse(s1.toString().contains("REM") || s1.toString().contains("TOKEN"))

        // An hour later: no library fetch (cached for a day), only the playtime query; only the game whose time grew is emitted.
        now = t0.plusSeconds(3600)
        val http2 = Script(listOf(ok("token.json"), ok("recent-later.json")))
        val (o2, s2) = EaSource().collect(SourceContext(http2, store, {}, { now }), s1)
        assertEquals(2, http2.reqs.size); assertTrue(http2.query(1).startsWith("query{me{recentGames"))
        assertEquals(1, store.puts)
        assertEquals(listOf("star-wars-jedi-fallen-order" to 270), o2.map { it.sourceGameId to it.payload.getInt("minutes") })
        assertEquals(t0.iso(), s2.getString("owned_at"))

        // A day after the library fetch it is fetched again.
        now = t0.plusSeconds(24 * 3600)
        val http3 = Script(listOf(ok("token.json"), ok("library.json"), ok("recent-later.json")))
        val (o3, s3) = EaSource().collect(SourceContext(http3, store, {}, { now }), s2)
        assertTrue(o3.isEmpty()); assertEquals(now.iso(), s3.getString("owned_at"))
        assertEquals(270, s3.getJSONObject("minutes").getInt("star-wars-jedi-fallen-order"))
    }

    @Test fun manyGamesAreAskedForFortyAtATime() {
        val items = (1..85).joinToString(",") { """{"product":{"gameSlug":"g$it","name":"G$it","baseItem":{"gameType":"BASE_GAME","title":"G$it"}}}""" }
        val lib = HttpResult.Ok(200, """{"data":{"me":{"ea":{"items":[$items]},"steam":{"items":[]}}}}""", emptyMap())
        val empty = HttpResult.Ok(200, """{"data":{"me":{"recentGames":{"items":[]}}}}""", emptyMap())
        val http = Script(listOf(ok("token.json"), lib, empty, empty, empty))
        EaSource().collect(SourceContext(http, Store(jar), {}, { t0 }), null)
        assertEquals(5, http.reqs.size)
        assertTrue(http.query(4).contains("\"g81\"") && http.query(4).contains("\"g85\"") && !http.query(4).contains("\"g80\""))
    }

    @Test fun errorsAreSafeAndNeverCarryTheSecrets() {
        fun msg(store: Store, vararg r: HttpResult) = try {
            EaSource().collect(SourceContext(Script(r.toList()), store, {}, { t0 }), null); "no error"
        } catch (e: SourceException) { e.message!! }
        assertEquals("ea.session not set", msg(Store(null)))
        assertEquals(EaSource.LOGIN, msg(Store("not json")))
        assertEquals(EaSource.LOGIN, msg(Store("""{"_nx_mpcid":"MP1"}""")))
        assertEquals(EaSource.LOGIN, msg(Store(jar), ok("login-required.json")))
        assertEquals(EaSource.LOGIN, msg(Store(jar), HttpResult.Failure(302, "", mapOf("location" to "https://signin.ea.com/x"))))
        assertEquals(EaSource.LOGIN, msg(Store(jar), ok("token.json"), ok("unauthenticated.json")))
        assertEquals(EaSource.LOGIN, msg(Store(jar), ok("token.json"), HttpResult.Failure(401, "FAKE-ACCESS-TOKEN")))
        assertEquals("EA HTTP 503", msg(Store(jar), ok("token.json"), HttpResult.Failure(503, "SID1")))
        assertEquals("EA rate limited (429)", msg(Store(jar), ok("token.json"), HttpResult.RateLimited(5)))
        assertEquals("EA network error (SocketTimeoutException)", msg(Store(jar), HttpResult.NetworkError("SocketTimeoutException")))
        assertEquals("EA response not understood", msg(Store(jar), ok("token.json"), HttpResult.Ok(200, "<html>", emptyMap())))
        assertEquals("EA refused a query", msg(Store(jar), ok("token.json"), HttpResult.Ok(200, """{"errors":[{"message":"bad"}]}""", emptyMap())))
    }
}
