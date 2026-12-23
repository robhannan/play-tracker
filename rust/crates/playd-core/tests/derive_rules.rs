//! The derive rules the Kotlin unit tests pin (`android/core/src/test/.../DeriveTest.kt`, `SessionRowsTest.kt`), one Rust test
//! each, with the same names in snake case. The SQL half of `SessionRowsTest` is in `playd-db`'s tests.

use std::collections::{BTreeMap, BTreeSet};

use playd_core::derive::{self, AliasRow, DeriveResult, LifetimeRow, PlayDayRow, SessionRow};
use playd_core::json::{JsonObject, Value};
use playd_core::model::{Kind, Observation};
use playd_core::zone::{LocalDate, Zone};
use serde_json::json;

#[derive(Default)]
struct T {
    seq: usize,
    logs: Vec<String>,
}

fn obj(v: Value) -> JsonObject {
    v.as_object().expect("an object").clone()
}

fn n<T: Into<Value>>(v: Option<T>) -> Value {
    v.map_or(Value::Null, Into::into)
}

impl T {
    fn next(&mut self, p: &str) -> Option<String> {
        self.seq += 1;
        Some(format!("{p}{}", self.seq))
    }

    #[allow(clippy::too_many_arguments)]
    fn total_full(
        &mut self,
        src: &str,
        id: &str,
        title: Option<&str>,
        plat: &str,
        at: &str,
        minutes: Option<i32>,
        lp: Option<&str>,
        fp: Option<&str>,
        concept: Option<i64>,
    ) -> Observation {
        let mut p = obj(json!({"minutes": n(minutes), "last_played": n(lp), "first_played": n(fp)}));
        if let Some(c) = concept {
            p.insert("concept_id".into(), c.into());
        }
        Observation {
            source: src.into(),
            kind: Kind::Total,
            observed_at: at.into(),
            source_game_id: Some(id.into()),
            title: title.map(Into::into),
            platform: Some(plat.into()),
            payload: p,
            dedupe_key: self.next("t"),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn total(
        &mut self,
        src: &str,
        id: &str,
        title: &str,
        plat: &str,
        at: &str,
        minutes: Option<i32>,
        lp: Option<&str>,
    ) -> Observation {
        self.total_full(src, id, Some(title), plat, at, minutes, lp, None, None)
    }

    fn daily(&mut self, src: &str, id: &str, plat: &str, at: &str, date: &str, minutes: i32) -> Observation {
        Observation {
            source: src.into(),
            kind: Kind::Daily,
            observed_at: at.into(),
            source_game_id: Some(id.into()),
            title: Some("Daily Game".into()),
            platform: Some(plat.into()),
            payload: obj(json!({"date": date, "minutes": minutes})),
            dedupe_key: self.next("d"),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn session(
        &mut self,
        src: &str,
        id: &str,
        title: &str,
        plat: &str,
        at: &str,
        start: &str,
        end: Option<&str>,
        via: Option<&str>,
    ) -> Observation {
        let mut p = obj(json!({"start": start, "end": n(end)}));
        if let Some(v) = via {
            p.insert("via".into(), v.into());
        }
        Observation {
            source: src.into(),
            kind: Kind::Session,
            observed_at: at.into(),
            source_game_id: Some(id.into()),
            title: Some(title.into()),
            platform: Some(plat.into()),
            payload: p,
            dedupe_key: self.next("s"),
        }
    }

    fn alias(&mut self, at: &str, action: &str, a: (&str, &str), b: Option<(&str, &str)>) -> Observation {
        let k = |p: (&str, &str)| json!({"source": p.0, "source_game_id": p.1});
        let mut p = obj(json!({"action": action, "a": k(a)}));
        if let Some(b) = b {
            p.insert("b".into(), k(b));
        }
        Observation {
            source: "manual".into(),
            kind: Kind::Alias,
            observed_at: at.into(),
            source_game_id: None,
            title: None,
            platform: None,
            payload: p,
            dedupe_key: self.next("a"),
        }
    }

    fn imp(&mut self, title: &str, plat: &str, at: &str, minutes: Option<i32>) -> Observation {
        let id = format!("title:{}", title.to_lowercase().replace(' ', "-"));
        Observation {
            source: "import:switch-play-activity".into(),
            kind: Kind::Total,
            observed_at: at.into(),
            source_game_id: Some(id),
            title: Some(title.into()),
            platform: Some(plat.into()),
            payload: obj(json!({"minutes": n(minutes), "last_played": null, "first_played": null, "at_least": true})),
            dedupe_key: self.next("i"),
        }
    }

    fn gdpr(&mut self, id: &str, title: &str, date: &str, minutes: i32) -> Observation {
        Observation {
            source: "import:psn-gdpr".into(),
            kind: Kind::Daily,
            observed_at: "2026-12-16T12:00:00Z".into(),
            source_game_id: Some(id.into()),
            title: Some(title.into()),
            platform: Some("ps".into()),
            payload: obj(json!({"date": date, "minutes": minutes, "sessions": 1})),
            dedupe_key: self.next("g"),
        }
    }

    fn run(&mut self, list: &[Observation]) -> DeriveResult {
        let logs = &mut self.logs;
        derive::run(list, &mut |l| logs.push(l.to_string()), &Zone::london())
    }
}

fn quiet(list: &[Observation]) -> DeriveResult {
    derive::run(list, &mut |_| {}, &Zone::london())
}

fn days(r: &DeriveResult) -> Vec<(String, String, i32)> {
    r.play_days
        .iter()
        .map(|d| (d.platform.clone(), d.date.clone(), d.minutes))
        .collect()
}

fn dm(r: &DeriveResult) -> Vec<(String, i32)> {
    r.play_days.iter().map(|d| (d.date.clone(), d.minutes)).collect()
}

fn s3(p: &str, d: &str, m: i32) -> (String, String, i32) {
    (p.into(), d.into(), m)
}

fn s2(d: &str, m: i32) -> (String, i32) {
    (d.into(), m)
}

fn pd(game_id: i32, platform: &str, date: &str, minutes: i32, known: bool, basis: &str) -> PlayDayRow {
    PlayDayRow {
        game_id,
        platform: platform.into(),
        date: date.into(),
        minutes,
        minutes_known: known,
        basis: basis.into(),
    }
}

fn lt(
    game_id: i32,
    platform: &str,
    minutes: Option<i32>,
    fp: Option<&str>,
    as_of: &str,
    at_least: bool,
) -> LifetimeRow {
    LifetimeRow {
        game_id,
        platform: platform.into(),
        minutes,
        first_played: fp.map(Into::into),
        as_of: as_of.into(),
        at_least,
    }
}

fn hows(r: &DeriveResult) -> BTreeSet<String> {
    r.aliases.iter().map(|a| a.how.clone()).collect()
}

fn set(v: &[&str]) -> BTreeSet<String> {
    v.iter().map(|s| s.to_string()).collect()
}

#[test]
fn platform_tags_are_removed_from_the_game_but_kept_on_source_records_and_explicit_splits() {
    let mut t = T::default();
    let pc = t.total(
        "xbox",
        "1",
        "Halo 2 (PC)",
        "xbox",
        "2026-01-01T10:00:00Z",
        Some(45),
        None,
    );
    let other = t.total("steam", "2", "Halo 2", "steam", "2026-01-02T10:00:00Z", Some(30), None);
    assert_eq!(t.run(std::slice::from_ref(&pc)).games[0].name, "Halo 2");
    let merged = t.run(&[other.clone(), pc.clone()]);
    assert_eq!(merged.games.len(), 1);
    assert_eq!(merged.games[0].name, "Halo 2");
    assert_eq!(merged.aliases.len(), 2);
    assert_eq!(hows(&merged), set(&["exact", "name"]));
    assert_eq!(merged.lifetime.iter().map(|l| l.minutes.unwrap_or(0)).sum::<i32>(), 75);
    assert_eq!(pc.title.as_deref(), Some("Halo 2 (PC)"));
    let split = t.alias("2026-01-03T10:00:00Z", "split", ("xbox", "1"), None);
    let names: Vec<String> = t.run(&[pc, other, split]).games.into_iter().map(|g| g.name).collect();
    assert_eq!(names, ["Halo 2 (PC)", "Halo 2"]);
}

// ---- totals -> days ----

#[test]
fn first_sighting_is_lifetime_not_play() {
    let mut t = T::default();
    let o = t.total_full(
        "steam",
        "10",
        Some("Game A"),
        "steam",
        "2026-12-10T18:00:00Z",
        Some(600),
        Some("2026-12-09T20:00:00Z"),
        Some("2025-01-01T00:00:00Z"),
        None,
    );
    let r = t.run(&[o]);
    assert!(r.play_days.is_empty());
    assert_eq!(
        r.lifetime,
        [lt(
            1,
            "steam",
            Some(600),
            Some("2025-01-01T00:00:00Z"),
            "2026-12-10T18:00:00Z",
            false
        )]
    );
    assert_eq!(
        r.aliases,
        [AliasRow {
            source: "steam".into(),
            source_game_id: "10".into(),
            game_id: 1,
            how: "exact".into()
        }]
    );
}

#[test]
fn normal_hour_puts_the_delta_on_the_last_played_date() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "10",
            "Game A",
            "steam",
            "2026-12-10T18:00:00Z",
            Some(600),
            Some("2026-12-10T17:00:00Z"),
        ),
        t.total(
            "steam",
            "10",
            "Game A",
            "steam",
            "2026-12-10T19:00:00Z",
            Some(630),
            Some("2026-12-10T18:40:00Z"),
        ),
        t.total(
            "steam",
            "10",
            "Game A",
            "steam",
            "2026-12-10T20:00:00Z",
            Some(630),
            Some("2026-12-10T18:40:00Z"),
        ), // unchanged
    ];
    let r = t.run(&o);
    assert_eq!(r.play_days, [pd(1, "steam", "2026-12-10", 30, true, "delta")]);
    assert_eq!(r.lifetime[0].minutes, Some(600));
}

#[test]
fn two_days_without_runs_spread_evenly_and_the_sum_matches() {
    let mut t = T::default();
    let base = t.total(
        "psn",
        "A",
        "G",
        "ps5",
        "2026-12-10T20:00:00Z",
        Some(100),
        Some("2026-12-10T19:00:00Z"),
    );
    let e = t.total(
        "psn",
        "A",
        "G",
        "ps5",
        "2026-12-12T20:00:00Z",
        Some(190),
        Some("2026-12-12T19:30:00Z"),
    );
    let even = t.run(&[base.clone(), e]);
    assert_eq!(
        days(&even),
        [
            s3("ps5", "2026-12-10", 30),
            s3("ps5", "2026-12-11", 30),
            s3("ps5", "2026-12-12", 30)
        ]
    );
    let o = t.total(
        "psn",
        "A",
        "G",
        "ps5",
        "2026-12-12T20:00:00Z",
        Some(200),
        Some("2026-12-12T19:30:00Z"),
    );
    let odd = t.run(&[base.clone(), o]);
    assert_eq!(
        odd.play_days.iter().map(|d| d.minutes).collect::<Vec<_>>(),
        [33, 33, 34]
    ); // remainder to the latest dates
    assert_eq!(odd.play_days.iter().map(|d| d.minutes).sum::<i32>(), 100);
    let f = t.total(
        "psn",
        "A",
        "G",
        "ps5",
        "2026-12-12T20:00:00Z",
        Some(102),
        Some("2026-12-12T19:30:00Z"),
    );
    let few = t.run(&[base, f]);
    assert_eq!(dm(&few), [s2("2026-12-11", 1), s2("2026-12-12", 1)]); // no zero rows
}

#[test]
fn window_starts_at_the_previous_observation_not_an_old_last_played() {
    let mut t = T::default();
    let o = [
        t.total(
            "psn",
            "A",
            "G",
            "ps4",
            "2026-12-10T12:00:00Z",
            Some(100),
            Some("2019-04-02T21:00:00Z"),
        ),
        t.total(
            "psn",
            "A",
            "G",
            "ps4",
            "2026-12-11T22:00:00Z",
            Some(160),
            Some("2026-12-11T21:00:00Z"),
        ),
    ];
    assert_eq!(dm(&t.run(&o)), [s2("2026-12-10", 30), s2("2026-12-11", 30)]);
    let o2 = [
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T12:00:00Z",
            Some(100),
            Some("2026-12-05T21:00:00Z"),
        ),
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T13:00:00Z",
            Some(110),
            Some("2026-12-10T12:30:00Z"),
        ),
    ];
    assert_eq!(dm(&t.run(&o2)), [s2("2026-12-10", 10)]);
}

