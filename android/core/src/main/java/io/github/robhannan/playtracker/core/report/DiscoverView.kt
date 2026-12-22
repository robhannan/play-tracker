// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.igdb.*
import io.github.robhannan.playtracker.core.report.Html.esc
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

object DiscoverView {
    private val date = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
    private fun Taste.label() = info.name + if (prefs.rating >= 4) " · ${prefs.rating}★" else " · Favourite"

    fun render(cache: JSONObject, candidates: List<Discovery>, tastes: List<Taste>, hidden: JSONObject, today: LocalDate, configured: Boolean,
        played: Map<Long, String> = emptyMap(),
    ) = buildString {
        val games = candidates.filterNot { it.id in played }
        val ranked = Discover.rank(games, tastes)
        val used = linkedMapOf<Long, Discovery>()
        val chartDay = cache.optJSONObject("history")?.keys()?.asSequence()?.maxOrNull()?.let(LocalDate::parse)
        val current = chartDay?.let { Discover.ranks(cache, it) }.orEmpty()
        val popular = games.filter { it.id in current }.sortedBy { current[it.id] }
        val dated = games.filter { it.info.releaseDate != null }.sortedBy { it.info.releaseDate }
        val newReleases = dated.filter { it.info.releaseDate!! in today.minusDays(29)..today }.reversed()
        val comingSoon = dated.filter { it.info.releaseDate!! in today.plusDays(1)..today.plusDays(180) }
        val gems = games.filter { (it.info.userScore ?: 0) >= 80 && (it.info.userCount ?: 0) in 10..99 }.sortedByDescending { it.info.userScore }
        val liked = tastes.filter { it.weight > 0 }.sortedByDescending { it.weight }
        val developers = liked.flatMap { it.info.developers }.toSet()
        val fromDevelopers = ranked.map { it.game }.filter { it.info.developers.any(developers::contains) }
        val slides = slides(ranked, popular, current, newReleases, comingSoon, gems, fromDevelopers, developers)
        val hero = slides.firstOrNull()?.game
        if (hero == null) {
            val message = when {
                !configured -> "Connect IGDB in Settings to get new releases and recommendations."
                !cache.has("feeds") -> "Discover will fill in after the next IGDB sync."
                else -> "No more games to show on your platforms. Check back after the next sync."
            }
            append("""<p class="muted">$message</p>""")
        } else {
            if (slides.size > 1) append("""<div class="spotlights" role="group" aria-label="Discover spotlights"><div aria-live="polite" aria-atomic="true">""")
            slides.forEachIndexed { i, slide ->
                val game = slide.game
                used[game.id] = game
                val image = game.banner() ?: game.choice.cover?.src
                append("""<article class="spotlight"${if (i != 0) " hidden" else ""}>""")
                if (image != null) append("""<img src="${esc(image)}" alt="" onerror="${Html.ON_ERROR_DROP}"${if (i != 0) " loading=\"lazy\"" else ""}>""")
                append("""<div><strong>✦ ${esc(slide.title)}</strong><h3>${esc(game.info.name)}</h3>""")
                slide.reason?.let { append("<p>${esc(it)}</p>") }
                game.info.summary?.let { append("""<p class="synopsis">${esc(it)}</p>""") }
                append("""<div class="edit"><button data-act="want" data-choice="${esc(game.choice.payload().toString())}">+ Start Playing</button>
                    <button data-open="${game.id}">Details</button><span class="msg" role="status"></span></div></div></article>""")
            }
            if (slides.size > 1) {
                append("""</div><div class="spotlight-dots" hidden>""")
                slides.forEachIndexed { i, slide ->
                    val label = esc("${i + 1} of ${slides.size} · ${slide.title}")
                    append("""<button type="button" aria-label="$label" title="$label" aria-pressed="${i == 0}"></button>""")
                }
                append("</div></div>")
            }
            if (tastes.none { it.weight > 0 }) append("""<p class="muted">Rate games four or five stars or mark favourites to personalise your picks.</p>""")
        }

        fun shelf(title: String, entries: List<Discovery>, caption: (Discovery) -> String) {
            val cards = entries.filter { it.id != hero?.id }.take(12)
            if (cards.isEmpty()) return
            append("""<h3>${esc(title)}</h3><div class="discover-strip">""")
            for (game in cards) {
                used[game.id] = game
                append("""<button data-open="${game.id}">${poster(game)}<b>${esc(game.info.name)}</b><small>${esc(caption(game))}</small></button>""")
            }
            append("</div>")
        }
        shelf("New releases", newReleases) { date.format(it.info.releaseDate) }
        if (popular.isNotEmpty() && chartDay != null) {
            val periods = listOf(7L, 30L).associateWith { Discover.ranks(cache, chartDay.minusDays(it)) }.filterValues { it.isNotEmpty() }
            append("<h3>Trending games")
            if (periods.isNotEmpty()) {
                append(""" <select aria-label="Chart period" id="chart-period"><option value="0">Popular now</option>""")
                for (days in periods.keys) append("""<option value="$days">Rising · $days days</option>""")
                append("</select>")
            }
            append("""</h3><small class="muted">Excludes games you’ve played or marked “Not interested”.<br>""")
            if (periods.isEmpty()) append("Popular now · ")
            append("IGDB visits · Top 100 · ${date.format(chartDay)}</small>")
            for ((days, before) in mapOf(0L to emptyMap<Long, Int>()) + periods) {
                fun rise(g: Discovery) = (before[g.id] ?: 101) - current.getValue(g.id)
                val rows = if (days == 0L) popular else popular.filter { rise(it) > 0 }.sortedByDescending(::rise)
                append("""<div class="discover-chart" data-period="$days" ${if (days != 0L) "hidden" else ""}>""")
                if (rows.isEmpty()) append("<p>No games climbed the chart in this period.</p>")
                for (game in rows.take(6)) {
                    used[game.id] = game
                    val change = when {
                        days == 0L -> ""
                        game.id !in before -> "New"
                        else -> "↑ ${rise(game)}"
                    }
                    append("""<button data-open="${game.id}"><em>#${current[game.id]}</em>${poster(game)}<b>${esc(game.info.name)}</b><small>$change</small></button>""")
                }
                append("</div>")
            }
        }
        val picks = ranked.filter { it.reason != null && it.points > 0 && it.game != hero }.take(8)
        shelf("More for you", picks.map { it.game }) { g -> "Because you loved " + picks.first { it.game == g }.reason!!.label() }
        val seeds = liked.filter { taste -> taste.info.similar.any { s -> games.any { it.id == s.id && it != hero } } }
        if (seeds.isNotEmpty()) {
            val seed = seeds[(today.toEpochDay() % seeds.size).toInt()]
            shelf("Because you loved ${seed.info.name}", ranked.map { it.game }.filter { g -> seed.info.similar.any { it.id == g.id } }) {
                it.info.genres.firstOrNull().orEmpty()
            }
        }
        shelf("Coming soon", comingSoon) { date.format(it.info.releaseDate) }
        shelf("Hidden gems", gems) { "${it.info.userScore}/100 · ${it.info.userCount} ratings" }
        shelf("From developers you love", fromDevelopers) {
            it.info.developers.first(developers::contains)
        }
        fun decisions(label: String, entries: Map<String, String>, action: String, undo: String) {
            if (entries.isEmpty()) return
            append("""<details class="dismissed" data-list="$action"><summary>$label <span>${entries.size}</span>
                <svg width="18" height="18" viewBox="0 0 20 20" aria-hidden="true"><path d="m5 8 5 5 5-5" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg></summary>""")
            for ((id, title) in entries) {
                val name = esc(title)
                append("""<div><span>$name</span><button data-$action="${esc(id)}" aria-label="$undo $name">$undo</button></div>""")
            }
            append("</details>")
        }
        decisions("Played", played.mapKeys { it.key.toString() }, "unplay", "Unmark")
        decisions("Not interested", hidden.keys().asSequence().associateWith { hidden.optString(it) }, "restore", "Restore")
        if (hero != null) {
            append("""<p class="small muted">Games and artwork from IGDB. Release dates may vary by region.</p>""")
        }
        for (game in used.values) {
            val similar = liked.filter { taste -> taste.info.similar.any { it.id == game.id } }
            detail(game, similar)
        }
    }

