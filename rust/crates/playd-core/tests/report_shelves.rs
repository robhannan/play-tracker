//! ContinuePlayingTest, LibrarySpotlightTest and RatingPromptTest from the Kotlin report.
mod report;

use playd_core::ach::{
    row::AchRow,
    story_results::StoryState::{Finished, NotFinished},
};
use playd_core::report::{
    art_view::{ArtRef, GameArt},
    continue_playing::{self, ContinueChoice},
    game_key,
    library_spotlight::{self, Pick},
    played_choice::PlayedChoice,
    rating_prompt::{self, Prompt},
    report_data::{HeatPlay, ReportData, ReportTotal, StoryBrief},
    want_to_play::WantToPlay,
};
use playd_core::{
    derive,
    model::Observation,
    prefs::GamePrefs,
    zone::{LocalDate, Zone},
};
use report::*;
use std::collections::{BTreeMap, BTreeSet};

fn games(now: &str, n: i32, name: &str) -> ReportData {
    let mut d = data(at(now));
    d.games = (1..=n)
        .map(|i| game(i, &format!("{name} {i}"), vec![key("steam", &i.to_string())]))
        .collect();
    d
}

fn prefs(rating: i32, favourite: bool) -> GamePrefs {
    GamePrefs {
        rating,
        favourite,
        ..Default::default()
    }
}

fn totals(d: &ReportData) -> BTreeMap<i32, Vec<ReportTotal>> {
    let mut by_game = BTreeMap::new();
    for t in &d.totals {
        by_game.entry(t.game_id).or_insert_with(Vec::new).push(t.clone());
    }
    by_game
}

fn lifetime(id: i32, minutes: i32) -> ReportTotal {
    total(id, "steam", Some(minutes), 0, None, None, None)
}

fn shelf() -> ReportData {
    let mut d = games("2026-12-18T18:00:00Z", 10, "Game");
    d.games[3].manual_perfect = true;
    d.days = vec![day(3, "steam", "2026-12-16", 30, true)];
    d.sessions = vec![
        session(
            Some(1),
            "steam",
            "2026-12-18T09:00:00Z",
            Some("2026-12-18T10:00:00Z"),
            "exact",
        ),
        session(Some(2), "steam", "2026-12-18T11:00:00Z", None, "exact"),
    ];
    d.totals = (1..=10).map(|i| lifetime(i, if i == 7 { 0 } else { 10 })).collect();
    d.ach.insert(5, vec![AchRow::new("steam", "5", 3, Some(3))]);
    d.story.insert(6, StoryBrief::new(Finished, None, false));
    d.story.insert(8, StoryBrief::new(NotFinished, None, false));
    d.reported_last.insert(8, date("2026-12-17"));
    let art = |src: &str, width, height| {
        Some(ArtRef {
            src: src.into(),
            width,
            height,
            large: None,
        })
    };
    d.art.insert(
        1,
        GameArt {
            landscape: art("grid.jpg", 920, 430),
            backdrop: art("hero.jpg", 1920, 620),
            platform_backdrop: art("platform.jpg", 460, 215),
            ..Default::default()
        },
    );
    d.game_prefs.insert(2, prefs(4, true));
    d.wanted_games = vec![WantToPlay::new("Game 1"), WantToPlay::new("Unplayed")];
    d
}

#[test]
fn ranks_by_play_and_keeps_completed_games_but_not_zero_time_ones() {
    let d = shelf();
    let ranked = continue_playing::ranked(&d, &Zone::utc());
    assert_eq!(
        ranked.iter().map(|e| e.game.id).collect::<Vec<_>>(),
        [2, 1, 8, 3, 10, 4, 5, 6, 9]
    );
    assert_eq!(ranked.last().unwrap().last, None);
}