#[test]
fn a_stale_or_missing_last_played_dates_the_delta_by_the_snapshot_that_saw_it() {
    // Steam's hourly list has no last-played, so the source carries the old one forward: a session after a gap must not
    // land on the previous session's day (Super Battle Golf, 2026-12-22, went onto 2026-09-26), nor spread over the week
    // since the previous snapshot.
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "4069520",
            "G",
            "deck",
            "2026-12-15T18:12:31Z",
            Some(939),
            Some("2026-09-26T22:27:54Z"),
        ),
        t.total(
            "steam",
            "4069520",
            "G",
            "deck",
            "2026-12-22T21:18:43Z",
            Some(972),
            Some("2026-09-26T22:27:54Z"),
        ),
    ];
    assert_eq!(dm(&t.run(&o)), [s2("2026-12-22", 33)]);
    // No last-played at all: the same, not spread from a snapshot days earlier.
    let o2 = [
        t.total("steam", "204360", "H", "deck", "2026-12-15T21:18:43Z", Some(3), None),
        t.total("steam", "204360", "H", "deck", "2026-12-22T22:38:08Z", Some(63), None),
    ];
    assert_eq!(dm(&t.run(&o2)), [s2("2026-12-22", 60)]);
}

#[test]
fn total_corrected_downward_is_ignored_and_logged_then_growth_counts_from_the_lower_value() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T10:00:00Z",
            Some(100),
            Some("2026-12-10T09:00:00Z"),
        ),
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T11:00:00Z",
            Some(90),
            Some("2026-12-10T10:30:00Z"),
        ),
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T12:00:00Z",
            Some(95),
            Some("2026-12-10T11:30:00Z"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.play_days, [pd(1, "steam", "2026-12-10", 5, true, "delta")]);
    assert_eq!(t.logs.len(), 1);
    assert!(t.logs[0].starts_with("negative delta ignored"), "{}", t.logs[0]);
}

#[test]
fn dates_are_europe_london_local() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-07-01T23:10:00Z",
            Some(10),
            Some("2026-07-01T23:00:00Z"),
        ),
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-07-01T23:45:00Z",
            Some(40),
            Some("2026-07-01T23:30:00Z"),
        ),
    ];
    assert_eq!(dm(&t.run(&o)), [s2("2026-07-02", 30)]);
}

#[test]
fn steam_zero_minute_total_and_later_minutes() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-10T10:00:00Z",
            Some(0),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "steam",
            "1",
            "G",
            "steam",
            "2026-12-11T10:00:00Z",
            Some(25),
            Some("2026-12-11T09:00:00Z"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.lifetime[0].minutes, Some(0));
    assert_eq!(dm(&r), [s2("2026-12-10", 12), s2("2026-12-11", 13)]);
}

