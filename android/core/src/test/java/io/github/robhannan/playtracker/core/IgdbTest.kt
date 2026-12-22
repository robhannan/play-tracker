package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.igdb.Discover
import io.github.robhannan.playtracker.core.igdb.IgdbApi
import io.github.robhannan.playtracker.core.igdb.IgdbCandidate
import io.github.robhannan.playtracker.core.igdb.IgdbConfidence
import io.github.robhannan.playtracker.core.igdb.IgdbCreds
import io.github.robhannan.playtracker.core.igdb.IgdbGameIn
import io.github.robhannan.playtracker.core.igdb.IgdbLimits
import io.github.robhannan.playtracker.core.igdb.IgdbMatch
import io.github.robhannan.playtracker.core.igdb.IgdbMatchRow
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import io.github.robhannan.playtracker.core.igdb.IgdbPlanner
import io.github.robhannan.playtracker.core.igdb.IgdbPlatforms
import io.github.robhannan.playtracker.core.igdb.IgdbRun
import io.github.robhannan.playtracker.core.igdb.IgdbTtb
import io.github.robhannan.playtracker.core.igdb.IgdbWrite
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** IGDB: the token flow, the Steam / PlayStation / 360 batch resolve, name matching and its tie rules, trimming, the planner and the run's caps (answers of 2026-12-16, trimmed). */
class IgdbTest {
    private val now = Instant.parse("2026-12-16T12:00:00Z")
    private fun res(n: String) = javaClass.getResource("/igdb/$n")!!.readText()

    private class MemSecrets(val map: HashMap<String, String> = HashMap()) : Secrets {
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    /** Answers by endpoint; every request is kept. [clock] moves by [tickMs] per request, for the time cap. */
    private class Net(val onTokenCall: (HttpRequest) -> HttpResult, val onApi: (String, String, HttpRequest) -> HttpResult) : Http {
        val reqs = ArrayList<HttpRequest>()
        var now = 0L
        var tickMs = 0L
        override fun request(req: HttpRequest): HttpResult {
            reqs.add(req); now += tickMs
            if (req.url == IgdbApi.TOKEN_URL) return onTokenCall(req)
            return onApi(req.url.removePrefix(IgdbApi.BASE + "/"), String(req.body ?: ByteArray(0)), req)
        }
        fun api(endpoint: String) = reqs.filter { it.url == IgdbApi.endpoint(endpoint) }
        fun bodies(endpoint: String) = api(endpoint).map { String(it.body!!) }
    }

    private fun ok(body: String) = HttpResult.Ok(200, body, emptyMap())
    private val secretValue = "s3cr3t-value-xyz"
    private val creds = IgdbCreds("client-abc", secretValue)

    /** The default routes: the real shapes of the trimmed fixtures. */
    private fun net(search: (String) -> String = { "[]" }, tick: Long = 0, fill: Boolean = false, token: (HttpRequest) -> HttpResult = { ok(res("token.json")) }) = Net(token) { ep, body, _ ->
        when {
            ep == "external_games" && body.contains("external_game_source = 1 ") -> ok(res("ext_steam.json"))
            ep == "external_games" && body.contains("external_game_source = 36") -> ok(res("ext_psn.json"))
            ep == "external_games" -> ok(res("ext_x360.json"))
            ep == "games" && body.startsWith("search ") -> ok(search(body))
            ep == "games" && body.startsWith("fields name; where slug") -> ok(res("slug.json"))
            ep == "games" -> ok(only(res("games.json"), body, "id", fill))
            ep == "game_time_to_beats" -> ok(only(res("ttb.json"), body, "game_id", false))
            else -> HttpResult.Failure(404, "")
        }
    }.also { it.tickMs = tick }

    /** The fixture rows whose [field] is among the ids the query asked for (`where id = (1,2)`), as the real API answers. */
    private fun only(json: String, body: String, field: String, fill: Boolean): String {
        val ids = body.substringAfter("where ", "").substringAfter("(", "").substringBefore(")").split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
        val a = JSONArray(json); val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optLong(field) in ids) out.put(a.getJSONObject(i))
        if (fill) for (id in ids) if ((0 until a.length()).none { a.getJSONObject(it).optLong(field) == id }) out.put(JSONObject().put("id", id).put("name", "Game $id"))
        return out.toString()
    }

    private fun game(
        id: String, name: String = id, steam: String? = null, psn: Long? = null, xbox: Long? = null, platforms: Set<String> = emptySet(), last: String? = null,
        match: IgdbMatchRow? = null, fetched: String? = null,
    ) = IgdbGameIn(KeyRef("steam", id), name, steam, psn, xbox, platforms, last, match, fetched)

    @Test fun startPlayingSchedulesOnlyMissingOrStaleMetadataWithoutMatching() {
        val p = IgdbPlanner.plan(emptyList(), now, mapOf(10L to null, 11L to now.toString(), 12L to "2024-01-01T00:00:00Z"))
        assertEquals(listOf(10L, 12L), p.details)
        assertTrue(p.search.isEmpty() && p.pinned.isEmpty())
        val weekOld = now.minus(java.time.Duration.ofDays(8)).toString()
        assertEquals(listOf(21L), IgdbPlanner.plan(emptyList(), now, mapOf(20L to weekOld, 21L to weekOld), setOf(21L)).details)
    }

    @Test fun openingASavedGameFetchesOnlyItsMetadataAndTimeToBeat() {
        val http = net()
        val p = IgdbPlanner.plan(emptyList(), now, mapOf(72L to null))
        val out = IgdbRun.run(http, tokenSecrets(), creds, p, now, IgdbLimits(maxRequests = 4, maxMs = 8_000))
        val meta = out.writes.single() as IgdbWrite.Meta
        assertEquals(72L, meta.igdbId)
        val info = requireNotNull(IgdbMeta.parse(meta.json))
        assertTrue(info.hasContent && !info.summary.isNullOrBlank())
        assertNotNull(info.ttb)
        assertEquals(listOf(IgdbApi.games(listOf(72L))), http.bodies("games"))
        assertEquals(listOf(IgdbApi.timeToBeat(listOf(72L))), http.bodies("game_time_to_beats"))
    }

    private fun plan(vararg g: IgdbGameIn) = IgdbPlanner.plan(g.toList(), now)

    // ---- requests ----

