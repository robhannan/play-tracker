//! Ported from `HeroTest.kt` (WP16 R3a): the header banner (last played game, its art, caption, icons) and the relative
//! "Updated" time. Replay's platform colours (`ReplayPage.colour`) are R3c's and stay in the Kotlin test.

mod report;

use std::collections::{BTreeMap, HashMap};

use playd_core::art::urls;
use playd_core::art::{ArtOrigin, ArtRole, ArtShape, ArtStatus};
use playd_core::report::art_view::{ArtRef, ArtRow, GameArt, SgdbMatchInfo, art_pick};
use playd_core::report::report_data::{
    ReportData, ReportDay, ReportGame, ReportSession, ReportSource, ReportTotal, fmt,
};
use playd_core::report::{favicon, hero, html, platform_icons};
use playd_core::zone::Instant;
use report::*;

fn now() -> Instant {
    at("2026-12-16T12:00:00Z")
}

fn hero_ref() -> ArtRef {
    ArtRef::new("https://cdn2.steamgriddb.com/hero_thumb/aaa.jpg", 849, 274, None)
}

fn poster() -> ArtRef {
    ArtRef::new("https://cdn2.steamgriddb.com/thumb/bbb.jpg", 267, 400, None)
}

fn logo() -> ArtRef {
    ArtRef::new("https://cdn2.steamgriddb.com/logo_thumb/ccc.png", 500, 150, None)
}

fn g(id: i32, name: &str) -> ReportGame {
    game(id, name, vec![key("steam", &id.to_string())])
}

#[derive(Default)]
struct D {
    days: Vec<ReportDay>,
    totals: Vec<ReportTotal>,
    sessions: Vec<ReportSession>,
    art: BTreeMap<i32, GameArt>,
    sources: Vec<ReportSource>,
    seen_at: HashMap<(i32, String), Instant>,
}

fn make(games: Vec<ReportGame>, d: D) -> ReportData {
    ReportData {
        games,
        days: d.days,
        totals: d.totals,
        sessions: d.sessions,
        art: d.art,
        sources: d.sources,
        seen_at: d.seen_at,
        ..data(now())
    }
}

fn t(id: i32, p: &str, last: Option<&str>) -> ReportTotal {
    total(id, p, None, 10, None, last, None)
}

fn pick_id(d: &ReportData) -> i32 {
    hero::last_played(d, &london()).unwrap().game.id
}

// ---- which game ----

#[test]
fn tracked_day_beats_an_older_last_played() {
    let d = make(
        vec![g(1, "A"), g(2, "B")],
        D {
            days: vec![day(2, "ps5", "2026-12-15", 30, true)],
            totals: vec![t(1, "steam", Some("2026-12-10"))],
            ..D::default()
        },
    );
    assert_eq!(2, pick_id(&d));
    assert_eq!("ps5", hero::last_played(&d, &london()).unwrap().platform);
}

#[test]
fn ties_go_by_session_then_minutes_then_id() {
    let games = vec![g(1, "A"), g(2, "B"), g(3, "C")];
    let days = vec![
        day(1, "steam", "2026-12-15", 90, true),
        day(2, "ps5", "2026-12-15", 20, true),
        day(3, "steam", "2026-12-15", 90, true),
    ];
    // no sessions: most minutes, then the lower id
    assert_eq!(
        1,
        pick_id(&make(
            games.clone(),
            D {
                days: days.clone(),
                ..D::default()
            }
        ))
    );
    // a later session start decides first
    let s = vec![
        session(Some(2), "ps5", "2026-12-15T21:00:00Z", None, "exact"),
        session(
            Some(1),
            "steam",
            "2026-12-15T10:00:00Z",
            Some("2026-12-15T11:30:00Z"),
            "exact",
        ),
    ];
    assert_eq!(
        2,
        pick_id(&make(
            games,
            D {
                days,
                sessions: s,
                ..D::default()
            }
        ))
    );
}

