//! GamePageTest and the detail-page cases of the achievement, story, IGDB, goal and preference tests.
mod report;
use playd_core::{
    ach::{
        dlc::DlcProgress,
        items::AchItem,
        row::AchRow,
        story_results::{StoryMemberRow, StoryResult, StoryState},
    },
    art::{ArtRole, ArtStatus},
    goals::{GoalSheet, GoalStatus, text},
    igdb::{meta, parse},
    json::{OrgJson, Value, org_json_string},
    prefs::{GamePrefs, Pref},
    report::{
        ach_view,
        art_view::{ArtRef, GameArt, SgdbAttention, SgdbInfo, SgdbMatchInfo},
        game_page,
        igdb_view::{self, IgdbDetail, IgdbMatchInfo},
        played_choice::PlayedChoice,
        report_data::{GameDetail, ReportFact},
        story_view::{self, StoryDetail},
        want_to_play::WantToPlay,
    },
    sources::xbox::XboxEdition,
};
use report::*;

fn detail() -> GameDetail {
    GameDetail {
        now: at("2026-12-16T12:00:00Z"),
        game: game(1, "Game", vec![key("steam", "42")]),
        ..Default::default()
    }
}
fn page(d: &GameDetail) -> String {
    game_page::render(d, "csrf-x", &london())
}
fn body(s: &str) -> &str {
    before(after(s, "<body>"), "<script>")
}
fn has(s: &str, parts: &[&str]) {
    for part in parts {
        assert!(s.contains(part), "missing {part}");
    }
}
fn lacks(s: &str, parts: &[&str]) {
    for part in parts {
        assert!(!s.contains(part), "unexpected {part}");
    }
}
fn fact(src: &str, id: &str, p: &str, title: &str, json: &str) -> ReportFact {
    ReportFact::parse(src, id, Some(p), Some(title), "2026-12-15T00:00:00Z", json).unwrap()
}

#[test]
fn empty_game_and_untrusted_titles() {
    let mut d = detail();
    d.game.name = "A & <script>bad()</script>".into();
    d.game.keys = vec![key("steam", "a\"<b>")];
    let html = game_page::render(&d, "\"<&", &london());
    has(
        &html,
        &[
            "A &amp; &lt;script&gt;",
            "a&quot;&lt;b&gt;",
            "content=\"&quot;&lt;&amp;\"",
            "No totals yet.",
            "No tracked play yet.",
            "Not played since tracking began.",
            "time not reported",
            "No tracked play in the last 26 weeks",
            "Nothing stored from the platforms",
            "Back to report",
        ],
    );
    lacks(
        body(&html),
        &[
            "<script>bad",
            "<section id=\"achievements\"",
            "class=\"wk\"",
            "id=\"when\"",
            "src=\"https://",
            "<section class=\"about\"",
        ],
    );
}