    @Test fun theQueriesAreApicalypseWithQuotedValues() {
        assertEquals("fields uid,game.name; where external_game_source = 1 & uid = (\"620\",\"72850\"); limit 500;", IgdbApi.steam(listOf("620", "72850")))
        assertEquals("fields uid,game.name; where external_game_source = 36 & uid = (\"10002684\"); limit 500;", IgdbApi.psn(listOf(10002684)))
        assertEquals("66acd000-77fe-1000-9115-d802415608cb", IgdbApi.x360Uid(1096157387))
        assertTrue(IgdbApi.xbox(listOf(1313671226)).contains("external_game_source = (11,31) & uid = (\"66acd000-77fe-1000-9115-d8024e4d083a\")"))
        assertEquals("search \"Tears \\\"of\\\" the \\\\ Kingdom\"; fields name,first_release_date,platforms,game_type,parent_game,version_parent; where game_type = (0,4,8,9,10,11); limit 10;", IgdbApi.search("Tears \"of\" the \\ Kingdom™"))
        assertEquals("fields id,name; where slug = \"portal-2\"; limit 1;".replace("id,name", "name"), IgdbApi.slug("portal-2"))
        assertTrue(IgdbApi.games(listOf(1, 2, 3)).endsWith("where id = (1,2,3); limit 3;"))
        assertEquals("fields game_id,hastily,normally,completely,count; where game_id = (1,2); limit 2;", IgdbApi.timeToBeat(listOf(1, 2)))
        assertEquals("client_id=a%26b&client_secret=c+d&grant_type=client_credentials", String(IgdbApi.tokenBody("a&b", "c d")))
        // only fields the page uses
        assertFalse(IgdbApi.GAME_FIELDS.contains("storyline") || IgdbApi.GAME_FIELDS.contains("total_rating"))
    }

    @Test fun parsesTheTrimmedRealAnswers() {
        val steam = IgdbParse.external(res("ext_steam.json"))!!
        assertEquals(listOf("620" to 72L, "72850" to 472L), steam.map { it.uid to it.gameId })
        assertEquals("Portal2".length, steam[0].name!!.replace(" ", "").length)
        val hits = IgdbParse.search(res("search_oot.json"))!!
        assertEquals(10, hits.size)
        assertEquals(1029L, hits.first { it.name == "The Legend of Zelda: Ocarina of Time" }.id)
        assertEquals(5, hits.first { it.id == 172478L }.type); assertEquals(1998, hits.first { it.id == 1029L }.year)
        assertEquals(setOf(5, 4, 416, 41), hits.first { it.id == 1029L }.platforms)
        assertFalse(hits.first { it.id == 199421L }.dated)
        val ttb = IgdbParse.timeToBeat(res("ttb.json"))!!
        assertEquals(IgdbTtb(16650, 37309, 97500, 37), ttb[72])
        assertEquals(IgdbTtb(null, 21600, null, 3), ttb[113119])
        assertEquals(72L to "Portal 2", IgdbParse.slug(res("slug.json")).let { it!!.first to it.second!!.replace("Portal2", "Portal 2") })
        assertEquals(2, IgdbParse.games(res("games.json"))!!.size)
        assertNull(IgdbParse.external("{}")); assertNull(IgdbParse.search("nope")); assertNull(IgdbParse.games("{}")); assertNull(IgdbParse.timeToBeat("x"))
        assertEquals(1, IgdbParse.external("""[{"uid":"1","game":5},{"uid":"2"},{"game":{"id":3}}]""")!!.size)
    }

    // ---- the token ----

    private fun steamPlan() = plan(game("a", "Portal 2", steam = "620", last = "2026-12-15"))

    @Test fun withoutAStoredTokenOneIsRequestedAndKeptEncryptedWithItsExpiry() {
        val secrets = MemSecrets(); val http = net()
        val out = IgdbRun.run(http, secrets, creds, steamPlan(), now)
        val t = http.reqs.first()
        assertEquals(IgdbApi.TOKEN_URL, t.url); assertEquals("POST", t.method)
        val body = String(t.body!!)
        assertTrue(body.contains("client_id=client-abc") && body.contains("client_secret=$secretValue") && body.contains("grant_type=client_credentials"))
        assertFalse("the secret is never in the address or a header", t.url.contains(secretValue) || t.headers.values.any { it.contains(secretValue) })
        assertEquals("test-token-not-real", secrets.map["igdb.token"]); assertEquals((now.epochSecond + 5432435).toString(), secrets.map["igdb.token.expires"])
        for (r in http.api("external_games") + http.api("games")) {
            assertEquals("Bearer test-token-not-real", r.headers["Authorization"]); assertEquals("client-abc", r.headers["Client-ID"])
            assertEquals("POST", r.method); assertEquals(300L, r.minSpacingMs)
            assertFalse(r.url.contains("test-token") || String(r.body!!).contains("test-token") || String(r.body!!).contains(secretValue))
        }
        assertNull(out.error)
        // nothing printable carries a secret or the token
        assertFalse((out.notes + listOfNotNull(out.error, creds.toString())).joinToString(" ").let { it.contains(secretValue) || it.contains("test-token") })
    }