#[test]
fn unknown_minutes_give_marker_days_not_known() {
    let mut t = T::default();
    let o = [
        t.total(
            "xbox",
            "X",
            "Halo",
            "xbox",
            "2026-12-10T10:00:00Z",
            None,
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "xbox",
            "X",
            "Halo",
            "xbox",
            "2026-12-11T10:00:00Z",
            None,
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "xbox",
            "X",
            "Halo",
            "xbox",
            "2026-12-12T10:00:00Z",
            None,
            Some("2026-12-12T08:00:00Z"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.play_days, [pd(1, "xbox", "2026-12-12", 0, false, "delta")]);
    assert_eq!(r.lifetime[0].minutes, None);
}

#[test]
fn daily_observations_map_straight_and_the_latest_for_a_date_wins() {
    let mut t = T::default();
    let o = [
        t.daily("xbox", "X", "xbox", "2026-12-10T20:00:00Z", "2026-12-10", 40),
        t.daily("xbox", "X", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 55),
        t.daily("xbox", "X", "xbox", "2026-12-11T23:00:00Z", "2026-12-11", 20),
    ];
    assert_eq!(
        t.run(&o).play_days,
        [
            pd(1, "xbox", "2026-12-10", 55, true, "daily"),
            pd(1, "xbox", "2026-12-11", 20, true, "daily")
        ]
    );
}

#[test]
fn sessions_sum_by_start_date_and_open_ones_wait() {
    let mut t = T::default();
    let o = [
        t.session(
            "mac",
            "com.x",
            "Mac Game",
            "mac",
            "2026-12-10T19:00:00Z",
            "2026-12-10T18:00:00Z",
            Some("2026-12-10T18:30:00Z"),
            None,
        ),
        t.session(
            "mac",
            "com.x",
            "Mac Game",
            "mac",
            "2026-12-10T22:00:00Z",
            "2026-12-10T21:00:00Z",
            Some("2026-12-10T21:20:30Z"),
            None,
        ),
        t.session(
            "mac",
            "com.x",
            "Mac Game",
            "mac",
            "2026-12-10T23:00:00Z",
            "2026-12-10T23:30:00Z",
            Some("2026-12-11T00:30:00Z"),
            None,
        ),
        t.session(
            "mac",
            "com.x",
            "Mac Game",
            "mac",
            "2026-12-12T10:00:00Z",
            "2026-12-12T09:00:00Z",
            None,
            None,
        ),
    ];
    assert_eq!(
        t.run(&o).play_days,
        [pd(1, "mac", "2026-12-10", 30 + 21 + 60, true, "sessions")]
    ); // 20:30 rounds to 21
    let s = t.session(
        "mac",
        "com.x",
        "Mac Game",
        "mac",
        "2026-12-12T09:00:00Z",
        "2026-12-12T09:00:00Z",
        None,
        None,
    );
    let c = t.session(
        "mac",
        "com.x",
        "Mac Game",
        "mac",
        "2026-12-12T10:00:00Z",
        "2026-12-12T09:00:00Z",
        Some("2026-12-12T09:45:00Z"),
        None,
    );
    assert_eq!(t.run(&[c.clone(), s.clone()]).play_days[0].minutes, 45);
    assert_eq!(t.run(&[s, c]).play_days[0].minutes, 45);
}

#[test]
fn steam_mac_delta_is_superseded_by_mac_sessions_on_their_days_only() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "730",
            "Counter Game",
            "mac",
            "2026-12-10T10:00:00Z",
            Some(100),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "steam",
            "730",
            "Counter Game",
            "mac",
            "2026-12-12T22:00:00Z",
            Some(190),
            Some("2026-12-12T21:00:00Z"),
        ),
        t.session(
            "mac",
            "com.counter",
            "Counter Game",
            "mac",
            "2026-12-11T20:00:00Z",
            "2026-12-11T19:00:00Z",
            Some("2026-12-11T19:50:00Z"),
            Some("steam"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 1);
    assert_eq!(hows(&r), set(&["exact", "name"]));
    assert_eq!(
        r.play_days,
        [
            pd(1, "mac", "2026-12-10", 30, true, "delta"),
            pd(1, "mac", "2026-12-11", 50, true, "sessions"),
            pd(1, "mac", "2026-12-12", 30, true, "delta")
        ]
    );
}

#[test]
fn daily_beats_delta_and_sessions_beat_daily() {
    let mut t = T::default();
    let o = [
        t.total(
            "x",
            "1",
            "G",
            "xbox",
            "2026-12-10T10:00:00Z",
            Some(100),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "x",
            "1",
            "G",
            "xbox",
            "2026-12-10T12:00:00Z",
            Some(130),
            Some("2026-12-10T11:00:00Z"),
        ),
        t.daily("x", "1", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 33),
    ];
    assert_eq!(t.run(&o).play_days, [pd(1, "xbox", "2026-12-10", 33, true, "daily")]);
    let o2 = [
        t.daily("x", "1", "xbox", "2026-12-10T23:00:00Z", "2026-12-10", 33),
        t.session(
            "x",
            "1",
            "G",
            "xbox",
            "2026-12-10T23:00:00Z",
            "2026-12-10T20:00:00Z",
            Some("2026-12-10T20:40:00Z"),
            None,
        ),
    ];
    assert_eq!(
        t.run(&o2).play_days,
        [pd(1, "xbox", "2026-12-10", 40, true, "sessions")]
    );
}

// ---- one game across platforms ----

#[test]
fn one_steam_game_on_three_platforms_is_one_game_by_exact_id() {
    let mut t = T::default();
    let o = [
        t.total(
            "steam",
            "620",
            "Portal 2",
            "steam",
            "2026-12-10T10:00:00Z",
            Some(500),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "steam",
            "620",
            "Portal 2",
            "deck",
            "2026-12-10T10:00:00Z",
            Some(120),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "steam",
            "620",
            "Portal 2",
            "deck",
            "2026-12-10T12:00:00Z",
            Some(150),
            Some("2026-12-10T11:00:00Z"),
        ),
        t.total(
            "steam",
            "620",
            "Portal 2",
            "mac",
            "2026-12-10T10:00:00Z",
            Some(30),
            Some("2026-12-01T09:00:00Z"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 1);
    assert_eq!(r.games[0].name, "Portal 2");
    assert_eq!(
        r.aliases,
        [AliasRow {
            source: "steam".into(),
            source_game_id: "620".into(),
            game_id: 1,
            how: "exact".into()
        }]
    );
    assert_eq!(
        r.lifetime.iter().map(|l| l.platform.as_str()).collect::<Vec<_>>(),
        ["deck", "mac", "steam"]
    );
    assert_eq!(
        r.lifetime.iter().map(|l| l.minutes).collect::<Vec<_>>(),
        [Some(120), Some(30), Some(500)]
    );
    assert_eq!(days(&r), [s3("deck", "2026-12-10", 30)]);
}

#[test]
fn ps4_and_ps5_linked_by_concept_are_exact_even_with_different_names() {
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "CUSA1",
            Some("Space Thing"),
            "ps4",
            "2026-12-10T10:00:00Z",
            Some(600),
            Some("2026-12-01T09:00:00Z"),
            None,
            Some(77),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("Space Thing: Enhanced Edition"),
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
            None,
            Some(77),
        ),
        t.total_full(
            "psn",
            "CUSA9",
            Some("Space Thing"),
            "ps4",
            "2026-12-10T10:00:00Z",
            Some(10),
            Some("2026-12-09T09:00:00Z"),
            None,
            Some(77),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 1);
    assert_eq!(hows(&r), set(&["exact"]));
    assert_eq!(r.aliases.len(), 3);
    let m: BTreeMap<&str, Option<i32>> = r.lifetime.iter().map(|l| (l.platform.as_str(), l.minutes)).collect();
    assert_eq!(m, BTreeMap::from([("ps4", Some(610)), ("ps5", Some(60))])); // the two ps4 ids add up
}

#[test]
fn two_psn_ids_of_one_game_on_the_same_platform_add_up_on_a_day() {
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "CUSA1",
            Some("G"),
            "ps4",
            "2026-12-10T10:00:00Z",
            Some(100),
            Some("2026-12-09T09:00:00Z"),
            None,
            Some(5),
        ),
        t.total_full(
            "psn",
            "CUSA9",
            Some("G"),
            "ps4",
            "2026-12-10T10:00:00Z",
            Some(10),
            Some("2026-12-09T09:00:00Z"),
            None,
            Some(5),
        ),
        t.total_full(
            "psn",
            "CUSA1",
            Some("G"),
            "ps4",
            "2026-12-10T12:00:00Z",
            Some(120),
            Some("2026-12-10T11:00:00Z"),
            None,
            Some(5),
        ),
        t.total_full(
            "psn",
            "CUSA9",
            Some("G"),
            "ps4",
            "2026-12-10T12:00:00Z",
            Some(15),
            Some("2026-12-10T11:00:00Z"),
            None,
            Some(5),
        ),
    ];
    assert_eq!(days(&t.run(&o)), [s3("ps4", "2026-12-10", 25)]);
}