#[test]
fn summary_shows_stats_before_both_shelves_and_counts_distinct_recent_days() {
    let h = render(&shelf(), "csrf");
    let recent = h.find(r#"<section id="continue">"#).unwrap();
    let start = h.find(r#"<section id="want">"#).unwrap();
    let stats = h.find(r#"<div class="hero">"#).unwrap();
    let breakdown = h.find(r#"<details class="breakdown">"#).unwrap();
    assert!(stats < recent && recent < breakdown && breakdown < start);
    let s = &h[recent..start];
    assert!(s.contains(r#"</section><details class="breakdown">"#));
    let hero = s.find("hero.jpg").unwrap();
    assert!(s.find("grid.jpg").unwrap() < hero && hero < s.find("platform.jpg").unwrap());
    assert!(before(after(&h, "data-plays=\"[["), "]").ends_with(",null,true,4"));
    for part in [
        r#"class="play-strip landscape" "#,
        "/v1/want/search",
        "/v1/continue",
        r#"class="play-strip posters" "#,
        r#"aria-controls="want-search">+ Add"#,
        "Played 1 of 7 days",
        r#"<details class="play-actions">"#,
    ] {
        assert!(h.contains(part), "{part}");
    }
}

#[test]
fn shelves_and_search_reuse_the_delayed_reload_animation() {
    let h = render(&shelf(), "csrf");
    let dialog = before(after(&h, r#"<dialog id="reload" "#), "</dialog>");
    assert!(dialog.contains(r#"id="playd-loading" "#));
    assert!(dialog.contains("prefers-reduced-motion: no-preference"));
    for marker in ["data-plays=\"", r#"id="want-loading" "#] {
        assert!(before(after(&h, marker), "</div>").contains(r##"href="#playd-loading""##));
    }
    assert!(h.contains("#reload[open],.widget-loader{animation:playd-wait 200ms"));
}

#[test]
fn drop_and_restore_survive_backup_and_do_not_change_history_or_start_playing() {
    let mut d = shelf();
    let mut choice = ContinueChoice::parse_body(r#"{"game":"/game/steam%7C1","drop":true}"#).unwrap();
    let drop = choice.observation(d.now, "first");
    choice.drop = false;
    let rows = [drop, choice.observation(at("2026-12-18T18:00:01Z"), "second")];
    let mut restored = Observation::parse_array(&Observation::to_json_array(&rows).to_string(), false).unwrap();
    assert_eq!(
        continue_playing::dropped(&restored[..1]),
        [(kref("steam", "1"), d.now)].into()
    );
    restored.reverse();
    assert!(continue_playing::dropped(&restored).is_empty());
    assert_eq!(
        derive::run(&[], &mut |_| {}, &Zone::utc()),
        derive::run(&rows, &mut |_| {}, &Zone::utc())
    );
    assert!(render(&d, "csrf").contains(r#"<h2>Continue Playing</h2>"#));
    assert_eq!(continue_playing::ranked(&d, &Zone::utc()).len(), 9);
    d.dropped_keys.insert(kref("steam", "1"), d.now);
    let h = render(&d, "csrf");
    assert_eq!(continue_playing::ranked(&d, &Zone::utc()).len(), 8);
    assert!(!h.contains("continue-dropped") && !h.contains("Dropped ("));
    assert!(
        !continue_playing::ranked(&d, &Zone::utc())
            .iter()
            .any(|e| e.game.id == 1)
    );
    assert!(h.contains(r#"Start Playing <span class="sub">2"#));
    assert!(h.contains("Drop from Start Playing") && h.contains("<span>10 games</span>"));
}

#[test]
fn shows_only_the_ten_most_recent_games_and_refills_after_a_drop() {
    let mut d = games("2026-12-21T12:00:00Z", 12, "Game");
    d.days = (1..=12)
        .map(|i| day(i, "steam", &format!("2026-12-{:02}", i + 1), 30, true))
        .collect();
    let shown = |d: &ReportData| count(before(after(&render(d, "csrf"), "data-plays=\""), "\""), "[");
    // The outer array plus one per game.
    assert_eq!(shown(&d), 11);
    d.dropped_keys.insert(kref("steam", "12"), d.now);
    assert_eq!(shown(&d), 11);
    let ids: Vec<_> = continue_playing::ranked(&d, &Zone::utc())
        .iter()
        .map(|e| e.game.id)
        .collect();
    assert_eq!(ids[..10], [11, 10, 9, 8, 7, 6, 5, 4, 3, 2]);
}

#[test]
fn playing_a_dropped_game_again_brings_it_back() {
    let mut d = games("2026-12-21T12:00:00Z", 2, "Game");
    d.days = vec![
        day(1, "steam", "2026-12-20", 30, true),
        day(2, "steam", "2026-12-20", 30, true),
    ];
    let ids = |d: &ReportData| -> Vec<i32> {
        continue_playing::ranked(d, &Zone::utc())
            .iter()
            .map(|e| e.game.id)
            .collect()
    };
    d.dropped_keys.insert(kref("steam", "1"), at("2026-12-20T20:00:00Z"));
    assert_eq!(ids(&d), [2]);
    // A play day after the drop.
    d.days.push(day(1, "steam", "2026-12-21", 30, true));
    assert_eq!(ids(&d), [1, 2]);
    // The same day: only a session ending after the drop counts.
    d.days.pop();
    d.sessions = vec![session(
        Some(1),
        "steam",
        "2026-12-20T18:00:00Z",
        Some("2026-12-20T19:00:00Z"),
        "exact",
    )];
    assert_eq!(ids(&d), [2]);
    d.sessions = vec![session(
        Some(1),
        "steam",
        "2026-12-20T21:00:00Z",
        Some("2026-12-20T22:00:00Z"),
        "exact",
    )];
    assert_eq!(ids(&d), [1, 2]);
}

fn library() -> ReportData {
    games("2026-12-21T12:00:00Z", 4, "Game")
}

fn pick(d: &ReportData, day: LocalDate, home: Option<i32>) -> Option<Pick> {
    library_spotlight::slides(d, day, home, &[], &totals(d))
        .into_iter()
        .next()
}

// Pick does not implement PartialEq. Compare all six fields as Kotlin's data class does.
fn same_pick(a: &Pick, b: &Pick) -> bool {
    a.title == b.title
        && a.caption == b.caption
        && a.name == b.name
        && a.href == b.href
        && a.art == b.art
        && a.game == b.game
}

fn history(id: i32, minutes: i32) -> Vec<HeatPlay> {
    vec![HeatPlay {
        game_id: id,
        minutes,
        known: minutes > 0,
        imported: false,
        platform: String::new(),
    }]
}

#[test]
fn rotates_by_local_day_across_eligible_categories() {
    let mut d = library();
    let today = date("2026-12-21");
    d.day_games = Some(
        (0..4)
            .map(|i| (date("2025-12-21").plus_days(i), history(3, 20)))
            .collect(),
    );
    d.totals = vec![
        lifetime(1, 60),
        total(1, "ps5", Some(45), 0, None, None, None),
        lifetime(2, 90),
    ];
    d.game_prefs.insert(2, prefs(4, false));
    d.ach.insert(4, vec![AchRow::new("psn", "4", 9, Some(10))]);
    let picks: Vec<_> = (0..4).map(|i| pick(&d, today.plus_days(i), None).unwrap()).collect();
    let titles = ["Most played", "Personal favourite", "On this day", "Nearly there"];
    assert_eq!(picks.iter().map(|p| p.title.as_str()).collect::<Vec<_>>(), titles);
    assert_eq!(
        picks.iter().map(|p| p.game.as_ref().unwrap().id).collect::<Vec<_>>(),
        [1, 2, 3, 4]
    );
    assert_eq!(picks[0].caption, "1 h 45 m played in total");
    assert_eq!(picks[2].caption, "You played on 23 Dec 2025");
    assert_eq!(picks[3].caption, "1 trophy left on PlayStation");
    assert!(same_pick(&pick(&d, today, None).unwrap(), &picks[0]));
    let slides = library_spotlight::slides(&d, today, Some(1), &[], &totals(&d));
    assert_ne!(slides[0].game.as_ref().unwrap().id, 1);
    assert_eq!(
        slides.iter().map(|p| p.title.as_str()).collect::<BTreeSet<_>>(),
        titles.into()
    );
    let h = render(&d, "c");
    assert!(h.contains(r#"class="spotlight-dots" hidden"#));
    assert_eq!(count(&h, r#"class="library-spotlight">"#), 1);
    assert_eq!(count(&h, r#"class="library-spotlight" hidden>"#), 3);
    let mut single = library();
    single.totals.push(lifetime(1, 60));
    assert!(!render(&single, "c").contains(r#"id="spotlights""#));
}

#[test]
fn stable_order_and_fallback_when_home_has_the_only_pick() {
    let mut d = library();
    let today = date("2026-12-21");
    d.game_prefs = [(1, prefs(0, true)), (2, prefs(5, false)), (3, prefs(3, false))].into();
    let first = pick(&d, today, None).unwrap();
    d.games.reverse();
    assert!(same_pick(&first, &pick(&d, today, None).unwrap()));
    assert!(!same_pick(&first, &pick(&d, today.plus_days(1), None).unwrap()));
    let mut d = library();
    d.totals = vec![lifetime(1, 100), lifetime(2, 80)];
    assert_eq!(pick(&d, today, Some(1)).unwrap().game.unwrap().id, 1);
    d.totals = vec![total(1, "steam", None, 0, None, None, None), lifetime(2, 0)];
    d.game_prefs.insert(1, prefs(3, false));
    assert!(pick(&d, today, None).is_none());
}

#[test]
fn matching_dates_only_and_no_completed_lists() {
    let mut d = library();
    let leap = date("2024-02-29");
    d.day_games = Some(
        [leap, date("2023-02-28"), leap.plus_days(1)]
            .into_iter()
            .map(|day| (day, history(1, 0)))
            .collect(),
    );
    assert!(pick(&d, leap, None).is_none());
    d.older_play_dates.insert(2, date("2020-02-29"));
    assert_eq!(pick(&d, leap, None).unwrap().caption, "You played on 29 Feb 2020");
    let mut d = library();
    let close = AchRow::new("steam", "x", 98, Some(100));
    d.games[1].manual_perfect = true;
    d.ach
        .insert(1, vec![close.clone(), AchRow::new("psn", "y", 10, Some(10))]);
    d.ach.insert(2, vec![close.clone()]);
    d.ach.insert(
        3,
        vec![AchRow {
            earned: 89,
            ..close.clone()
        }],
    );
    d.ach.insert(4, vec![AchRow { total: None, ..close }]);
    assert!(pick(&d, date("2026-12-21"), None).is_none());
}

#[test]
fn historically_played_favourite_links_to_its_own_page() {
    let mut d = library();
    let past = PlayedChoice {
        igdb_id: 123,
        title: "Past game".into(),
        played: true,
        cover_id: None,
        platforms: vec![],
    };
    let key = past.page_key();
    d.played_prefs.insert(key.clone(), prefs(0, true));
    let today = date("2026-12-21");
    assert!(pick(&d, today, None).is_none());
    let slides = library_spotlight::slides(&d, today, None, &[past], &totals(&d));
    assert_eq!(slides.len(), 1);
    assert_eq!(slides[0].title, "Personal favourite");
    assert_eq!(slides[0].href, Some(game_key::href(&key)));
}

fn rating(times: &[(i32, i32)]) -> ReportData {
    let mut d = games("2026-12-20T15:00:00Z", 4, "Game &");
    d.totals = times
        .iter()
        .map(|&(id, m)| total(id, "steam", Some(m), 0, None, Some("2026-12-20"), None))
        .collect();
    d
}

fn prompts(d: &ReportData) -> Vec<Prompt> {
    let zone = Zone::utc();
    rating_prompt::candidates(d, &continue_playing::recent(d, &zone), &[], &zone, &totals(d))
}

fn milestones(d: &ReportData) -> Vec<String> {
    prompts(d).into_iter().map(|p| p.milestone).collect()
}

#[test]
fn thresholds_use_combined_minutes_and_require_known_play_order() {
    let mut d = rating(&[(1, 600)]);
    d.totals.push(lifetime(2, 6100));
    assert!(prompts(&d).is_empty());
    d.totals.pop();
    d.totals.push(total(1, "ps5", None, 1, None, None, None));
    assert_eq!(milestones(&d), ["10h"]);
    d.totals[0].lifetime_minutes = Some(5999);
    assert_eq!(milestones(&d), ["100h", "10h"]);
}

#[test]
fn most_recent_eligible_game_per_milestone_uses_session_times() {
    let mut d = rating(&[(1, 6001), (2, 601), (3, 8000), (4, 6100)]);
    d.game_prefs = [(3, prefs(2, false)), (4, prefs(0, true))].into();
    d.sessions = vec![
        session(Some(2), "steam", "2026-12-20T12:00:00Z", None, "exact"),
        session(Some(1), "steam", "2026-12-20T10:00:00Z", None, "exact"),
    ];
    assert_eq!(
        prompts(&d)
            .into_iter()
            .map(|p| p.key.source_game_id)
            .collect::<Vec<_>>(),
        ["1", "2"]
    );
    let mut d = rating(&[(1, 6100)]);
    d.game_prefs.insert(1, prefs(4, false));
    assert!(prompts(&d).is_empty());
    d.game_prefs.insert(1, prefs(0, true));
    assert_eq!(milestones(&d), ["10h"]);
}

#[test]
fn completion_comes_first_and_preserves_existing_rating() {
    let mut d = rating(&[(1, 6000), (2, 601)]);
    d.game_prefs.insert(3, prefs(4, false));
    d.story
        .insert(3, StoryBrief::new(Finished, Some("2026-12-19".into()), false));
    assert_eq!(milestones(&d), ["completed-2026-12-19", "100h", "10h"]);
    let h = render(&d, "csrf");
    let marker = r#"<aside class="rating-prompt" "#;
    assert!(before(&h, "</main>").contains(marker));
    let toast = before(after(&h, marker), "</aside>");
    assert!(toast.contains("Game &amp; 3") && toast.contains("Still 4 stars?"));
    assert_eq!(count(toast, r#"aria-pressed="true""#), 4);
    assert!(toast.contains("Rate 5 out of 5"));
    assert_eq!(count(toast, r#"data-pref="rating""#), 5);
    assert!(h.contains(r#"data-pref="favourite" value="1" aria-pressed="false"><span>"#));
    for js in [
        "function preferenceControls(buttons)",
        "display(pref, value, before)",
        "display(pref, before)",
    ] {
        assert!(script_has(&h, js), "{js}");
    }
}

#[test]
fn undated_manual_finish_needs_recent_decision_and_current_completion() {
    let mut d = rating(&[]);
    d.story.insert(1, StoryBrief::new(Finished, None, true));
    assert!(prompts(&d).is_empty());
    d.recent_manual_finishes.insert(kref("steam", "1"), d.now.iso());
    assert_eq!(prompts(&d).len(), 1);
    d.story.insert(1, StoryBrief::new(NotFinished, None, true));
    assert!(prompts(&d).is_empty());
    d.story
        .insert(1, StoryBrief::new(Finished, Some("2026-12-18".into()), true));
    assert!(prompts(&d).is_empty());
}

#[test]
fn start_playing_links_a_game_played_by_hand_to_its_played_page() {
    let mut d = games("2026-12-21T12:00:00Z", 1, "Game");
    let played = PlayedChoice {
        igdb_id: 7,
        title: "Old Game".into(),
        played: true,
        cover_id: None,
        platforms: vec![],
    };
    d.played_games = vec![played.clone()];
    d.wanted_games = vec![WantToPlay {
        igdb_id: Some(7),
        ..WantToPlay::new("Old Game")
    }];
    let h = render(&d, "csrf");
    assert!(h.contains(&format!(
        r#"href="{}">Old Game</a>"#,
        game_key::href(&played.page_key())
    )));
    d.played_games[0].played = false;
    let h = render(&d, "csrf");
    let saved = WantToPlay {
        igdb_id: Some(7),
        ..WantToPlay::new("Old Game")
    };
    assert!(h.contains(&format!(r#"href="{}">Old Game</a>"#, game_key::href(&saved.page_key()))));
}
