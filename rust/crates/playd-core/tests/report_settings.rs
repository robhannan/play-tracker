//! R3a cases from ServerPanelTest and WantToPlayTest. Game detail belongs to R3b,
//! QR rendering to R3c and server actions to the receiver and host.
mod report;

use playd_core::derive;
use playd_core::model::Observation;
use playd_core::report::report_data::weeks;
use playd_core::report::server_panel::{ServerStatus, base_url, base_urls, sign_in_link};
use playd_core::report::want_to_play::{Move, WantToPlay, entries, match_, parse_body, upcoming};
use playd_core::report::{game_key, html};
use playd_core::zone::{Instant, Zone, signature};
use report::*;
use std::collections::HashMap;

#[test]
fn an_address_is_only_scheme_host_and_port() {
    for (input, expected) in [
        (" HTTP://192.168.1.20:8473/ ", "http://192.168.1.20:8473"),
        ("https://playd.home.example", "https://playd.home.example"),
        ("https://playd.tail1234.ts.net/", "https://playd.tail1234.ts.net"),
    ] {
        assert_eq!(base_url(Some(input)).as_deref(), Some(expected));
    }
    for bad in [
        "",
        "192.168.1.20:8473",
        "ftp://h",
        "http://h/report",
        "http://h?x=1",
        "http://u@h",
        "http://h:0",
        "http://h:65536",
        "http://h:08473",
        "http://-h",
        "http://a..b",
        "javascript:alert(1)",
        "http://h#x",
        "http://[::1]:8473",
    ] {
        assert_eq!(base_url(Some(bad)), None, "{bad}");
    }
    assert_eq!(
        base_urls(Some(
            "http://192.168.1.20:8473, https://playd.example  http://192.168.1.20:8473"
        ))
        .unwrap(),
        ["http://192.168.1.20:8473", "https://playd.example"]
    );
    assert!(base_urls(None).unwrap().is_empty());
    assert!(base_urls(Some("http://ok:1 nope")).unwrap_err().contains(r#""nope""#));
    assert_eq!(
        sign_in_link("https://playd.example", "abcd-efgh"),
        "https://playd.example/?code=ABCDEFGH"
    );
}

fn empty_server() -> ServerStatus {
    ServerStatus {
        urls: vec![],
        last_run: None,
        next_run: None,
        observations: 0,
        db_bytes: 0,
        log: vec![],
        zone: london(),
        zone_from_settings: false,
        default_zone: london(),
    }
}

#[test]
fn settings_shows_the_server_only_when_there_is_one() {
    let d = data(at("2026-12-22T14:00:00Z"));
    let page = |s: Option<&ServerStatus>| html::render(&d, "csrf", &london(), Some(&html::SetupShown::new()), s);
    assert!(!page(None).contains("This server"));
    let server = ServerStatus {
        urls: vec!["http://192.168.1.20:8473".into()],
        last_run: Some(at("2026-12-22T13:50:00Z")),
        next_run: Some(at("2026-12-22T14:50:00Z")),
        observations: 1976,
        db_bytes: 12_345_678,
        log: vec![
            "2026-12-22 13:50:00 first <b>".into(),
            "2026-12-22 13:51:00 second".into(),
        ],
        ..empty_server()
    };
    let html = page(Some(&server));
    for s in [
        "This server",
        "http://192.168.1.20:8473",
        "1,976",
        "12.3 MB",
        r#"data-server-action="pair""#,
        r#"data-server-action="sign-in""#,
        "13:51:00 second\n2026-12-22 13:50:00 first &lt;b&gt;",
    ] {
        assert!(html.contains(s), "{s}");
    }
    let unset = page(Some(&empty_server()));
    for s in ["PLAYD_URL", "not yet", "not booked", "Nothing logged yet"] {
        assert!(unset.contains(s), "{s}");
    }
}

#[test]
fn a_time_zone_is_a_region_name_and_the_report_follows_it() {
    assert_eq!(Zone::parse(Some(" Europe/Paris ")).unwrap().id(), "Europe/Paris");
    assert_eq!(Zone::parse(Some("UTC")).unwrap().id(), "UTC");
    for bad in [
        None,
        Some(""),
        Some("+02:00"),
        Some("Z"),
        Some("Nowhere/Place"),
        Some(&"x".repeat(65)),
    ] {
        assert!(Zone::parse(bad).is_none(), "{bad:?}");
    }
    let tokyo = Zone::region("Asia/Tokyo").unwrap();
    assert_eq!(signature("v2:1:2", &london()), "v2:1:2");
    assert_eq!(signature("v2:1:2", &tokyo), "v2:1:2|tz=Asia/Tokyo");
    let late = at("2026-12-22T20:00:00Z");
    assert_eq!(late.date(&london()), date("2026-12-22"));
    assert_eq!(late.date(&tokyo), date("2026-12-23"));
    assert_eq!(weeks::today(late, &tokyo), date("2026-12-23"));
    let server = ServerStatus {
        zone: Zone::region("Europe/Paris").unwrap(),
        zone_from_settings: true,
        default_zone: Zone::region("America/New_York").unwrap(),
        ..empty_server()
    };
    let html = html::render(
        &data(late),
        "csrf",
        &server.zone,
        Some(&html::SetupShown::new()),
        Some(&server),
    );
    for s in [
        "<strong>Europe/Paris</strong> (chosen here)",
        "data-server-zone",
        r#"<option value="Asia/Tokyo">"#,
        "Days are local (Europe/Paris)",
    ] {
        assert!(html.contains(s), "{s}");
    }
}

fn now(offset: i64) -> Instant {
    Instant::of_epoch_second(at("2026-12-18T10:00:00Z").second + offset)
}

fn choice(pick: &WantToPlay, offset: i64) -> Observation {
    parse_body(&pick.payload_text())
        .unwrap()
        .observation(now(offset), &offset.to_string())
}

fn restore(rows: &[Observation]) -> Vec<Observation> {
    Observation::parse_array(&Observation::to_json_array(rows).to_string(), false).unwrap()
}

fn titles(rows: &[Observation]) -> Vec<String> {
    entries(rows).into_iter().map(|p| p.title).collect()
}

fn no_play(rows: &[Observation]) {
    assert_eq!(
        derive::run(rows, &mut |_| {}, &london()),
        derive::run(&[], &mut |_| {}, &london())
    );
}

#[test]
fn restored_list_keeps_latest_choices_and_never_creates_play() {
    let mut rows = vec![
        choice(&WantToPlay::new("Outer   Wilds "), 0),
        choice(&WantToPlay::new("Hades"), 1),
        choice(&WantToPlay::new("outer wilds"), 2),
    ];
    assert_eq!(titles(&rows), ["Hades", "Outer Wilds"]);
    rows.push(choice(
        &WantToPlay {
            add: false,
            ..WantToPlay::new("HADES")
        },
        3,
    ));
    let mut restored = restore(&rows);
    restored.reverse();
    assert_eq!(titles(&restored), ["Outer Wilds"]);
    no_play(&restored);
    restored.push(choice(&WantToPlay::new("Hades"), 4));
    assert_eq!(titles(&restored), ["Hades", "Outer Wilds"]);
}

fn shelf(html: &str) -> &str {
    before(after(html, r#"<section id="want">"#), "</section>")
}

#[test]
fn search_upgrades_title_and_keeps_distinct_editions_through_backup() {
    let old = WantToPlay {
        igdb_id: Some(12),
        cover_id: Some("co_old".into()),
        year: Some(2006),
        ..WantToPlay::new("Prey")
    };
    let new = WantToPlay {
        igdb_id: Some(14),
        cover_id: Some("co_new".into()),
        year: Some(2017),
        ..WantToPlay::new("Prey")
    };
    let mut rows = vec![
        choice(&WantToPlay::new("prey"), 0),
        choice(&old, 1),
        choice(&new, 2),
        choice(&old, 3),
        choice(&WantToPlay::new("PREY"), 4),
    ];
    let picks = entries(&restore(&rows));
    assert_eq!(picks, [new.clone(), old.clone()]);
    assert_eq!(match_(&picks, "Prey (2006)", Some(12)), Some(&old));
    assert_eq!(match_(&picks, "Prey", None), None);
    rows.push(choice(
        &WantToPlay {
            add: false,
            ..old.clone()
        },
        10,
    ));
    assert_eq!(entries(&rows), std::slice::from_ref(&new));
    let mut d = data(now(0));
    d.wanted_games = picks;
    let html = render(&d, "csrf");
    for s in [
        r#"class="want-grip" data-id="14""#,
        r#"id="want-reorder" role="switch" aria-checked="false""#,
        "https://images.igdb.com/igdb/image/upload/t_cover_big/co_new.jpg",
        ">2006</span>",
    ] {
        assert!(html.contains(s), "{s}");
    }
    d.games.push(game(1, "Prey", vec![key("steam", "1")]));
    let ambiguous = render(&d, "csrf");
    assert_ne!(old.page_key(), new.page_key());
    for pick in &d.wanted_games {
        let url = game_key::href(&pick.page_key());
        assert!(html.contains(&format!(r#"<a class="gl" href="{url}">Prey</a>"#)));
        assert_eq!(game_key::parse_path(&url), Some(pick.page_key()));
        assert!(shelf(&ambiguous).contains(&url));
    }
}

#[test]
fn moves_survive_restore_without_changing_editions_or_creating_play() {
    let plain = WantToPlay::new("Hades");
    let old = WantToPlay {
        igdb_id: Some(12),
        ..WantToPlay::new("Prey")
    };
    let new = WantToPlay {
        igdb_id: Some(14),
        ..WantToPlay::new("Prey")
    };
    let picks = [plain.clone(), old.clone(), new.clone()];
    let mut rows = vec![choice(&plain, 0), choice(&old, 1), choice(&new, 2)];
    let front = Move {
        move_: plain.page_key().source_game_id,
        before: Some("14".into()),
    };
    rows.push(front.observation(&picks, now(3), "3").unwrap());
    assert_eq!(entries(&rows), [plain, new, old.clone()]);
    let end = Move {
        move_: "14".into(),
        before: None,
    };
    rows.push(end.observation(&picks, now(4), "4").unwrap());
    let mut restored = restore(&rows);
    restored.reverse();
    assert_eq!(entries(&restored), picks);
    no_play(&restored);
    restored.push(choice(&WantToPlay::new("Doom"), 5));
    restored.push(choice(&WantToPlay { add: false, ..old }, 6));
    assert_eq!(titles(&restored), ["Doom", "Hades", "Prey"]);
    for m in [
        Move {
            move_: "12".into(),
            before: Some("99".into()),
        },
        Move {
            move_: "99".into(),
            before: None,
        },
    ] {
        assert!(m.observation(&picks, now(0), "invalid").is_err());
    }
}

#[test]
fn marks_unreleased_picks() {
    let today = date("2026-12-18");
    let pick = WantToPlay {
        igdb_id: Some(40),
        year: Some(2027),
        ..WantToPlay::new("Hollow Knight: Silksong")
    };
    let plain = WantToPlay::new("Hades");
    for (year, expected) in [
        (Some(2027), Some("Coming 2027")),
        (Some(2026), None),
        (None, Some("Date TBA")),
    ] {
        assert_eq!(
            upcoming(&WantToPlay { year, ..pick.clone() }, &HashMap::new(), today).as_deref(),
            expected
        );
    }
    assert_eq!(upcoming(&plain, &HashMap::from([(40, None)]), today), None);
    for (day, expected) in [
        (None, Some("Date TBA")),
        (Some("2028-12-31"), Some("Coming 2028")),
        (Some("2026-12-31"), Some("Coming Dec")),
        (Some("2026-12-18"), None),
    ] {
        let releases = HashMap::from([(40, day.map(|s| date(s).epoch_day() * 86400))]);
        assert_eq!(upcoming(&pick, &releases, today).as_deref(), expected);
    }
    let mut d = data(now(0));
    d.wanted_games = vec![pick, plain];
    d.want_releases.insert(40, None);
    let html = render(&d, "csrf");
    assert_eq!(count(after(&html, r#"<section id="want">"#), "want-soon"), 1);
    assert!(html.contains(r#"<div class="gc upcoming">"#) && html.contains(">Date TBA</span>"));
}

#[test]
fn rejects_invalid_input() {
    for body in [
        "bad",
        r#"{"title":"A","add":true,"igdbId":0}"#,
        r#"{"title":"A","add":true,"igdbId":123,"coverId":"../bad"}"#,
        r#"{"title":"  ","add":true}"#,
        r#"{"title":1,"add":true}"#,
        r#"{"title":"Game","add":"false"}"#,
        &format!(r#"{{"title":"{}","add":true}}"#, "x".repeat(513)),
    ] {
        assert!(parse_body(body).is_err(), "{body}");
    }
}

#[test]
fn opens_saved_details_unless_there_is_a_unique_library_match() {
    let mut d = data(now(0));
    d.wanted_games = vec![WantToPlay::new("outer wilds"), WantToPlay::new("<script>")];
    let html = render(&d, "csrf");
    let empty = shelf(&html);
    assert!(empty.contains("Search IGDB"));
    assert!(!empty.contains("Add title only"));
    assert!(empty.contains("&lt;script&gt;"));
    let saved = game_key::href(&WantToPlay::new("Outer Wilds").page_key());
    assert!(empty.contains(&saved));
    d.games.push(game(1, "Outer Wilds", vec![key("steam", "1")]));
    assert!(shelf(&render(&d, "csrf")).contains("/game/steam%7C1"));
    d.games.push(game(2, "Outer Wilds", vec![key("steam", "1")]));
    assert!(shelf(&render(&d, "csrf")).contains(&saved));
}
