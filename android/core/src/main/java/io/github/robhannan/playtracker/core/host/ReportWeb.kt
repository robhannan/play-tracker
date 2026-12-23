package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.WebHooks
import io.github.robhannan.playtracker.core.ach.Story
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.DbStoryStore
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.Replay
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.WantToPlay
import java.time.Instant

/** The receiver's report hooks: render the page, and store a decision then rebuild before answering. */
object ReportWeb {
    private val resolveLock = Any()

    /** What Settings may show for each setup key ([io.github.robhannan.playtracker.core.setup.Setup.shown]); the Steam ID falls back to the build's. */
    private fun setupShown(c: Host, secrets: SecretStore): Map<String, String?> =
        io.github.robhannan.playtracker.core.setup.Setup.SHOWN_KEYS.associateWith { key ->
            if (key == io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID) Sources.steamId(c).ifEmpty { null }
            else io.github.robhannan.playtracker.core.setup.Setup.shown(key, secrets.get(key))
        }

    /** The API suite supplies the fixed clock and cached-only lookups here. */
    fun gamePage(
        db: SqlDb, key: KeyRef, csrf: String, now: () -> Instant,
        metadataFor: (Long) -> IgdbDetail, artFor: (WantToPlay, String?) -> GameArt,
    ): String? {
        val detail = if (key.source == WantToPlay.PAGE_SOURCE) {
            // Only look up an id from an active saved entry, never an arbitrary URL parameter.
            Db.wantedGames(db).singleOrNull { it.pageKey == key }?.let { entry ->
                val metadata = entry.igdbId?.let { metadataFor(it) }
                val art = artFor(entry, metadata?.info?.steamUrl)
                entry.detail(now(), metadata, ReportQueries.imageChoices(db).applyTo(art))
            }
        } else if (key.source == PlayedChoice.PAGE_SOURCE) {
            Db.playedGames(db).values.singleOrNull { it.pageKey == key }?.let { entry ->
                val metadata = metadataFor(entry.igdbId)
                // Opening the page is a request: fetch missing SteamGridDB art now (a few requests at most), as Start Playing pages do.
                val art = artFor(entry.artworkEntry, metadata?.info?.steamUrl)
                entry.detail(now(), metadata, ReportQueries.loadPrefs(db, listOf(key)),
                    DbStoryStore(db).playedCompletions()[key], ReportQueries.imageChoices(db).applyTo(art))
            }
        } else ReportQueries.loadGame(db, now(), key)
        return detail?.let { GamePage.render(it, csrf) }
    }

    /** Settings' two routes on the secrets store; a saved key books a catch-up run. The API suite passes fakes. */
    fun setupActions(
        secrets: SecretStore, http: io.github.robhannan.playtracker.core.Http, now: () -> Instant, random: java.security.SecureRandom,
        bookSoon: (String) -> Unit,
    ) = io.github.robhannan.playtracker.core.setup.SetupActions(
        object : io.github.robhannan.playtracker.core.setup.SetupStore {
            override fun get(key: String) = secrets.get(key)
            override fun put(key: String, value: String) = secrets.put(key, value)
            override fun remove(key: String) = secrets.remove(key)
        },
        http, now, random,
        changed = { key ->
            // The key name only, never the value.
            Journal.log("settings: $key saved")
            if (key != "tailscale.host") runCatching { bookSoon("settings: $key saved") }
        },
    )

    fun hooks(c: Host): WebHooks {
        val app = c
        val secrets = app.secrets
        val setup = setupActions(secrets, UrlHttp(5_000, 8_000), { Instant.now() }, java.security.SecureRandom()) { app.bookSoon(it) }
        val decisions = Decisions(app.db, { Instant.now() }, { java.util.UUID.randomUUID().toString() }, { DeriveRunner.runNow(app) }, { StoryRunner.forGame(app, it) })
        return WebHooks(
            page = { csrf ->
                Html.render(ReportQueries.load(app.db.readableDatabase, Instant.now(), Sources.enabled(app).map { it.name } + "derive"), csrf, setup = setupShown(app, secrets),
                    server = app.server?.let { ServerActions.status(app, it) })
            },
            server = app.server?.let { info -> { body -> ServerActions.handle(app, info, body, Instant.now()) } },
            setup = { body -> setup.save(body) },
            nintendoSignIn = { body -> setup.nintendo(body) },
            readIcon = { io.github.robhannan.playtracker.core.db.PhoneIconRows.read(app.db.readableDatabase, it) },
            storeIcon = { pkg, bytes -> PhoneIcons.store(app, pkg, bytes) },
            resolve = decisions::resolve,
            replayCover = { id ->
                val art = ReportQueries.loadArt(app.db.readableDatabase, id)[id]
                ReplayCover.get((art?.poster ?: art?.backdrop)?.src)
            },
            replay = { year ->
                val now = Instant.now()
                val y = year ?: Replay.defaultYear(now)
                val input = ReportQueries.loadReplay(app.db.readableDatabase, now, y)
                ReplayPage.render(Replay.compute(input), input)
            },
            achievements = { key -> ReportQueries.loadGame(app.db.readableDatabase, Instant.now(), key)?.let { AchView.page(it) } },
            game = { key, csrf ->
                gamePage(app.db.readableDatabase, key, csrf, { Instant.now() },
                    { IgdbPhase.savedDetail(app, it) }, { entry, url -> SgdbPhase.savedArt(app, entry, url) })
            },
            artChoice = decisions::art,
            artOptions = { id, role -> SgdbPhase.artOptions(app, id, role) },
            discover = { DiscoverStore.report(app.db, it, IgdbPhase.configured(app)) },
            bulkPlayed = { DiscoverStore.bulk(app, it) },
            gameSearch = { DiscoverStore.search(app.db.readableDatabase, IgdbPhase.toolbarSearch(app, it)) },
            wantSearch = { IgdbPhase.search(app, it) },
            continueChoice = { app.db.storeContinue(it) },
            wantMove = { app.db.moveWant(it) },
            wantChoice = { app.db.storeWant(it) },
            goalChoice = decisions::goal,
            prefChoice = decisions::pref,
            storyChoice = decisions::story,
        )
    }