#[test]
fn same_name_on_ps5_and_switch2_merges_and_is_tagged_name() {
    let mut t = T::default();
    let o = [
        t.total(
            "psn",
            "PPSA2",
            "Cool Game™",
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "nintendo",
            "0100AB",
            "Cool Game",
            "switch2",
            "2026-12-10T11:00:00Z",
            Some(30),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "psn",
            "PPSA3",
            "Cool Game Remastered",
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(5),
            Some("2026-12-09T09:00:00Z"),
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 2);
    let how: BTreeMap<String, (i32, String)> = r
        .aliases
        .iter()
        .map(|a| (format!("{}/{}", a.source, a.source_game_id), (a.game_id, a.how.clone())))
        .collect();
    assert_eq!(how["psn/PPSA2"], (1, "exact".into()));
    assert_eq!(how["nintendo/0100AB"], (1, "name".into()));
    assert_eq!(how["psn/PPSA3"], (2, "exact".into()));
    assert_eq!(r.games[0].name, "Cool Game™"); // as the earliest source gave it
}

// ---- user decisions ----

fn name_merged(t: &mut T) -> Vec<Observation> {
    vec![
        t.total(
            "psn",
            "PPSA2",
            "Cool Game",
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "nintendo",
            "0100AB",
            "Cool Game",
            "switch2",
            "2026-12-10T11:00:00Z",
            Some(30),
            Some("2026-12-09T09:00:00Z"),
        ),
    ]
}

#[test]
fn a_user_split_overrides_the_name_merge_and_survives_rebuilds_and_new_data() {
    let mut t = T::default();
    let mut base = name_merged(&mut t);
    base.push(t.alias("2026-12-11T09:00:00Z", "split", ("nintendo", "0100AB"), None));
    let r1 = quiet(&base);
    assert_eq!(r1.games.len(), 2);
    let how: BTreeMap<String, String> = r1
        .aliases
        .iter()
        .map(|a| (format!("{}/{}", a.source, a.source_game_id), a.how.clone()))
        .collect();
    assert_eq!(
        how,
        BTreeMap::from([
            ("psn/PPSA2".into(), "exact".into()),
            ("nintendo/0100AB".into(), "user".into())
        ])
    );
    assert_ne!(r1.aliases[0].game_id, r1.aliases[1].game_id);
    assert_eq!(r1, quiet(&base)); // rebuild twice
    let rev: Vec<_> = base.iter().rev().cloned().collect();
    assert_eq!(r1, quiet(&rev));
    let mut more = base.clone();
    more.push(t.total(
        "nintendo",
        "0100AB",
        "Cool Game",
        "switch2",
        "2026-12-12T11:00:00Z",
        Some(50),
        Some("2026-12-12T10:00:00Z"),
    ));
    more.push(t.total(
        "psn",
        "PPSA2",
        "Cool Game",
        "ps5",
        "2026-12-12T11:00:00Z",
        Some(70),
        Some("2026-12-12T10:00:00Z"),
    ));
    let r2 = quiet(&more);
    assert_eq!(r2.games.len(), 2); // still split after new observations
    assert_eq!(
        r2.play_days.iter().map(|d| d.game_id).collect::<BTreeSet<_>>(),
        BTreeSet::from([1, 2])
    );
}

#[test]
fn a_user_merge_joins_different_names_and_a_later_split_undoes_it() {
    let mut t = T::default();
    let obs = vec![
        t.total(
            "steam",
            "1",
            "Foo",
            "steam",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
        ),
        t.total(
            "psn",
            "A",
            "Foo: The Game",
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
        ),
    ];
    assert_eq!(quiet(&obs).games.len(), 2);
    let merge = t.alias("2026-12-11T09:00:00Z", "merge", ("steam", "1"), Some(("psn", "A")));
    let merged = quiet(&[obs.clone(), vec![merge.clone()]].concat());
    assert_eq!(merged.games.len(), 1);
    assert_eq!(hows(&merged), set(&["user"]));
    let split = t.alias("2026-12-12T09:00:00Z", "split", ("psn", "A"), None);
    let undone = quiet(&[obs.clone(), vec![merge.clone(), split.clone()]].concat());
    assert_eq!(undone.games.len(), 2);
    // the latest word wins whatever the order they are given in
    assert_eq!(undone, quiet(&[obs.clone(), vec![split, merge]].concat()));
    // re-merging after the split joins them again
    let early_split = t.alias("2026-12-11T09:00:00Z", "split", ("psn", "A"), None);
    let late_merge = t.alias("2026-12-12T09:00:00Z", "merge", ("steam", "1"), Some(("psn", "A")));
    assert_eq!(quiet(&[obs, vec![early_split, late_merge]].concat()).games.len(), 1);
}

#[test]
fn a_split_detaches_from_an_exact_group_too() {
    let mut t = T::default();
    let obs = vec![
        t.total_full(
            "psn",
            "CUSA1",
            Some("Space Thing"),
            "ps4",
            "2026-12-10T10:00:00Z",
            Some(600),
            Some("2026-12-01T09:00:00Z"),
            None,
            Some(77),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("Space Thing"),
            "ps5",
            "2026-12-10T10:00:00Z",
            Some(60),
            Some("2026-12-09T09:00:00Z"),
            None,
            Some(77),
        ),
        t.alias("2026-12-11T09:00:00Z", "split", ("psn", "PPSA1"), None),
    ];
    assert_eq!(quiet(&obs).games.len(), 2);
}

#[test]
fn aliases_for_unknown_games_and_bad_payloads_are_ignored_and_logged() {
    let mut t = T::default();
    let mut list = name_merged(&mut t);
    list.push(t.alias("2026-12-11T09:00:00Z", "split", ("psn", "NOPE"), None));
    list.push(Observation {
        source: "manual".into(),
        kind: Kind::Alias,
        observed_at: "2026-12-11T09:00:00Z".into(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: obj(json!({"action": "?"})),
        dedupe_key: Some("bad".into()),
    });
    let r = t.run(&list);
    assert_eq!(r.games.len(), 1);
    assert_eq!(t.logs.len(), 2);
}

// ---- determinism ----

#[test]
fn rebuilding_twice_and_in_any_order_gives_identical_tables() {
    // Kotlin uses Synthetic.year(40 games, 15 played, 60 days); the corpus's synthetic set is the same generator's output.
    let obs: Vec<Observation> = playd_golden::read_jsonl("derive/synthetic/observations.jsonl")
        .iter()
        .map(|r| Observation::from_json(r).unwrap())
        .collect();
    let a = quiet(&obs);
    assert_eq!(a, quiet(&obs));
    // A fixed shuffle (a linear congruential generator, so no crate is needed).
    let mut shuffled = obs.clone();
    let mut x: u64 = 3;
    for i in (1..shuffled.len()).rev() {
        x = x
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        shuffled.swap(i, (x >> 33) as usize % (i + 1));
    }
    assert_eq!(a, quiet(&shuffled));
    assert!((40..=50).contains(&a.games.len()));
    assert!(!a.play_days.is_empty());
    assert!(a.aliases.iter().any(|a| a.how == "name"));
    assert_eq!(
        a.games.iter().map(|g| g.id).collect::<Vec<_>>(),
        (1..=a.games.len() as i32).collect::<Vec<_>>()
    );
}

#[test]
fn observations_without_a_game_id_are_skipped() {
    let r = quiet(&[Observation {
        source: "tv".into(),
        kind: Kind::ConsoleOn,
        observed_at: "2026-12-10T10:00:00Z".into(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: obj(json!({"device": "PS5"})),
        dedupe_key: Some("c1".into()),
    }]);
    assert!(r.games.is_empty() && r.play_days.is_empty());
}

// ---- imports (WP11): lifetime figures, never dated play ----

#[test]
fn an_import_is_a_lifetime_lower_bound_and_never_play() {
    let mut t = T::default();
    let o = [
        t.imp("Mario Kart 8 Deluxe", "switch", "2026-12-15T12:00:00Z", Some(2400)),
        t.imp("Virtual Boy", "switch", "2026-12-15T12:00:00Z", None),
    ];
    let r = t.run(&o);
    assert!(r.play_days.is_empty());
    assert_eq!(
        r.lifetime,
        [
            lt(1, "switch", Some(2400), None, "2026-12-15T12:00:00Z", true),
            lt(2, "switch", None, None, "2026-12-15T12:00:00Z", true)
        ]
    );
}

#[test]
fn a_later_import_replaces_the_figure_and_still_makes_no_play_days() {
    let mut t = T::default();
    let o = [
        t.imp("Mario Kart 8 Deluxe", "switch", "2026-12-15T12:00:00Z", Some(2400)),
        t.imp("Mario Kart 8 Deluxe", "switch", "2027-02-01T12:00:00Z", Some(3000)),
        t.imp("Mario Kart 8 Deluxe", "switch", "2027-01-01T12:00:00Z", Some(2700)),
    ];
    let r = t.run(&o);
    assert!(r.play_days.is_empty());
    assert_eq!(
        r.lifetime,
        [lt(1, "switch", Some(3000), None, "2027-02-01T12:00:00Z", true)]
    );
    let o2 = [
        t.imp("X", "switch", "2026-12-15T12:00:00Z", Some(60)),
        t.imp("X", "switch", "2026-12-16T12:00:00Z", None),
    ];
    let r2 = t.run(&o2);
    assert!(r2.play_days.is_empty());
    assert_eq!(r2.lifetime[0].minutes, None);
    let dated = Observation {
        source: "import:switch-play-activity".into(),
        kind: Kind::Total,
        observed_at: "2026-12-15T12:00:00Z".into(),
        source_game_id: Some("title:d".into()),
        title: Some("D".into()),
        platform: Some("switch".into()),
        payload: obj(json!({"minutes": 60, "last_played": "2026-12-14T10:00:00Z", "at_least": true})),
        dedupe_key: Some("id1".into()),
    };
    let dated2 = Observation {
        observed_at: "2026-12-16T12:00:00Z".into(),
        payload: obj(json!({"minutes": 120, "last_played": "2026-12-15T10:00:00Z", "at_least": true})),
        dedupe_key: Some("id2".into()),
        ..dated.clone()
    };
    assert!(t.run(&[dated, dated2]).play_days.is_empty());
}

#[test]
fn an_import_merges_by_name_with_steam_and_nintendo_and_adds_to_play() {
    let mut t = T::default();
    let nd = |id: &str, title: &str, plat: &str, minutes: i32, key: &str| Observation {
        source: "nintendo".into(),
        kind: Kind::Daily,
        observed_at: "2026-12-16T08:00:00Z".into(),
        source_game_id: Some(id.into()),
        title: Some(title.into()),
        platform: Some(plat.into()),
        payload: obj(json!({"date": "2026-12-15", "minutes": minutes})),
        dedupe_key: Some(key.into()),
    };
    let o = [
        t.total(
            "steam",
            "413150",
            "Stardew Valley",
            "steam",
            "2026-12-10T10:00:00Z",
            Some(6000),
            Some("2026-12-09T09:00:00Z"),
        ),
        nd("0100E65002BB8000", "Stardew Valley", "switch", 30, "nd1"),
        t.imp("Stardew Valley", "switch", "2026-12-15T12:00:00Z", Some(60)),
        t.imp("Pokémon Pokopia", "switch2", "2026-12-15T12:00:00Z", Some(9000)),
        nd("0100POKO", "Pokemon Pokopia", "switch2", 45, "nd2"),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 2);
    let gid = r.aliases.iter().find(|a| a.source == "steam").unwrap().game_id;
    let stardew: Vec<&AliasRow> = r
        .aliases
        .iter()
        .filter(|a| a.source != "steam" && a.game_id == gid)
        .collect();
    assert_eq!(
        stardew.iter().map(|a| a.source.clone()).collect::<BTreeSet<_>>(),
        set(&["import:switch-play-activity", "nintendo"])
    );
    assert!(stardew.iter().all(|a| a.how == "name"));
    let life: BTreeSet<(String, i32)> = r
        .lifetime
        .iter()
        .filter(|l| l.game_id == gid)
        .map(|l| (l.platform.clone(), l.minutes.unwrap()))
        .collect();
    assert_eq!(life, BTreeSet::from([("steam".into(), 6000), ("switch".into(), 60)]));
    let g_days: Vec<_> = r
        .play_days
        .iter()
        .filter(|d| d.game_id == gid)
        .map(|d| (d.platform.clone(), d.date.clone(), d.minutes))
        .collect();
    assert_eq!(g_days, [s3("switch", "2026-12-15", 30)]);
    assert_eq!(r.aliases.iter().filter(|a| a.game_id != gid).count(), 2); // Pokopia: import + nintendo daily, merged despite é
    let poko = r.lifetime.iter().find(|l| l.platform == "switch2").unwrap();
    assert!(poko.at_least && poko.minutes == Some(9000));
    assert!(r.lifetime.iter().filter(|l| l.platform == "steam").all(|l| !l.at_least));
}

// ---- Sony GDPR import (WP11): dated, approximate, inside the PSN lifetime ----

const PSN_FIRST: &str = "2026-12-10T10:00:00Z";

fn date_n(start: (i32, u8, u8), i: i64) -> String {
    LocalDate::of(start.0, start.1, start.2)
        .unwrap()
        .plus_days(i)
        .to_string()
}

#[test]
fn sony_names_merge_with_the_psn_game() {
    use playd_core::derive::games::normalise;
    let pairs = [
        ("DESTINY 2", "Destiny 2"),
        ("Fall Guys: Ultimate  Knockout", "Fall Guys: Ultimate Knockout"),
        (
            "Crash\u{2122} Team Racing Nitro-Fueled",
            "Crash Team Racing Nitro-Fueled",
        ),
        ("HOT WHEELS UNLEASHED\u{2122}", "Hot Wheels Unleashed"),
    ];
    for (sony, psn) in pairs {
        assert_eq!(normalise(Some(psn)), normalise(Some(sony)), "{sony}");
    }
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "CUSA1",
            Some("Destiny 2"),
            "ps4",
            PSN_FIRST,
            Some(6000),
            None,
            None,
            Some(7),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("Destiny 2"),
            "ps5",
            PSN_FIRST,
            Some(600),
            None,
            None,
            Some(7),
        ),
        t.total(
            "psn",
            "CUSA2",
            "Fall Guys: Ultimate Knockout",
            "ps5",
            PSN_FIRST,
            Some(600),
            None,
        ),
        t.gdpr("title:destiny-2", "DESTINY 2", "2020-05-01", 60),
        t.gdpr("title:destiny-2-b", "Destiny 2", "2020-05-02", 60),
        t.gdpr(
            "title:fall-guys-ultimate-knockout",
            "Fall Guys: Ultimate  Knockout",
            "2021-01-01",
            60,
        ),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 2);
    let gid = r.aliases.iter().find(|a| a.source_game_id == "CUSA1").unwrap().game_id;
    let ids: BTreeSet<String> = r
        .aliases
        .iter()
        .filter(|a| a.game_id == gid && a.source == "import:psn-gdpr")
        .map(|a| a.source_game_id.clone())
        .collect();
    assert_eq!(ids, set(&["title:destiny-2", "title:destiny-2-b"]));
    assert!(
        r.aliases
            .iter()
            .filter(|a| a.source == "import:psn-gdpr")
            .all(|a| a.how == "name" || a.how == "exact")
    );
    assert_eq!(
        days(&r)[..2],
        [s3("ps4", "2020-05-01", 60), s3("ps4", "2020-05-02", 60)]
    );
    let life: BTreeSet<(String, i32)> = r
        .lifetime
        .iter()
        .filter(|l| l.game_id == gid)
        .map(|l| (l.platform.clone(), l.minutes.unwrap()))
        .collect();
    assert_eq!(life, BTreeSet::from([("ps4".into(), 6000), ("ps5".into(), 600)]));
    assert!(r.play_days.iter().all(|d| d.basis == "import"));
}

#[test]
fn days_split_between_ps4_and_ps5_at_the_ps5_first_played_date() {
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "CUSA1",
            Some("Destiny 2"),
            "ps4",
            PSN_FIRST,
            Some(6000),
            None,
            Some("2019-09-01T10:00:00Z"),
            Some(7),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("Destiny 2"),
            "ps5",
            PSN_FIRST,
            Some(6000),
            None,
            Some("2021-03-15T10:00:00Z"),
            Some(7),
        ),
        t.gdpr("title:destiny-2", "Destiny 2", "2019-09-02", 60),
        t.gdpr("title:destiny-2", "Destiny 2", "2021-03-14", 60),
        t.gdpr("title:destiny-2", "Destiny 2", "2021-03-15", 60),
        t.gdpr("title:destiny-2", "Destiny 2", "2024-01-01", 60),
    ];
    assert_eq!(
        days(&t.run(&o)),
        [
            s3("ps4", "2019-09-02", 60),
            s3("ps4", "2021-03-14", 60),
            s3("ps5", "2021-03-15", 60),
            s3("ps5", "2024-01-01", 60)
        ]
    );
}