#[test]
fn a_day_without_sessions_ties_by_when_its_play_was_seen() {
    // Zelda on the Switch 2 (Nintendo: minutes per day, no sessions) and Pokémon on the phone (a session), both on the 16th
    let games = vec![g(1, "Zelda"), g(2, "Pokémon")];
    let mut zelda = day(1, "switch2", "2026-12-16", 30, true);
    zelda.basis = "daily".into();
    let mut poke = day(2, "android", "2026-12-16", 12, true);
    poke.basis = "sessions".into();
    let phone = vec![session(
        Some(2),
        "android",
        "2026-12-16T11:58:00Z",
        Some("2026-12-16T12:10:00Z"),
        "exact",
    )];
    let pick = |seen: Option<&str>| {
        let d = make(
            games.clone(),
            D {
                days: vec![zelda.clone(), poke.clone()],
                sessions: phone.clone(),
                seen_at: seen
                    .map(|s| HashMap::from([((1, "switch2".to_string()), at(s))]))
                    .unwrap_or_default(),
                ..D::default()
            },
        );
        hero::last_played(&d, &london()).unwrap().game.name.clone()
    };
    assert_eq!("Zelda", pick(Some("2026-12-16T15:04:00Z"))); // Zelda's minutes grew after the phone session ended
    assert_eq!("Zelda", pick(Some("2026-12-17T00:20:00Z"))); // late play, seen just after midnight
    assert_eq!("Pokémon", pick(Some("2026-12-16T10:04:00Z"))); // Zelda in the morning, then the phone
    assert_eq!("Pokémon", pick(Some("2026-12-16T12:05:00Z"))); // seen before the session ended
    assert_eq!("Pokémon", pick(None)); // never seen: a session still wins, as before
    assert_eq!("Pokémon", pick(Some("2026-12-18T09:00:00Z"))); // seen two days later: not about this day
}

#[test]
fn a_sessions_latest_moment_is_its_end() {
    let games = vec![g(1, "A"), g(2, "B")];
    let days = vec![
        day(1, "mac", "2026-12-15", 120, true),
        day(2, "android", "2026-12-15", 10, true),
    ];
    // A started first but ran past B's short session
    let s = vec![
        session(
            Some(1),
            "mac",
            "2026-12-15T10:00:00Z",
            Some("2026-12-15T13:00:00Z"),
            "exact",
        ),
        session(
            Some(2),
            "android",
            "2026-12-15T11:00:00Z",
            Some("2026-12-15T11:10:00Z"),
            "exact",
        ),
    ];
    assert_eq!(
        1,
        pick_id(&make(
            games,
            D {
                days,
                sessions: s,
                ..D::default()
            }
        ))
    );
}

#[test]
fn no_days_falls_back_to_totals_and_nothing_means_no_banner() {
    let d = make(
        vec![g(1, "A"), g(2, "B")],
        D {
            totals: vec![
                t(1, "steam", Some("2026-12-01")),
                t(2, "mac", Some("2026-12-09")),
                t(2, "steam", None),
            ],
            ..D::default()
        },
    );
    let p = hero::last_played(&d, &london()).unwrap();
    assert_eq!(2, p.game.id);
    assert_eq!("mac", p.platform);
    assert!(hero::last_played(&make(vec![], D::default()), &london()).is_none());
    let one = make(
        vec![g(1, "A")],
        D {
            totals: vec![t(1, "steam", None)],
            ..D::default()
        },
    );
    assert!(hero::last_played(&one, &london()).is_none());
    let html = render(&make(vec![], D::default()), "c");
    assert!(!html.contains("<a class=\"hbcap\""));
    assert!(html.contains("<header><div><h1><svg role=\"img\" aria-label=\"Playd\""));
}

// ---- which image ----

fn row(role: ArtRole, origin: ArtOrigin, url: &str, shape: ArtShape) -> ArtRow {
    ArtRow {
        source: "steam".into(),
        source_game_id: "1".into(),
        role,
        origin,
        url: url.into(),
        shape,
        width: 0,
        height: 0,
        full: None,
    }
}

#[test]
fn banner_image_order() {
    let sg = row(ArtRole::Backdrop, ArtOrigin::Sgdb, &hero_ref().src, ArtShape::Landscape);
    let plat = row(
        ArtRole::Backdrop,
        ArtOrigin::Platform,
        "https://cdn.cloudflare.steamstatic.com/steam/apps/1/header.jpg",
        ArtShape::Landscape,
    );
    let pos = row(
        ArtRole::Poster,
        ArtOrigin::Platform,
        "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg",
        ArtShape::Portrait,
    );
    let m = vec![SgdbMatchInfo {
        source: "steam".into(),
        source_game_id: "1".into(),
        status: ArtStatus::Ok,
        sgdb_id: Some(5),
        name: Some("A".into()),
        how: None,
    }];
    let a = art_pick::choose(&[sg, plat.clone(), pos.clone()], &m, &[]);
    assert_eq!(hero_ref().src, hero::image(Some(&a)).unwrap().0.src);
    let b = art_pick::choose(&[plat, pos.clone()], &m, &[]);
    assert!(hero::image(Some(&b)).unwrap().0.src.contains("header.jpg"));
    let c = art_pick::choose(&[pos], &[], &[]);
    let p = hero::image(Some(&c)).unwrap();
    assert!(p.1 && p.0.src.contains("library_600x900"), "poster stands in, blurred");
    assert!(hero::image(Some(&art_pick::choose(&[], &[], &[]))).is_none());
    assert!(hero::image(None).is_none());
}