    @Test fun aStoredTokenIsUsedUntilADayBeforeItEnds() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "stored-token", "igdb.token.expires" to (now.epochSecond + 3 * 86400).toString()))
        val http = net()
        IgdbRun.run(http, secrets, creds, steamPlan(), now)
        assertTrue("no token request", http.reqs.none { it.url == IgdbApi.TOKEN_URL })
        assertEquals("Bearer stored-token", http.reqs.first().headers["Authorization"])
        // ends in 12 hours: renewed before the first query
        secrets.map["igdb.token.expires"] = (now.epochSecond + 12 * 3600).toString()
        val http2 = net(); IgdbRun.run(http2, secrets, creds, steamPlan(), now)
        assertEquals(IgdbApi.TOKEN_URL, http2.reqs.first().url)
        assertEquals("Bearer test-token-not-real", http2.reqs[1].headers["Authorization"])
        assertNull(IgdbRun.storedToken(MemSecrets(hashMapOf("igdb.token" to "x")), now)); assertNull(IgdbRun.storedToken(MemSecrets(), now))
        assertEquals("x", IgdbRun.storedToken(MemSecrets(hashMapOf("igdb.token" to "x", "igdb.token.expires" to (now.epochSecond + 90000).toString())), now))
    }

    @Test fun a401RenewsTheTokenOnceAndRetries() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "stale", "igdb.token.expires" to (now.epochSecond + 30 * 86400).toString()))
        var first = true
        val http = Net({ ok(res("token.json")) }) { ep, body, req ->
            if (req.headers["Authorization"] == "Bearer stale") { first = false; HttpResult.Failure(401, """{"message":"Authorization Failure"}""") }
            else if (ep == "external_games") ok(res("ext_steam.json")) else if (ep == "game_time_to_beats") ok(res("ttb.json")) else ok(res("games.json"))
        }
        val out = IgdbRun.run(http, secrets, creds, steamPlan(), now)
        assertFalse(first); assertNull(out.error); assertEquals("test-token-not-real", secrets.map["igdb.token"])
        assertEquals(1, http.reqs.count { it.url == IgdbApi.TOKEN_URL })
        assertTrue(out.writes.any { it is IgdbWrite.Match && it.status == ArtStatus.OK })
    }

    @Test fun aSecond401OrARefusedTokenRequestStopsWithA12HourBreak() {
        val secrets = MemSecrets()
        val always401 = Net({ ok(res("token.json")) }) { _, _, _ -> HttpResult.Failure(401, "{}") }
        val a = IgdbRun.run(always401, secrets, creds, steamPlan(), now)
        assertEquals(IgdbRun.KEYS_REJECTED, a.error); assertEquals(now.plus(Duration.ofHours(12)).toString(), a.blockUntil); assertTrue(a.writes.isEmpty())
        assertEquals("a token made this run and refused: no second token request", 1, always401.reqs.count { it.url == IgdbApi.TOKEN_URL })
        for (status in listOf(400, 403)) {
            val refused = net(token = { HttpResult.Failure(status, """{"status":$status,"message":"invalid client"}""") })
            val r = IgdbRun.run(refused, MemSecrets(), creds, steamPlan(), now)
            assertEquals(IgdbRun.KEYS_REJECTED, r.error); assertEquals(now.plus(Duration.ofHours(12)).toString(), r.blockUntil)
            assertEquals("no query was sent", 1, refused.reqs.size)
            assertFalse((listOfNotNull(r.error) + r.notes).joinToString().contains(secretValue))
        }
        val bad = IgdbRun.parseToken("""{"access_token":"","expires_in":5,"token_type":"bearer"}""", now)
        assertNull(bad); assertNull(IgdbRun.parseToken("""{"access_token":"a","expires_in":0}""", now)); assertNull(IgdbRun.parseToken("nope", now))
        assertNull(IgdbRun.parseToken("""{"access_token":"a","expires_in":9,"token_type":"mac"}""", now))
    }

    @Test fun aRateLimitAndRepeatedServerErrorsStopTheRun() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))
        val limited = Net({ ok("") }) { _, _, _ -> HttpResult.RateLimited(3600) }
        val a = IgdbRun.run(limited, secrets, creds, steamPlan(), now)
        assertEquals(now.plusSeconds(3600).toString(), a.blockUntil); assertTrue(a.error!!.contains("429")); assertEquals(1, limited.reqs.size)
        val noHeader = IgdbRun.run(Net({ ok("") }) { _, _, _ -> HttpResult.RateLimited(null) }, secrets, creds, steamPlan(), now)
        assertEquals(now.plus(Duration.ofMinutes(15)).toString(), noHeader.blockUntil)
        val down = Net({ ok("") }) { _, _, _ -> HttpResult.Failure(503, "") }
        val b = IgdbRun.run(down, secrets, creds, plan(game("a", steam = "1"), game("b", steam = "2")), now)
        assertTrue(b.error!!.contains("server error")); assertNull(b.blockUntil); assertTrue(b.writes.isEmpty())
        val offline = Net({ ok("") }) { _, _, _ -> HttpResult.NetworkError("UnknownHostException") }
        val c = IgdbRun.run(offline, secrets, creds, steamPlan(), now)
        assertTrue(c.error!!.contains("network")); assertTrue(c.writes.isEmpty())
    }

    // ---- Steam, PlayStation and 360 batches ----

    @Test fun steamAppIdsAreResolvedInOneBatchQuery() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))
        val http = net()
        val p = plan(game("620", "Portal 2", steam = "620", last = "2026-12-15"), game("72850", "The Elder Scrolls V: Skyrim", steam = "72850", last = "2026-12-14"), game("2828500", "Jackbox Megapicker", steam = "2828500", last = "2026-12-13"))
        val out = IgdbRun.run(http, secrets, creds, p, now)
        assertEquals("one request for all three appids", listOf("fields uid,game.name; where external_game_source = 1 & uid = (\"620\",\"72850\",\"2828500\"); limit 500;"), http.bodies("external_games"))
        val m = out.writes.filterIsInstance<IgdbWrite.Match>().associateBy { it.key.sourceGameId }
        assertEquals(72L, m["620"]!!.igdbId); assertEquals("steam", m["620"]!!.how); assertEquals(ArtStatus.OK, m["620"]!!.status)
        assertEquals(472L, m["72850"]!!.igdbId)
        // the launcher has no IGDB entry for its appid: it falls back to a name search (one request, nothing found: "none", looked at again in 30 days)
        assertEquals(1, http.bodies("games").count { it.startsWith("search \"Jackbox Megapicker\"") })
        assertEquals(ArtStatus.NONE, m["2828500"]!!.status); assertEquals(now.plus(Duration.ofDays(30)).toString(), m["2828500"]!!.nextTry)
        // and the resolved ones get their details in the same run, newest first
        assertTrue(http.bodies("games").any { it.endsWith("where id = (72,472); limit 2;") })
        assertEquals(setOf(72L, 472L), out.writes.filterIsInstance<IgdbWrite.Meta>().map { it.igdbId }.toSet())
        assertEquals("{}", out.writes.filterIsInstance<IgdbWrite.Meta>().first { it.igdbId == 472L }.json)   // IGDB sent nothing for it in this fixture
    }

    @Test fun batchesAreAtMostFortyAndPlayStationAnd360UseTheirOwnIds() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))
        val many = (1..85).map { game("s$it", "Game $it", steam = "$it", last = "2026-12-%02d".format(1 + it % 28)) }
        val http = net()
        IgdbRun.run(http, secrets, creds, IgdbPlanner.plan(many, now), now, IgdbLimits(maxRequests = 3))
        assertEquals(3, http.api("external_games").size)
        assertEquals(listOf(40, 40, 5), IgdbPlanner.plan(many, now).steam.chunked(IgdbPlanner.EXT_BATCH).map { it.size })
        val http2 = net()
        val out = IgdbRun.run(
            http2, secrets, creds,
            plan(
                IgdbGameIn(KeyRef("psn", "PPSA21567_00"), "ASTRO BOT", null, 10002684, null, setOf("ps5"), "2026-12-15", null, null),
                IgdbGameIn(KeyRef("xbox", "1313671226"), "Dark Souls", null, null, 1313671226, setOf("xbox"), "2026-12-10", null, null),
            ),
            now,
        )
        assertEquals(listOf("fields uid,game.name; where external_game_source = 36 & uid = (\"10002684\"); limit 500;"), http2.bodies("external_games").filter { it.contains("= 36") })
        assertTrue(http2.bodies("external_games").any { it.contains("66acd000-77fe-1000-9115-d8024e4d083a") })
        val m = out.writes.filterIsInstance<IgdbWrite.Match>().associateBy { it.key.source }
        assertEquals(303811L to "psn", m["psn"]!!.igdbId!! to m["psn"]!!.how); assertEquals(2155L to "xbox", m["xbox"]!!.igdbId!! to m["xbox"]!!.how)
        assertEquals("Dark Souls", m["xbox"]!!.name)
    }

    @Test fun anExternalIdThatPointsToSeveralGamesIsNotTaken() {
        val rows = IgdbParse.external("""[{"uid":"9","game":{"id":1,"name":"A"}},{"uid":"9","game":{"id":2,"name":"B"}},{"uid":"9","game":{"id":1,"name":"A"}}]""")!!
        assertNull(IgdbMatch.single(rows)); assertEquals(1L, IgdbMatch.single(rows.take(1))!!.gameId); assertEquals(1L, IgdbMatch.single(listOf(rows[0], rows[2]))!!.gameId)
        assertNull(IgdbMatch.single(emptyList()))
    }

    // ---- name matching ----

    private fun c(id: Long, name: String, year: Int? = 2000, platforms: Set<Int> = emptySet(), type: Int = 0, dated: Boolean = true) = IgdbCandidate(id, name, year, platforms, type, dated)
    private fun pick(name: String, vararg cs: IgdbCandidate, year: Int? = null, our: Set<String> = emptySet()) = IgdbMatch.choose(name, year, IgdbPlatforms.idsFor(our), cs.toList())

    @Test fun modsAndFanProjectsAreNeverAccepted() {
        // made-up names in the shapes of "Ocarina of Time Redux" and "Super Mario 64: Ocarina of Time": type 5 (mod) with a parent game
        assertEquals(IgdbConfidence.NONE, pick("Quest of Zorp Redux", c(1, "Quest of Zorp Redux", type = 5)).confidence)
        assertEquals(IgdbConfidence.NONE, pick("Quest of Zorp", c(2, "Super Plumber 64: Quest of Zorp", type = 5), c(3, "Quest of Zorp Redux", type = 5)).confidence)
        assertNull(pick("Quest of Zorp", c(2, "Quest of Zorp", type = 5)).game)
        for (t in listOf(1, 2, 3, 5, 6, 7, 12, 13, 14)) assertNull("type $t", pick("Quest of Zorp", c(9, "Quest of Zorp", type = t)).game)
        for (t in listOf(0, 4, 8, 9, 10, 11)) assertEquals("type $t", 9L, pick("Quest of Zorp", c(9, "Quest of Zorp", type = t)).game?.id)
        // a mod with the same name as the game does not make it ambiguous
        val r = pick("Quest of Zorp", c(2, "Quest of Zorp", type = 5), c(3, "Quest of Zorp", type = 0))
        assertEquals(3L, r.game!!.id); assertEquals(IgdbConfidence.EXACT, r.confidence)
        // on the real answer for a search of "The Legend of Zelda: Ocarina of Time", the mods around it are ignored
        val real = IgdbParse.search(res("search_oot.json"))!!
        assertEquals(1029L, IgdbMatch.choose("The Legend of Zelda: Ocarina of Time", null, emptySet(), real).game!!.id)
        assertEquals(IgdbConfidence.NONE, IgdbMatch.choose("Ocarina of Time Redux", null, emptySet(), real).confidence)
        assertEquals(IgdbConfidence.NONE, IgdbMatch.choose("Super Mario 64: Ocarina of Time", null, emptySet(), real).confidence)
    }

    @Test fun exactBeatsNearAndNearNeedsOneAnswerAndNothingIsGuessed() {
        assertEquals(IgdbConfidence.EXACT, pick("Hades", c(1, "Hades"), c(2, "Hades II")).confidence)
        val near = pick("Quest of Zorp: Deluxe Edition", c(1, "Quest of Zorp"), c(2, "Quest of Zorp 2"))
        assertEquals(IgdbConfidence.NEAR, near.confidence); assertEquals(1L, near.game!!.id)
        assertEquals(IgdbConfidence.NEAR, pick("Quest of Zorp (PS5)".replace("(PS5)", "for PS5"), c(1, "The Quest of Zorp")).confidence)
        assertEquals(IgdbConfidence.NONE, pick("Quest of Zorp", c(1, "Quest of Zorp 2"), c(2, "Zorp")).confidence)
        assertEquals(IgdbConfidence.NONE, pick("", c(1, "x")).confidence); assertEquals(IgdbConfidence.NONE, pick("Zorp").confidence)
        assertEquals("™ and case do not matter", 1L, pick("QUEST of Zorp™", c(1, "Quest of Zorp")).game!!.id)
        assertEquals(IgdbConfidence.AMBIGUOUS, pick("Quest of Zorp", c(1, "Quest of Zorp"), c(2, "Quest of Zorp")).confidence)
        assertEquals(IgdbConfidence.AMBIGUOUS, pick("Quest of Zorp", c(1, "Quest of Zorp", platforms = setOf(6)), c(2, "Quest of Zorp", platforms = setOf(6)), our = setOf("pc")).confidence)
        assertEquals("the same game twice in the answer is one game", 1L, pick("Zorp", c(1, "Zorp"), c(1, "Zorp")).game!!.id)
    }

    @Test fun tiesAreBrokenByYearThenPlatformThenMainGameThenReleaseDate() {
        val old = c(1, "Hadeon", year = 1995, platforms = setOf(6)); val new = c(2, "Hadeon", year = 2020, platforms = setOf(130, 6, 14))
        assertEquals("year known", 2L, pick("Hadeon", old, new, year = 2020).game!!.id)
        assertEquals("no candidate has the year: not used", IgdbConfidence.AMBIGUOUS, pick("Hadeon", old, new, year = 2001).confidence)
        assertEquals("our platform overlaps one", 2L, pick("Hadeon", old, new, our = setOf("switch")).game!!.id)
        assertEquals("Mac too", 2L, pick("Hadeon", old, new, our = setOf("mac")).game!!.id)
        assertEquals("both overlap: still a tie", IgdbConfidence.AMBIGUOUS, pick("Hadeon", old, new, our = setOf("pc")).confidence)
        assertEquals("neither overlaps: the step is skipped, still a tie", IgdbConfidence.AMBIGUOUS, pick("Hadeon", old, new, our = setOf("ps5")).confidence)
        val main = c(3, "Zorp: Origins", platforms = setOf(4), type = 0); val remake = c(4, "Zorp: Origins", platforms = setOf(508), type = 8)
        assertEquals("main game preferred", 3L, pick("Zorp: Origins", main, remake).game!!.id)
        assertEquals("but our platform decides first", 4L, pick("Zorp: Origins", main, remake, our = setOf("switch2")).game!!.id)
        val undated = c(5, "Zorp Jr", dated = false, year = null); val dated = c(6, "Zorp Jr")
        assertEquals("a fan project with no release date loses", 6L, pick("Zorp Jr", undated, dated).game!!.id)
        assertEquals(IgdbConfidence.AMBIGUOUS, pick("Zorp Jr", undated, c(7, "Zorp Jr", dated = false, year = null)).confidence)
        assertEquals(setOf(167, 48), IgdbPlatforms.idsFor(listOf("ps5", "ps4"))); assertEquals(setOf(49, 169, 12), IgdbPlatforms.idsFor(listOf("xbox"))); assertEquals(setOf(34), IgdbPlatforms.idsFor(listOf("android")))
        assertEquals(setOf(6), IgdbPlatforms.idsFor(listOf("pc", "steam", "deck"))); assertEquals(emptySet<Int>(), IgdbPlatforms.idsFor(listOf("tv")))
    }

    @Test fun aSearchRunStoresExactNearAmbiguousAndNoneWithTheirRetryTimes() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))
        val http = net(search = { body ->
            when {
                body.contains("\"The Legend of Zelda: Ocarina of Time\"") -> res("search_oot.json")
                body.contains("\"Twin Zorp\"") -> """[{"id":50,"name":"Twin Zorp","game_type":0,"first_release_date":1000000000,"platforms":[6]},{"id":51,"name":"Twin Zorp","game_type":0,"first_release_date":1100000000,"platforms":[6]}]"""
                body.contains("\"Zorp Deluxe Edition\"") -> """[{"id":60,"name":"Zorp","game_type":0,"first_release_date":1000000000}]"""
                else -> "[]"
            }
        })
        val p = plan(
            game("o", "The Legend of Zelda: Ocarina of Time", platforms = setOf("switch"), last = "2026-12-15"), game("t", "Twin Zorp", last = "2026-12-14"),
            game("n", "Zorp Deluxe Edition", last = "2026-12-13"), game("x", "Nothing Like This", last = "2026-12-12"),
        )
        val out = IgdbRun.run(http, secrets, creds, p, now)
        val m = out.writes.filterIsInstance<IgdbWrite.Match>().associateBy { it.key.sourceGameId }
        assertEquals(1029L to "exact", m["o"]!!.igdbId!! to m["o"]!!.how)
        assertEquals(ArtStatus.NONE to "ambiguous", m["t"]!!.status to m["t"]!!.how); assertNull(m["t"]!!.igdbId)
        assertEquals(60L to "near", m["n"]!!.igdbId!! to m["n"]!!.how)
        assertEquals(ArtStatus.NONE to "none", m["x"]!!.status to m["x"]!!.how); assertEquals(now.plus(Duration.ofDays(30)).toString(), m["x"]!!.nextTry)
        // a search failure (an answer that is not a list) is a retry with a backoff, not a "none"
        val bad = IgdbRun.run(net(search = { "{}" }), secrets, creds, plan(game("z", "Zed")), now)
        val f = bad.writes.single() as IgdbWrite.Match
        assertEquals(ArtStatus.FAILED to "failed", f.status to f.how); assertEquals(1, f.tries); assertEquals(now.plus(Duration.ofHours(2)).toString(), f.nextTry)
    }

    // ---- trimming ----

    @Test fun trimmingKeepsOnlyWhatThePageUsesAndStaysSmall() {
        val g = IgdbParse.games(res("games.json"))!!.first { it.optLong("id") == 72L }
        val ttb = IgdbParse.timeToBeat(res("ttb.json"))!![72]
        val j = IgdbMeta.trim(g, ttb)
        val text = j.toString()
        assertTrue("about 1 to 2 KB, from about 4 KB of compact JSON (6 KB pretty-printed)", text.length in 1000..2500 && g.toString().length > 4000)
        for (dropped in listOf("storyline", "slug", "release_dates", "involved_companies", "aggregated_rating", "total_rating", "human", "\"id\"", "platforms")) assertFalse(dropped, text.contains(dropped))
        val i = IgdbMeta.parse(text)!!
        assertEquals("Portal 2", i.name); assertTrue(i.summary!!.startsWith("Sequel to the acclaimed Portal"))
        assertEquals(1303084800L, i.released); assertEquals("2011-04-18", i.releaseDate.toString())
        assertEquals(listOf("Platform", "Puzzle", "Adventure"), i.genres); assertEquals(listOf("Action", "Science fiction", "Comedy"), i.themes)
        assertEquals(listOf("Single player", "Multiplayer", "Co-operative", "Split screen"), i.modes); assertEquals(listOf("First person"), i.perspectives)
        assertEquals(listOf("Valve"), i.developers); assertEquals(listOf("Valve", "Electronic Arts"), i.publishers); assertEquals(listOf("Portal"), i.series)
        assertEquals(92 to 9, i.criticScore!! to i.criticCount!!); assertEquals(91 to 4571, i.userScore!! to i.userCount!!)
        assertEquals("https://www.igdb.com/games/portal-2", i.igdbUrl); assertEquals("http://www.thinkwithportals.com/", i.officialUrl)
        assertEquals("https://store.steampowered.com/app/620", i.steamUrl); assertEquals("https://en.wikipedia.org/wiki/Portal_2", i.wikiUrl)
        assertEquals(3, i.trailers.size); assertEquals("mC_u9ZwlIUc", i.trailers[0].videoId)
        assertEquals(8, i.similar.size); assertEquals(16992L, i.similar[0].id); assertEquals(listOf("Portal 2: Peer Review", "Portal 2: In Motion"), i.addons.map { it.name })
        assertEquals(IgdbTtb(16650, 37309, 97500, 37), i.ttb)
        // per platform: the earliest date each, in date order, only platforms with a name
        val dates = i.releases.toMap()
        assertEquals(1303084800L, dates[6]); assertEquals(1303084800L, dates[14]); assertEquals(1303257600L, dates[9]); assertEquals(1393372800L, dates[3]); assertEquals(1656374400L, dates[130])
        assertEquals(i.releases.sortedBy { it.second }, i.releases)
        // the columns of the Games list come from the same JSON
        assertEquals("Platform|Puzzle|Adventure", IgdbMeta.genresColumn(j)); assertEquals("2011-04-18", IgdbMeta.releasedColumn(j))
        assertEquals(listOf("Platform", "Puzzle", "Adventure"), IgdbMeta.brief("Platform|Puzzle|Adventure", "2011-04-18").genres)
    }

    @Test fun trimmingCapsEverythingAndDropsUnsafeValues() {
        val big = JSONObject()
            .put("id", 1).put("name", "N".repeat(300)).put("summary", ("word ".repeat(600)))
            .put("genres", JSONArray((1..20).map { JSONObject().put("name", "Genre $it") }))
            .put("similar_games", JSONArray((1..30).map { JSONObject().put("id", it).put("name", "S$it") }))
            .put("dlcs", JSONArray((1..30).map { JSONObject().put("id", 100 + it).put("name", "D$it").also { o ->
                if (it == 2) o.put("first_release_date", 1717804800).put("cover", JSONObject().put("image_id", "co2abc"))
                if (it == 3) o.put("cover", JSONObject().put("image_id", "co3xyz"))
                if (it == 4) o.put("cover", JSONObject().put("image_id", "bad id\""))
            } }))
            .put("expansions", JSONArray(listOf(JSONObject().put("id", 101).put("name", "dup of D1"))))
            .put("involved_companies", JSONArray((1..9).map { JSONObject().put("developer", true).put("company", JSONObject().put("name", "Dev $it")) }))
            .put("videos", JSONArray(listOf("abc", "OK_video-1", "bad id!", "OK_video-2", "OK_video-3", "OK_video-4").map { JSONObject().put("video_id", it).put("name", "T") }))
            .put("url", "https://evil.example/games/x").put("rating", 150).put("aggregated_rating", -3).put("rating_count", 0)
            .put("websites", JSONArray(listOf(JSONObject().put("type", 1).put("url", "javascript:alert(1)"), JSONObject().put("type", 13).put("url", "https://store.steampowered.com/app/1\" onclick=\"x"), JSONObject().put("type", 3).put("url", "https://en.wikipedia.org/wiki/X"))))
            .put("release_dates", JSONArray(listOf(JSONObject().put("platform", 99999).put("date", 5), JSONObject().put("platform", 6).put("date", 9), JSONObject().put("platform", 6).put("date", 3))))
        val j = IgdbMeta.trim(big, null)
        val i = IgdbMeta.parse(j.toString())!!
        assertEquals(90, i.name.length); assertTrue(i.summary!!.length <= IgdbMeta.MAX_SUMMARY && i.summary!!.endsWith("…"))
        assertEquals(6, i.genres.size); assertEquals(8, i.similar.size); assertEquals(20, i.addons.size); assertEquals("a duplicate id is listed once", 1, i.addons.count { it.id == 101L })
        assertEquals("an add-on keeps its release date", 1717804800L, i.addons.first { it.id == 102L }.released); assertNull(i.addons.first { it.id == 103L }.released)
        assertEquals("an add-on keeps its cover", "co2abc", i.addons.first { it.id == 102L }.cover)
        val noDate = i.addons.first { it.id == 103L }
        assertEquals("a cover with no date: the date stays null", Pair(null, "co3xyz"), Pair(noDate.released, noDate.cover))
        assertNull("an unsafe image id is dropped", i.addons.first { it.id == 104L }.cover)
        assertEquals("the version that asks for add-on dates and covers", 3, j.optInt("v"))
        assertTrue(listOf("dlcs.first_release_date", "expansions.first_release_date", "dlcs.cover.image_id", "expansions.cover.image_id").all(IgdbApi.GAME_FIELDS::contains))
        assertEquals(4, i.developers.size)
        assertEquals("a short, odd or fourth video id is dropped", listOf("OK_video-1", "OK_video-2", "OK_video-3"), i.trailers.map { it.videoId })
        assertNull("not an igdb.com address", i.igdbUrl); assertNull("javascript: is not a link", i.officialUrl); assertNull("a quote in a url", i.steamUrl)
        assertEquals("https://en.wikipedia.org/wiki/X", i.wikiUrl)
        assertNull(i.criticScore); assertNull(i.userScore); assertNull(i.userCount)
        assertEquals(listOf(6 to 3L), i.releases)
        assertNull(IgdbMeta.parse("{}")); assertNull(IgdbMeta.parse("not json")); assertNull(IgdbMeta.parse(null))
        assertFalse(IgdbMeta.parse("""{"n":"X"}""")!!.hasContent)
    }

    // ---- planner ----

    private val oldFetch = now.minus(Duration.ofDays(200)).toString()
    private val freshFetch = now.minus(Duration.ofDays(10)).toString()
    private fun ok(id: Long, how: String = "exact") = IgdbMatchRow(ArtStatus.OK, id, "N", how = how)

    @Test fun theUsersPinsComeFirstThenTheMostRecentlyPlayed() {
        val p = plan(
            game("old", "Old", last = "2025-01-01"), game("recent", "Recent", last = "2026-12-15"), game("never", "Never", last = null), game("mid", "Mid", last = "2026-10-01"),
            game("pin", "Pin", last = "2020-01-01", match = IgdbMatchRow(ArtStatus.OK, 5, null, how = "user")),
            game("pin2", "Pin 2", last = null, match = IgdbMatchRow(ArtStatus.OK, 6, null, how = "user"), fetched = freshFetch),
        )
        assertEquals(listOf(5L), p.pinnedDetails)
        assertEquals(listOf("recent", "mid", "old", "never"), p.search.map { it.key.sourceGameId })
        assertEquals(listOf(5L), p.pinned.keys.filter { it == 5L })
    }

    @Test fun matchesWaitForTheirRetryAndDetailsRefreshAfter180Days() {
        val p = plan(
            game("fresh", match = ok(1), fetched = freshFetch), game("stale", last = "2026-12-01", match = ok(2), fetched = oldFetch), game("missing", last = "2026-12-10", match = ok(3)),
            game("none-wait", match = IgdbMatchRow(ArtStatus.NONE, null, null, 0, now.plus(Duration.ofDays(3)).toString(), "none")),
            game("none-due", match = IgdbMatchRow(ArtStatus.NONE, null, null, 0, now.minusSeconds(1).toString(), "ambiguous")),
            game("failed-wait", match = IgdbMatchRow(ArtStatus.FAILED, null, null, 1, now.plus(Duration.ofHours(1)).toString(), "failed")),
            game("failed-due", match = IgdbMatchRow(ArtStatus.FAILED, null, null, 1, now.minus(Duration.ofHours(1)).toString(), "failed")),
            game("badpin", match = IgdbMatchRow(ArtStatus.FAILED, 9, null, 1, null, "user")),
            game("slug", match = IgdbMatchRow(ArtStatus.OK, null, "portal-2", 0, null, "user")),
            game("slug-failed", match = IgdbMatchRow(ArtStatus.FAILED, null, "nope", 1, null, "user")),
        )
        assertEquals(listOf(3L, 2L).sorted(), p.details.sorted()); assertEquals("most recent first", listOf(3L, 2L), p.details)
        assertEquals(setOf("none-due", "failed-due"), p.search.map { it.key.sourceGameId }.toSet())
        assertEquals(listOf("slug"), p.slugs.map { it.key.sourceGameId })
        assertTrue(p.search.none { it.key.sourceGameId == "badpin" })
        assertTrue(IgdbPlanner.metaDue(null, now)); assertTrue(IgdbPlanner.metaDue(oldFetch, now)); assertFalse(IgdbPlanner.metaDue(freshFetch, now))
        assertTrue(plan(game("a", match = ok(1), fetched = freshFetch)).isEmpty)
    }

    @Test fun aSlugPinIsLookedUpOnceAndAMissingIdFailsThePin() {
        val secrets = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))
        val http = net()
        val out = IgdbRun.run(http, secrets, creds, plan(game("s", "Portal Two", match = IgdbMatchRow(ArtStatus.OK, null, "portal-2", 0, null, "user"))), now)
        val m = out.writes.filterIsInstance<IgdbWrite.Match>().single()
        assertEquals(72L to "user", m.igdbId!! to m.how); assertEquals(ArtStatus.OK, m.status)
        assertEquals(listOf("fields name; where slug = \"portal-2\"; limit 1;"), http.bodies("games").filter { it.contains("slug") })
        assertTrue("its details follow in the same run", out.writes.any { it is IgdbWrite.Meta && it.igdbId == 72L })
        val none = IgdbRun.run(Net({ ok("") }) { ep, _, _ -> ok("[]") }, secrets, creds, plan(game("s", match = IgdbMatchRow(ArtStatus.OK, null, "no-such", 0, null, "user"))), now)
        val f = none.writes.filterIsInstance<IgdbWrite.Match>().single()
        assertEquals(ArtStatus.FAILED to "user", f.status to f.how); assertEquals("no-such", f.name); assertEquals(1, f.tries); assertNull(f.nextTry)
        // a pinned id IGDB does not have: the pin fails (id kept), once
        val pinned = game("p", match = IgdbMatchRow(ArtStatus.OK, 424242, null, 0, null, "user"))
        val miss = IgdbRun.run(net(), secrets, creds, plan(pinned), now)
        val pf = miss.writes.filterIsInstance<IgdbWrite.Match>().single()
        assertEquals(ArtStatus.FAILED to 424242L, pf.status to pf.igdbId); assertEquals("user", pf.how)
        assertEquals("{}", miss.writes.filterIsInstance<IgdbWrite.Meta>().single().json)
        assertTrue(plan(pinned.copy(match = IgdbMatchRow(pf.status, pf.igdbId, pf.name, pf.tries, pf.nextTry, pf.how))).isEmpty)
    }

    // ---- caps ----

    @Test fun toolbarSearchGetsDiscoverDetailsInOneRequest() {
        val http = net(search = { query ->
            assertTrue(query.contains("screenshots.image_id"))
            assertTrue(query.contains("summary"))
            """[{"id":1,"name":"A","summary":"Preview","platforms":[6]}]"""
        })
        val hits = IgdbRun.search(http, tokenSecrets(), creds, "A", now, true, Discover::searchResults).games!!
        assertEquals("Preview", hits.single().info.summary)
        assertEquals(1, http.reqs.size)
    }

    @Test fun interactiveSearchGetsCoversWithoutFetchingDetailsAndHonoursLimits() {
        val http = net(search = { query ->
            assertTrue(query.contains("cover.image_id"))
            assertTrue(query.startsWith("search " + IgdbApi.quote("A \"B\"")))
            """[{"id":1,"name":"A","first_release_date":946684800,"cover":{"image_id":"co123"}},
                {"id":2,"name":"B","cover":{"image_id":"../bad"}}]"""
        })
        val hits = IgdbRun.search(http, tokenSecrets(), creds, "A \"B\"", now).games!!
        assertEquals(1, http.reqs.size)
        assertEquals("co123", hits.first().coverId)
        assertEquals(2000, hits.first().year)
        assertNull(hits.last().coverId)
        val limited = Net({ error("unexpected token request") }) { _, _, _ -> HttpResult.RateLimited(1800L) }
        val result = IgdbRun.search(limited, tokenSecrets(), creds, "Game", now)
        assertNull(result.games)
        assertEquals(now.plusSeconds(1800).toString(), result.blockUntil)
    }

    private fun tokenSecrets() = MemSecrets(hashMapOf("igdb.token" to "t", "igdb.token.expires" to (now.epochSecond + 9 * 86400).toString()))

    @Test fun detailsComeInBatchesOfTwentyFiveWithOneTimeToBeatRequestEach() {
        val due = (1..60).map { game("d$it", "G$it", last = "2026-11-%02d".format(1 + it % 28), match = ok(1000L + it)) }
        val http = net(fill = true)
        val out = IgdbRun.run(http, tokenSecrets(), creds, IgdbPlanner.plan(due, now), now, IgdbLimits(maxRequests = 4))
        assertEquals(4, http.reqs.size)
        assertEquals(listOf(25, 25), http.bodies("games").map { b -> b.substringAfter("where id = (").substringBefore(")").split(",").size })
        assertEquals(2, http.api("game_time_to_beats").size)
        assertEquals(50, out.writes.filterIsInstance<IgdbWrite.Meta>().map { it.igdbId }.toSet().size)
        assertTrue(out.notes.contains("budget reached"))
        // a batch needs room for both of its requests: with three left the second batch is not started
        val http3 = net(fill = true); IgdbRun.run(http3, tokenSecrets(), creds, IgdbPlanner.plan(due, now), now, IgdbLimits(maxRequests = 3))
        assertEquals(2, http3.reqs.size)
    }

    @Test fun discoverSharesTheLibraryBudgetAndRateLimitEvenOnAnEmptyPlan() {
        val net = Net({ error("stored token") }) { _, _, _ -> HttpResult.RateLimited(1200) }
        fun run(limits: IgdbLimits) = IgdbRun.run(net, tokenSecrets(), creds, plan(), now, limits,
            discover = { ask -> ask("popularity_primitives", "fields game_id;") })
        assertEquals(0, run(IgdbLimits(maxBytes = 80_000)).requests)
        assertEquals(0, run(IgdbLimits(maxMs = 0)).requests)
        assertEquals(0, run(IgdbLimits(maxRequests = 2)).requests)
        assertEquals(now.plusSeconds(1200).toString(), run(IgdbLimits()).blockUntil)
        assertEquals(1, net.reqs.size)
    }

    @Test fun theRunStopsAtItsRequestByteAndTimeCaps() {
        val searchers = (1..50).map { game("q$it", "Quest $it", last = "2026-12-%02d".format(1 + it % 28)) }
        val p = IgdbPlanner.plan(searchers, now)
        val a = net(); val oa = IgdbRun.run(a, tokenSecrets(), creds, p, now, IgdbLimits(maxRequests = 30))
        assertEquals(30, a.reqs.size); assertTrue(oa.requests == 30 && oa.notes.contains("budget reached"))
        val b = net(search = { "[" + " ".repeat(40_000) + "]" }); val ob = IgdbRun.run(b, tokenSecrets(), creds, p, now, IgdbLimits(maxBytes = 100_000))
        assertTrue("stops once the byte cap is passed: ${b.reqs.size}", b.reqs.size in 3..4); assertTrue(ob.bytes >= 100_000)
        val t = net(tick = 4_000); val ot = IgdbRun.run(t, tokenSecrets(), creds, p, now, IgdbLimits(maxMs = 10_000, clock = { t.now }))
        assertEquals("time cap of 10 s at 4 s a request", 3, t.reqs.size); assertEquals(3, ot.requests)
        assertEquals(300_000L, IgdbLimits.bytesFor(0)); assertEquals(150_000L, IgdbLimits.bytesFor(800_000)); assertEquals(0L, IgdbLimits.bytesFor(2_000_000)); assertEquals(300_000L, IgdbLimits.bytesFor(-5))
        val defaults = IgdbLimits(); assertEquals(30, defaults.maxRequests); assertEquals(300_000L, defaults.maxBytes); assertEquals(20_000L, defaults.maxMs); assertEquals(300L, IgdbRun.GAP_MS)
    }

    @Test fun searchesAndDetailsShareTheRunSoNeitherStarves() {
        val matched = (1..80).map { game("m$it", "M$it", last = "2026-11-%02d".format(1 + it % 28), match = ok(2000L + it)) }
        val unmatched = (1..40).map { game("u$it", "U$it", last = "2026-12-%02d".format(1 + it % 28)) }
        val http = net(fill = true); val out = IgdbRun.run(http, tokenSecrets(), creds, IgdbPlanner.plan(matched + unmatched, now), now)
        assertEquals(30, http.reqs.size)
        assertEquals("rounds of a details batch (two requests) and ten searches: 12, 24, then 2 and 4", 3, http.bodies("games").count { it.startsWith("fields name,summary") })
        assertEquals(24, http.bodies("games").count { it.startsWith("search ") })
        assertTrue(out.writes.any { it is IgdbWrite.Meta } && out.writes.any { it is IgdbWrite.Match })
    }

    @Test fun abbreviatedAndroidLabelUsesTheFullTitleWhenNoPackageMatchExists() {
        val title = "Pokémon Trading Card Game Pocket"
        val http = net(search = { query ->
            assertTrue(query.contains(title))
            """[{"id":288324,"name":"$title","platforms":[34,39]}]"""
        })
        val phone = game("p", "Pokémon TCGP", platforms = setOf("android")).copy(key = KeyRef("android", "jp.pokemon.pokemontcgp"))
        val result = IgdbRun.run(http, MemSecrets(), creds, plan(phone), now)
        assertEquals(288324L, result.writes.filterIsInstance<IgdbWrite.Match>().single().igdbId)
    }

    @Test fun androidMatchesPackagesBeforeLabelsAndRejectsUnrelatedNamesakes() {
        fun mobile(pkg: String, name: String) = game(pkg, name, platforms = setOf("android")).copy(key = KeyRef("android", pkg))
        val http = Net({ ok(res("token.json")) }) { ep, body, _ ->
            when {
                ep == "external_games" -> ok("""[{"uid":"com.example.short","game":{"id":42,"name":"Full Game Title"}}]""")
                body.startsWith("search ") -> ok("""[{"id":3,"name":"Mothership","platforms":[6]}]""")
                ep == "games" -> ok("""[{"id":42,"cover":{"image_id":"co123"}}]""")
                else -> ok("[]")
            }
        }
        val games = plan(mobile("com.example.short", "Short"), mobile("com.example.other", "Mothership"))
        val out = IgdbRun.run(http, MemSecrets(), creds, games, now)
        assertTrue(http.bodies("external_games").single().contains("external_game_source = 15"))
        assertTrue(http.bodies("games").single { it.startsWith("search ") }.contains("Mothership"))
        assertTrue(http.bodies("games").any { it.contains("cover.image_id") })
        val matches = out.writes.filterIsInstance<IgdbWrite.Match>().associateBy { it.key.sourceGameId }
        assertEquals(42L, matches.getValue("com.example.short").igdbId)
        assertEquals(ArtStatus.NONE, matches.getValue("com.example.other").status)
        assertEquals("co123", out.writes.filterIsInstance<IgdbWrite.Meta>().single().coverId)
        assertNull(IgdbMeta.coverId(JSONObject("""{"cover":{"image_id":"../bad"}}""")))
        assertNull(IgdbMeta.coverId(JSONObject()))
    }
}
