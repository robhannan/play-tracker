//! Ported from `HeatmapTest.kt` (WP16 R3a): the year heatmap, its per-day card data and the time-unknown days.

mod report;

use std::collections::{BTreeMap, BTreeSet, HashSet};

use playd_core::report::art_view::{ArtRef, GameArt};
use playd_core::report::game_key;
use playd_core::report::heatmap::{self, HourRow, WINDOW_DAYS};
use playd_core::report::jvm_json::Obj;
use playd_core::report::report_data::{HeatPlay, HeatUnk, ReportGame};
use playd_core::zone::LocalDate;
use report::*;
use serde_json::Value;

fn today() -> LocalDate {
    date("2026-12-15")
}

#[test]
fn level_thresholds_are_fixed() {
    assert_eq!(0, heatmap::level(0, false));
    assert_eq!(1, heatmap::level(0, true));
    assert_eq!(1, heatmap::level(29, true));
    assert_eq!(2, heatmap::level(30, true));
    assert_eq!(2, heatmap::level(89, true));
    assert_eq!(3, heatmap::level(90, true));
    assert_eq!(3, heatmap::level(179, true));
    assert_eq!(4, heatmap::level(180, true));
    assert_eq!(4, heatmap::level(1000, true));
}

fn dated(ds: &[(&str, i32)]) -> BTreeMap<LocalDate, i32> {
    ds.iter().map(|(d, m)| (date(d), *m)).collect()
}

fn page_at(ds: &[(&str, i32)], since: Option<&str>, now: &str) -> String {
    let mut d = data(at(now));
    d.daily = Some(dated(ds));
    d.tracked_since = since.map(Into::into);
    render(&d, "c")
}

fn page(ds: &[(&str, i32)], since: Option<&str>) -> String {
    page_at(ds, since, "2026-12-15T21:10:00Z")
}

/// `Regex("<i( class=\"[^\"]*\")?( title=\"[^\"]*\")?></i>")` over the grid: (whole, class group, title group).
fn cells(html: &str) -> Vec<(String, String, String)> {
    let grid = before(after(html, "id=\"hm\">"), "</div>");
    let mut out = Vec::new();
    let mut rest = grid;
    while let Some(i) = rest.find("<i") {
        let t = &rest[i + 2..];
        rest = t;
        let mut s = t;
        let mut class = String::new();
        let mut title = String::new();
        if let Some(r) = s.strip_prefix(" class=\"") {
            let Some(q) = r.find('"') else { continue };
            class = format!(" class=\"{}\"", &r[..q]);
            s = &r[q + 1..];
        }
        if let Some(r) = s.strip_prefix(" title=\"") {
            let Some(q) = r.find('"') else { continue };
            title = format!(" title=\"{}\"", &r[..q]);
            s = &r[q + 1..];
        }
        if s.starts_with("></i>") {
            out.push((format!("<i{class}{title}></i>"), class, title));
        }
    }
    out
}

#[test]
fn streak_card_and_calendar_are_gone() {
    let html = page(&[("2026-12-14", 125), ("2026-12-15", 20)], Some("2026-12-09"));
    for s in [
        "streak",
        "Streak",
        "sk-",
        "id=\"skc\"",
        "Dropped this month",
        "Active days",
    ] {
        assert!(!html.contains(s), "{s}");
    }
}

#[test]
fn one_cell_per_day_in_monday_first_week_columns() {
    let html = page(&[("2026-12-14", 125)], Some("2026-12-09"));
    // 15 Dec 2026 is a Tuesday: a year back is Tue 16 Dec 2025, so the grid starts on Mon 15 Dec 2025 and ends on Sun 20 Dec 2026: 53 weeks.
    assert!(html.contains("style=\"--w:53\""));
    let c = cells(&html);
    assert_eq!(53 * 7, c.len());
    // no title: the script writes "Mon 15 Dec: no data (before tracking began)" from the date
    assert_eq!("<i class=\"n\"></i>", c[0].0);
    // Wed 16 to Sun 20 Dec: spacers
    assert_eq!(
        5,
        c.iter()
            .filter(|(v, cls, _)| cls == " class=\"f\"" || v == "<i class=\"f\"></i>")
            .count()
    );
}