// ---- markup ----

fn full_art() -> GameArt {
    GameArt {
        poster: Some(poster()),
        backdrop: Some(hero_ref()),
        logo: Some(logo()),
        ..GameArt::default()
    }
}

fn page(name: &str, art: Option<GameArt>) -> String {
    let d = make(
        vec![g(1, name)],
        D {
            days: vec![day(1, "steam", "2026-12-15", 30, true)],
            art: art.map(|a| BTreeMap::from([(1, a)])).unwrap_or_default(),
            ..D::default()
        },
    );
    render(&d, "c")
}

#[test]
fn banner_markup() {
    let html = page("Portal 2", Some(full_art()));
    let img = first_tag(&html, "<img class=\"hbimg\"").unwrap();
    assert!(
        img.contains(&format!("src=\"{}\"", hero_ref().src))
            && img.contains("alt=\"\"")
            && img.contains("aria-hidden=\"true\"")
            && img.contains("loading=\"eager\"")
            && img.contains("fetchpriority=\"high\"")
            && img.contains("decoding=\"async\"")
            && img.contains("referrerpolicy=\"no-referrer\"")
            && img.contains("onerror=\"this.remove()\""),
        "{img}"
    );
    // Regex("<a class=\"hbcap\" href=\"([^\"]+)\">.*?</a>")
    let start = html.find("<a class=\"hbcap\" href=\"").unwrap();
    let rest = &html[start..];
    let c = &rest[..rest.find("</a>").unwrap() + 4];
    let href = before(after(c, "href=\""), "\"");
    assert!(href.starts_with("/game/"));
    assert!(
        c.contains("Last played")
            && c.contains("aria-label=\"PC\"")
            && c.contains("<title>PC</title>")
            && c.contains("yesterday"),
        "{c}"
    );
    assert!(
        c.contains("class=\"hblogo\"")
            && c.contains("alt=\"Portal 2\"")
            && c.contains("onerror=\"var h=this.parentNode;h.className='';h.textContent=this.alt\""),
        "logo with the name as alt and the logo fallback"
    );
    assert!(
        html.contains("<header class=\"hb\">")
            && html.find("<h1><svg role=\"img\" aria-label=\"Playd\"") > html.find("hbimg"),
        "the title and nav sit on the banner"
    );
    assert_eq!(1, count(&html, "<script"), "still exactly one script");
}

#[test]
fn no_logo_shows_the_escaped_name_and_poster_only_is_blurred() {
    let html = page(
        "<b>Tom & \"Jerry\"</b>",
        Some(GameArt {
            poster: Some(poster()),
            ..GameArt::default()
        }),
    );
    assert!(html.contains("class=\"hbimg pz\""));
    assert!(html.contains("<span class=\"hbn\">&lt;b&gt;Tom &amp; &quot;Jerry&quot;&lt;/b&gt;</span>"));
    assert!(!html.contains("<b>Tom"));
}

#[test]
fn no_art_means_the_plain_header() {
    let html = page("Portal 2", None);
    assert!(!html.contains("class=\"hb\""));
    assert!(!html.contains("<a class=\"hbcap\""));
    assert!(html.contains("<header><div><h1><svg role=\"img\" aria-label=\"Playd\""));
    assert!(!page("Portal 2", Some(GameArt::default())).contains("<a class=\"hbcap\""));
}

#[test]
fn pc_label_names_the_source_when_both_exist() {
    let d = make(
        vec![g(1, "A")],
        D {
            days: vec![
                day(1, "pc", "2026-12-15", 30, true),
                day(1, "steam", "2026-12-01", 30, true),
            ],
            art: BTreeMap::from([(
                1,
                GameArt {
                    backdrop: Some(hero_ref()),
                    ..GameArt::default()
                },
            )]),
            ..D::default()
        },
    );
    assert!(render(&d, "c").contains("aria-label=\"PC (Xbox)\""));
}

#[test]
fn csp_and_image_hosts_unchanged() {
    let html = page("Portal 2", Some(full_art()));
    let mut rest = html.as_str();
    while let Some(i) = rest.find("src=\"http") {
        let t = &rest[i + 5..];
        let url = &t[..t.find('"').unwrap()];
        if url.starts_with("http://") || url.starts_with("https://") {
            assert!(urls::normalize(Some(url)).is_some(), "{url}");
        }
        rest = t;
    }
    assert!(
        !(html.replace(favicon::LINK, "").contains("<link ") || html.contains("url(http") || html.contains("@import"))
    );
}

// ---- icons ----