    /** One hero slide: a category's leading game and why it is there. */
    data class Slide(val title: String, val game: Discovery, val reason: String?)

    /**
     * The hero carousel: the leading game of each category, in a fixed order, each game at most once. The top personal pick opens it; without
     * any category the best-ranked game is the single featured slide.
     */
    private fun slides(
        ranked: List<Suggestion>, popular: List<Discovery>, ranks: Map<Long, Int>, newReleases: List<Discovery>, comingSoon: List<Discovery>,
        gems: List<Discovery>, fromDevelopers: List<Discovery>, developers: Set<String>,
    ): List<Slide> {
        val slides = mutableListOf<Slide>()
        fun add(title: String, entries: List<Discovery>, reason: (Discovery) -> String?) {
            val game = entries.firstOrNull { g -> slides.none { it.game.id == g.id } } ?: return
            slides.add(Slide(title, game, reason(game)))
        }
        val picks = ranked.filter { it.reason != null && it.points > 0 }
        add("Top pick for you", picks.map { it.game }) { g -> "Because you loved " + picks.first { it.game == g }.reason!!.label() }
        add("Trending now", popular) { "#${ranks[it.id]} on IGDB right now" }
        add("New release", newReleases) { "Released ${date.format(it.info.releaseDate)}" }
        add("Coming soon", comingSoon) { "Out ${date.format(it.info.releaseDate)}" }
        add("Hidden gem", gems) { "${it.info.userScore}/100 from ${it.info.userCount} player ratings" }
        add("From developers you love", fromDevelopers) { g -> "By " + g.info.developers.first(developers::contains) }
        if (slides.isEmpty()) add("Featured game", ranked.map { it.game }) { null }
        return slides
    }