#[test]
fn merged_names_and_primary_key_controls_are_in_the_linked_platforms_dialog() {
    let mut d = detail();
    d.game.keys.push(key_how("psn", "A", "name"));
    d.facts = vec![
        fact("steam", "42", "steam", "Game", "{}"),
        fact("psn", "A", "ps5", "Other & title", "{}"),
    ];
    let html = page(&d);
    let keys = before(
        after(body(&html), r#"<dialog class="sheet" aria-label="Linked platforms">"#),
        "</dialog>",
    );
    has(
        keys,
        &[
            "merged by name",
            "data-act=\"split\"",
            "data-act=\"primary\" data-k=\"psn|A\"",
            "Make Other &amp; title the primary name",
            ">primary</span>",
            "id=\"keys\"",
        ],
    );
    lacks(keys, &["data-act=\"primary\" data-k=\"steam|42\"", "id=\"art\""]);
    has(
        body(&html),
        &[
            r##"<a href="#keys" aria-haspopup="dialog">Manage linked platforms</a>"##,
            r##"<a href="#art" aria-haspopup="dialog">Change artwork</a>"##,
            r#"<dialog class="sheet" aria-label="Artwork">"#,
        ],
    );
    lacks(body(&html), &["<details class=\"adv\"", "id=\"advanced\""]);
    assert!(html.find("id=\"history\"") < html.find("<dialog class=\"sheet\""));
    d.facts[1].title = Some("Game".into());
    assert!(!body(&page(&d)).contains("Make primary"));
}

#[test]
fn platform_shares_pc_labels_and_partial_times() {
    let mut d = detail();
    d.totals = vec![
        total(1, "pc", Some(30), 0, None, None, None),
        total(1, "steam", Some(90), 0, None, None, None),
    ];
    let html = page(&d);
    has(
        &html,
        &["PC (Steam)", "PC (Xbox)", "class=\"band steam\"", "75.0%", "25.0%"],
    );
    assert!(html.find("75.0%") < html.find("25.0%"));
    d.totals[0] = at_least(total(1, "deck", Some(30), 0, None, None, None));
    let html = page(&d);
    has(&html, &["Steam Deck", "Before tracking 30 m+", "2 h+"]);
    lacks(body(&html), &["PC (Steam)", "75.0%"]);
}

#[test]
fn imports_stay_out_of_tracked_time_and_history_groups_months() {
    let mut d = detail();
    d.totals = vec![total(1, "ps5", Some(600), 120, None, None, None)];
    d.days = vec![
        day(1, "ps5", "2026-11-10", 0, false),
        day(1, "ps5", "2026-12-02", 30, true),
        day(1, "ps5", "2026-12-15", 90, true),
    ];
    d.days[1].basis = "sessions".into();
    d.days[2].basis = "delta".into();
    d.imported_days = vec![day(1, "ps5", "2024-03-01", 120, true)];
    d.imported_days[0].basis = "import".into();
    let html = page(&d);
    let h = after(body(&html), "id=\"history\"");
    has(
        h,
        &[
            "December 2026",
            "2 days",
            "2 h",
            "March 2024",
            "time unknown",
            "from total change",
            "times not listed",
            "no times reported",
            "Sony data report",
            "class=\"wk\"",
        ],
    );
    assert!(h.find("Tue 15 Dec") < h.find("Wed 2 Dec") && h.find("December 2026") < h.find("November 2026"));
    assert_eq!(count(h, r#"<details class="mon" open>"#), 2);
    has(&html, &["2 h dated", "12 h"]);
}

#[test]
fn sessions_show_local_times_and_the_limit() {
    let mut d = detail();
    d.days = vec![
        day(1, "mac", "2026-12-15", 80, true),
        day(1, "mac", "2026-12-14", 0, false),
    ];
    d.sessions = vec![
        session(
            Some(1),
            "mac",
            "2026-12-15T19:05:00Z",
            Some("2026-12-15T20:25:00Z"),
            "exact",
        ),
        session(Some(1), "mac", "2026-12-14T17:40:00Z", None, "inferred"),
    ];
    d.session_count = 5;
    let html = page(&d);
    has(
        &html,
        &[
            "19:05–20:25",
            "17:40– no end",
            "left:79.51%;width:5.56%",
            "1 h 20 m",
            "pill gold\">inferred",
            "newest 2 of 5 sessions",
            "2 days · 5 sessions",
            "Mostly <b>19:00–21:00</b>",
        ],
    );
    lacks(body(&html), &["pill gold\">exact", "id=\"sessions\""]);
}

#[test]
fn midnight_clips_the_track_but_lists_the_start_once() {
    let mut d = detail();
    d.days = vec![
        day(1, "mac", "2026-12-15", 30, true),
        day(1, "mac", "2026-12-14", 30, true),
    ];
    d.sessions = vec![session(
        Some(1),
        "mac",
        "2026-12-14T23:30:00Z",
        Some("2026-12-15T00:30:00Z"),
        "exact",
    )];
    d.session_count = 1;
    let html = page(&d);
    has(&html, &["left:97.92%;width:2.08%", "left:0.00%;width:2.08%"]);
    assert_eq!(count(&html, ">23:30–00:30</span>"), 1);
    d.days = vec![day(1, "mac", "2026-03-29", 60, true)];
    d.sessions = vec![session(
        Some(1),
        "mac",
        "2026-03-29T00:00:00Z",
        Some("2026-03-29T01:00:00Z"),
        "exact",
    )];
    has(&page(&d), &["left:0.00%;width:4.35%", "00:00–02:00"]);
}

#[test]
fn psn_editions_share_facts_but_different_consoles_do_not() {
    let mut d = detail();
    d.facts = vec![
        fact(
            "psn",
            "1",
            "ps5",
            "Game PS5",
            r#"{"minutes":60,"play_count":7,"category":"ps5_native_game","concept_id":777}"#,
        ),
        fact("psn", "2", "ps5", "Game PS5", r#"{"minutes":30,"play_count":5}"#),
        fact("psn", "3", "ps4", "Game", r#"{"minutes":15}"#),
        fact("xbox", "4", "xbox", "Game", "{}"),
    ];
    let html = page(&d);
    let facts = before(after(&html, "id=\"platform-facts\""), "</section>");
    has(
        facts,
        &[
            "1 h 30 m",
            "Times played (PlayStation&#39;s count)",
            "<b>12</b>",
            "ps5 native game",
            "PlayStation concept",
            "777",
            "Listed as Game PS5",
            "not reported for this title",
        ],
    );
    assert_eq!(count(facts, "<h3>PlayStation"), 2);
}

#[test]
fn corrected_platforms_keep_the_key_and_total() {
    let mut d = detail();
    d.game.keys.push(key("xbox", "2"));
    d.game.xbox_editions = vec![XboxEdition::X360];
    d.totals = vec![
        total(1, "xbox", Some(45), 0, None, None, None),
        total(1, "steam", Some(100), 0, None, None, None),
    ];
    d.facts = vec![fact("xbox", "2", "xbox", "Game", "{}")];
    assert!(page(&d).contains("/platforms/12.svg"));
    d.prefs.platform_overrides.insert("xbox".into(), vec![8, 49]);
    d.game = d.game.with_overrides(Some(&d.prefs));
    let html = page(&d);
    has(
        &html,
        &[
            "/platforms/8.svg",
            "/platforms/49.svg",
            "id=\"edit-tracked\"",
            r#"value="xbox" data-key="xbox|2" data-selected="8 49" data-auto="Xbox 360""#,
            "2 h 25 m",
        ],
    );
}

fn item(name: &str, earned: bool, when: Option<&str>) -> AchItem {
    AchItem::new(
        "steam",
        "42",
        name,
        name,
        Some("Try <this>"),
        earned,
        when,
        Some(10.0),
        false,
    )
}

#[test]
fn latest_unlock_needs_current_items_and_the_full_list_includes_locked() {
    let mut d = detail();
    d.ach = vec![AchRow::new("steam", "42", 3, Some(4))];
    d.achievement_items = vec![
        item("Still locked", false, None),
        item("Offline", true, None),
        item("Earlier", true, Some("2026-12-13T08:00:00Z")),
        item("New & shiny", true, Some("2026-12-13T09:00:00Z")),
    ];
    let html = page(&d);
    has(
        &html,
        &["/game/steam%7C42/achievements", "New &amp; shiny", "Latest unlock"],
    );
    assert!(!html.contains("Still locked"));
    let full = ach_view::page(&d, &london());
    has(
        &full,
        &[
            "Try &lt;this&gt;",
            ">Locked</div>",
            "data-rarity=\"10.0\"",
            "10% of players",
            "id=\"achfilters\" hidden",
            "id=\"aplatform\"",
            "data-time=",
        ],
    );
    let pos = ["New &amp; shiny", "Earlier", "Offline", "Still locked"].map(|n| full.find(n).unwrap());
    assert!(pos.is_sorted());
    d.achievement_items.remove(1);
    assert!(!page(&d).contains("Latest unlock"));
}

#[test]
fn achievement_order_breaks_percent_ties_by_fraction_then_count_then_source() {
    let rows = vec![
        AchRow::new("xbox", "a", 5, Some(10)),
        AchRow::new("steam", "b", 5, Some(10)),
        AchRow::new("xbox", "c", 20, Some(40)),
        AchRow::new("steam", "d", 99, Some(100)),
        AchRow::new("xbox", "e", 199, Some(200)),
    ];
    let order = ach_view::ordered(rows);
    assert_eq!(
        order.iter().map(|r| r.source_game_id.as_str()).collect::<Vec<_>>(),
        ["e", "d", "c", "b", "a"]
    );
}

#[test]
fn android_reports_locked_count_and_xp_without_inventing_items() {
    let mut d = detail();
    let mut row = AchRow::new("android", "app", 1, Some(5));
    row.detail = Some(serde_json::from_str(r#"{"xp":500}"#).unwrap());
    d.ach.push(row);
    d.achievement_items.push(AchItem::new(
        "android", "app", "1", "Won", None, true, None, None, false,
    ));
    has(
        &ach_view::page(&d, &london()),
        &[
            "500 XP",
            "data-locked>4 locked · Google Play Games only lists unlocked achievements.",
        ],
    );
    d.achievement_items.clear();
    assert!(ach_view::page(&d, &london()).contains("Individual achievements are unavailable."));
}

fn result() -> StoryResult {
    StoryResult {
        state: StoryState::Finished,
        confidence: Some("high".into()),
        manual: false,
        ach_name: Some("The End".into()),
        finished_at: Some("2026-12-14T23:30:00Z".into()),
        members: vec![],
        all_of: false,
        why: String::new(),
        dlc: vec![],
    }
}
fn member(name: &str, source: &str, earned: bool, when: Option<&str>) -> StoryMemberRow {
    StoryMemberRow {
        name: name.into(),
        source: source.into(),
        earned,
        at: when.map(String::from),
        campaign: None,
        missing: false,
    }
}
#[test]
fn endings_group_by_first_unlock_then_source_and_deduplicate_editions() {
    let rows = vec![
        member("Zed", "xbox", false, None),
        member("All or Nothing", "xbox", true, Some("2012-04-18")),
        member("Eureka!", "steam", true, Some("2013-01-02")),
        member("beta", "steam", false, None),
        member("Alpha", "steam", false, None),
        member("Gamma", "psn", false, None),
    ];
    let groups = story_view::groups(&rows);
    assert_eq!(groups.iter().map(|g| g.0).collect::<Vec<_>>(), ["xbox", "steam", "psn"]);
    assert_eq!(
        groups[1].1.iter().map(|m| m.name.as_str()).collect::<Vec<_>>(),
        ["Alpha", "beta", "Eureka!"]
    );
    let mut d = detail();
    let mut r = result();
    r.members = rows;
    r.members.push(r.members[0].clone());
    d.story = Some(StoryDetail::new(r.clone(), &[]));
    let html = page(&d);
    let story = before(after(&html, "<section id=\"story\">"), "</section>");
    assert_eq!(count(story, "Zed"), 1);
    assert_eq!(count(story, "class=\"sth small\""), 3);
    has(
        story,
        &[
            "Finished when any one of these is earned",
            "&#10003; Eureka!",
            "&#9675; Gamma",
            "not earned",
        ],
    );
    r.members.truncate(2);
    r.all_of = true;
    r.state = StoryState::NotFinished;
    d.story = Some(StoryDetail::new(r.clone(), &[]));
    let html = page(&d);
    has(&html, &["not finished yet", "1 of 2 required endings earned"]);
    assert!(!body(&html).contains("class=\"sth small\""));
    r.state = StoryState::Unknown;
    r.confidence = Some("low".into());
    d.story = Some(StoryDetail::new(r, &[]));
    has(
        &page(&d),
        &[
            "not known",
            "A low-confidence guess, not counted",
            "&ldquo;All or Nothing&rdquo; (earned)",
        ],
    );
}

#[test]
fn story_icons_manual_decisions_and_opt_in_extra_groups() {
    let mut d = detail();
    let mut end = item("The End", true, None);
    end.icon = Some("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111.jpg".into());
    let mut bonus = item("Bonus", false, None);
    bonus.group = Some("DLC".into());
    let mut r = result();
    d.story = Some(StoryDetail::new(r.clone(), &[end, bonus]));
    let html = page(&d);
    has(
        &html,
        &[
            "finished on 14 Dec 2026",
            "achlatest stend\"><img",
            "aaa111.jpg",
            "Ending achievement</div><strong>The End",
            "id=\"stextra\"",
            "<option data-extra hidden disabled",
            "Bonus (extra group)",
            "data-act=\"storyach\"",
        ],
    );
    r.ach_name = None;
    r.manual = true;
    r.finished_at = Some("2026-12-01".into());
    d.story = Some(StoryDetail::new(r, &[]));
    d.game.manual_perfect = true;
    let html = page(&d);
    has(
        &html,
        &[
            "finished on 1 Dec 2026",
            "Ending achievement</div><strong>-",
            "data-act=\"storyreset\">Automatic</button>",
            "Remove manual 100%",
            "title=\"Marked by hand\"",
        ],
    );
    lacks(
        body(&html),
        &["<section id=\"achievements\"", "The date of the unlock is not known"],
    );
}

#[test]
fn collection_and_dlc_keep_separate_progress_and_dates() {
    let mut d = detail();
    let mut r = result();
    r.state = StoryState::NotFinished;
    r.all_of = true;
    r.members = vec![
        member("First", "steam", true, Some("2024-03-02")),
        member("Next", "steam", false, None),
    ];
    for m in &mut r.members {
        m.campaign = Some(format!("Part {}", m.name));
    }
    r.members[1].missing = true;
    let arrival = DlcProgress {
        name: "Arrival".into(),
        finished: true,
        date: Some("2014-03-02T20:00:00Z".into()),
        evidence: Some("Last <Stand>".into()),
        manual: false,
        missing: false,
        endings: vec!["First".into(), "Next".into()],
    };
    r.dlc = vec![
        arrival.clone(),
        DlcProgress {
            name: "Lair".into(),
            finished: false,
            manual: true,
            endings: vec![],
            ..arrival
        },
    ];
    d.story = Some(StoryDetail::new(
        r,
        &[item("First", true, None), item("Next", false, None)],
    ));
    let html = page(&d);
    has(
        &html,
        &[
            "Collection <span",
            "1 of 2 campaigns finished",
            "Awaiting data",
            "Part First",
            "1 of 2 finished",
            "Last &lt;Stand&gt;",
            "2 Mar 2014",
            "class=\"dlceps\"",
            "Not finished",
            "data-act=\"dlcreset\"",
            "data-act=\"dlctrack\"",
        ],
    );
    let mut section = String::new();
    story_view::dlc_section(
        &mut section,
        d.story.as_ref(),
        &london(),
        &[("Arrival".into(), "co123".into())],
    );
    has(
        &section,
        &["t_cover_small/co123.jpg", "class=\"ai dcov\"", "class=\"nai\""],
    );
}

#[test]
fn custom_goals_offer_a_template_then_replace_the_story_and_show_progress() {
    let mut d = detail();
    d.game.name = "The Legend of Zelda: Ocarina of Time".into();
    let html = page(&d);
    has(
        &html,
        &[
            r#"<li class="glrow"><input type="text" name="name" aria-label="Goal" placeholder="Goal" maxlength="80" value="Defeat Ganon and save Hyrule">"#,
            r#"name="story" checked> Story</label>"#,
            r#"value="Find all Pieces of Heart">"#,
            r#"<template id="glrow"><li class="glrow"><input type="text" name="name" aria-label="Goal" placeholder="Goal" maxlength="80" value="">"#,
            "data-act=\"goaladd\">Add goal</button>",
            "Track these goals",
            "Track goals</a>",
        ],
    );
    let defs = text::parse(text::suggest(&d.game.name).unwrap().text).unwrap();
    let mut goals: Vec<_> = defs
        .into_iter()
        .map(|def| GoalStatus {
            def,
            count: None,
            total: None,
            done: false,
            at: None,
        })
        .collect();
    goals[1].done = true;
    goals[1].at = Some("2026-12-17T15:55:00Z".into());
    goals[2].count = Some(57);
    goals[2].total = Some(100);
    d.goals = Some(GoalSheet { goals });
    d.ach.push(AchRow::new("goals", "1", 1, Some(12)));
    d.story = Some(StoryDetail::new(result(), &[]));
    let html = page(&d);
    has(
        &html,
        &[
            "1 of 12 done",
            "class=\"gsh\">Story",
            "class=\"gsh\">100%",
            "17 Dec 2026, 15:55",
            "57/100",
            "name=\"at\" value=\"2026-12-17T15:55\"",
            "data-goal=\"find-all-pieces-of-heart\"",
            r#"<li class="glrow" data-id="find-all-pieces-of-heart">"#,
            "Save goals",
            "Edit goals</a>",
            "data-act=\"goalclear\"",
        ],
    );
    lacks(
        body(&html),
        &["<section id=\"story\"", "<section id=\"achievements\"", "<textarea"],
    );
}

fn portal() -> IgdbDetail {
    let fixture = |file: &str| std::fs::read_to_string(playd_golden::dir().join("fixtures/igdb").join(file)).unwrap();
    let g = parse::games(&fixture("games.json"))
        .unwrap()
        .into_iter()
        .find(|g| g.opt_long("id") == 72)
        .unwrap();
    let ttb = parse::time_to_beat(&fixture("ttb.json")).unwrap()[&72];
    let json = org_json_string(&Value::Object(meta::trim(&g, Some(&ttb))));
    let info = meta::parse(Some(&json)).unwrap();
    let selected = IgdbMatchInfo {
        source: "steam".into(),
        source_game_id: "620".into(),
        status: ArtStatus::Ok,
        igdb_id: Some(72),
        name: Some("Portal 2".into()),
        how: Some("steam".into()),
        cover_id: None,
    };
    IgdbDetail {
        selected: Some(selected),
        info: Some(info),
        library: [(16992, kref("steam", "477160")), (114140, kref("psn", "A B"))].into(),
        ..Default::default()
    }
}
#[test]
fn about_uses_stored_details_and_links_only_library_matches() {
    let mut d = detail();
    d.igdb = Some(portal());
    let html = page(&d);
    let about = before(after(&html, "<section class=\"about\""), "</section>");
    has(
        about,
        &[
            "18 Apr 2011",
            "<span>Switch</span> 28 Jun 2022",
            "<dt>Developer</dt><dd>Valve",
            "Valve, Electronic Arts",
            "Platform, Puzzle, Adventure",
            "Critics <b>92</b>",
            "(4,571 ratings)",
            "4.5 h · 10 h · 27 h",
            "(37 players)",
            "▶ Trailer",
            "/game/steam%7C477160",
            "/game/psn%7CA%20B",
            "The Turing Test",
        ],
    );
    assert_eq!(count(about, "class=\"gl2\""), 2);
    lacks(about, &["<iframe", "<img", "<script", "src=", ">The Turing Test</a>"]);
    has(
        &html,
        &[
            "Developed by <b>Valve</b>",
            "2011 · Platform · Puzzle",
            "matched by Steam id",
            "Search on IGDB",
            "data-act=\"igpin\"",
        ],
    );
}

#[test]
fn summary_uses_utf16_length_and_unsafe_links_are_omitted() {
    let mut ig = portal();
    let info = ig.info.as_mut().unwrap();
    info.summary = Some("🦀".repeat(165));
    info.developers = vec!["<Dev>".into()];
    info.official_url = Some("javascript:alert(1)".into());
    let mut html = String::new();
    igdb_view::summary(&mut html, Some(info));
    assert!(html.contains("class=\"sum1\""));
    info.summary = Some("<img>".repeat(70));
    let mut d = detail();
    d.igdb = Some(ig);
    let html = page(&d);
    has(&html, &["&lt;Dev&gt;", "&lt;img&gt;", "id=\"sumt\"", "class=\"sumb\""]);
    lacks(body(&html), &["<Dev>", "javascript:alert(1)"]);
}

#[test]
fn saved_games_offer_drop_and_artwork_without_tracking_or_preferences() {
    let w = WantToPlay {
        igdb_id: Some(12),
        cover_id: Some("co_12".into()),
        year: Some(2027),
        ..WantToPlay::new("A & B")
    };
    let art = GameArt {
        sgdb: Some(SgdbInfo {
            id: Some(42),
            name: None,
            cleared: false,
        }),
        ..Default::default()
    };
    let html = page(&w.detail(detail().now, None, art));
    has(
        body(&html),
        &[
            "<h1>A &amp; B</h1>",
            "co_12.jpg",
            ">2027</p>",
            "In Start Playing",
            ">Drop</button>",
            "Game details are unavailable",
            "Search IGDB",
            "start|12",
            "data-role=\"poster\"",
            "data-role=\"backdrop\"",
            "data-role=\"logo\"",
        ],
    );
    lacks(
        body(&html),
        &[
            "Tracking details",
            "Play history",
            "data-pref=",
            "data-unplay",
            "data-role=\"landscape\"",
            "data-role=\"icon\"",
        ],
    );
    let html = page(&w.detail(detail().now, Some(portal()), GameArt::default()));
    has(&html, &["Watch trailer</a>", "id=\"about\""]);
    let mut tracked = detail();
    let off = page(&tracked);
    has(
        &off,
        &[
            "id=\"playagain\"",
            "title=\"Play again · Add to Start Playing\" aria-pressed=\"false\"",
            "&quot;add&quot;:true",
        ],
    );
    assert!(!body(&off).contains("data-act=\"want\""));
    tracked.wanted = Some(w);
    has(
        &page(&tracked),
        &[
            "title=\"Play again · On Start Playing\" aria-pressed=\"true\"",
            "Play history",
        ],
    );
    assert!(!body(&page(&tracked)).contains("Drop from Start Playing"));
}

#[test]
fn historical_ratings_and_completion_use_the_played_key() {
    let h = PlayedChoice {
        igdb_id: 7,
        title: "Game".into(),
        played: true,
        cover_id: None,
        platforms: vec![8],
    };
    let prefs = GamePrefs {
        rating: 4,
        favourite: true,
        set: [Pref::Rating, Pref::Favourite].into(),
        ..Default::default()
    };
    let html = page(&h.detail(detail().now, None, prefs, Some(result()), GameArt::default()));
    has(
        body(&html),
        &[
            r#"data-key="played|7" data-saved="rating favourite""#,
            "Story completed",
            "2026-12-14",
            "Undo completion",
            "Played · Time unknown",
            "start|7",
            "class=\"toast\"",
            r##"<div class="tools"><a href="#story">"##,
            "id=\"playagain\" data-choice=\"{&quot;add&quot;:true,&quot;igdbId&quot;:7,&quot;title&quot;:&quot;Game&quot;}\"",
            r##"<details class="more"><summary aria-label="More actions">•••</summary><div><a href="#art" aria-haspopup="dialog">Change artwork</a>"##,
            r#"Change artwork</a><button type="button" class="quiet" data-unplay="7">Remove from played</button><span class="unplay-ask""#,
            "data-unplay-yes>Remove</button>",
        ],
    );
    assert_eq!(
        body(&html)
            .split("<button data-pref=\"rating\"")
            .skip(1)
            .filter(|s| before(s, ">").contains("aria-pressed=\"true\""))
            .count(),
        4
    );
    lacks(
        body(&html),
        &[
            "Tracking details",
            "Watch trailer",
            r#"class="edit-links""#,
            "Manage game details",
        ],
    );
    let html = page(&h.detail(detail().now, None, GamePrefs::default(), None, GameArt::default()));
    has(&html, &["Mark as completed", "Add date"]);
    let html = page(&h.detail(
        detail().now,
        Some(portal()),
        GamePrefs::default(),
        None,
        GameArt::default(),
    ));
    has(body(&html), &[r#"<a aria-label="Watch trailer""#]);
}

#[test]
fn artwork_controls_open_for_attention_and_allow_automatic_reset() {
    let mut d = detail();
    d.art = Some(GameArt {
        poster: Some(ArtRef::new("https://images.igdb.com/a.jpg", 100, 200, None)),
        attention: Some(SgdbAttention::FailedPin),
        sgdb: Some(SgdbInfo {
            id: Some(5),
            name: None,
            cleared: false,
        }),
        custom_roles: [ArtRole::Poster].into(),
        match_: Some(SgdbMatchInfo {
            source: "steam".into(),
            source_game_id: "42".into(),
            status: ArtStatus::Failed,
            sgdb_id: Some(5),
            name: Some("A & B".into()),
            how: Some("user".into()),
        }),
        ..Default::default()
    });
    let html = page(&d);
    has(
        body(&html),
        &[
            "SteamGridDB doesn't know the ID set for this game. <a href=\"#art\" aria-haspopup=\"dialog\">Change artwork</a>",
            "Cover from IGDB.",
            "Use platform art",
            "Use automatic poster",
            "data-role=\"landscape\"",
            "data-role=\"icon\"",
            "A &amp; B",
            "set by you, but SteamGridDB has no game with this id",
            "https://www.steamgriddb.com/game/5",
        ],
    );
}

#[test]
fn newest_trophy_breakdown_and_gamerscore_are_ordered_by_progress() {
    let mut d = detail();
    let mut ps = AchRow::new("psn", "A", 16, Some(36));
    ps.detail = Some(
        serde_json::from_str(r#"{"np":"NP1","plat":"ps5","dp":1,"g":2,"dg":5,"b":10,"db":20,"base_done":1}"#).unwrap(),
    );
    ps.fetched_at = "2026-12-14".into();
    let mut stale = ps.clone();
    stale.source_game_id = "B".into();
    stale.fetched_at = "2026-12-13".into();
    stale.earned = 14;
    let mut xbox = AchRow::new("xbox", "3", 11, None);
    xbox.points_earned = Some(160);
    xbox.points_total = Some(2345);
    xbox.last_unlock = Some("2026-12-13T09:00:00Z".into());
    d.ach = vec![xbox, stale, AchRow::new("steam", "42", 17, Some(50)), ps];
    let html = page(&d);
    let cards = before(after(&html, r#"<section id="achievements">"#), "</section>");
    has(
        cards,
        &[
            "<h3>PS5",
            "16 of 36",
            "Platinum <b>0/1",
            "Gold <b>2/5",
            "Bronze <b>10/20",
            "✓ Base game",
            "17 of 50",
            "11 unlocked",
            "Gamerscore 160 of 2345 G",
            "aria-valuenow=\"6\"",
            "Last unlock 13 Dec 2026",
        ],
    );
    lacks(cards, &["14 of 36", "PlayStation PS"]);
    assert!(cards.find("<h3>PS5") < cards.find("<h3>Steam") && cards.find("<h3>Steam") < cards.find("<h3>Xbox"));
    d.ach[2].earned = 50;
    has(
        &page(&d),
        &["class=\"seal perfect\"", "card achc done", "href=\"#perfect\""],
    );
}

#[test]
fn achievement_dates_are_only_an_estimate_when_there_is_no_play_date() {
    let mut d = detail();
    let mut row = AchRow::new("xbox", "1", 2, Some(4));
    row.first_unlock = Some("2018-09-05T15:00:00Z".into());
    row.last_unlock = Some("2019-01-14T22:00:00Z".into());
    d.ach.push(row);
    let html = page(&d);
    has(
        &html,
        &[
            "Played 2018–2019",
            "(approx.)",
            "First achievement 5 Sep 2018 · last 14 Jan 2019",
            "No tracked play yet.",
        ],
    );
    d.days.push(day(1, "xbox", "2019-01-14", 0, false));
    assert!(!body(&page(&d)).contains("(approx.)"));
    d.ach[0].first_unlock = None;
    d.ach[0].last_unlock = Some("2019-01-14 invalid".into());
    assert!(!body(&page(&d)).contains("Last unlock"));
}

#[test]
fn share_card_shows_the_art_and_key_numbers_without_links() {
    let mut d = detail();
    d.game.name = "A & <b>".into();
    d.game.manual_perfect = true;
    d.prefs = GamePrefs {
        rating: 3,
        favourite: true,
        set: [Pref::Rating, Pref::Favourite].into(),
        ..Default::default()
    };
    let poster = ArtRef {
        src: "https://cdn2.steamgriddb.com/grid/p.png".into(),
        width: 600,
        height: 900,
        large: None,
    };
    d.art = Some(GameArt {
        poster: Some(poster.clone()),
        backdrop: Some(ArtRef {
            src: "https://cdn2.steamgriddb.com/hero/b.png".into(),
            ..poster
        }),
        ..Default::default()
    });
    let html = page(&d);
    let card = before(after(&html, "<dialog class=\"sharecard\""), "</dialog>");
    has(
        card,
        &[
            "<p class=\"gc-n\">A &amp; &lt;b&gt;</p>",
            "src=\"https://cdn2.steamgriddb.com/grid/p.png\" data-art=\"poster\"",
            "src=\"https://cdn2.steamgriddb.com/hero/b.png\" data-art=\"backdrop\"",
            "<span class=\"on\">★★★</span><span class=\"off\">★★</span><span class=\"fav\">♥</span>",
            "<div class=\"gc-aw perfect\"><span class=\"gc-bm\"><svg aria-hidden=\"true\" ",
            "</span><p class=\"gc-bl\"><b>100%</b><small>Complete</small></p></div>",
            "class=\"sc-share sc-icon\" aria-label=\"Share image\" title=\"Share image\" hidden><svg ",
            "class=\"sc-save sc-icon\" aria-label=\"Save image\" title=\"Save image\"><svg ",
            "class=\"sc-close sc-icon\" aria-label=\"Close\" title=\"Close\"><svg ",
            "<div class=\"sc-wait\" hidden><svg class=\"widget-loader\" viewBox=\"0 0 100 100\" role=\"img\" aria-label=\"Loading\"><use href=\"#playd-loading\"/></svg></div>",
        ],
    );
    lacks(card, &["href=\"/", "/game/"]);
    assert!(html.contains("dialog.sharecard"), "the share script is on the page");

    // A game without art or play still has a card: the monogram and nothing made up.
    let html = page(&detail());
    let card = before(after(&html, "<dialog class=\"sharecard\""), "</dialog>");
    lacks(card, &["gc-bd", "data-art", "gc-r", "gc-aw", "<dt>"]);
    has(card, &["<span class=\"gc-po\"><b>G</b></span>"]);
}

#[test]
fn share_card_splits_playtime_across_platforms() {
    let mut d = detail();
    d.totals = vec![
        total(1, "deck", Some(60), 0, None, None, None),
        total(1, "ps5", Some(600), 120, None, None, None),
    ];
    d.days = vec![
        day(1, "ps5", "2026-12-10", 30, true),
        day(1, "ps5", "2026-12-12", 30, true),
    ];
    let html = page(&d);
    let card = before(after(&html, "<dialog class=\"sharecard\""), "</dialog>");
    // Playtime and days fill a row, so the dates share the next: First played starts it.
    has(
        card,
        &[
            "<div class=\"gc-first\"><dt>First played</dt><dd>10 Dec 2026</dd></div><div><dt>Last played</dt><dd>12 Dec 2026</dd></div>",
        ],
    );
    // Most played first: the marks in the header, then the bar and the legend with each platform's time.
    has(
        card,
        &[
            "<b class=\"gc-pi\"><svg class=\"ci\" aria-hidden=\"true\" focusable=\"false\"><use href=\"#pi-ps5\"/></svg><svg class=\"ci\" aria-hidden=\"true\" focusable=\"false\"><use href=\"#pi-deck\"/></svg></b>",
            "<i style=\"flex:720;background:#70deeb\"></i><i style=\"flex:60;background:#ffb879\"></i>",
            "<span>PS5</span><span class=\"m\">12 h</span>",
            "<span>Steam Deck</span><span class=\"m\">1 h</span>",
        ],
    );
    // One platform: its name in the header and no split.
    d.totals.remove(0);
    let html = page(&d);
    let card = before(after(&html, "<dialog class=\"sharecard\""), "</dialog>");
    has(card, &["<use href=\"#pi-ps5\"/></svg>PS5</b>"]);
    lacks(card, &["gc-pl", "gc-pi"]);
}