#[test]
fn per_day_titles_and_levels() {
    let html = page(&[("2026-12-14", 125), ("2026-12-15", 20)], Some("2026-12-09"));
    assert!(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"));
    assert!(html.contains("<i class=\"l1 tod\" title=\"Tue 15 Dec: 20 m\"></i>"));
    let grid = before(after(&html, "id=\"hm\">"), "<div class=\"hm-tip\"");
    assert!(
        grid.contains("<i></i>") && !grid.contains("no play"),
        "empty days carry no title (the script adds it)"
    );
    assert!(grid.contains("<i class=\"n\"></i>") && !grid.contains("before tracking began"));
    assert!(script_has(heatmap::JS, "'no play'") && script_has(heatmap::JS, "'no data (before tracking began)'"));
    assert!(html.contains("aria-label=\"Daily play, last 12 months. 2 days played in the last 12 months.\""));
    assert!(html.contains("<span class=\"muted\">Last 12 months</span>") && html.contains("no data</span>"));
}

#[test]
fn unknown_minutes_is_level_one() {
    let html = page(&[("2026-12-14", 0)], Some("2026-12-09"));
    assert!(html.contains("<i class=\"l1\" title=\"Mon 14 Dec: played, time unknown\"></i>"));
}

#[test]
fn no_data_anywhere_is_all_no_data() {
    let html = page(&[], None);
    assert!(html.contains("0 days played"));
    assert!(!html.contains("l1\" title"));
    assert!(cells(&html).iter().all(|(_, _, t)| t.is_empty())); // every day is "no data": no titles
}

#[test]
fn month_labels_do_not_crowd() {
    let html = page(&[("2026-12-14", 60)], Some("2026-01-01"));
    // Regex("<em style=\"grid-column:(\\d+)\">([A-Z][a-z]{2})</em>")
    let mut labels: Vec<(i32, String)> = Vec::new();
    for p in parts(&html, "<em style=\"grid-column:") {
        let Some(q) = p.find("\">") else { continue };
        let Ok(n) = p[..q].parse::<i32>() else { continue };
        let rest = &p[q + 2..];
        if rest.len() >= 8 && &rest[3..8] == "</em>" {
            let m = &rest[..3];
            let b = m.as_bytes();
            if b[0].is_ascii_uppercase() && b[1].is_ascii_lowercase() && b[2].is_ascii_lowercase() {
                labels.push((n, m.to_string()));
            }
        }
    }
    assert!((10..=13).contains(&labels.len()));
    assert!(labels.windows(2).all(|w| w[1].0 - w[0].0 >= 4));
    assert!(labels.iter().all(|l| l.0 <= 51));
    assert_eq!("Dec", labels.last().unwrap().1);
}

#[test]
fn one_script_and_tap_caption() {
    let html = page(&[("2026-12-14", 60)], None);
    assert_eq!(
        1,
        count(&html, "<script"),
        "the day data is a template, not a second script"
    );
    assert!(
        html.contains("id=\"hmd\"") && !heatmap::JS.contains("hmd") && !html.contains("aria-live"),
        "the caption is plain text now, not rewritten on hover"
    );
}

#[test]
fn day_boundary_follows_london_across_the_clock_change() {
    // 29 Mar 2027 00:30 BST is 28 Mar 23:30 UTC: today is the 29th, the cell for it carries the minutes and is today's.
    let mut d = data(at("2027-03-28T23:30:00Z"));
    d.days = ["2027-03-27", "2027-03-28", "2027-03-29"]
        .iter()
        .map(|x| day(1, "steam", x, 45, true))
        .collect();
    let html = render(&d, "c");
    assert!(html.contains("<i class=\"l2 tod\" title=\"Mon 29 Mar: 45 m, 1 game\"></i>"));
    assert!(html.contains("title=\"Sun 28 Mar: 45 m, 1 game\""));
}

#[test]
fn year_render_is_quick_and_small() {
    let mut rnd = Lcg(3);
    let mut daily = BTreeMap::new();
    for i in 0..WINDOW_DAYS {
        if rnd.next_int(100) < 65 {
            daily.insert(today().plus_days(-i), rnd.next_int(300));
        }
    }
    let mut d = data(at("2026-12-15T21:10:00Z"));
    d.daily = Some(daily);
    let times: Vec<(u128, usize)> = (0..3)
        .map(|_| {
            let t0 = std::time::Instant::now();
            let mut sb = String::new();
            heatmap::render(&mut sb, &d, today(), &BTreeSet::new());
            (t0.elapsed().as_micros(), sb.len())
        })
        .collect();
    eprintln!(
        "heatmap render (cold, warm, warm) us: {:?}, {} chars",
        times.iter().map(|t| t.0).collect::<Vec<_>>(),
        times[0].1
    );
    assert!(times.iter().all(|t| t.0 < 50_000));
    assert!(times[0].1 < 30_000);
}

fn page_imp(imp: &[(&str, i32)], ds: &[(&str, i32)]) -> String {
    let mut d = data(at("2026-12-15T21:10:00Z"));
    d.daily = Some(dated(ds));
    d.tracked_since = Some("2026-12-09".into());
    d.imported_daily = dated(imp);
    render(&d, "c")
}

#[test]
fn import_only_days_look_like_tracked_play() {
    let html = page_imp(&[("2026-07-11", 130), ("2026-12-10", 45)], &[("2026-12-14", 125)]);
    assert!(html.contains("<i class=\"l3\" title=\"Sat 11 Jul: 2 h 10 m\"></i>"));
    // an imported day can sit inside the tracked window too, when nothing was tracked that day
    assert!(html.contains("<i class=\"l2\" title=\"Thu 10 Dec: 45 m\"></i>"));
    // the rest of the time before tracking stays "no data"
    assert!(html.contains("<i class=\"n\"></i>"));
    assert!(!html.contains("approx."));
    assert!(!html.contains("class=\"a\""));
}

#[test]
fn a_day_with_tracked_and_imported_play_counts_as_tracked() {
    let html = page_imp(&[("2026-12-14", 500)], &[("2026-12-14", 125)]);
    assert!(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"));
    assert!(!html.contains("approx."));
}

#[test]
fn caption_counts_imported_days_without_marking_them() {
    let with_imp = page_imp(
        &[("2026-07-11", 130), ("2026-07-12", 60), ("2026-12-14", 9)],
        &[("2026-12-14", 125), ("2026-12-15", 20)],
    );
    assert!(with_imp.contains("4 days played in the last 12 months<"));
    assert!(!with_imp.contains("Sony data"));
    // imported days outside the 12-month window are not counted
    assert!(page_imp(&[("2024-01-01", 60)], &[("2026-12-14", 125)]).contains("1 day played in the last 12 months<"));
}

// --- per-game day card (JSON + short titles), time-unknown days, cursor ---

fn games() -> Vec<ReportGame> {
    vec![
        game(1, "Destiny 2", vec![key("steam", "1085660")]),
        game(2, "Balatro", vec![]),
        game(3, "Halo 4", vec![]),
        game(4, "Celeste <1> & \"co\" </script><!--", vec![]),
    ]
}

fn hp(id: i32, minutes: i32, known: bool, platform: &str) -> HeatPlay {
    HeatPlay {
        game_id: id,
        minutes,
        known,
        imported: false,
        platform: platform.into(),
    }
}

fn hp_imp(id: i32, minutes: i32, platform: &str) -> HeatPlay {
    HeatPlay {
        imported: true,
        ..hp(id, minutes, true, platform)
    }
}

fn unk(id: i32, achievements: i32, last_played: bool) -> HeatUnk {
    HeatUnk {
        game_id: id,
        achievements,
        last_played,
    }
}

#[derive(Default)]
struct P2<'a> {
    daily: &'a [(&'a str, i32)],
    imp: &'a [(&'a str, i32)],
    plays: Vec<(&'a str, Vec<HeatPlay>)>,
    unk: Vec<(&'a str, Vec<HeatUnk>)>,
    since: Option<&'a str>,
    art: BTreeMap<i32, GameArt>,
}

fn page2(p: P2) -> String {
    let mut d = data(at("2026-12-15T21:10:00Z"));
    d.games = games();
    d.art = p.art;
    d.daily = Some(dated(p.daily));
    d.tracked_since = Some(p.since.unwrap_or("2026-12-01").into());
    d.imported_daily = dated(p.imp);
    d.day_games = Some(p.plays.into_iter().map(|(k, v)| (date(k), v)).collect());
    d.unknown_days = p.unk.into_iter().map(|(k, v)| (date(k), v)).collect();
    render(&d, "c")
}

/// The embedded blob, parsed.
fn blob(html: &str) -> Value {
    let raw = before(after(html, "<template id=\"hmj\">"), "</template>");
    serde_json::from_str(raw).unwrap()
}

fn d_str<'a>(j: &'a Value, idx: &str) -> &'a str {
    j["d"][idx].as_str().unwrap()
}

