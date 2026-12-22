// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.ZoneId

internal object RatingPrompt {
    data class Prompt(val key: KeyRef, val title: String, val art: ArtRef?, val milestone: String, val message: String, val rating: Int = 0)

    // Only send the most recent candidate for each milestone. The browser remembers dismissals.
    fun candidates(
        data: ReportData, recent: List<ContinuePlaying.Entry>, historical: List<PlayedChoice>,
        zone: ZoneId, totals: Map<Int, List<ReportTotal>>,
    ): List<Prompt> {
        val today = Weeks.today(data.now, zone)
        var completed: Prompt? = null
        var latest = java.time.Instant.MIN
        fun finish(story: StoryBrief?, manual: String?, key: KeyRef, title: String, art: ArtRef?, rating: Int) {
            if (story?.state != StoryState.FINISHED) return
            val date = story.finishedAt ?: manual?.takeIf { story.manual } ?: return
            val day = StoryView.day(date, zone) ?: return
            if (day !in today.minusDays(1)..today) return
            val at = Html.parseInstant(date) ?: day.atStartOfDay(zone).toInstant()
            if (at > data.now || at <= latest) return
            latest = at
            val question = when (rating) {
                0 -> "How was it?"
                1 -> "Still 1 star?"
                else -> "Still $rating stars?"
            }
            completed = Prompt(key, title, art, "completed-$date", "Just completed · $question", rating)
        }
        for (game in data.games) {
            val story = data.story[game.id] ?: continue
            val manual = game.keys.mapNotNull { data.recentManualFinishes[it.ref] }.maxOrNull()
            finish(story, manual, GameKey.linkKey(game) ?: continue, game.name, data.art[game.id]?.tile, data.gamePrefs[game.id]?.rating ?: 0)
        }
        for (entry in historical) {
            val key = entry.pageKey
            finish(data.playedCompletions[key], data.recentManualFinishes[key], key, entry.title,
                entry.coverId?.let(IgdbCover::ref), data.playedPrefs[key]?.rating ?: 0)
        }
        var favourite: Prompt? = null
        var rate: Prompt? = null
        for ((game, last) in recent) {
            val prefs = data.gamePrefs[game.id]
            if (last == null || (prefs?.rating ?: 0) != 0) continue
            val times = totals[game.id].orEmpty()
            val minutes = times.sumOf { (it.lifetimeMinutes ?: 0) + it.trackedMinutes }
            if (minutes <= 600) continue
            val askFavourite = minutes >= 6000 && prefs?.favourite != true
            if (rate != null && !askFavourite) continue
            val key = GameKey.linkKey(game) ?: continue
            val time = Fmt.minutes(minutes, times.any { it.lifetimeAtLeast }).replace(" ", "")
            val art = data.art[game.id]?.tile
            if (askFavourite)
                favourite = Prompt(key, game.name, art, "100h", "$time played · A favourite?")
            if (rate == null) rate = Prompt(key, game.name, art, "10h", "$time played · How was it?")
            if (favourite != null) break
        }
        return listOfNotNull(completed, favourite, rate)
    }

    fun render(sb: StringBuilder, p: Prompt) {
        sb.append("""<aside class="rating-prompt" hidden data-key="${esc(Html.keyStr(p.key))}" data-game="${GameKey.href(p.key)}" data-milestone="${esc(p.milestone)}" aria-label="${esc(p.title)}">
            <div class="prompt-title">""")
        Html.tile(sb, p.title, "", art = p.art)
        sb.append("""<div><strong>${esc(p.title)}</strong><small role="status">${esc(p.message)}</small></div>
            <button aria-label="Dismiss"><svg aria-hidden="true" viewBox="0 0 24 24"><path d="M5 5l14 14M19 5 5 19"/></svg></button></div>
            <div class="prompt-actions">""")
        if (p.milestone == "100h") {
            sb.append("""<button data-pref="favourite" value="1" aria-pressed="false"><span>${GameHeader.heart}</span>Add to favourites</button>""")
        } else for (n in 1..5) {
            sb.append("""<button data-pref="rating" value="$n" aria-label="Rate $n out of 5" aria-pressed="${n <= p.rating}">${GameHeader.star}</button>""")
        }
        sb.append("</div></aside>")
    }

    const val CSS = GameHeader.PREFERENCE_CSS + """
.rating-prompt{position:fixed;z-index:20;bottom:calc(84px + env(safe-area-inset-bottom));left:50%;transform:translateX(-50%);width:min(92%,420px);padding:12px 14px 7px;border-radius:21px;background:var(--raised);border:1px solid var(--border);box-shadow:0 5px 20px #0003;text-align:center}
.prompt-title,.prompt-actions,.rating-prompt button{display:flex;align-items:center;justify-content:center;gap:8px}
.prompt-title>div,.prompt-actions button{flex:1;min-width:0}
.prompt-title strong{display:block;white-space:nowrap;text-overflow:ellipsis;overflow:hidden;font-size:16px}
.prompt-title small{display:block;color:var(--muted);font-size:13px}
.rating-prompt button{background:none;border:0;padding:0;color:var(--muted);height:44px}
.prompt-title .tile,.prompt-title button{width:40px;height:40px}
.prompt-actions{margin-top:9px;border-top:1px solid var(--border);padding-top:4px;gap:0}
.rating-prompt svg{width:24px;height:24px;fill:none;stroke:currentColor;stroke-linejoin:round;stroke-linecap:round;stroke-width:2}
.prompt-title svg{width:18px;height:18px}
.prompt-actions button:only-child{color:#a42159}
@media(prefers-color-scheme:dark){.prompt-actions button:only-child{color:#ffb2cc}}
.prompt-actions button:only-child svg{width:20px;height:20px}
.prompt-actions button,.prompt-actions button>span{position:relative}
.prompt-actions button>span{display:flex;align-items:center;justify-content:center}
.prompt-actions button:disabled{opacity:1}
.prompt-actions [data-pref=rating][aria-pressed=true]{color:var(--gold)}
@media(prefers-color-scheme:dark){
 .prompt-actions [data-pref=rating][aria-pressed=true]{color:#ffce68}
 .prompt-actions [data-pref=favourite][aria-pressed=true]{color:#fc8198}
}
.prompt-actions [aria-pressed=true] svg{fill:currentColor}
@media(hover:hover){.prompt-actions button:hover{background:var(--accent-bg)}}
@media print{.rating-prompt{display:none}}
body:has(input:focus,textarea:focus,select:focus) .rating-prompt{display:none}
"""
}