    fun search(hits: List<Discovery>, library: Map<Long, KeyRef>, unmatched: Map<String, List<KeyRef>>) = buildString {
        val editions = hits.groupingBy { WantToPlay.key(it.info.name) }.eachCount()
        for (hit in hits) {
            val name = WantToPlay.key(hit.info.name)
            val key = library[hit.id] ?: unmatched[name]?.singleOrNull()?.takeIf { editions[name] == 1 }
            if (key != null) append("""<a class="search-hit" href="${esc(GameKey.href(key))}">""")
            else append("""<button type="button" class="search-hit" data-open="${hit.id}" aria-haspopup="dialog">""")
            append(poster(hit)).append("<b>").append(esc(hit.info.name)).append("</b>")
            hit.info.releaseDate?.let { append("<small>${it.year}</small>") }
            if (key != null) append("</a>") else {
                append("</button>")
                detail(hit, emptyList(), "search-pick")
            }
        }
    }

    private fun Discovery.banner() = backdrop?.let { "https://images.igdb.com/igdb/image/upload/t_screenshot_big/$it.jpg" }

    private fun StringBuilder.detail(game: Discovery, similar: List<Taste>, prefix: String = "pick") {
        val info = game.info
        val banner = game.banner()
        append("""<template id="$prefix-${game.id}"><div class="pick-scroll"><div class="pick-art">""")
        banner?.let { append("""<img src="${esc(it)}" alt="" onerror="${Html.ON_ERROR_DROP}">""") }
        append("""<div class="pick-heading">""")
        append(poster(game))
        append("<div>")
        info.developers.firstOrNull()?.let { append("""<small>${esc(it)}</small>""") }
        append("""<h3 id="pick-name">${esc(info.name)}</h3>""")
        val facts = listOfNotNull(info.releaseDate?.format(date), info.genres.firstOrNull())
        if (facts.isNotEmpty()) append("""<span>${esc(facts.joinToString(" · "))}</span>""")
        append("""</div></div></div><div class="pick-body"><div class="pick-meta">""")
        game.score?.let {
            val source = if (info.criticScore != null) "Critics" else "Players"
            append("""<span class="pick-score"><b style="--score:$it%">$it</b>$source</span>""")
        }
        for (id in game.platforms) {
            val name = IgdbPlatforms.NAMES[id] ?: continue
            append("""<span class="pick-platform">${PlayedPlatforms.icon(id)}<span class="platform-name">${esc(name)}</span></span>""")
        }
        append("</div>")
        if (similar.isNotEmpty()) {
            append("""<div class="pick-reason"><strong>✦ Similar to</strong>""")
            for (taste in similar.take(3)) {
                val rating = if (taste.prefs.rating >= 4) "${taste.prefs.rating} ★" else "♥ Favourite"
                append("""<div>${esc(taste.info.name)} <b>$rating</b></div>""")
            }
            append("</div>")
        }
        info.summary?.let { append("<p>${esc(it)}</p>") }
        info.igdbUrl?.let { append("""<a href="${esc(it)}" target="_blank" rel="noopener noreferrer">View on IGDB ↗</a>""") }
        append("""</div></div><div class="pick-actions">""")
        Html.wantButton(this, game.choice)
        val page = GameKey.href(KeyRef(PlayedChoice.PAGE_SOURCE, game.id.toString()))
        append("""<div class="edit"><button type="button" data-act="played" data-page="$page" data-played="${game.id}">Played</button>
            <span class="msg" role="status"></span></div>""")
        append("""<button class="quiet" data-dismiss="${game.id}">Not interested</button></div></template>""")
    }