fn rows_of(j: &Value, idx: &str) -> Vec<Vec<i32>> {
    d_str(j, idx)
        .split(';')
        .map(|r| r.split(',').map(|x| x.parse().unwrap()).collect())
        .collect()
}

fn game_name(j: &Value, i: usize) -> String {
    j["g"][i][0].as_str().unwrap().to_string()
}

/// Cell index of a date: days since the grid's first Monday.
fn idx(d: &str) -> String {
    let t = today();
    let back = t.plus_days(-364);
    let first = back.plus_days(-((back.epoch_day() + 3).rem_euclid(7)));
    (date(d).epoch_day() - first.epoch_day()).to_string()
}

#[test]
fn titles_are_short_and_the_breakdown_is_one_json_blob() {
    let html = page2(P2 {
        daily: &[("2026-12-14", 161)],
        plays: vec![(
            "2026-12-14",
            vec![
                hp(2, 31, true, "steam"),
                hp(1, 130, true, "ps5"),
                hp(3, 0, false, "xbox"),
            ],
        )],
        ..P2::default()
    });
    assert!(
        html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 41 m, 3 games\"></i>"),
        "{html}"
    );
    assert!(
        !(html.contains("Destiny 2 (") || html.contains("2 h 10 m")),
        "no per-game text in the cell titles"
    );
    let j = blob(&html);
    let rows = rows_of(&j, &idx("2026-12-14"));
    // busiest first, the unknown-length play last
    assert_eq!(
        vec!["Destiny 2", "Balatro", "Halo 4"],
        rows.iter().map(|r| game_name(&j, r[0] as usize)).collect::<Vec<_>>()
    );
    assert_eq!("0,1,130;1,2,31;2,3,-1", d_str(&j, &idx("2026-12-14"))); // game, 1 + chip, minutes
    assert_eq!(
        vec!["ps5", "steam", "xbox"],
        (0..3).map(|i| j["p"][i][0].as_str().unwrap()).collect::<Vec<_>>()
    );
    assert_eq!(
        "/game/steam%7C1085660",
        format!("/game/{}", j["g"][0][1].as_str().unwrap())
    );
    assert_eq!("PS5", j["p"][0][1].as_str().unwrap());
    assert!(html.contains("<div class=\"hm-tip\" id=\"hmt\" role=\"tooltip\" hidden></div>"));
    assert!(html.contains("data-first=\"2025-12-15\""));
    assert_eq!(1, count(&html, "id=\"hmj\""));
}