#[test]
fn without_a_ps5_first_played_date_the_ps5_launch_is_the_switch_over() {
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "CUSA1",
            Some("Destiny 2"),
            "ps4",
            PSN_FIRST,
            Some(6000),
            None,
            None,
            Some(7),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("Destiny 2"),
            "ps5",
            PSN_FIRST,
            Some(6000),
            None,
            None,
            Some(7),
        ),
        t.gdpr("title:destiny-2", "Destiny 2", "2020-11-11", 60),
        t.gdpr("title:destiny-2", "Destiny 2", "2020-11-12", 60),
    ];
    assert_eq!(
        days(&t.run(&o)),
        [s3("ps4", "2020-11-11", 60), s3("ps5", "2020-11-12", 60)]
    );
}

#[test]
fn each_platform_is_scaled_against_its_own_lifetime() {
    let mut t = T::default();
    let mut o = vec![
        t.total_full(
            "psn",
            "CUSA1",
            Some("G"),
            "ps4",
            PSN_FIRST,
            Some(1200),
            None,
            Some("2019-01-01T00:00:00Z"),
            Some(9),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("G"),
            "ps5",
            PSN_FIRST,
            Some(300),
            None,
            Some("2021-06-01T00:00:00Z"),
            Some(9),
        ),
    ];
    for i in 0..10 {
        o.push(t.gdpr("title:g", "G", &date_n((2019, 1, 1), i), 120));
    }
    for i in 0..10 {
        o.push(t.gdpr("title:g", "G", &date_n((2022, 1, 1), i), 120));
    }
    let r = t.run(&o);
    let sum = |p: &str| {
        r.play_days
            .iter()
            .filter(|d| d.platform == p)
            .map(|d| d.minutes)
            .sum::<i32>()
    };
    assert_eq!(sum("ps4"), 1200);
    assert_eq!(sum("ps5"), 300);
    assert!(
        r.play_days
            .iter()
            .filter(|d| d.platform == "ps4")
            .all(|d| d.minutes == 120)
    );
    assert!(
        r.play_days
            .iter()
            .filter(|d| d.platform == "ps5")
            .all(|d| d.minutes == 30)
    );
}

