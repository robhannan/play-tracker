//! Ported from `HtmlTest.kt` (WP16 R3a): the main report page's rules.

mod report;

use playd_core::report::favicon;
use playd_core::report::platform_icons;
use playd_core::report::report_data::{
    HiddenGame, ReportCandidate, ReportData, ReportFact, ReportItem, fixes, fmt, weeks,
};
use report::*;

fn now() -> playd_core::zone::Instant {
    at("2026-12-16T12:00:00Z") // a Wednesday
}

fn d() -> ReportData {
    data(now())
}

#[test]
fn hidden_games_can_be_restored_even_when_the_library_is_empty() {
    let mut data = d();
    data.hidden_games = vec![HiddenGame {
        name: "Mothership <app>".into(),
        keys: vec![kref("android", "app.companion")],
    }];
    let html = render(&data, "csrf");
    assert!(html.contains("Hidden games (1)"));
    assert!(html.contains("Mothership &lt;app&gt;"));
    assert!(html.contains(r#"data-act="restore" data-keys="[&quot;android|app.companion&quot;]""#));
}

#[test]
fn overview_uses_the_latest_tracked_or_reported_day_for_display_and_sorting() {
    let reported = ReportFact::last_played_day(r#"{"last_played":"2024-06-10T23:30:00Z"}"#, &london()).unwrap();
    assert_eq!(date("2024-06-11"), reported);
    let mut data = d();
    data.games = vec![
        game(1, "Destiny 2", vec![]),
        game(2, "Tracked", vec![]),
        game(3, "Older", vec![]),
    ];
    data.totals = vec![
        total(1, "steam", Some(100), 0, None, None, None),
        total(2, "steam", Some(100), 10, None, Some("2024-06-12"), None),
        total(3, "steam", Some(100), 10, None, Some("2024-06-09"), None),
    ];
    data.reported_last = data.games.iter().map(|g| (g.id, reported)).collect();
    let html = render(&data, "c");
    let cards: Vec<&str> = parts(&html, "<article class=\"gc\"")
        .into_iter()
        .map(|c| before(c, "</article>"))
        .collect();
    assert_eq!(3, cards.len());
    assert!(cards[0].contains("data-l=\"2024-06-12\""));
    assert!(cards[2].contains("Destiny 2"));
    for card in &cards[1..] {
        assert!(card.contains("data-l=\"2024-06-11\""));
        assert!(card.contains(&format!("Last played {}", fmt::date_label(reported))));
        assert!(!card.contains("No tracked date"));
    }
}

#[test]
fn weekly_play_keeps_daily_details_without_poster_carousels() {
    let mut data = d();
    data.games = vec![
        game(1, "A & B", vec![key("steam", "1")]),
        game(2, "Other", vec![key("psn", "2")]),
    ];
    data.days = vec![
        day(1, "deck", "2026-12-14", 40, true),
        day(1, "steam", "2026-12-15", 30, true),
        day(1, "pc", "2026-12-16", 0, false),
        day(2, "ps4", "2026-12-15", 60, true),
        day(2, "ps4", "2026-12-12", 0, false),
    ];
    let html = render(&data, "c");
    let weekly = before(after(&html, r#"<details class="breakdown">"#), "</details>");
    assert!(weekly.starts_with(r#"<summary class="play-week">"#));
    assert!(weekly.find("week-toggle") > weekly.find("</summary>"));
    assert!(!weekly.contains(r#"class="shelf""#));
    assert!(!weekly.contains(r#"class="cover""#));
    assert!(weekly.contains(r#"href="/game/steam%7C1""#) && weekly.contains("A &amp; B"));
    assert!(weekly.contains("pi-steam") && weekly.contains("pi-deck") && weekly.contains("pi-pc"));
    let summaries: Vec<&str> = parts(weekly, r#"<span class="week-count" "#)
        .into_iter()
        .map(|s| before(s, "</summary>"))
        .collect();
    assert_eq!(2, summaries.len());
    assert!(summaries[0].contains("Played 3 of 7 days"));
    assert!(summaries[1].contains("Played 1 of 7 days"));
    assert!(summaries[0].contains("aria-current=\"date\""));
    assert!(!summaries[1].contains("aria-current"));
    assert_eq!(4, count(summaries[0], "Upcoming"));
    assert!(html.contains("played, time unknown"));
}

/// `Regex("""<div class="day[^"]*"><h3>([^<]+)""")`'s captures, trimmed.
fn day_headings(week: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut rest = week;
    while let Some(i) = rest.find("<div class=\"day") {
        let t = &rest[i + "<div class=\"day".len()..];
        rest = t;
        let Some(q) = t.find('"') else { break };
        let Some(h) = t[q..].strip_prefix("\"><h3>") else {
            continue;
        };
        let text = &h[..h.find('<').unwrap_or(h.len())];
        if !text.is_empty() {
            out.push(text.trim().to_string());
        }
    }
    out
}

#[test]
fn daily_breakdown_shows_newest_days_first_and_omits_future_days() {
    let html = render(&d(), "c");
    assert_eq!(2, count(&html, "Played 0 of 7 days"));
    let weeks: Vec<&str> = ["this-week", "last-week"]
        .iter()
        .map(|w| before(after(&html, &format!(r#"<section id="{w}">"#)), "</section>"))
        .collect();
    assert_eq!(vec!["Wed 16 Dec", "Tue 15 Dec", "Mon 14 Dec"], day_headings(weeks[0]));
    assert_eq!(
        vec![
            "Sun 13 Dec",
            "Sat 12 Dec",
            "Fri 11 Dec",
            "Thu 10 Dec",
            "Wed 9 Dec",
            "Tue 8 Dec",
            "Mon 7 Dec"
        ],
        day_headings(weeks[1])
    );
}

#[test]
fn minutes_are_written_as_hours_and_minutes() {
    assert_eq!("1 h 25 m", fmt::minutes(85));
    assert_eq!("2 h", fmt::minutes(120));
    assert_eq!("40 m", fmt::minutes(40));
    assert_eq!("0 m", fmt::minutes(0));
    assert_eq!("0 m", fmt::minutes(-5));
    assert_eq!("30 h 1 m", fmt::minutes(1801));
}

#[test]
fn text_from_outside_is_escaped_everywhere() {
    let evil = "<script>alert(1)</script> & \"q\" 'x'";
    let mut data = d();
    data.games = vec![game(
        1,
        evil,
        vec![key_how("steam", "<i>1", "name"), key_how("psn", "\"><b>", "name")],
    )];
    data.days = vec![day(1, "steam", "2026-12-16", 30, true)];
    data.totals = vec![total(
        1,
        "steam",
        Some(10),
        30,
        None,
        Some("2026-12-16"),
        Some("2026-12-16"),
    )];
    data.sources = vec![source(
        "steam",
        None,
        Some("2026-12-16T11:00:00Z"),
        Some(false),
        Some("<b>boom</b>"),
        None,
    )];
    data.items = vec![ReportItem {
        device: "PS<5".into(),
        start: "2026-12-15T19:00:00Z".into(),
        end: None,
        candidates: vec![ReportCandidate {
            game_name: "<c>".into(),
            key: kref("a\"b", "<id>"),
        }],
    }];
    let html = render(&data, "csrf<");
    assert!(!html.contains("<script>alert"));
    assert!(!html.contains("<b>boom"));
    assert!(!html.contains("<i>1"));
    assert!(!html.contains("\"><b>"));
    assert!(html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;q&quot; &#39;x&#39;"));
    assert!(html.contains("&lt;b&gt;boom&lt;/b&gt;"));
    // exactly our own script element (the page's inline JS) is present
    assert_eq!(1, count(&html, "<script"));
}

#[test]
fn settings_shows_source_status_and_keeps_direct_links() {
    let ok_a = source(
        "steam",
        Some("2026-12-16T11:00:00Z"),
        Some("2026-12-16T11:00:00Z"),
        Some(true),
        None,
        Some(3),
    );
    let ok_b = source(
        "xbox",
        Some("2026-12-16T10:00:00Z"),
        Some("2026-12-16T10:00:00Z"),
        Some(true),
        None,
        Some(0),
    );
    let mut data = d();
    data.sources = vec![ok_a.clone(), ok_b.clone()];
    let fine = render(&data, "c");
    assert!(fine.contains(
        "<details id=\"sources\" class=\"quietsrc\"><summary class=\"muted small\">All 2 sources ok · last run"
    ));
    assert!(fine.contains(r#"<section id="settings"><h2>Settings</h2><h3>Sources</h3>"#));
    assert!(fine.contains(r##"href="#settings" aria-label="Settings" "##));
    assert!(fine.contains("href=\"#sources\" class=\"sync ready\""));
    let mut bad_b = ok_b;
    bad_b.last_run_ok = Some(false);
    bad_b.error = Some("xbox network error".into());
    data.sources = vec![ok_a, bad_b];
    let bad = render(&data, "c");
    assert!(bad.contains("<details id=\"sources\" class=\"quietsrc\" open><summary class=\"muted small\"><span class=\"err\">1 source needs attention</span> · last run"));
    assert!(bad.find("id=\"sources\"") > bad.find("id=\"games\""));
    data.sources = vec![];
    assert!(render(&data, "c").contains(
        "<details id=\"sources\" class=\"quietsrc\" open><summary class=\"muted small\">No source has run yet"
    ));
    assert!(bad.contains("class=\"sync warning\"") && bad.contains("1 source needs attention"));
}

#[test]
fn the_phones_card_shows_its_last_send() {
    let t = Some("2026-12-16T11:00:00Z");
    let mut data = d();
    data.sources = vec![
        source("android", t, t, Some(true), None, Some(2)),
        source("steam", t, t, Some(true), None, Some(3)),
        source("gpg", t, t, Some(true), None, Some(1)),
        source("import:3ds", t, t, Some(true), None, Some(4)),
    ];
    let html = render(&data, "c");
    // the 3DS uploader (WP17) too, with the 3DS's icon
    assert!(html.contains("<h3>3DS play history <span class=\"pill ok\">ok</span></h3><p>Last send: "));
    assert!(html.contains("<span class=\"source-icon nintendo3ds\">"));
    assert!(html.contains("<h3>Android phone <span class=\"pill ok\">ok</span></h3><p>Last send: "));
    // the Mac's Google Play Games push (WP14 part B) is a send too
    assert!(html.contains("<h3>Google Play Games <span class=\"pill ok\">ok</span></h3><p>Last send: "));
    assert!(html.contains("<h3>Steam <span class=\"pill ok\">ok</span></h3><p>Last good run: "));
}

#[test]
fn the_empty_page_has_every_empty_state() {
    let html = render(&d(), "c");
    assert!(!html.contains("id=\"resolve\""), "no items: no resolve section");
    assert!(html.contains("No games yet."));
    assert!(html.contains("No source has run yet."));
    assert!(html.contains("This week"));
    assert!(html.contains("Last week"));
    assert!(html.contains("No play recorded."));
    assert!(html.contains("<meta name=\"viewport\""));
}

#[test]
fn the_page_is_self_contained() {
    let mut data = d();
    data.games = vec![game(1, "A", vec![key("steam", "1")])];
    data.days = vec![day(1, "steam", "2026-12-16", 5, true)];
    let html = render(&data, "c");
    assert!(!links_out(&html));
    assert!(!html.contains("url("));
    assert!(!html.contains("@import"));
    assert!(
        !html.replace(favicon::LINK, "").contains("<link"),
        "only the page's own icon is a link"
    );
    for img in tags(&html, "<img ") {
        assert!(img.contains(r#"src="/platforms/"#));
    }
    assert!(html.contains("prefers-color-scheme:dark"));
    assert!(html.contains("max-width:640px"));
}

#[test]
fn steam_remainder_and_xbox_pc_are_both_pc_and_their_label_names_the_source_only_when_a_game_has_both() {
    assert_eq!("PC", fmt::platform("steam", false));
    assert_eq!("PC", fmt::platform("pc", false));
    assert_eq!("PC (Steam)", fmt::platform("steam", true));
    assert_eq!("PC (Xbox)", fmt::platform("pc", true));
    assert_eq!("Steam Deck", fmt::platform("deck", true));
    assert_eq!("Mac", fmt::platform("mac", true));
    assert_eq!("Switch", fmt::platform("switch", false));
    assert_eq!("Switch 2", fmt::platform("switch2", false));
    assert!(fmt::pc_both(["steam", "pc", "deck"]));
    assert!(!fmt::pc_both(["steam", "deck"]));
    assert!(!fmt::pc_both(["pc"]));
    let mut data = d();
    data.games = vec![
        game(1, "Both", vec![key("steam", "1"), key_how("xbox", "X", "name")]),
        game(2, "SteamOnly", vec![key("steam", "2")]),
        game(3, "PcOnly", vec![key("xbox", "Y")]),
    ];
    data.days = vec![
        day(1, "steam", "2026-12-16", 10, true),
        day(2, "steam", "2026-12-16", 10, true),
        day(3, "pc", "2026-12-16", 10, true),
    ];
    // game 1's pc platform appears only in its lifetime totals, not on the day shown: the label is still per game
    data.totals = vec![
        total(1, "steam", Some(10), 10, None, None, None),
        total(1, "pc", Some(50), 0, None, None, None),
        total(2, "steam", Some(10), 10, None, None, None),
        total(3, "pc", Some(10), 10, None, None, None),
    ];
    let html = render(&data, "c");
    // ids and classes unchanged, labels differ
    let steam = platform_icons::use_icon("steam");
    let pc = platform_icons::use_icon("pc");
    assert!(html.contains(&format!("<span class=\"chip steam\">{steam}PC (Steam)</span>")));
    assert!(html.contains(&format!("<span class=\"chip steam\">{steam}PC</span>")));
    assert!(html.contains(&format!("<span class=\"chip pc\">{pc}PC</span>")));
    assert!(html.contains("aria-label=\"PC (Steam): "));
    assert!(html.contains("aria-label=\"PC (Xbox): "));
    // the Games tracked tooltips label platforms library-wide
    let rows = strip(&html, "<template class=\"ptt\">", "</template>");
    assert!(!rows.contains(&format!("<span class=\"chip pc\">{pc}PC (Xbox)</span>")));
    assert!(!before(&html, "</main>").contains(">Steam</span>"));
    assert!(!html.contains("</i>Steam "));
    assert!(html.contains(".steam{--pf:#af92ff") && html.contains(".xbox{--pf:#b2dc75"));
}

fn lum(h: &str) -> f64 {
    let c: Vec<f64> = (0..3)
        .map(|i| i64::from_str_radix(&h[1 + i * 2..3 + i * 2], 16).unwrap() as f64 / 255.0)
        .map(|v| {
            if v <= 0.03928 {
                v / 12.92
            } else {
                ((v + 0.055) / 1.055).powf(2.4)
            }
        })
        .collect();
    0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
}

fn is_hex(s: &str) -> bool {
    s.chars().all(|c| c.is_ascii_digit() || ('a'..='f').contains(&c))
}

#[test]
fn platform_fills_keep_readable_text_and_distinct_hues() {
    let html = render(&d(), "c");
    let mut fills: std::collections::HashMap<String, String> = std::collections::HashMap::new();
    // Regex("\\.(\\w+)\\{--pf:(#[0-9a-f]{6});--pt:(#[0-9a-f]{3,6})\\}")
    let mut rest = html.as_str();
    while let Some(i) = rest.find("{--pf:#") {
        let head = &rest[..i];
        let name_start = head
            .rfind(|c: char| !(c.is_alphanumeric() || c == '_'))
            .map_or(0, |j| j + 1);
        let name = &head[name_start..];
        let dot = name_start > 0 && head.as_bytes()[name_start - 1] == b'.';
        let t = &rest[i + "{--pf:".len()..];
        rest = &rest[i + 1..];
        if !dot || name.is_empty() || t.len() < 7 || !is_hex(&t[1..7]) {
            continue;
        }
        let fill = &t[..7];
        let Some(pt) = t[7..].strip_prefix(";--pt:#") else {
            continue;
        };
        let Some(close) = pt.find('}') else { continue };
        let fg = &pt[..close];
        if !(3..=6).contains(&fg.len()) || !is_hex(fg) {
            continue;
        }
        let fg = if fg.len() == 3 {
            let b: Vec<char> = fg.chars().collect();
            format!("#{0}{0}{1}{1}{2}{2}", b[0], b[1], b[2])
        } else {
            format!("#{fg}")
        };
        let (l1, l2) = (lum(fill), lum(&fg));
        let (a, b) = if l1 >= l2 { (l1, l2) } else { (l2, l1) };
        assert!((a + 0.05) / (b + 0.05) >= 4.5, "{name}");
        fills.insert(name.to_string(), fill.to_string());
    }
    assert_eq!(13, fills.len());
    let distinct: std::collections::HashSet<&String> = fills.values().collect();
    assert_eq!(fills.len(), distinct.len());
}

#[test]
fn platforms_get_their_own_colour_class_and_only_known_ones_become_classes() {
    let ps = [
        "steam",
        "deck",
        "mac",
        "ps5",
        "ps4",
        "switch2",
        "switch",
        "nintendo3ds",
        "xbox",
        "pc",
        "ea",
        "android",
    ];
    let mut data = d();
    data.games = ps
        .iter()
        .enumerate()
        .map(|(i, p)| game(i as i32 + 1, &format!("Game {p}"), vec![key(p, &i.to_string())]))
        .collect();
    data.days = ps
        .iter()
        .enumerate()
        .map(|(i, p)| day(i as i32 + 1, p, "2026-12-16", 10, true))
        .collect();
    let html = render(&data, "c");
    for p in ps {
        assert!(html.contains(&format!("<span class=\"chip {p}\">")), "{p}");
    }
    // an unknown platform id never reaches a class attribute
    let mut odd = d();
    odd.games = vec![game(1, "X", vec![key("steam", "1")])];
    odd.days = vec![day(1, "\"><i x=", "2026-12-16", 10, true)];
    let odd = render(&odd, "c");
    assert!(odd.contains("<span class=\"chip px\">"));
    assert!(!odd.contains("<span class=\"chip px\"><svg")); // no icon for a platform without one
    assert!(!odd.contains("class=\"chip \"><i"));
    assert!(!odd.contains("<i x="));
}

#[test]
fn hero_shows_week_comparison() {
    let g = game(1, "Alpha", vec![key("steam", "1")]);
    let days = vec![
        day(1, "steam", "2026-12-14", 60, true), // Mon
        day(1, "steam", "2026-12-15", 30, true), // Tue
        day(1, "steam", "2026-12-12", 20, true), // last Sat
    ];
    let mut data = d();
    data.games = vec![g];
    data.days = days.clone();
    let html = render(&data, "c"); // Wednesday with no play yet
    assert!(html.contains("<strong>1 h 30 m</strong>"));
    assert!(html.contains("↗&#xfe0e; 1 h 10 m</span> vs last week"));
    data.days = vec![days[2].clone()];
    assert!(render(&data, "c").contains("↘&#xfe0e; 20 m</span> vs last week"));
    let mut sixty = days[2].clone();
    sixty.minutes = 60;
    data.days = vec![days[0].clone(), sixty];
    assert!(render(&data, "c").contains("Same as last week"));
    assert!(html.contains("id=\"heat\"") && !html.contains("streak"));
}

#[test]
fn games_get_monogram_tiles_and_a_per_platform_bar() {
    let mut data = d();
    data.games = vec![game(1, "the witcher 3", vec![key("steam", "1")])];
    data.totals = vec![
        total(1, "steam", Some(100), 20, None, Some("2026-12-01"), Some("2026-11-20")),
        total(1, "ps5", Some(0), 30, None, None, None),
    ];
    let html = render(&data, "c");
    assert!(html.contains(">TW</span>"));
    assert!(
        html.contains("<div class=\"bar ptb\"")
            && html.contains("style=\"flex:120\"")
            && html.contains("style=\"flex:30\"")
    );
    assert!(html.contains("2 weeks ago"));
}

#[test]
fn game_cards_carry_no_merge_or_key_machinery() {
    let mut data = d();
    data.games = vec![game(
        1,
        "HELLDIVERS",
        vec![
            key("steam", "553850"),
            key_how("psn", "PPSA1", "name"),
            key_how("psn", "CUSA1", "name"),
            key_how("steam", "9", "user"),
        ],
    )];
    data.days = vec![day(1, "ps5", "2026-12-16", 85, true)];
    data.totals = vec![total(
        1,
        "ps5",
        Some(60),
        85,
        None,
        Some("2026-12-16"),
        Some("2026-12-16"),
    )];
    let html = render(&data, "c");
    for s in [
        "merged by name",
        "edited by you",
        "data-act=\"split\"",
        "data-act=\"reset\"",
        "choose keys",
        "Split selected",
        "psn|PPSA1",
    ] {
        assert!(!html.contains(s), "report page must not contain: {s}");
    }
    assert!(!html.contains("data-act=\"merge\""), "merging moved to the game page");
}

#[test]
fn game_names_in_week_rows_and_game_cards_link_to_their_detail_page() {
    let mut data = d();
    data.games = vec![
        game(
            1,
            "Hades <II>",
            vec![key("steam", "1145350"), key_how("psn", "A&B", "name")],
        ),
        game(2, "Orphan", vec![]),
    ];
    data.days = vec![
        day(1, "steam", "2026-12-16", 30, true),
        day(2, "steam", "2026-12-16", 10, true),
    ];
    data.totals = vec![total(
        1,
        "steam",
        Some(10),
        30,
        None,
        Some("2026-12-16"),
        Some("2026-12-16"),
    )];
    let html = render(&data, "c");
    let href = "href=\"/game/psn%7CA%26B\"";
    assert_eq!(
        2,
        count(&html, &format!("<a class=\"gl\" {href}>Hades &lt;II&gt;</a>")),
        "a link in the week row and in the games card"
    );
    assert!(!html.contains("<a class=\"gl\" href=\"/game/\""));
    assert!(
        html.contains(">Orphan<") && !html.contains(">Orphan</a>"),
        "a game with no keys stays plain text"
    );
    assert!(!links_out(&html));
}

#[test]
fn week_boundaries_are_monday_to_sunday_in_london_time() {
    let z = london();
    assert_eq!(date("2026-12-14"), weeks::monday(date("2026-12-20"))); // Sunday belongs to the week before
    assert_eq!(date("2026-12-21"), weeks::monday(date("2026-12-21")));
    assert_eq!(date("2026-12-14"), weeks::monday(date("2026-12-14")));
    // 23:30 UTC on Sunday 14 June 2026 is already Monday 15 June in London (BST)
    assert_eq!(date("2026-06-15"), weeks::today(at("2026-06-14T23:30:00Z"), &z));
    // and 00:30 UTC on a winter Monday is still Monday
    assert_eq!(date("2026-12-14"), weeks::today(at("2026-12-14T00:30:00Z"), &z));
    // 23:30 UTC on winter Sunday is Sunday
    assert_eq!(date("2026-12-13"), weeks::today(at("2026-12-13T23:30:00Z"), &z));
}

#[test]
fn play_goes_into_the_right_week_and_day() {
    let mut data = d();
    data.games = vec![game(1, "Alpha", vec![key("steam", "1")])];
    data.days = vec![
        day(1, "steam", "2026-12-13", 11, true), // Sunday: last week
        day(1, "steam", "2026-12-14", 22, true), // Monday: this week
        day(1, "steam", "2026-12-16", 33, true), // Wednesday (today)
        day(1, "steam", "2026-12-06", 44, true), // the Sunday before last week: neither
    ];
    let html = render(&data, "c");
    let this_week = before(after(&html, "<section id=\"this-week\">"), "</section>");
    let last_week = before(after(&html, "<section id=\"last-week\">"), "</section>");
    assert!(this_week.contains("Mon 14 Dec to Sun 20 Dec"));
    assert!(this_week.contains("55 m")); // 22 + 33 in the heading total
    assert!(this_week.contains("Wed 16 Dec") && this_week.contains("today"));
    assert!(
        !after(this_week, "</summary>").contains("Thu 17 Dec"),
        "days after today are not listed"
    );
    assert!(
        last_week.contains("Mon 7 Dec to Sun 13 Dec") && last_week.contains("Sun 13 Dec") && last_week.contains("11 m")
    );
    assert!(!(last_week.contains("44 m") || this_week.contains("44 m")));
    assert!(last_week.contains("Sat 12 Dec")); // a whole last week is listed, empty days included
}

#[test]
fn session_times_are_shown_in_local_time_where_known() {
    let mut data = data(at("2026-06-15T22:00:00Z"));
    data.games = vec![game(1, "Alpha", vec![key("mac", "com.x")])];
    data.days = vec![day(1, "mac", "2026-06-15", 130, true)];
    data.sessions = vec![session(
        Some(1),
        "mac",
        "2026-06-15T18:40:00Z",
        Some("2026-06-15T20:50:00Z"),
        "exact",
    )];
    let html = render(&data, "c");
    assert!(html.contains("19:40–21:50")); // BST
    assert!(html.contains("2 h 10 m"));
}

#[test]
fn lower_bound_totals_get_a_plus_and_unknown_ones_say_a_little_while() {
    let t = |p: &str, life: Option<i32>, tracked: i32, at: bool| {
        let mut t = total(1, p, life, tracked, None, None, None);
        t.lifetime_at_least = at;
        t
    };
    assert_eq!("31 h+", fmt::minutes_at_least(1860, true));
    assert_eq!("31 h", fmt::minutes_at_least(1860, false));
    assert_eq!("31 h+", fmt::total(&[t("switch", Some(1860), 0, true)]));
    assert_eq!("31 h 30 m+", fmt::total(&[t("switch", Some(1860), 30, true)]));
    // known minutes sum, any lower bound marks the sum
    assert_eq!(
        "4 h+",
        fmt::total(&[t("switch", Some(120), 0, true), t("steam", Some(100), 20, false)])
    );
    assert_eq!("2 h", fmt::total(&[t("steam", Some(100), 20, false)]));
    assert_eq!("played a little while", fmt::total(&[t("switch", None, 0, true)]));
    assert_eq!("30 m+", fmt::total(&[t("switch", None, 30, true)]));
    assert_eq!("played a little while", fmt::lifetime(&[t("switch", None, 0, true)]));
    assert_eq!("Switch Play Activity", fmt::source("import:switch-play-activity"));
}

#[test]
fn report_cards_show_plus_and_a_little_while() {
    let mut data = d();
    data.games = vec![
        game(
            1,
            "Mario Kart 8 Deluxe",
            vec![
                key_how("import:switch-play-activity", "title:mk8", "name"),
                key("nintendo", "01"),
            ],
        ),
        game(2, "Virtual Boy", vec![key("import:switch-play-activity", "title:vb")]),
    ];
    data.totals = vec![
        at_least(total(1, "switch", Some(2400), 0, None, None, None)),
        at_least(total(2, "switch", None, 0, None, None, None)),
    ];
    let html = render(&data, "c");
    assert!(html.contains("<span class=\"gt\">40 h+</span>"));
    assert!(html.contains("Before tracking 40 h+"));
    assert!(html.contains("aria-label=\"Switch: 40 h+\""));
    assert!(html.contains("<span class=\"gt\">played a little while</span>"));
    assert!(html.contains("aria-label=\"Switch: played a little while\""));
}

#[test]
fn unknown_minutes_say_so() {
    let mut data = d();
    data.games = vec![game(1, "X", vec![key("xbox", "1")])];
    data.days = vec![day(1, "xbox", "2026-12-16", 0, false)];
    assert!(render(&data, "c").contains("played, time unknown"));
}

#[test]
fn totals_show_lifetime_tracked_and_combined() {
    let mut data = d();
    data.games = vec![game(1, "Dual", vec![key("psn", "A"), key("steam", "1")])];
    data.totals = vec![
        total(
            1,
            "ps5",
            Some(600),
            90,
            Some("2020-01-01T00:00:00Z"),
            Some("2026-12-15"),
            Some("2026-12-10"),
        ),
        total(1, "steam", Some(60), 0, None, None, None),
    ];
    let html = render(&data, "c");
    let row = before(after(&html, "id=\"totals\""), "</section>");
    assert!(row.contains("12 h 30 m")); // 600+90+60 = 750 combined
    assert!(row.contains("Before tracking 11 h")); // 660 before tracking
    assert!(row.contains("Tracked 1 h 30 m")); // tracked
    assert!(row.contains("aria-label=\"PS5: 11 h 30 m\"") && row.contains("aria-label=\"PC: 1 h\""));
    assert!(row.contains("15 Dec 2026") && row.contains("yesterday"));
}

#[test]
fn sources_show_last_good_run_the_error_and_the_fix() {
    let mut data = d();
    data.sources = vec![
        source(
            "psn",
            Some("2026-12-14T10:00:00Z"),
            Some("2026-12-16T11:00:00Z"),
            Some(false),
            Some("PSN needs a new NPSSO"),
            None,
        ),
        source(
            "steam",
            Some("2026-12-16T11:00:00Z"),
            Some("2026-12-16T11:00:00Z"),
            Some(true),
            None,
            Some(3),
        ),
        source("xbox", None, None, None, None, None),
    ];
    let html = render(&data, "c");
    assert!(html.contains("1 source needs attention"));
    assert!(html.contains("PSN needs a new NPSSO"));
    assert!(html.contains("get a new NPSSO, then save it in Settings, Accounts and keys."));
    assert!(html.contains("Last good run: Mon 14 Dec 10:00"));
    assert!(html.contains("not run yet"));
    assert!(html.contains("Last good run: <span class=\"muted\">never</span>"));
}

#[test]
fn fixes_for_known_errors() {
    assert!(
        fixes::for_error("steam", Some("steam.apikey not set"))
            .unwrap()
            .contains("Settings, Accounts and keys (steam.apikey)")
    );
    assert!(
        fixes::for_error("xbox", Some("xbox.openxbl not set"))
            .unwrap()
            .contains("Settings, Accounts and keys (xbox.openxbl)")
    );
    assert!(
        fixes::for_error("psn", Some("PSN needs a new NPSSO"))
            .unwrap()
            .contains("playstation.com")
    );
    assert!(
        fixes::for_error("psn", Some("psn rate limited (429)"))
            .unwrap()
            .contains("temporary")
    );
    assert!(fixes::for_error("steam", Some("SomethingOdd")).is_none());
    assert!(fixes::for_error("steam", None).is_none());
}

#[test]
fn items_to_resolve_render_with_the_assign_action() {
    let mut data = d();
    data.games = vec![game(1, "Alpha", vec![key("psn", "A")])];
    data.items = vec![ReportItem {
        device: "ps5".into(),
        start: "2026-12-15T19:00:00Z".into(),
        end: Some("2026-12-15T21:00:00Z".into()),
        candidates: vec![ReportCandidate {
            game_name: "Alpha".into(),
            key: kref("psn", "A"),
        }],
    }];
    let html = render(&data, "c");
    assert!(html.contains("1 item to resolve"));
    assert!(html.contains("data-act=\"assign\""));
    assert!(html.contains("data-start=\"2026-12-15T19:00:00Z\""));
    assert!(!html.contains("Nothing to resolve."));
}

#[test]
fn the_merge_choices_list_games_by_name() {
    let choice = |name: &str, id: &str| playd_core::report::html::MergeChoice {
        name: name.into(),
        key: key("steam", id).key_ref(),
        art: None,
        played: false,
    };
    let options = playd_core::report::html::merge_options(&[choice("B", "1"), choice("a", "2")]);
    assert!(options.find(">a<") < options.find(">B<"));
    assert!(options.find(">a<").is_some());
}

#[test]
fn the_csrf_value_is_embedded() {
    assert!(render(&d(), "abc123").contains("<meta name=\"csrf\" content=\"abc123\">"));
}

#[test]
fn a_year_of_games_renders_quickly_and_not_huge() {
    let mut data = d();
    data.games = (1..=300)
        .map(|i| game(i, &format!("Game {i}"), vec![key("steam", &i.to_string())]))
        .collect();
    data.totals = data
        .games
        .iter()
        .map(|g| {
            let last = format!("2026-12-0{}", 1 + g.id % 9);
            total(g.id, "steam", Some(100), 20, None, Some(&last), Some("2026-12-01"))
        })
        .collect();
    data.days = data
        .games
        .iter()
        .take(60)
        .flat_map(|g| (14..=16).map(move |d| day(g.id, "steam", &format!("2026-12-{d}"), 30, true)))
        .collect();
    let t0 = std::time::Instant::now();
    let html = render(&data, "c");
    let ms = t0.elapsed().as_millis();
    assert!(ms < 1000, "took {ms} ms");
    assert!(html.len() < 600 * 1024);
}

#[test]
fn total_playtime_tile_sums_every_game_and_replaces_last_week() {
    let mut data = d();
    data.totals = vec![
        total(1, "ps5", Some(90_000), 120, None, None, None), // 1,502 h
        total(2, "steam", Some(600), 30, None, None, None),   // 10 h 30 m
        at_least(total(3, "switch", Some(2400), 0, None, None, None)),
        total(4, "xbox", None, 0, None, None, None), // unknown length
    ];
    data.games = (1..=4)
        .map(|i| game(i, &format!("g{i}"), vec![key("steam", &i.to_string())]))
        .collect();
    let html = render(&data, "c");
    let tile = before(after(&html, "<span class=\"muted\">Total playtime</span>"), "</div>");
    // 93,150 m = 1,552 h 30 m, whole hours, a lower bound because of the Switch figure
    assert!(tile.contains("<strong>Over 1,552 hours</strong>"), "{tile}");
    assert!(tile.contains("about 64 days · plus 1 game of unknown length"), "{tile}");
    assert!(!html.contains("<span class=\"muted\">Last week</span>"));
}