#[test]
fn the_same_game_on_two_platforms_gets_a_row_each_and_pc_labels_name_the_source() {
    let mut d = data(at("2026-12-15T21:10:00Z"));
    d.games = games();
    d.days = vec![
        day(1, "steam", "2026-12-14", 30, true),
        day(1, "pc", "2026-12-14", 20, true),
    ];
    d.totals = vec![
        total(1, "steam", Some(1), 30, None, None, None),
        total(1, "pc", Some(1), 20, None, None, None),
    ];
    d.tracked_since = Some("2026-12-01".into());
    let html = render(&d, "c");
    let j = blob(&html);
    assert_eq!(2, rows_of(&j, &idx("2026-12-14")).len());
    assert!(html.contains("Mon 14 Dec: 50 m, 1 game\""));
    let labels: HashSet<&str> = j["p"]
        .as_array()
        .unwrap()
        .iter()
        .map(|p| p[1].as_str().unwrap())
        .collect();
    assert_eq!(HashSet::from(["PC (Steam)", "PC (Xbox)"]), labels);
}

#[test]
fn imported_day_breakdown_and_tracked_wins_over_import() {
    let html = page2(P2 {
        imp: &[("2026-12-10", 45), ("2026-12-14", 500)],
        daily: &[("2026-12-14", 20)],
        plays: vec![
            ("2026-12-10", vec![hp_imp(1, 45, "ps4")]),
            ("2026-12-14", vec![hp(2, 20, true, "mac"), hp_imp(1, 500, "ps4")]),
        ],
        ..P2::default()
    });
    assert!(html.contains("title=\"Thu 10 Dec: 45 m, 1 game\""));
    assert!(html.contains("title=\"Mon 14 Dec: 20 m, 1 game\""));
    let j = blob(&html);
    assert_eq!(1, rows_of(&j, &idx("2026-12-14")).len());
    let chip = rows_of(&j, &idx("2026-12-10"))[0][1] - 1;
    assert_eq!("ps4", j["p"][chip as usize][0].as_str().unwrap());
}