#[test]
fn a_side_without_lifetime_minutes_is_capped_by_what_is_left_of_the_combined_lifetime() {
    let mut t = T::default();
    let mut o = vec![
        t.total_full(
            "psn",
            "CUSA1",
            Some("G"),
            "ps4",
            PSN_FIRST,
            Some(700),
            None,
            Some("2019-01-01T00:00:00Z"),
            Some(9),
        ),
        t.total_full(
            "psn",
            "PPSA1",
            Some("G"),
            "ps5",
            PSN_FIRST,
            None,
            None,
            Some("2021-06-01T00:00:00Z"),
            Some(9),
        ),
    ];
    for i in 0..5 {
        o.push(t.gdpr("title:g", "G", &date_n((2019, 1, 1), i), 100));
    }
    for i in 0..5 {
        o.push(t.gdpr("title:g", "G", &date_n((2022, 1, 1), i), 100));
    }
    let r = t.run(&o);
    let sum = |p: &str| {
        r.play_days
            .iter()
            .filter(|d| d.platform == p)
            .map(|d| d.minutes)
            .sum::<i32>()
    };
    assert_eq!(sum("ps4"), 500);
    assert_eq!(sum("ps5"), 200); // 700 combined less the 500 PS4 kept
}

#[test]
fn a_game_listed_on_one_platform_keeps_it_even_for_old_days() {
    let mut t = T::default();
    let o = [
        t.total_full(
            "psn",
            "PPSA1",
            Some("G"),
            "ps5",
            PSN_FIRST,
            Some(6000),
            None,
            Some("2021-06-01T00:00:00Z"),
            None,
        ),
        t.gdpr("title:g", "G", "2019-01-01", 60),
        t.gdpr("title:g", "G", "2023-01-01", 60),
    ];
    assert_eq!(
        t.run(&o)
            .play_days
            .iter()
            .map(|d| d.platform.as_str())
            .collect::<Vec<_>>(),
        ["ps5", "ps5"]
    );
}

