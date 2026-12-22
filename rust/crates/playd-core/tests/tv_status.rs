//! TvStatusTest.kt.
use playd_core::report::{
    report_data::{ReportData, ReportDay, ReportGame, ReportSource, fmt},
    tv_status::{State, TvStatus, day_letter, trend},
};
use playd_core::zone::{Instant, Zone};
fn status(rows: &[(i32, u8, i32, bool)], sources: Vec<ReportSource>) -> TvStatus {
    let data = ReportData {
        now: Instant::parse("2026-12-16T12:00:00Z").unwrap(),
        games: vec![ReportGame::new(1, "Alpha", vec![]), ReportGame::new(2, "Beta", vec![])],
        days: rows
            .iter()
            .map(|&(game_id, d, minutes, known)| ReportDay {
                game_id,
                platform: "steam".into(),
                date: format!("2026-12-{d:02}"),
                minutes,
                known,
                basis: "delta".into(),
            })
            .collect(),
        sources,
        ..Default::default()
    };
    TvStatus::from(&data, &Zone::london())
}
#[test]
fn compares_weeks_and_names_the_top_game() {
    let s = status(
        &[
            (1, 14, 60, true),
            (2, 15, 25, true),
            (1, 16, 10, true),
            (1, 13, 500, true),
        ],
        vec![],
    );
    assert_eq!((s.week_minutes, s.delta_minutes), (95, -405));
    assert_eq!(s.comparison, "vs last week");
    assert_eq!(trend(s.delta_minutes), "↘ 6 h 45 m");
    assert_eq!(s.top_game.as_deref(), Some("Alpha"));
    assert_eq!(s.top_minutes, 70);
    assert_eq!(s.top_time, "1 h 10 m");
    assert_eq!((s.games, s.days_played, s.today_index), (2, 3, 2));
    assert_eq!(s.per_day, [60, 25, 10, 0, 0, 0, 0]);
    assert_eq!(day_letter(s.today_index), "W");
    let mixed = status(&[(2, 14, 25, true), (1, 15, 25, true), (2, 16, 0, false)], vec![]);
    assert_eq!(mixed.top_game.as_deref(), Some("Beta"));
    assert_eq!(mixed.top_time, "25 m + ?");
}
#[test]
fn empty_and_unknown_weeks() {
    let s = status(&[(2, 8, 0, false)], vec![]);
    assert_eq!(s.top_game, None);
    assert_eq!(s.comparison, "0 games");
    assert_eq!(s.days_played, 0);
    assert_eq!(s.per_day, [0; 7]);
    assert_eq!(trend(0), "");
    let s = status(&[(1, 14, 0, false), (1, 15, 0, true), (2, 16, 0, false)], vec![]);
    assert_eq!(s.top_game.as_deref(), Some("Beta"));
    assert_eq!(s.top_time, "Time unknown");
    assert_eq!((s.games, s.days_played), (2, 3));
    assert_eq!(s.comparison, "2 games");
}
fn source(name: &str, ok: Option<bool>) -> ReportSource {
    ReportSource {
        name: name.into(),
        last_ok: None,
        last_run_at: None,
        last_run_ok: ok,
        error: None,
        last_count: None,
    }
}
#[test]
fn failures_first_in_source_order() {
    let s = status(
        &[],
        vec![
            source("steam", Some(true)),
            source("psn", Some(false)),
            source("xbox", None),
            source("nintendo", Some(false)),
            source("derive", Some(true)),
        ],
    );
    assert_eq!(
        s.sources.into_iter().map(|s| s.label).collect::<Vec<_>>(),
        ["psn", "nintendo", "steam", "xbox", "derive"].map(fmt::source)
    );
}
#[test]
fn report_wording_and_attention() {
    let waiting = status(&[], vec![source("steam", None)]);
    assert_eq!(waiting.state, State::Waiting);
    assert_eq!(waiting.updated, "No data collected yet");
    assert_eq!(waiting.sources[0].pill, "not run yet");
    assert_eq!(waiting.sources[0].detail, "Last good run: never");
    let phone = ReportSource {
        last_ok: Some("2026-12-16T11:55:00Z".into()),
        last_count: Some(3),
        ..source("android", Some(true))
    };
    assert_eq!(status(&[], vec![phone.clone()]).state, State::Ready);
    let psn = ReportSource {
        last_ok: Some("2026-12-15T09:00:00Z".into()),
        last_run_at: Some("2026-12-16T11:00:00Z".into()),
        error: Some("PSN needs a new NPSSO".into()),
        ..source("psn", Some(false))
    };
    let s = status(&[], vec![phone, psn]);
    assert_eq!(s.state, State::Warning);
    assert_eq!(s.attention(), 1);
    assert_eq!(s.updated, "Updated 5 minutes ago");
    let psn = &s.sources[0];
    let phone = &s.sources[1];
    assert_eq!(phone.label, "Android phone");
    assert_eq!(phone.detail, "Last send: Wed 16 Dec 11:55 (3 new)");
    assert_eq!(psn.pill, "needs attention");
    assert_eq!(
        psn.error.as_deref(),
        Some("Failed Wed 16 Dec 11:00: PSN needs a new NPSSO")
    );
    assert_eq!(
        psn.fix.as_deref(),
        Some("Sign in at playstation.com, get a new NPSSO, then save it in Settings, Accounts and keys.")
    );
}
