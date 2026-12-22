//! `report/RatingPrompt.kt`: the small prompt asking to rate a game just completed, or one played over 10 (or 100)
//! hours. Only the most recent candidate per milestone is sent; the browser remembers dismissals.

use std::collections::BTreeMap;
use std::sync::LazyLock;

use super::art_view::{ArtRef, igdb_cover};
use super::continue_playing::Entry;
use super::html::{self, Push, esc};
use super::played_choice::PlayedChoice;
use super::report_data::{KeyRef, ReportData, ReportTotal, StoryBrief, fmt, weeks};
use super::{game_header, game_key, story_view};
use crate::ach::story_results::StoryState;
use crate::zone::{Instant, LocalDate, Zone};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Prompt {
    pub key: KeyRef,
    pub title: String,
    pub art: Option<ArtRef>,
    pub milestone: String,
    pub message: String,
    pub rating: i32,
}

/// The first moment of `day` in `zone` (`atStartOfDay(zone).toInstant()`; after a gap, its end).
pub fn start_of_day(day: LocalDate, zone: &Zone) -> Instant {
    let civil = jiff::civil::date(day.year as i16, day.month as i8, day.day as i8);
    let z = civil.to_zoned_datetime(zone.tz().clone()).expect("a day in range");
    Instant::of_epoch_second(z.timestamp().as_second())
}

pub fn candidates(
    data: &ReportData,
    recent: &[Entry],
    historical: &[PlayedChoice],
    zone: &Zone,
    totals: &BTreeMap<i32, Vec<ReportTotal>>,
) -> Vec<Prompt> {
    let today = weeks::today(data.now, zone);
    let mut completed: Option<Prompt> = None;
    let mut latest: Option<Instant> = None;
    let mut finish = |story: Option<&StoryBrief>,
                      manual: Option<&str>,
                      key: KeyRef,
                      title: &str,
                      art: Option<ArtRef>,
                      rating: i32| {
        let Some(story) = story.filter(|s| s.state == StoryState::Finished) else {
            return;
        };
        let Some(date) = story.finished_at.as_deref().or(manual.filter(|_| story.manual)) else {
            return;
        };
        let Some(day) = story_view::day(Some(date), zone) else {
            return;
        };
        if day < today.plus_days(-1) || day > today {
            return;
        }
        let at = Instant::parse(date).unwrap_or_else(|| start_of_day(day, zone));
        if at > data.now || latest.is_some_and(|l| at <= l) {
            return;
        }
        latest = Some(at);
        let question = match rating {
            0 => "How was it?".to_string(),
            1 => "Still 1 star?".to_string(),
            _ => format!("Still {rating} stars?"),
        };
        completed = Some(Prompt {
            key,
            title: title.into(),
            art,
            milestone: format!("completed-{date}"),
            message: format!("Just completed · {question}"),
            rating,
        });
    };
    for game in &data.games {
        let Some(story) = data.story.get(&game.id) else {
            continue;
        };
        let manual = game
            .keys
            .iter()
            .filter_map(|k| data.recent_manual_finishes.get(&k.key_ref()))
            .max_by(|a, b| crate::text::cmp_utf16(a, b));
        let Some(key) = game_key::link_key(game) else { continue };
        let rating = data.game_prefs.get(&game.id).map_or(0, |p| p.rating);
        finish(
            Some(story),
            manual.map(String::as_str),
            key,
            &game.name,
            data.art.get(&game.id).and_then(|a| a.tile()).cloned(),
            rating,
        );
    }
    for entry in historical {
        let key = entry.page_key();
        let art = entry.cover_id.as_deref().map(igdb_cover::art_ref);
        let rating = data.played_prefs.get(&key).map_or(0, |p| p.rating);
        finish(
            data.played_completions.get(&key),
            data.recent_manual_finishes.get(&key).map(String::as_str),
            key.clone(),
            &entry.title,
            art,
            rating,
        );
    }
    let mut favourite: Option<Prompt> = None;
    let mut rate: Option<Prompt> = None;
    for e in recent {
        let game = e.game;
        let prefs = data.game_prefs.get(&game.id);
        if e.last.is_none() || prefs.map_or(0, |p| p.rating) != 0 {
            continue;
        }
        let times: &[ReportTotal] = totals.get(&game.id).map_or(&[], Vec::as_slice);
        let minutes: i32 = times
            .iter()
            .map(|t| t.lifetime_minutes.unwrap_or(0) + t.tracked_minutes)
            .sum();
        if minutes <= 600 {
            continue;
        }
        let ask_favourite = minutes >= 6000 && !prefs.is_some_and(|p| p.favourite);
        if rate.is_some() && !ask_favourite {
            continue;
        }
        let Some(key) = game_key::link_key(game) else { continue };
        let time = fmt::minutes_at_least(minutes, times.iter().any(|t| t.lifetime_at_least)).replace(' ', "");
        let art = data.art.get(&game.id).and_then(|a| a.tile()).cloned();
        let prompt = |milestone: &str, message: String| Prompt {
            key: key.clone(),
            title: game.name.clone(),
            art: art.clone(),
            milestone: milestone.into(),
            message,
            rating: 0,
        };
        if ask_favourite {
            favourite = Some(prompt("100h", format!("{time} played · A favourite?")));
        }
        if rate.is_none() {
            rate = Some(prompt("10h", format!("{time} played · How was it?")));
        }
        if favourite.is_some() {
            break;
        }
    }
    [completed, favourite, rate].into_iter().flatten().collect()
}

pub fn render(sb: &mut String, p: &Prompt) {
    let key = esc(&html::key_str(&p.key));
    let href = game_key::href(&p.key);
    let milestone = esc(&p.milestone);
    let title = esc(&p.title);
    sb.a([
        r#"<aside class="rating-prompt" hidden data-key=""#,
        &key,
        r#"" data-game=""#,
        &href,
        r#"" data-milestone=""#,
        &milestone,
        r#"" aria-label=""#,
        &title,
        r#"">
            <div class="prompt-title">"#,
    ]
    .concat());
    html::tile(sb, &p.title, "", false, p.art.as_ref(), None);
    let message = esc(&p.message);
    sb.a([r#"<div><strong>"#, &title, r#"</strong><small role="status">"#, &message, r#"</small></div>
            <button aria-label="Dismiss"><svg aria-hidden="true" viewBox="0 0 24 24"><path d="M5 5l14 14M19 5 5 19"/></svg></button></div>
            <div class="prompt-actions">"#].concat());
    if p.milestone == "100h" {
        sb.a(format!(
            r#"<button data-pref="favourite" value="1" aria-pressed="false"><span>{}</span>Add to favourites</button>"#,
            *game_header::HEART
        ));
    } else {
        for n in 1..=5 {
            sb.a(format!(
                r#"<button data-pref="rating" value="{n}" aria-label="Rate {n} out of 5" aria-pressed="{}">{}</button>"#,
                n <= p.rating,
                *game_header::STAR
            ));
        }
    }
    sb.a("</div></aside>");
}

pub static CSS: LazyLock<String> = LazyLock::new(|| {
    [game_header::PREFERENCE_CSS, r#"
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
"#].concat()
});