#[test]
fn imported_days_never_exceed_the_psn_lifetime_and_scale_proportionally() {
    let mut t = T::default();
    let mut o = vec![t.total("psn", "P1", "G", "ps5", PSN_FIRST, Some(600), None)];
    for i in 0..20 {
        o.push(t.gdpr("title:g", "G", &date_n((2021, 1, 1), i), 120));
    }
    o.push(t.gdpr("title:g", "G", "2022-01-01", 26 * 60));
    let r = t.run(&o);
    assert_eq!(r.play_days.iter().map(|d| d.minutes).sum::<i32>(), 600); // scaled to exactly the lifetime (largest remainders)
    assert_eq!(r.play_days.len(), 21);
    let regular: Vec<i32> = r
        .play_days
        .iter()
        .filter(|d| d.date.as_str() < "2022")
        .map(|d| d.minutes)
        .collect();
    assert!(regular.iter().max().unwrap() - regular.iter().min().unwrap() <= 1); // the 120-minute days scaled by one factor
    let big = r.play_days.iter().find(|d| d.date == "2022-01-01").unwrap().minutes;
    let avg = f64::from(regular.iter().sum::<i32>()) / regular.len() as f64;
    assert!((f64::from(big) / avg - 1440.0 / 120.0).abs() <= 0.5); // 24 h (the cap), not 26 h, before scaling
    assert_eq!(r.lifetime, [lt(1, "ps5", Some(600), None, PSN_FIRST, false)]); // the lifetime is unchanged
    assert!(t.logs.iter().any(|l| l.contains("scaled down")));
}

#[test]
fn imported_days_under_the_lifetime_are_kept_as_they_are() {
    let mut t = T::default();
    let o = [
        t.total("psn", "P1", "G", "ps5", PSN_FIRST, Some(6000), None),
        t.gdpr("title:g", "G", "2022-01-01", 120),
        t.gdpr("title:g", "G", "2022-01-02", 90),
    ];
    assert_eq!(
        days(&t.run(&o)),
        [s3("ps5", "2022-01-01", 120), s3("ps5", "2022-01-02", 90)]
    );
}

#[test]
fn a_single_imported_day_is_capped_at_twenty_four_hours() {
    let mut t = T::default();
    let o = [
        t.total("psn", "P1", "G", "ps5", PSN_FIRST, Some(100_000), None),
        t.gdpr("title:g", "G", "2022-01-01", 1000 * 60),
    ];
    assert_eq!(
        t.run(&o).play_days.iter().map(|d| d.minutes).collect::<Vec<_>>(),
        [1440]
    );
    // no PSN lifetime to check against: still capped, and the capped sum becomes the lifetime
    let o2 = [
        t.gdpr("title:only", "Only Sony", "2019-07-01", 30 * 60),
        t.gdpr("title:only", "Only Sony", "2019-07-02", 60),
    ];
    let r2 = t.run(&o2);
    assert_eq!(r2.play_days.iter().map(|d| d.minutes).collect::<Vec<_>>(), [1440, 60]);
    assert_eq!(
        r2.play_days.iter().map(|d| d.platform.as_str()).collect::<Vec<_>>(),
        ["ps4", "ps4"]
    ); // before the PS5 launch
    assert_eq!(r2.lifetime.len(), 1);
    assert_eq!(r2.lifetime[0].minutes, Some(1500));
    assert_eq!(r2.lifetime[0].platform, "ps4");
}

#[test]
fn an_import_only_game_after_the_ps5_launch_is_ps5_and_psn_days_cover_the_time_after_the_baseline() {
    let mut t = T::default();
    let o = [t.gdpr("title:only", "Only Sony", "2021-02-01", 60)];
    assert_eq!(t.run(&o).play_days[0].platform, "ps5");
    let o2 = [
        t.total("psn", "P1", "G", "ps5", PSN_FIRST, Some(6000), None),
        t.gdpr("title:g", "G", "2026-12-09", 60),
        t.gdpr("title:g", "G", "2026-12-10", 60),
        t.gdpr("title:g", "G", "2026-12-12", 60),
    ];
    assert_eq!(
        t.run(&o2).play_days.iter().map(|d| d.date.as_str()).collect::<Vec<_>>(),
        ["2026-12-09"]
    );
}

#[test]
fn imported_days_never_beat_a_real_day_and_rebuilds_are_identical() {
    let mut t = T::default();
    let obs = vec![
        t.total("psn", "P1", "G", "ps5", "2026-12-12T08:00:00Z", Some(600), None),
        t.total(
            "psn",
            "P1",
            "G",
            "ps5",
            "2026-12-12T10:00:00Z",
            Some(660),
            Some("2026-12-12T09:00:00Z"),
        ),
        t.gdpr("title:g", "G", "2026-11-30", 60),
        t.gdpr("title:g", "G", "2026-12-12", 500),
    ];
    let a = t.run(&obs);
    assert_eq!(
        a.play_days
            .iter()
            .map(|d| (d.date.as_str(), d.basis.as_str()))
            .collect::<Vec<_>>(),
        [("2026-11-30", "import"), ("2026-12-12", "delta")]
    );
    assert_eq!(a.play_days.iter().map(|d| d.minutes).collect::<Vec<_>>(), [60, 60]);
    let mut again: Vec<_> = obs.iter().rev().cloned().collect();
    again.push(obs.last().unwrap().clone());
    let b = t.run(&again);
    assert_eq!(a.play_days, b.play_days);
    assert_eq!(a.lifetime, b.lifetime);
}

// ---- SessionRowsTest: derive's `exact` rows ----

fn phone(t: &mut T, src: &str, id: &str, title: &str, at: &str, start: &str, end: Option<&str>) -> Observation {
    t.session(src, id, title, src, at, start, end, None)
}

/// Mac and phone sessions together: an open-then-closed pair, an away split, a backwards one and one still open.
fn mixed(t: &mut T) -> Vec<Observation> {
    vec![
        phone(
            t,
            "mac",
            "com.x",
            "Mac Game",
            "2026-12-15T19:00:00Z",
            "2026-12-15T18:00:00Z",
            Some("2026-12-15T18:30:00Z"),
        ),
        phone(
            t,
            "mac",
            "com.x",
            "Mac Game",
            "2026-12-15T23:00:00Z",
            "2026-12-15T22:50:00Z",
            Some("2026-12-15T22:40:00Z"),
        ),
        phone(
            t,
            "android",
            "com.example.puzzle",
            "Puzzle",
            "2026-12-15T20:01:00Z",
            "2026-12-15T20:00:00Z",
            None,
        ),
        phone(
            t,
            "android",
            "com.example.puzzle",
            "Puzzle",
            "2026-12-15T20:06:00Z",
            "2026-12-15T20:00:00Z",
            Some("2026-12-15T20:06:00Z"),
        ),
        phone(
            t,
            "android",
            "com.example.racer",
            "Racer",
            "2026-12-15T21:20:00Z",
            "2026-12-15T21:00:00Z",
            Some("2026-12-15T21:20:00Z"),
        ),
        phone(
            t,
            "android",
            "com.example.racer",
            "Racer",
            "2026-12-15T21:40:00Z",
            "2026-12-15T21:25:00Z",
            Some("2026-12-15T21:40:00Z"),
        ),
        phone(
            t,
            "android",
            "com.example.idle",
            "Idle",
            "2026-12-16T09:01:00Z",
            "2026-12-16T09:00:00Z",
            None,
        ),
    ]
}

fn game_of(r: &DeriveResult, source: &str, id: &str) -> i32 {
    r.aliases
        .iter()
        .find(|a| a.source == source && a.source_game_id == id)
        .unwrap()
        .game_id
}

fn srow(game_id: i32, platform: &str, start: &str, end: &str) -> SessionRow {
    SessionRow {
        game_id,
        platform: platform.into(),
        start: start.into(),
        end: end.into(),
        basis: "exact".into(),
    }
}

