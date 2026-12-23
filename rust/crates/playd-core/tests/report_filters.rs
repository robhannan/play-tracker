//! GameFilterTest.kt and PlatformChartsTest.kt. The browser applies the filters to these cards.
mod report;
use playd_core::ach::{row::AchRow, story_results::StoryState};
use playd_core::igdb::meta::IgdbBrief;
use playd_core::prefs::GamePrefs;
use playd_core::report::{
    art_view::{ArtRef, GameArt, SgdbAttention, SgdbInfo},
    game_filter, html, platform_charts,
    played_choice::PlayedChoice,
    report_data::{ReportData, ReportDay, StoryBrief},
};
use report::*;

fn library(names: &[&str]) -> ReportData {
    let mut d = data(at("2026-12-16T12:00:00Z"));
    for (id, name) in (1..).zip(names) {
        d.games.push(game(id, name, vec![key("steam", &id.to_string())]));
        d.totals.push(total(id, "steam", Some(60), 0, None, None, None));
    }
    d
}
fn card<'a>(html: &'a str, name: &str) -> &'a str {
    let attr = format!("data-n=\"{name}\"");
    tags(html, "<article class=\"gc")
        .into_iter()
        .find(|t| t.contains(&attr))
        .unwrap()
}
fn contains_all(html: &str, parts: &[&str]) {
    for part in parts {
        assert!(html.contains(part), "missing {part}");
    }
}
fn historical() -> PlayedChoice {
    PlayedChoice {
        igdb_id: 123,
        title: "Historical".into(),
        played: true,
        cover_id: None,
        platforms: vec![],
    }
}

