//! ReplayTest.kt, excluding the HTTP route (R4).
use playd_core::report::{
    art_view::{ArtRef, GameArt},
    replay::{self, ReplayInput, ReplayUnlock, compute},
    replay_page,
    report_data::{HeatUnk, ReportDay, ReportGame, ReportKey, ReportSession},
};
use playd_core::zone::{Instant, LocalDate, Zone};

fn date(s: &str) -> LocalDate {
    LocalDate::parse(s).unwrap()
}
fn day(game_id: i32, p: &str, d: &str, m: i32) -> ReportDay {
    ReportDay {
        game_id,
        platform: p.into(),
        date: d.into(),
        minutes: m,
        known: m > 0,
        basis: "delta".into(),
    }
}
fn input(days: Vec<ReportDay>) -> ReplayInput {
    let games = [
        ("Hades II", "steam"),
        ("Astro Bot", "psn"),
        ("Forza Horizon 5", "xbox"),
        ("Destiny 2", "steam"),
    ]
    .into_iter()
    .enumerate()
    .map(|(i, (name, source))| {
        let id = i as i32 + 1;
        ReportGame::new(id, name, vec![ReportKey::new(source, &id.to_string(), "exact")])
    })
    .collect();
    ReplayInput {
        games,
        days,
        now: Instant::parse("2026-12-18T12:00:00Z").unwrap(),
        year: 2026,
        years: vec![2026, 2025],
        ..Default::default()
    }
}
fn page(input: &ReplayInput) -> String {
    let z = Zone::london();
    replay_page::render(&compute(input, &z), input, &z)
}
#[test]
fn ranks_by_known_minutes_then_days() {
    let data = input(vec![
        day(1, "steam", "2026-03-01", 120),
        day(1, "deck", "2026-03-02", 60),
        day(2, "ps5", "2026-03-01", 200),
        day(3, "xbox", "2026-04-01", 0),
        day(3, "xbox", "2026-04-02", 0),
        day(4, "steam", "2025-12-31", 500),
    ]);
    let s = compute(&data, &Zone::london());
    assert_eq!(s.games.iter().map(|g| g.game.id).collect::<Vec<_>>(), [2, 1, 3]);
    assert_eq!((s.minutes, s.active_days, s.days_in_year), (380, 4, 352));
    assert!(s.has_unknown && s.games[2].unknown && s.partial);
    assert_eq!(s.games[1].platforms, ["steam", "deck"]);
    assert_eq!(
        s.platforms.iter().map(|p| p.platform.as_str()).collect::<Vec<_>>(),
        ["ps5", "steam", "deck", "xbox"]
    );
    assert_eq!(s.busiest_month, Some(3));
    let d = s.busiest_day.unwrap();
    assert_eq!((d.date, d.minutes), (date("2026-03-01"), 320));
    let html = page(&data);
    let slide = html
        .split("aria-label=\"Platforms\"")
        .nth(1)
        .unwrap()
        .split("</section>")
        .next()
        .unwrap();
    assert!(slide.split("<h2").next().unwrap().contains("#pi-ps5"));
    assert!(slide.contains("--d:1;color:#70deeb\">PS5</h2>"));
    assert!(slide.split("<ul").nth(1).unwrap().contains("#pi-steam"));
}
#[test]
fn latest_streak_wins_ties() {
    let d = date("2026-01-01");
    let st = replay::streak([0, 1, 4, 5, 6, 31, 32, 33].map(|n| d.plus_days(n))).unwrap();
    assert_eq!((st.days, st.from, st.to), (3, date("2026-02-01"), date("2026-02-03")));
    assert!(replay::streak([]).is_none())
}
#[test]
fn evidence_is_play_without_extra_minutes() {
    let mut data = input(vec![day(1, "steam", "2026-05-01", 30)]);
    data.unlocks = [
        ("Common", "2026-05-10T20:00:00Z", 40.),
        ("Rare one", "2026-05-10T21:00:00Z", 0.4),
        ("Last year", "2025-05-10T21:00:00Z", 0.1),
    ]
    .into_iter()
    .map(|(name, at, r)| ReplayUnlock {
        game_id: 3,
        name: name.into(),
        earned_at: at.into(),
        rarity: Some(r),
        ..Default::default()
    })
    .collect();
    data.evidence.insert(
        date("2026-05-10"),
        vec![HeatUnk {
            game_id: 3,
            achievements: 2,
            last_played: false,
        }],
    );
    let s = compute(&data, &Zone::london());
    assert_eq!((s.active_days, s.unlocks, s.minutes), (2, 2, 30));
    assert_eq!(s.rarest.unwrap().name, "Rare one");
    assert_eq!((s.games[1].days, s.games[1].achievements), (1, 2));
    assert!(s.games[1].unknown);
    assert_eq!((s.sources.evidence_only, s.sources.tracked), (1, 1));
    let mut imported = day(1, "ps5", "2026-05-01", 10);
    imported.basis = "import".into();
    data.days.push(imported);
    let s = compute(&data, &Zone::london());
    assert!(s.approximate);
    assert_eq!(s.sources.imported, 0);
}
#[test]
fn old_games_finished_stories_completed_lists_and_persona() {
    let mut data = input(vec![
        day(1, "steam", "2026-02-01", 900),
        day(2, "ps5", "2026-02-02", 100),
        day(4, "steam", "2026-03-01", 90),
    ]);
    data.first_seen = [
        (1, date("2026-02-01")),
        (2, date("2024-02-02")),
        (4, date("1970-01-01")),
    ]
    .into();
    data.finished = [(1, date("2026-02-01")), (2, date("2025-03-03"))].into();
    data.completed.insert(1);
    let s = compute(&data, &Zone::london());
    assert_eq!(s.new_games.len(), 1);
    assert_eq!(s.new_games[0].game.id, 1);
    assert_eq!(s.finished.len(), 1);
    assert_eq!(s.finished[0].0.game.id, 1);
    assert_eq!(s.completed[0].game.id, 1);
    let p = s.persona.unwrap();
    assert_eq!(p.key, "devotee");
    assert!(p.why.contains("Hades II"));
}
#[test]
fn timed_sessions_split_at_local_hour_boundaries() {
    let mut data = input(vec![day(1, "mac", "2026-07-01", 105)]);
    data.sessions = (1..=5)
        .map(|d| ReportSession {
            game_id: Some(1),
            platform: "mac".into(),
            start: format!("2026-07-0{d}T20:30:00Z"),
            end: Some(format!("2026-07-0{d}T22:15:00Z")),
            basis: "exact".into(),
        })
        .collect();
    let s = compute(&data, &Zone::london());
    assert_eq!(&s.hours.unwrap()[21..], [150, 300, 75]);
    assert_eq!((s.session_count, s.longest_session.unwrap().1), (5, 105));
    assert_eq!(s.persona.unwrap().key, "owl");
    assert!(page(&data).contains("peaked around <b>22:00</b>"));
    data.sessions.pop();
    assert!(compute(&data, &Zone::london()).hours.is_none());
}
#[test]
fn year_switch_and_bounds() {
    let now = input(vec![]).now;
    let zone = Zone::london();
    for (at, y) in [("2027-01-14T23:59:59Z", 2026), ("2027-01-15T00:00:00Z", 2027)] {
        assert_eq!(replay::default_year(Instant::parse(at).unwrap(), &zone), y)
    }
    for good in ["/replay?y=2025", "/replay?x=1&y=2025", "/replay?y=٢٠٢٥"] {
        assert_eq!(replay_page::year_param(good, now, &zone), Some(2025))
    }
    for bad in [
        "/replay",
        "/replay?y=",
        "/replay?y=20255",
        "/replay?y=abcd",
        "/replay?y=1900",
        "/replay?y=2099",
        "/replay?y=-202",
    ] {
        assert_eq!(replay_page::year_param(bad, now, &zone), None)
    }
}
#[test]
fn names_escaped_no_remote_scripts_and_card_excludes_navigation() {
    let mut data = input(vec![
        day(1, "steam", "2026-03-01", 300),
        day(2, "ps5", "2026-03-02", 30),
    ]);
    data.games[0].name = "<script>alert(1)</script>\"&".into();
    data.unlocks.push(ReplayUnlock {
        game_id: 1,
        name: "<b>x</b>".into(),
        earned_at: "2026-03-01T10:00:00Z".into(),
        rarity: Some(1.5),
        icon: Some("https://shared.akamai.steamstatic.com/a.jpg".into()),
        ..Default::default()
    });
    data.art.insert(
        1,
        GameArt {
            poster: Some(ArtRef {
                src: "https://cdn2.steamgriddb.com/p.png".into(),
                width: 600,
                height: 900,
                large: None,
            }),
            ..Default::default()
        },
    );
    let html = page(&data);
    for bad in ["<script>alert", "<b>x</b>", "@import", "url("] {
        assert!(!html.contains(bad))
    }
    for good in [
        "&lt;script&gt;alert(1)&lt;/script&gt;&quot;&amp;",
        "href=\"/replay?y=2025\"",
        "href=\"/game/steam%7C1\"",
        "Your game of the year",
    ] {
        assert!(html.contains(good))
    }
    assert!(html.contains("<img "));
    for src in html.split(" src=\"").skip(1) {
        assert!(
            src.starts_with("https://cdn2.steamgriddb.com/")
                || src.starts_with("https://shared.akamai.steamstatic.com/")
        )
    }
    for img in html.split("<img ").skip(1) {
        assert!(
            img.split('>')
                .next()
                .unwrap()
                .contains("referrerpolicy=\"no-referrer\"")
        )
    }
    let card = html
        .split("aria-label=\"Summary\"")
        .nth(1)
        .unwrap()
        .split("class=\"sc-status\"")
        .next()
        .unwrap();
    assert!(
        card.contains("<div class=\"sc-box\" data-year=\"2026\">")
            && card.contains("<div class=\"sc-wait\" hidden><svg ")
            && card.contains("id=\"playd-loading\"")
            && card.contains("data-cover=\"/replay/cover/1\"")
            && !card.contains("Replay another year")
    );
    assert!(html.contains(
        r#"<button type="button" class="sc-share sc-icon" aria-label="Share image" title="Share image" hidden><svg "#
    ));
    assert!(
        html.contains(
            r#"<button type="button" class="sc-save sc-icon" aria-label="Save image" title="Save image"><svg "#
        )
    );
}
#[test]
fn single_game_and_empty_year() {
    let mut data = input(vec![day(2, "ps5", "2026-05-17", 120)]);
    let html = page(&data);
    for part in ["wall fan", "pathLength=\"100\"", ">17</text>", "Astro Bot"] {
        assert!(html.contains(part))
    }
    assert!(!html.contains("<img "));
    data.year = 2023;
    let html = page(&data);
    assert!(html.contains("Nothing recorded for 2023.") && html.contains("href=\"/replay?y=2026\""));
    assert!(!html.contains("class=\"sc-save") && !html.contains("game of the year"));
}

#[test]
fn both_occurrences_of_the_autumn_hour_count() {
    let mut data = input(vec![day(1, "mac", "2026-10-25", 120)]);
    data.sessions = vec![
        ReportSession {
            game_id: Some(1),
            platform: "mac".into(),
            start: "2026-10-25T00:00:00Z".into(),
            end: Some("2026-10-25T02:00:00Z".into()),
            basis: "exact".into()
        };
        replay::MIN_SESSIONS
    ];
    let s = compute(&data, &Zone::london());
    let hours = s.hours.unwrap();
    assert_eq!(hours[1], 120 * replay::MIN_SESSIONS as i32);
    assert_eq!(hours.iter().sum::<i32>(), hours[1]);
}