#[test]
fn derive_emits_one_exact_row_per_closed_session() {
    let mut t = T::default();
    let m = mixed(&mut t);
    let r = t.run(&m);
    let (mac, puzzle, racer) = (
        game_of(&r, "mac", "com.x"),
        game_of(&r, "android", "com.example.puzzle"),
        game_of(&r, "android", "com.example.racer"),
    );
    let mut want = vec![
        srow(mac, "mac", "2026-12-15T18:00:00Z", "2026-12-15T18:30:00Z"),
        srow(puzzle, "android", "2026-12-15T20:00:00Z", "2026-12-15T20:06:00Z"),
        srow(racer, "android", "2026-12-15T21:00:00Z", "2026-12-15T21:20:00Z"),
        srow(racer, "android", "2026-12-15T21:25:00Z", "2026-12-15T21:40:00Z"),
    ];
    want.sort_by(|a, b| a.game_id.cmp(&b.game_id).then(a.start.cmp(&b.start)));
    assert_eq!(r.sessions, want);
    assert!(r.sessions.iter().all(|s| s.basis == "exact"));
    assert_eq!(t.logs.iter().filter(|l| l.contains("ends before it starts")).count(), 1);
    let mins: Vec<i32> = [mac, puzzle, racer]
        .iter()
        .map(|g| r.play_days.iter().find(|d| d.game_id == *g).unwrap().minutes)
        .collect();
    assert_eq!(mins, [30, 6, 35]);
    let rev: Vec<_> = m.iter().rev().cloned().collect();
    assert_eq!(r.sessions, t.run(&rev).sessions);
}

#[test]
fn a_session_gets_the_game_its_key_resolves_to() {
    let mut t = T::default();
    let total = Observation {
        source: "steam".into(),
        kind: Kind::Total,
        observed_at: "2026-12-14T10:00:00Z".into(),
        source_game_id: Some("123".into()),
        title: Some("Space Game".into()),
        platform: Some("steam".into()),
        payload: obj(json!({"minutes": 600, "last_played": "2026-12-14T10:00:00Z", "first_played": null})),
        dedupe_key: Some("t0".into()),
    };
    let obs = vec![
        total,
        phone(
            &mut t,
            "mac",
            "com.space",
            "SpaceGame.app",
            "2026-12-15T19:00:00Z",
            "2026-12-15T18:00:00Z",
            Some("2026-12-15T18:45:00Z"),
        ),
    ];
    assert_eq!(t.run(&obs).games.len(), 2);
    let merge = t.alias(
        "2026-12-15T20:00:00Z",
        "merge",
        ("mac", "com.space"),
        Some(("steam", "123")),
    );
    let merged = t.run(&[obs, vec![merge]].concat());
    assert_eq!(merged.games.len(), 1);
    assert_eq!(
        merged.sessions,
        [srow(
            game_of(&merged, "steam", "123"),
            "mac",
            "2026-12-15T18:00:00Z",
            "2026-12-15T18:45:00Z"
        )]
    );
}

#[test]
fn times_are_normalised_to_whole_second_utc() {
    let mut t = T::default();
    let o = [phone(
        &mut t,
        "mac",
        "com.x",
        "X",
        "2026-12-15T19:00:00Z",
        "2026-12-15T18:00:00.250Z",
        Some("2026-12-15T18:30:00.900Z"),
    )];
    assert_eq!(
        t.run(&o).sessions,
        [srow(1, "mac", "2026-12-15T18:00:00Z", "2026-12-15T18:30:00Z")]
    );
}

// ---- hidden games ----

#[test]
fn a_hidden_key_leaves_derive_and_the_latest_decision_wins() {
    let mut t = T::default();
    let vis = |at: &str, hidden: bool| Observation {
        source: "manual".into(),
        kind: Kind::Visibility,
        observed_at: at.into(),
        source_game_id: None,
        title: Some("Demo".into()),
        platform: None,
        payload: obj(json!({"hidden": hidden, "keys": [{"source": "steam", "source_game_id": "1"}, {"source": 5}]})),
        dedupe_key: None,
    };
    let g = t.total("steam", "1", "Demo", "steam", "2026-12-10T10:00:00Z", Some(5), None);
    let other = t.total("steam", "2", "Other", "steam", "2026-12-10T10:00:00Z", Some(5), None);
    let mut second = vis("2026-12-12T00:00:00Z", true);
    second.payload = obj(json!({"hidden":true,"keys":[{"source":"steam","source_game_id":"2"}]}));
    let mut decisions = vec![
        vis("2026-12-11T00:00:00Z", true),
        second,
        vis("2026-12-13T00:00:00Z", true),
    ];
    let ordered = derive::hidden_games_in_order(&decisions);
    assert_eq!(ordered[0].0.source_game_id, "1");
    assert_eq!(ordered[0].1.observed_at, decisions[2].observed_at);
    decisions.extend([vis("2026-12-14T00:00:00Z", false), vis("2026-12-15T00:00:00Z", true)]);
    let ordered = derive::hidden_games_in_order(&decisions);
    assert_eq!(ordered[0].0.source_game_id, "2");
    assert_eq!(ordered[1].0.source_game_id, "1");
    let hidden = derive::hidden_games(&[vis("2026-12-11T00:00:00Z", true)]);
    assert_eq!(
        hidden.keys().map(|k| k.source_game_id.as_str()).collect::<Vec<_>>(),
        ["1"]
    );
    assert_eq!(
        t.run(&[g.clone(), other.clone(), vis("2026-12-11T00:00:00Z", true)])
            .games
            .len(),
        1
    );
    // restored later, in any input order
    let back = [
        vis("2026-12-12T00:00:00Z", false),
        g,
        other,
        vis("2026-12-11T00:00:00Z", true),
    ];
    assert_eq!(t.run(&back).games.len(), 2);
    assert!(derive::hidden_games(&back).is_empty());
}

#[test]
fn a_3ds_import_keeps_its_platform_and_is_never_reconciled_with_psn() {
    let mut t = T::default();
    let three_ds = |t: &mut T, title: &str, date: &str, minutes: i32| Observation {
        source: "import:3ds".into(),
        kind: Kind::Daily,
        observed_at: "2026-12-23T12:00:00Z".into(),
        source_game_id: Some("3ds:0004000000012300".into()),
        title: Some(title.into()),
        platform: Some("nintendo3ds".into()),
        payload: obj(json!({"date": date, "minutes": minutes, "sessions": 1})),
        dedupe_key: t.next("3"),
    };
    // The same name on PSN with a smaller lifetime: a PlayStation import would be scaled down to it and put on PS4.
    let o = [
        t.total_full(
            "psn",
            "CUSA9",
            Some("Example Hunter"),
            "ps4",
            PSN_FIRST,
            Some(30),
            None,
            None,
            None,
        ),
        three_ds(&mut t, "Example Hunter", "2013-10-14", 90),
        three_ds(&mut t, "Example Hunter", "2013-10-15", 1500),
    ];
    let r = t.run(&o);
    assert_eq!(r.games.len(), 1, "one game by name");
    let gid = r.games[0].id;
    let mut got: Vec<(String, String, i32, String)> = r
        .play_days
        .iter()
        .filter(|d| d.game_id == gid)
        .map(|d| (d.platform.clone(), d.date.clone(), d.minutes, d.basis.clone()))
        .collect();
    got.sort();
    assert_eq!(
        got,
        [
            ("nintendo3ds".into(), "2013-10-14".into(), 90, "import".into()),
            ("nintendo3ds".into(), "2013-10-15".into(), 24 * 60, "import".into()),
        ]
    );
    let life: Vec<(String, Option<i32>, Option<String>)> = r
        .lifetime
        .iter()
        .filter(|l| l.game_id == gid)
        .map(|l| (l.platform.clone(), l.minutes, l.first_played.clone()))
        .collect();
    assert_eq!(
        life,
        [
            (
                "nintendo3ds".into(),
                Some(90 + 24 * 60),
                Some("2013-10-14T00:00:00Z".into())
            ),
            ("ps4".into(), Some(30), None),
        ]
    );
    assert!(!t.logs.iter().any(|l| l.contains("scaled down")), "{:?}", t.logs);
}