#[test]
fn time_unknown_day_is_hatched_and_its_card_rows_carry_the_evidence() {
    let html = page2(P2 {
        unk: vec![("2026-12-03", vec![unk(3, 3, false), unk(4, 0, true), unk(1, 1, true)])],
        since: Some("2026-12-09"),
        ..P2::default()
    });
    // before tracking began, still hatched
    assert!(
        html.contains("<i class=\"a\" title=\"Thu 3 Dec: played, time unknown, 3 games\"></i>"),
        "{html}"
    );
    assert!(html.contains("0 days played in the last 12 months, 1 more with time unknown<"));
    assert!(html.contains("<i class=\"a\"></i> played, time unknown"));
    let j = blob(&html);
    // Halo 4 (3 achievements), Destiny 2 (1 + last played), Celeste (last played)
    assert_eq!("0,0,-1,3,0;1,0,-1,1,1;2,0,-1,0,1", d_str(&j, &idx("2026-12-03")));
    assert_eq!(
        vec!["Halo 4", "Destiny 2", "Celeste <1> & \"co\" </script><!--"],
        (0..3).map(|i| game_name(&j, i)).collect::<Vec<_>>()
    );
}

#[test]
fn time_unknown_game_on_a_day_with_other_play_keeps_colour_and_joins_the_card() {
    let html = page2(P2 {
        daily: &[("2026-12-14", 95)],
        plays: vec![("2026-12-14", vec![hp(1, 95, true, "steam")])],
        unk: vec![("2026-12-14", vec![unk(1, 0, true), unk(2, 0, true)])],
        ..P2::default()
    });
    assert!(
        html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 1 h 35 m, 2 games\"></i>"),
        "{html}"
    );
    assert!(!html.contains("more with time unknown")); // a played day is not counted as time-unknown-only
    assert!(!html.contains("class=\"a\""));
    // Destiny 2 is not listed twice; Balatro joins with its evidence
    assert_eq!("0,1,95;1,0,-1,0,1", d_str(&blob(&html), &idx("2026-12-14")));
}

#[test]
fn no_evidence_no_hatch_no_legend_and_old_short_texts_unchanged() {
    let html = page2(P2 {
        daily: &[("2026-12-14", 125)],
        ..P2::default()
    });
    assert!(!html.contains("class=\"a\""));
    assert!(!html.contains("time unknown<"));
    assert!(html.contains("<i class=\"l3\" title=\"Mon 14 Dec: 2 h 5 m\"></i>"));
    assert!(html.contains("<i></i>"));
    assert_eq!(0, blob(&html)["d"].as_object().unwrap().len());
}

#[test]
fn day_title_texts() {
    let d = date("2026-12-03");
    assert_eq!("Thu 3 Dec: 2 h 41 m, 2 games", heatmap::day_title(d, '3', 161, 2));
    assert_eq!("Thu 3 Dec: 20 m, 1 game", heatmap::day_title(d, '1', 20, 1));
    assert_eq!("Thu 3 Dec: played, time unknown", heatmap::day_title(d, '1', 0, 0));
    assert_eq!(
        "Thu 3 Dec: played, time unknown, 2 games",
        heatmap::day_title(d, 'a', 0, 2)
    );
    assert_eq!("Thu 3 Dec: no play", heatmap::day_title(d, '0', 0, 0));
    assert_eq!(
        "Thu 3 Dec: no data (before tracking began)",
        heatmap::day_title(d, 'n', 0, 0)
    );
}