#[test]
fn every_platform_id_has_its_own_colour_in_both_themes() {
    for p in platform_icons::ids() {
        let rule = format!(".{p}{{--pf:#");
        let n = html::CSS
            .match_indices(&rule)
            .filter(|(i, _)| {
                let t = &html::CSS[i + rule.len()..];
                t.len() > 12 && t[..6].chars().all(|c| c.is_ascii_hexdigit()) && t[6..].starts_with(";--pt:")
            })
            .count();
        assert_eq!(2, n, "{p}: one dark and one light colour");
    }
}

#[test]
fn every_platform_id_has_an_icon() {
    let ids = [
        "ps5",
        "ps4",
        "switch2",
        "switch",
        "nintendo3ds",
        "xbox",
        "mac",
        "deck",
        "pc",
        "steam",
        "ea",
        "android",
    ];
    for p in ids {
        let label = fmt::platform(p, false);
        assert!(label != p, "{p} labelled");
        let s = platform_icons::svg(p, &label, "");
        let long_path = s.match_indices(" d=\"").any(|(i, _)| {
            let t = &s[i + 4..];
            t.find('"').is_some_and(|j| j >= 40)
        });
        assert!(
            s.starts_with("<svg")
                && s.contains("fill=\"currentColor\"")
                && s.contains("role=\"img\"")
                && s.contains(&format!("aria-label=\"{label}\""))
                && long_path,
            "{p}"
        );
    }
    let mut want: Vec<&str> = ids.to_vec();
    want.sort();
    let mut have = platform_icons::ids();
    have.sort();
    assert_eq!(want, have);
    assert_eq!("", platform_icons::svg("nope", "x", ""));
    assert!(platform_icons::svg("ps5", "<x>", "").contains("aria-label=\"&lt;x&gt;\""));
}

#[test]
fn chips_use_one_sprite_per_page() {
    let sprite = platform_icons::sprite();
    for p in platform_icons::ids() {
        assert!(sprite.contains(&format!("<symbol id=\"pi-{p}\"")), "{p}");
        let pw = if matches!(p, "switch2" | "nintendo3ds") {
            " pw"
        } else {
            ""
        };
        assert_eq!(
            format!("<svg class=\"ci{pw}\" aria-hidden=\"true\" focusable=\"false\"><use href=\"#pi-{p}\"/></svg>"),
            platform_icons::use_icon(p)
        );
    }
    assert_eq!("", platform_icons::use_icon("nope"));
    let d = make(
        vec![g(1, "Portal 2")],
        D {
            days: vec![day(1, "steam", "2026-12-15", 30, true)],
            ..D::default()
        },
    );
    let html = render(&d, "c");
    assert_eq!(1, count(&html, "<symbol id=\"pi-steam\""));
    assert!(html.contains(&format!(
        "<span class=\"chip steam\">{}",
        platform_icons::use_icon("steam")
    )));
}

// ---- Updated ----

#[test]
fn ago_boundaries() {
    let ago = |secs: i64| fmt::ago(Instant::of_epoch_second(now().second - secs), now());
    assert_eq!("just now", ago(0));
    assert_eq!("just now", ago(59));
    assert_eq!("just now", ago(-30));
    assert_eq!("1 minute ago", ago(60));
    assert_eq!("1 minute ago", ago(119));
    assert_eq!("2 minutes ago", ago(120));
    assert_eq!("59 minutes ago", ago(3599));
    assert_eq!("1 hour ago", ago(3600));
    assert_eq!("2 hours ago", ago(7200));
    assert_eq!("23 hours ago", ago(86399));
    assert_eq!("yesterday", ago(86400));
    assert_eq!("yesterday", ago(172_799));
    assert_eq!("2 days ago", ago(172_800));
    assert_eq!("3 days ago", ago(3 * 86400 + 5));
}

#[test]
fn updated_uses_the_last_successful_run() {
    let src = vec![
        source(
            "steam",
            Some("2026-12-16T11:55:00Z"),
            Some("2026-12-16T11:59:00Z"),
            Some(false),
            Some("boom"),
            Some(0),
        ),
        source(
            "psn",
            Some("2026-12-16T09:00:00Z"),
            Some("2026-12-16T09:00:00Z"),
            Some(true),
            None,
            Some(1),
        ),
        source("xbox", None, None, None, None, None),
    ];
    let html = render(
        &make(
            vec![],
            D {
                sources: src,
                ..D::default()
            },
        ),
        "c",
    );
    assert!(
        html.contains("Updated <time id=\"upd\" datetime=\"2026-12-16T11:55:00Z\" title=\"Wed 16 Dec 11:55 (Europe/London)\">5 minutes ago</time>"),
        "{html}"
    );
    assert!(
        script_has(&html, "byId('upd')") && script_has(&html, "setInterval"),
        "script refreshes it from the datetime attribute"
    );
    assert_eq!(1, count(&html, "<script"));
    assert!(render(&make(vec![], D::default()), "c").contains("No data collected yet"));
}