#[test]
fn games_keeps_its_local_filter_and_dock_search_always_targets_igdb() {
    fn dock(s: &str) -> &str {
        before(after(s, r#"<nav class="dock" "#), "</nav>")
    }
    let h = render(&library(&["A"]), "c");
    let search = r#"id="search-toggle" aria-label="Search IGDB" "#;
    assert!(!dock(&h).contains(r##"href="#activity" "##));
    contains_all(dock(&h), &[r##"href="#games" aria-label="Library" "##, search]);
    contains_all(
        &h,
        &[
            r#"<section id="activity">"#,
            r#"<section id="games"><h2>Library</h2>"#,
            r#"</div><button type="button" id="bulk-open" class="bulk-entry" "#,
            r#"<button type="button" id="bulk-find" aria-haspopup="dialog" hidden></button></p>"#,
            r#"id="q" type="search" "#,
        ],
    );
    assert!(script_has(&h, r##"a.length ? "#games?" + a.join("&") : "#games" "##));
    contains_all(dock(&render(&library(&[]), "c")), &[r##"href="#games" "##, search]);
}
fn collection(n: i32) -> ReportData {
    let mut d = library(&[]);
    for id in 1..=n {
        d.games
            .push(game(id, &format!("Game {id}"), vec![key("steam", &id.to_string())]));
        d.totals
            .push(total(id, "ps5", Some(600), 120, None, Some("2026-12-14"), None));
    }
    d
}
#[test]
fn layouts_share_one_library_and_sort_direction_is_always_available() {
    let h = render(&collection(5), "c");
    contains_all(
        before(after(&h, "id=\"gfx\""), "id=\"gfd\""),
        &["id=\"gs\"", "id=\"gd\""],
    );
    contains_all(
        &h,
        &[
            "data-layout=\"list\" ",
            "data-layout=\"grid\" ",
            "<span>5 games</span><span>60 hours</span>",
        ],
    );
    assert_eq!(count(&h, "<article class=\"gc\" "), 5);
    assert!(script_has(&h, r#"layout(o.view !== "list")"#) && script_has(&h, r#"a.push("view=list")"#));
    assert!(!h.contains("showall"));
}
#[test]
fn summary_uses_all_games_and_spotlights_the_playtime_leader() {
    let mut d = library(&["Earlier", "Recent & new"]);
    d.totals = vec![
        total(1, "steam", Some(60), 30, None, Some("2026-12-12"), None),
        total(2, "ps5", None, 0, None, Some("2026-12-15"), None),
    ];
    d.story.insert(1, StoryBrief::new(StoryState::Finished, None, false));
    d.ach.insert(2, vec![AchRow::new("psn", "2", 3, Some(4))]);
    let h = render(&d, "c");
    let section = before(after(&h, "<section id=\"games\">"), "id=\"gfx\"");
    contains_all(
        section,
        &[
            "<span>2 games</span><span>1+ hour</span>",
            "50% completed",
            "Earlier",
            "Most played",
            "1 h 30 m played in total",
        ],
    );
    assert!(!section.contains("Recent &amp; new"));
    let mut d = library(&["No date"]);
    d.totals[0].lifetime_minutes = None;
    let h = render(&d, "c");
    assert!(!h.contains("class=\"library-spotlight\""));
    assert!(h.contains("<span>Time unknown</span>"));
}
#[test]
fn quick_filters_use_explicit_favourites_including_historical_games() {
    let mut d = library(&["Favourite", "Rated", "Perfect"]);
    for t in &mut d.totals {
        t.platform = "ps5".into();
    }
    d.games[2].manual_perfect = true;
    let fav = GamePrefs {
        favourite: true,
        ..Default::default()
    };
    d.game_prefs.insert(1, fav.clone());
    d.game_prefs.insert(
        2,
        GamePrefs {
            rating: 5,
            ..Default::default()
        },
    );
    d.story.insert(1, StoryBrief::new(StoryState::Finished, None, false));
    d.played_games.push(historical());
    d.played_prefs.insert(historical().page_key(), fav);
    for (id, n) in [(1, 5), (2, 10), (3, 2)] {
        d.ach.insert(id, vec![AchRow::new("psn", &id.to_string(), n, Some(10))]);
    }
    let h = render(&d, "c");
    for name in ["favourite", "historical"] {
        assert!(card(&h, name).contains(" data-fav"));
    }
    assert!(!card(&h, "rated").contains(" data-fav"));
    for k in ["fav", "finished", "prog", "done"] {
        assert!(h.contains(&format!("data-shortcut=\"{k}\" ")));
    }
    assert!(script_has(&h, r#"a.push("fav=1")"#) && script_has(&h, r#"o.fav === "1""#));
}
#[test]
fn games_added_by_hand_can_be_merged_into_a_tracked_game() {
    let played = PlayedChoice {
        igdb_id: 427,
        title: "Final Fantasy VII".into(),
        platforms: vec![7],
        ..historical()
    };
    let tracked = html::MergeChoice {
        name: "Final Fantasy VII (2013)".into(),
        key: key("steam", "1").key_ref(),
        art: Some(ArtRef::new(
            "https://cdn2.steamgriddb.com/thumb/ff7.png",
            600,
            900,
            None,
        )),
        played: false,
    };
    let hand = html::MergeChoice {
        name: played.title.clone(),
        key: played.page_key(),
        art: None,
        played: true,
    };
    let h = html::merge_options(&[tracked, hand]);
    contains_all(
        &h,
        &[
            r#"<li hidden><button type="button" class="merge-hit" data-k="steam|1" data-name="Final Fantasy VII (2013)" aria-pressed="false"><span class="tile art "#,
            r#"<img src="https://cdn2.steamgriddb.com/thumb/ff7.png""#,
            r#"<span class="mh-name">Final Fantasy VII (2013)</span></button></li>"#,
            r#"<span class="mh-name">Final Fantasy VII<small class="muted">Added by hand</small></span>"#,
        ],
    );
    assert!(h.find("(2013)").unwrap() > h.find(r#"data-name="Final Fantasy VII""#).unwrap());
    assert!(!render(&library(&["Tracked"]), "c").contains("Merge two games"));
}
#[test]
fn historical_games_carry_their_igdb_release_date_and_genres() {
    let mut d = library(&["Tracked"]);
    d.totals[0].platform = "ps5".into();
    d.played_games.push(historical());
    d.played_igdb.insert(
        123,
        IgdbBrief {
            genres: vec!["Role-playing (RPG)".into()],
            released: Some("2022-01-28".into()),
        },
    );
    let h = render(&d, "c");
    contains_all(
        card(&h, "historical"),
        &[
            " data-r=\"2022-01-28\"",
            " data-g=\"role-playing-rpg\"",
            " data-o=\"s\"",
        ],
    );
    assert!(h.contains("Release date"));
    d.page_sgdb_linked.insert(historical().artwork_entry().page_key());
    assert!(!card(&render(&d, "c"), "historical").contains(" data-o="));
}
#[test]
fn cards_carry_short_data_attributes() {
    let mut d = library(&["Both", "Bare", "<b>\"Evil\" & co"]);
    d.totals = vec![
        total(
            1,
            "ps5",
            Some(600),
            120,
            Some("2026-01-02T10:00:00Z"),
            Some("2026-12-14"),
            Some("2026-11-20"),
        ),
        d.totals[0].clone(),
        total(2, "switch", None, 0, None, None, None),
        total(3, "pc", Some(10), 5, None, Some("2026-12-01"), Some("2026-12-01")),
    ];
    d.totals[0].tracked_days = 3;
    d.totals[3].tracked_days = 1;
    d.ach.insert(
        1,
        vec![
            AchRow::new("steam", "1", 10, Some(10)),
            AchRow::new("psn", "x", 5, Some(10)),
        ],
    );
    d.ach.insert(3, vec![AchRow::new("steam", "3", 10, Some(10))]);
    let h = render(&d, "c");
    contains_all(&h, &["data-filter=\"c=done\"", "2 at 100%"]);
    let both = card(&h, "both");
    contains_all(
        both,
        &[
            "data-p=\"ps5 steam\"",
            "data-t=\"780\"",
            "data-k=\"120\"",
            "data-l=\"2026-12-14\"",
            "data-f=\"2026-01-02\"",
            "data-d=\"3\"",
            "data-a=\"100\" data-c=\"1\"",
        ],
    );
    assert_eq!(
        after(card(&h, "bare"), "data-n=\"bare\""),
        " data-p=\"switch\" data-u=\"1\" data-o=\"s i\">"
    );
    assert!(!both.contains("data-z="));
    contains_all(
        card(&h, "&lt;b&gt;&quot;evil&quot; &amp; co"),
        &["data-z=\"1\"", "data-c=\"1\"", "data-a=\"100\""],
    );
    assert!(!h.contains("data-n=\"<b>"));
}
#[test]
fn attribute_overhead_per_card_is_small() {
    let mut d = collection(360);
    for t in &mut d.totals {
        t.first_played = Some("2026-01-02".into());
        t.tracked_since = Some("2026-11-20".into());
        t.tracked_days = 5;
    }
    let h = render(&d, "c");
    let cards = tags(&h, "<article class=\"gc");
    assert_eq!(cards.len(), 360);
    assert!(cards.iter().map(|s| s.len()).sum::<usize>() < 180 * 360);
    let mut bytes = 0;
    for k in "ptklfda".chars() {
        let prefix = format!(" data-{k}=\"");
        for s in parts(&h, &prefix) {
            bytes += prefix.len() + before(s, "\"").len() + 1;
        }
    }
    assert!(bytes < 100 * 360, "{bytes} bytes for 360 cards");
}
#[test]
fn controls_only_offer_platforms_present() {
    let mut d = library(&["A", "B"]);
    d.totals[0].platform = "ps5".into();
    d.totals[1].platform = "switch2".into();
    let h = render(&d, "c");
    contains_all(
        &h,
        &[
            r#"<button type="button" class="pf" aria-pressed="false" data-p="ps5">"#,
            r#"data-p="switch2"><i class="d switch2"></i>Switch 2</button>"#,
            "id=\"gfx\" hidden",
        ],
    );
    assert!(!h.contains(r#"class="pf" aria-pressed="false" data-p="xbox""#));
    for id in ["gs", "gc", "gt", "gp", "gempty"] {
        assert!(h.contains(&format!("id=\"{id}\"")));
    }
    let mut d = library(&["A"]);
    assert!(render(&d, "c").contains("</i>PC</button>"));
    d.totals.push(total(1, "pc", Some(60), 0, None, None, None));
    contains_all(&render(&d, "c"), &["PC (Steam)</button>", "PC (Xbox)</button>"]);
}
#[test]
fn platform_dropdown_groups_played_only_platforms_by_family_newest_first() {
    let keys = [
        "igdb-8", "android", "igdb-21", "steam", "igdb-39", "ps5", "igdb-12", "switch", "xbox", "igdb-999",
    ];
    let keys: Vec<String> = keys.iter().map(|k| k.to_string()).collect();
    let mut h = String::new();
    game_filter::controls(&mut h, &keys, &[], false, false, &[]);
    let device = &h[h.find("id=\"device\"").unwrap()..];
    let device = &device[..device.find("</select>").unwrap()];
    let values: Vec<&str> = device
        .split("<option value=\"")
        .skip(1)
        .map(|o| &o[..o.find('"').unwrap()])
        .collect();
    assert_eq!(
        values,
        [
            "", "ps5", "igdb-8", "switch", "igdb-21", "xbox", "igdb-12", "steam", "android", "igdb-39", "igdb-999"
        ]
    );
}
#[test]
fn script_and_date_thresholds_are_present() {
    let mut d = library(&["A"]);
    d.totals[0].platform = "ps5".into();
    let h = render(&d, "c");
    contains_all(
        &h,
        &[
            r#"data-y="2026-01-01" data-m="2026-11-16""#,
            "id=\"device\"",
            "All platforms",
            "#games?",
            "replaceState",
        ],
    );
    for js in ["{el,n:", "fr.appendChild(c.el)", "c.el.hidden"] {
        assert!(script_has(&h, js));
    }
    assert!(!h.contains("localStorage"));
    assert_eq!(count(&h, "<script"), 1);
    assert!(!links_out(&h));
}
#[test]
fn links_filter_offers_only_what_is_missing() {
    let mut d = library(&["Linked", "Platform art", "No igdb"]);
    let missing = d.games.pop().unwrap();
    d.art.insert(
        1,
        GameArt {
            sgdb: Some(SgdbInfo {
                id: Some(1),
                name: Some("Linked".into()),
                cleared: false,
            }),
            igdb: true,
            ..Default::default()
        },
    );
    d.art.insert(
        2,
        GameArt {
            sgdb: Some(SgdbInfo {
                id: None,
                name: None,
                cleared: true,
            }),
            igdb: true,
            ..Default::default()
        },
    );
    let h = render(&d, "c");
    assert!(!h.contains("id=\"gl\"") && !h.contains("data-o="));
    d.games.push(missing);
    d.art.insert(
        3,
        GameArt {
            sgdb: Some(SgdbInfo {
                id: Some(5),
                name: Some("x".into()),
                cleared: false,
            }),
            attention: Some(SgdbAttention::IgdbAmbiguous),
            ..Default::default()
        },
    );
    let h = render(&d, "c");
    contains_all(
        &h,
        &[
            "id=\"gl\"",
            "<option value=\"any\">Missing any</option>",
            "<option value=\"i\">No IGDB</option>",
            "<option value=\"a\">Needs a pick</option>",
        ],
    );
    assert!(!h.contains("<option value=\"s\">"));
    assert!(card(&h, "no igdb").contains("data-o=\"i a\""));
    for name in ["linked", "platform art"] {
        assert!(!card(&h, name).contains("data-o="));
    }
}

fn page(n: i32, platforms: &[(i32, &str)], days: Vec<ReportDay>) -> String {
    let mut d = data(at("2026-12-15T21:00:00Z"));
    d.games = (1..=n).map(|id| game(id, &format!("G{id}"), vec![])).collect();
    d.totals = platforms
        .iter()
        .map(|&(id, p)| total(id, p, Some(10), 0, None, None, None))
        .collect();
    d.days = days;
    render(&d, "c")
}
fn tile(h: &str) -> &str {
    let s = &h[h.find("<div class=\"stat plat\">").unwrap()..];
    let end = if s.contains("</template></div>") {
        "</template></div>"
    } else {
        "</div></div>"
    };
    &s[..s.find(end).unwrap() + end.len()]
}
fn spark(h: &str) -> &str {
    before(&h[h.find("<div class=\"spark\"").unwrap()..], "<div class=\"day")
}
#[test]
fn games_are_counted_once_per_platform() {
    let h = page(3, &[(1, "ps5"), (1, "ps4"), (2, "ps5"), (3, "switch2")], vec![]);
    let s = tile(&h);
    contains_all(
        s,
        &[
            "aria-label=\"PS5: 2 games\"",
            "aria-label=\"PS4: 1 game\"",
            "aria-label=\"Switch 2: 1 game\"",
            "add up to more than 3",
        ],
    );
    assert!(s.find("PS5: 2") < s.find("PS4: 1") && s.find("PS4: 1") < s.find("Switch 2: 1"));
}
#[test]
fn pc_is_labelled_by_source_when_both_exist() {
    contains_all(
        tile(&page(2, &[(1, "steam"), (2, "pc")], vec![])),
        &["PC (Steam): 1 game", "PC (Xbox): 1 game"],
    );
    assert!(tile(&page(1, &[(1, "steam")], vec![])).contains("aria-label=\"PC: 1 game\""));
}
#[test]
fn segments_carry_a_tooltip_template_instead_of_a_legend() {
    let h = page(2, &[(1, "ps5"), (2, "ps5"), (2, "xbox")], vec![]);
    let s = tile(&h);
    assert!(!s.contains("class=\"plats\"") && !s.contains("<details"));
    contains_all(s, &["data-pt=\"0\"", "data-pt=\"1\"", "tabindex=\"0\""]);
    let tpl = parts(s, "<template class=\"ptt\">");
    assert_eq!(tpl.len(), 2);
    assert!(
        tpl[0].starts_with("<span class=\"chip ps5\">")
            && before(tpl[0], "</template>").ends_with("<span>2 games</span>")
    );
    assert!(
        tpl[1].starts_with("<span class=\"chip xbox\">")
            && before(tpl[1], "</template>").ends_with("<span>1 game</span>")
    );
    assert!(page(1, &[(1, "ps5")], vec![]).contains(&platform_charts::JS.trim()[..40]));
}
#[test]
fn no_games_no_bar() {
    let h = page(0, &[], vec![]);
    assert!(h.contains("Games tracked") && !h.contains("class=\"ptip\""));
}
const MON: &str = "2026-12-14";
const TUE: &str = "2026-12-15";
#[test]
fn day_bars_are_stacked_in_platform_order_with_breakdown_titles() {
    let h = page(
        4,
        &[(1, "steam"), (2, "switch2"), (3, "switch2"), (4, "xbox")],
        vec![
            day(1, "steam", TUE, 100, true),
            day(2, "switch2", TUE, 70, true),
            day(3, "switch2", TUE, 0, false),
            day(1, "steam", MON, 60, true),
            day(4, "xbox", "2026-12-13", 0, false),
        ],
    );
    let s = spark(&h);
    contains_all(
        s,
        &[
            r#"title="Tue 15 Dec: 2 h 50 m — Switch 2 1 h 10 m, PC 1 h 40 m; time unknown on Switch 2""#,
            r#"class="switch2" style="flex:70"></i><i class="steam" style="flex:100""#,
            r#"class="sb now" style="height:100%""#,
            r#"class="sb" style="height:35%""#,
            r#"class="sb idle" style="height:3%""#,
        ],
    );
    assert!(!s.contains("Wed 16 Dec"));
}
#[test]
fn unknown_only_day_gets_a_hatched_stub() {
    let h = page(
        2,
        &[(1, "steam"), (2, "xbox")],
        vec![day(1, "steam", MON, 30, true), day(2, "xbox", TUE, 0, false)],
    );
    contains_all(
        spark(&h),
        &[
            "title=\"Tue 15 Dec: time unknown\"",
            r#"class="sb now unk" style="height:12%""#,
            "title=\"Mon 14 Dec: 30 m — PC 30 m\"",
        ],
    );
}
#[test]
fn empty_week_has_no_chart_and_past_empty_day_is_no_play() {
    assert!(!page(1, &[(1, "steam")], vec![]).contains("class=\"spark\""));
    assert!(
        spark(&page(1, &[(1, "steam")], vec![day(1, "steam", TUE, 20, true)]))
            .contains("title=\"Mon 14 Dec: no play\"")
    );
}
#[test]
fn pc_both_labels_and_escaping_in_day_titles() {
    let h = page(
        2,
        &[(1, "steam"), (2, "pc")],
        vec![day(1, "steam", TUE, 20, true), day(2, "pc", TUE, 30, true)],
    );
    let s = spark(&h);
    assert!(s.contains("PC (Steam) 20 m, PC (Xbox) 30 m") && !s.contains("<script"));
    let h = page(1, &[(1, "<b>x")], vec![day(1, "<b>x", TUE, 20, true)]);
    let s = spark(&h);
    contains_all(s, &["class=\"px\"", "&lt;b&gt;x 20 m"]);
    assert!(!s.contains("<b>x"));
}
#[test]
fn markup_stays_small_and_no_new_script() {
    let mut days = vec![];
    for d in 2..=15 {
        for p in ["ps5", "steam", "switch2", "xbox"] {
            days.push(day(1, p, &format!("2026-12-{d:02}"), 30, true));
        }
    }
    let h = page(1, &[(1, "ps5")], days);
    assert!(spark(&h).len() < 2500);
    assert_eq!(count(&h, "<script"), 1);
    assert_eq!(count(&page(1, &[], vec![]), "<script"), 1);
}