#[test]
fn card_rows_are_ordered_known_then_unknown_length_then_evidence_with_ties_by_name() {
    let names = BTreeMap::from([(1, "B"), (2, "A"), (3, "C"), (4, "D")]);
    let rows = heatmap::tip_rows(
        &[hp(1, 30, true, "x"), hp(2, 30, true, "x"), hp(3, 0, false, "x")],
        &[unk(4, 2, false)],
        &|id| names[&id].to_string(),
    );
    assert_eq!(vec![2, 1, 3, 4], rows.iter().map(|r| r.game_id).collect::<Vec<_>>());
    assert_eq!(vec![30, 30, -1, -1], rows.iter().map(|r| r.minutes).collect::<Vec<_>>());
}

#[test]
fn json_cannot_break_out_of_the_script() {
    let html = page2(P2 {
        daily: &[("2026-12-14", 10)],
        plays: vec![("2026-12-14", vec![hp(4, 10, true, "steam")])],
        ..P2::default()
    });
    let raw = before(after(&html, "id=\"hmj\">"), "</template>");
    assert!(!(raw.contains('<') || raw.contains('>') || raw.contains('&') || raw.contains('\u{2028}')));
    assert_eq!(
        1,
        count(&html, "</script>"),
        "a name cannot close the template or the script"
    );
    // and the name comes back intact
    assert_eq!("Celeste <1> & \"co\" </script><!--", game_name(&blob(&html), 0));
    assert!(!html.contains("Celeste <1>"));
}

#[test]
fn card_game_table_uses_icon_then_tile_then_nothing() {
    let html = page2(P2 {
        daily: &[("2026-12-14", 60)],
        plays: vec![(
            "2026-12-14",
            vec![
                hp(1, 20, true, "steam"),
                hp(2, 20, true, "steam"),
                hp(3, 20, true, "steam"),
            ],
        )],
        art: BTreeMap::from([
            (
                1,
                GameArt {
                    poster: Some(ArtRef::new("https://cdn2.steamgriddb.com/thumb/p1.jpg", 267, 400, None)),
                    icon: Some(ArtRef::new("https://cdn2.steamgriddb.com/icon/i1.png", 64, 64, None)),
                    ..GameArt::default()
                },
            ),
            (
                2,
                GameArt {
                    poster: Some(ArtRef::new("https://cdn2.steamgriddb.com/thumb/p2.jpg", 267, 400, None)),
                    ..GameArt::default()
                },
            ),
        ]),
        ..P2::default()
    });
    let j = blob(&html);
    let g = j["g"].as_array().unwrap();
    let row = |name: &str| g.iter().find(|r| r[0].as_str() == Some(name)).unwrap().clone();
    assert_eq!("steam%7C1085660", row("Destiny 2")[1].as_str().unwrap());
    // the CDN host is put back by the script
    assert_eq!("/icon/i1.png", row("Destiny 2")[2].as_str().unwrap());
    assert_eq!(0, row("Destiny 2")[3].as_i64().unwrap());
    assert_eq!("D2", row("Destiny 2")[4].as_str().unwrap());
    assert_eq!("/thumb/p2.jpg", row("Balatro")[2].as_str().unwrap());
    assert_eq!(1, row("Balatro")[3].as_i64().unwrap());
    assert_eq!("", row("Halo 4")[2].as_str().unwrap());
    assert_eq!("H4", row("Halo 4")[4].as_str().unwrap());
}

#[test]
fn card_script_and_styles_handle_hover_tap_focus_and_escape() {
    let js = heatmap::JS;
    for s in [
        "mouseover",
        "mouseleave",
        "'click'",
        "focusin",
        "focusout",
        "'Escape'",
        "ArrowDown",
        "aria-describedby",
        "removeAttribute('title')",
        "textContent",
        "createElementNS",
    ] {
        assert!(script_has(js, s), "{s}");
    }
    assert!(
        script_has(js, "slice(0,D.max)") && script_has(js, "' more'"),
        "rows are capped"
    );
    assert!(
        !(js.contains("innerHTML") || js.contains("insertAdjacent") || js.contains("document.write")),
        "nothing from the data goes in as markup"
    );
    assert!(script_has(js, "D.cdn+u")); // the host and the other constants are in the card's data (tipJson)
    let j: Value = serde_json::from_str(&heatmap::tip_json(vec![], vec![], Obj::new())).unwrap();
    assert_eq!("https://cdn2.steamgriddb.com", j["cdn"].as_str().unwrap());
    assert_eq!(game_key::PREFIX, j["pre"].as_str().unwrap());
    assert_eq!(i64::from(heatmap::MAX_LISTED), j["max"].as_i64().unwrap());
    assert!(
        !(js.contains("preventDefault();return false") || js.contains("stopPropagation")),
        "no document-wide handler that traps the page"
    );
    assert!(script_has(js, "innerWidth<=640")); // phone: the card takes the tile's width
    let css = heatmap::CSS;
    assert!(
        css.contains(".hm-tip{position:absolute")
            && css.contains("var(--raised)")
            && css.contains("var(--border)")
            && css.contains("var(--r)")
    );
    assert!(
        css.contains(".hm-tip{")
            && css.contains("pointer-events:none")
            && css.contains(".hm-tip.pin{pointer-events:auto}")
    );
    assert!(css.contains(".hm-y i[title]{cursor:pointer}") && css.contains(".hm-y i[role=button]{cursor:pointer}"));
}