    /**
     * The report's decision hooks (`POST /v1/resolve`, `/v1/art`, `/v1/story`, `/v1/goals`, `/v1/prefs`). [hooks] passes the clock, random ids and the
     * Host's runners; the API suite passes a fixed clock, numbered ids and the same runners on its test database.
     */
    class Decisions(
        private val db: Db, private val now: () -> Instant, private val newId: () -> String,
        private val deriveNow: () -> Unit, private val storyFor: (Int) -> Unit,
    ) {
        fun art(c: Resolve.ArtChoice): Int = db.storeArtChoice(c, now(), newId).also {
            Journal.log(if (c.imageChoice != null) "art: ${c.imageChoice?.role?.wire} updated for $it key(s)" else if (c.igdb != null) "art: IGDB game ${(c.igdb as? io.github.robhannan.playtracker.core.igdb.IgdbRef.Id)?.id ?: "by address"} set by the user for $it key(s)" else if (c.sgdbId != null) "art: SteamGridDB game ${c.sgdbId} set by the user for $it key(s)" else "art: ${if (c.usePlatform) "platform" else "SteamGridDB"} chosen for $it key(s)")
        }

        fun goal(d: io.github.robhannan.playtracker.core.goals.GoalDecision) {
            synchronized(resolveLock) {
                val (gameId, story) = db.storeGoal(d, now(), newId)
                Journal.log("goals: ${d.javaClass.simpleName.lowercase()} set by the user for a game" + if (story) ", story updated" else "")
                if (story) storyFor(gameId)
            }
        }

        fun pref(d: io.github.robhannan.playtracker.core.prefs.PrefDecision) {
            db.storePref(d, now(), newId)
            Journal.log("prefs: ${d.pref.wire} set by the user for a game")
        }

        fun story(o: io.github.robhannan.playtracker.core.ach.StoryOverride) {
            synchronized(resolveLock) {
                if (o.game.source == PlayedChoice.PAGE_SOURCE) {
                    db.storePlayedCompletion(o, now(), newId)
                } else {
                    val gameId = db.storeStoryOverride(o, now(), newId)
                    if (!o.action.isTrophy) storyFor(gameId)
                }
                Journal.log("story: ${o.action.wire} set by the user for a game")
            }
        }

        /**
         * Stores the decisions and runs derive **synchronously** before returning, so the reload that follows the 200 shows the change
         * (the once-a-minute debounce is for the stream of Mac and TV posts, not for a person clicking). Requests are serialised.
         * Decisions are stamped one second apart starting after every stored decision, so their order is the order they were made in.
         */
        fun resolve(all: List<io.github.robhannan.playtracker.core.report.ResolveAction>): Int = synchronized(resolveLock) {
            // A merge with a game added by hand on one side folds that entry into the tracked game (Db.attachPlayed); it has no keys to alias.
            val (attach, actions) = all.partition {
                it is io.github.robhannan.playtracker.core.report.ResolveAction.Merge && (it.a.source == PlayedChoice.PAGE_SOURCE || it.b.source == PlayedChoice.PAGE_SOURCE)
            }
            var attached = 0
            for (m in attach.filterIsInstance<io.github.robhannan.playtracker.core.report.ResolveAction.Merge>()) {
                val played = if (m.a.source == PlayedChoice.PAGE_SOURCE) m.a else m.b
                val tracked = if (played == m.a) m.b else m.a
                if (tracked.source == PlayedChoice.PAGE_SOURCE) throw InvalidObservation("Pick a tracked game for one side")
                val (gameId, story) = db.attachPlayed(played, tracked, now(), newId)
                if (story) storyFor(gameId)
                Journal.log("resolve: a game added by hand was merged into a tracked game")
                attached++
            }
            if (actions.isEmpty()) return attached
            val rdb = db.readableDatabase
            val last = ReportQueries.lastDecisionAt(rdb)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val now = now()
            val start = if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
            val hidden by lazy { ReportQueries.hiddenGames(rdb).flatMap { it.keys }.toSet() }
            val obs = Resolve.toObservations(
                actions, start, { ReportQueries.isKnownKey(rdb, it) }, newId,
                isHidden = { it in hidden }, gameName = { ReportQueries.gameName(rdb, it) },
            )
            val r = db.insertObservations(obs)
            Journal.log("resolve: stored ${r.stored} decision(s) (${actions.joinToString(",") { it.javaClass.simpleName }})")
            deriveNow()
            r.stored + attached
        }
    }
}