    private fun poster(game: Discovery) = buildString {
        append("""<span class="pick-cover" aria-hidden="true">""").append(esc(Html.monogram(game.info.name)))
        game.choice.cover?.let { append("""<img src="${esc(it.src)}" alt=""${Html.imgAttrs(Html.ON_ERROR_DROP)}>""") }
        append("</span>")
    }

    const val CSS = """
.dismissed summary svg{margin-left:auto;color:var(--muted)}
.dismissed[open] summary svg{transform:rotate(180deg)}
.dismissed>div{display:flex;align-items:center;gap:10px;justify-content:space-between;border-top:1px solid var(--border);font-size:.9rem;padding:4px 0}
.dismissed button{background:none;border:0;color:var(--accent);padding:0 4px 0 10px;min-height:44px;font-size:.84rem}
.dismissed button:hover{text-decoration:underline}
#chart-period{flex:0 1 auto;font-size:.85rem;font-weight:500}
#discover button[data-open]:hover b{color:var(--accent)}
#discover .discover-strip button{min-width:0;overflow-wrap:anywhere}
#discover h3{font-size:1.2rem;margin:24px 0 12px;justify-content:space-between;flex-wrap:wrap}
#discover .spotlight{position:relative;isolation:isolate;overflow:hidden;border-radius:18px;color:white;background:linear-gradient(135deg,#5e4998,#17132b)}
/* Every slide shares one grid cell, so the carousel keeps the tallest slide's height while browsing. */
#discover .spotlights{position:relative;user-select:none;-webkit-user-select:none}
.spotlights>div:first-child{display:grid}
#discover .spotlights .spotlight{grid-area:1/1;touch-action:pan-y pinch-zoom}
#discover .spotlights .spotlight[hidden]{display:block!important;visibility:hidden}
.spotlight>img,.spotlight:before{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.spotlight:before{content:"";background:linear-gradient(90deg,#0c0918f5,#0c0918b8 52%,#0c091822);z-index:-1}
.spotlight>div{padding:clamp(20px,4vw,44px);max-width:620px}
.spotlight strong{color:#d4caff;text-transform:uppercase;letter-spacing:1.6px;font-size:.75rem}
#discover .spotlight h3{font-size:clamp(1.9rem,4vw,3rem);line-height:1.1;letter-spacing:-1px;margin:12px 0}
.spotlight .synopsis{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:3;overflow:hidden}
.spotlight button{border-radius:24px;padding:9px 14px;background:#bbaaff;color:#150e27;border-color:transparent}
.spotlight button[data-open]{background:#151326a8;color:white;border-color:#ffffff66}
.discover-strip{display:flex;gap:var(--poster-gap);overflow-x:auto;scroll-snap-type:x proximity;padding:4px}
#discover button[data-open]:not(.spotlight button){color:inherit;background:none;border:0;text-align:left;padding:0}
.discover-strip button{flex:0 0 clamp(116px,30vw,158px);scroll-snap-align:start;display:flex;flex-direction:column;gap:4px}
.pick-cover{display:grid;place-items:center;position:relative;overflow:hidden;color:white;font-size:1.6rem;font-weight:700}
span.pick-cover{background:linear-gradient(145deg,#7153c1,#36256b)}
.pick-cover img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.discover-strip .pick-cover,.discover-chart .pick-cover{width:100%;aspect-ratio:var(--poster-ratio);border-radius:var(--poster-radius);margin-bottom:4px}
.discover-strip small{color:var(--muted);font-weight:400;font-size:.8rem}
.discover-chart:not([hidden]){display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,300px),1fr));gap:0 24px;margin-top:8px}
#discover .discover-chart button[data-open]{display:flex;align-items:center;gap:var(--row-gap);padding:var(--row-pad) 0;border-top:1px solid var(--border)}
.discover-chart em{color:var(--accent);font-size:1.1rem;min-width:40px}
.discover-chart .pick-cover{flex:none;font-size:.82rem;width:var(--thumb-width);margin:0;border-radius:var(--thumb-radius)}
.discover-chart small{margin-left:auto;color:var(--ok);white-space:nowrap}
#pick-dialog{color:var(--text);background:var(--surface);border:0;border-radius:22px;width:min(94%,540px);padding:0;overflow:hidden;box-shadow:0 24px 90px #0007}
#pick-dialog::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#pick-dialog form{position:absolute;top:12px;right:12px;z-index:2}
#pick-dialog form button{width:40px;height:40px;display:grid;place-items:center;background:var(--raised);color:var(--text);border:1px solid var(--border);border-radius:50%;padding:0}
#pick-dialog>div{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.pick-scroll{overflow:auto;overscroll-behavior:contain}
.pick-art{position:relative;isolation:isolate;overflow:hidden;background:radial-gradient(ellipse at top left,#57448c,#151027 80%);color:white}
.pick-art>img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;z-index:-2}
.pick-art:after{content:"";position:absolute;inset:0;background:linear-gradient(transparent 12%,#09071385 44%,#090713f7);z-index:-1}
.pick-heading{display:flex;gap:16px;align-items:flex-end;padding:68px 20px 20px}
.pick-art>img+.pick-heading{padding-top:clamp(94px,24vw,136px)}
.pick-heading>.pick-cover{width:23%;aspect-ratio:264/374;object-fit:cover;border-radius:9px;box-shadow:0 3px 14px #0006;outline:1px solid #ffffff38;flex:none}
#pick-dialog h3{display:block;font-size:clamp(1.35rem,5.6vw,1.9rem);line-height:1.09;letter-spacing:-.55px;margin:5px 0 7px;text-shadow:0 1px 6px #0008}
.pick-heading small,.pick-heading div>span{font-size:.81rem;line-height:1.4;display:block;text-shadow:0 1px 5px #000}
.pick-heading small{font-weight:650;color:#e0d8ff}
.pick-body{padding:18px 20px;line-height:1.55}
.pick-body p{margin:16px 0 0}
.pick-body a{display:inline-block;margin-top:14px;font-size:.86rem;text-decoration:none;font-weight:600}
.pick-meta,.pick-meta span{display:flex;gap:8px;align-items:center;flex-wrap:wrap;font-size:.81rem;font-weight:600}
.pick-meta:empty{display:none}
.pick-score{margin-right:6px}
.pick-score b{display:grid;place-items:center;width:39px;height:39px;font-size:.95rem;border-radius:50%;background:radial-gradient(closest-side,var(--surface) 81%,transparent 84%),conic-gradient(var(--accent) var(--score),var(--border) 0)}
.pick-platform{padding:5px 10px;border-radius:8px;background:var(--raised);color:var(--text)}
.pick-platform svg{width:15px;height:15px;fill:currentColor}.pick-platform .pw{width:22px}
.pick-reason{padding:12px 15px;margin-top:16px;border-radius:13px;background:var(--accent-bg);font-weight:600;font-size:.91rem}
.pick-reason strong{display:block;color:var(--accent);font-size:.72rem;letter-spacing:1.1px;text-transform:uppercase;margin-bottom:3px}
.pick-reason b{white-space:nowrap;color:var(--gold);margin-left:4px}
.pick-actions{flex:none;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;border-top:1px solid var(--border);padding:14px 18px}
#pick-dialog .edit{margin:0;display:grid}
#pick-dialog .edit button{background:var(--btn);color:var(--btnfg);width:100%;border:0;border-radius:24px;min-height:44px;padding:6px 8px}
#pick-dialog .msg:empty{display:none}
#pick-dialog [data-dismiss]{grid-column:1/-1;color:var(--muted);border:0;padding:8px;min-height:44px}
@media(max-width:380px){.pick-actions{padding:10px}.pick-actions button{font-size:.81rem}.pick-heading{gap:12px;padding-inline:16px}}
@media(max-width:540px){
 .spotlight>div{padding-top:106px}
 .spotlight:before{background:linear-gradient(0deg,#0c0918 5%,#0c0918cf 58%,transparent)}
}
@media print{#discover{display:none}}
"""
}