#[test]
fn every_day_cell_is_clickable_cursor() {
    assert!(heatmap::CSS.contains(".hm-y i[title]{cursor:pointer}"));
    assert!(heatmap::CSS.contains(".hm-y i.a,.hm-leg i.a{background:repeating-linear-gradient"));
}

fn hour(id: i32, h: &str, n: i32) -> HourRow {
    HourRow {
        game_id: id,
        hour: h.into(),
        count: n,
    }
}

#[test]
fn hours_become_london_days_across_dst() {
    // BST starts 28 Mar 2027 01:00 UTC: 23:00 UTC on the 27th is still the 27th (GMT), 23:00 UTC on 28 Jun is already the 29th.
    let m = heatmap::unknown_days(
        &[
            hour(1, "2027-03-27T23", 2),
            hour(1, "2027-03-28T00", 1),
            hour(1, "2027-06-28T23", 4),
            hour(2, "garbage", 1),
            hour(1, "2026-12-14T23", 1),
        ],
        &[hour(1, "2026-12-14T23", 1), hour(3, "2026-12-14T10", 1)],
        &london(),
    );
    // 23:00 GMT is the 27th; 00:00 UTC on the 28th is still GMT, the 28th
    assert_eq!(2, m[&date("2027-03-27")][0].achievements);
    assert_eq!(1, m[&date("2027-03-28")][0].achievements);
    assert_eq!(4, m[&date("2027-06-29")][0].achievements);
    let ids: HashSet<i32> = m[&date("2026-12-14")].iter().map(|u| u.game_id).collect();
    assert_eq!(HashSet::from([1, 3]), ids);
    let g1 = m[&date("2026-12-14")].iter().find(|u| u.game_id == 1).unwrap();
    assert!(g1.last_played);
    assert_eq!(1, g1.achievements);
    assert_eq!(4, m.len());
}

#[test]
fn breakdown_page_weight_stays_small() {
    let mut rnd = Lcg(4);
    let mut plays: BTreeMap<LocalDate, Vec<HeatPlay>> = BTreeMap::new();
    let mut daily: BTreeMap<LocalDate, i32> = BTreeMap::new();
    for i in 0..WINDOW_DAYS {
        if rnd.next_int(100) < 65 {
            let n = rnd.next_int(3);
            let mut l: Vec<HeatPlay> = Vec::new();
            for _ in 0..=n {
                let p = hp(
                    1 + rnd.next_int(40),
                    10 + rnd.next_int(200),
                    true,
                    ["steam", "ps5", "switch"][rnd.next_int(3) as usize],
                );
                if !l.iter().any(|x| x.game_id == p.game_id) {
                    l.push(p);
                }
            }
            let d = today().plus_days(-i);
            daily.insert(d, l.iter().map(|p| p.minutes).sum());
            plays.insert(d, l);
        }
    }
    let mk = |with_plays: bool| {
        let mut d = data(at("2026-12-15T21:10:00Z"));
        d.games = (1..=40).map(|i| game(i, &format!("Sample game {i}"), vec![])).collect();
        d.daily = Some(daily.clone());
        d.day_games = Some(if with_plays { plays.clone() } else { BTreeMap::new() });
        let mut sb = String::new();
        heatmap::render(&mut sb, &d, today(), &BTreeSet::new());
        sb.len()
    };
    eprintln!("heatmap chars without/with breakdown: {} / {}", mk(false), mk(true));
    assert!(mk(true) < 30_000); // 40 games over a year
}
