//! Ported from `BulkPlayedTest.kt` (WP16 R2d): pasted lists, platform aliases, the IGDB queries, matching and saves.

use playd_core::igdb::bulk_played::{self as bp, Line, Save};
use playd_core::json::{JsonObject, Value};

fn line(title: &str, platform: Option<i32>, year: Option<i32>) -> Line {
    Line {
        title: title.into(),
        platform,
        year,
    }
}

fn obj(s: &str) -> JsonObject {
    serde_json::from_str::<Value>(s).unwrap().as_object().unwrap().clone()
}

#[test]
fn parses_titles_with_platforms_and_years_in_every_pasted_shape() {
    let text = "Ico; PS2\n- Halo: Combat Evolved (Xbox, 2001)\n2. Pikmin - GameCube\nMetal Gear Solid 2 - Sons of Liberty\n\
                Shenmue (US)\nSpider-Man\tPS1\t2000\nPokémon Emerald | GBA\nSuper Mario 64 [N64]\n\nico; ps2\nWario Ware (3DS)";
    assert_eq!(
        bp::parse_lines(text, None).unwrap(),
        vec![
            line("Ico", Some(8), None),
            line("Halo: Combat Evolved", Some(11), Some(2001)),
            line("Pikmin", Some(21), None),
            line("Metal Gear Solid 2 - Sons of Liberty", None, None),
            line("Shenmue (US)", None, None),
            line("Spider-Man", Some(7), Some(2000)),
            line("Pokémon Emerald", Some(24), None),
            line("Super Mario 64", Some(4), None),
            line("Wario Ware", Some(37), None),
        ]
    );
}

#[test]
fn a_default_platform_fills_only_lines_without_one() {
    assert_eq!(
        bp::parse_lines("Ico\nHalo (Xbox)", Some(8)).unwrap(),
        vec![line("Ico", Some(8), None), line("Halo", Some(11), None)]
    );
}

#[test]
fn platform_aliases() {
    assert_eq!(bp::platform("PS 2"), Some(8));
    assert_eq!(bp::platform("Game Boy Advance"), Some(24));
    assert_eq!(bp::platform("360"), Some(12));
    assert_eq!(bp::platform("Genesis"), Some(29));
    assert_eq!(bp::platform("NGC"), Some(21));
    assert_eq!(bp::platform("US"), None);
    assert_eq!(bp::platform("Steam"), None, "a local id, not an IGDB platform");
}

#[test]
fn too_many_lines_is_refused() {
    let text = (1..=bp::MAX_LINES + 1)
        .map(|i| format!("Game {i}"))
        .collect::<Vec<_>>()
        .join("\n");
    assert!(bp::parse_lines(&text, None).is_err());
    let fewer = &text[..text.rfind('\n').unwrap()];
    assert_eq!(bp::parse_lines(fewer, None).unwrap().len(), bp::MAX_LINES);
}

#[test]
fn browse_queries_one_platform_by_ratings_or_by_search() {
    let q = bp::browse_query(8, 40, "").unwrap();
    assert!(q.contains("where platforms = (8)"), "{q}");
    assert!(q.contains("sort total_rating_count desc; limit 40; offset 40;"), "{q}");
    assert!(q.contains("version_parent = null"), "{q}");
    let s = bp::browse_query(8, 0, "Final \"Fantasy\"").unwrap();
    assert!(s.starts_with("search \"Final \\\"Fantasy\\\"\";"), "{s}");
    assert!(!s.contains("sort"));
    assert!(bp::browse_query(-1, 0, "").is_err());
    assert!(bp::browse_query(999, 0, "").is_err());
    assert!(bp::browse_query(8, 13, "").is_err());
    assert!(bp::browse_query(8, bp::MAX_OFFSET + bp::PAGE, "").is_err());
}

#[test]
fn browsing_shows_bundles_but_pasted_lines_never_match_one() {
    assert!(
        bp::browse_query(19, 0, "Super Mario All-Stars")
            .unwrap()
            .contains("game_type = (0,3,4,8,9,10,11)")
    );
    assert!(
        bp::match_query(&[line("Super Mario All-Stars", None, None)])
            .unwrap()
            .contains("game_type = (0,4,8,9,10,11)")
    );
    let all_stars = r#"[{"id":5,"name":"Super Mario All-Stars","platforms":[19],"game_type":3},
        {"id":6,"name":"Super Mario All-Stars DLC","platforms":[19],"game_type":1}]"#;
    let shown: Vec<i64> = bp::browse_results(all_stars).unwrap().iter().map(|g| g.id).collect();
    assert_eq!(shown, [5]);
    let lines = [line("Super Mario All-Stars", None, None)];
    let matched = bp::match_results(&format!(r#"[{{"name":"a0","result":{all_stars}}}]"#), &lines).unwrap();
    assert_eq!(matched[0].pick, None);
}

#[test]
fn match_query_asks_within_the_platform_and_openly() {
    let q = bp::match_query(&[line("Ico", Some(8), None), line("Halo", None, None)]).unwrap();
    assert_eq!(q.matches("query games").count(), 3);
    assert!(q.contains("query games \"p0\" { search \"Ico\";"), "{q}");
    assert!(q.contains("& platforms = (8); limit 10; };"), "{q}");
    assert!(q.contains("query games \"a1\" { search \"Halo\";"), "{q}");
    assert!(!q.contains("\"p1\""));
    let many: Vec<Line> = (0..=bp::CHUNK).map(|i| line(&format!("G{i}"), None, None)).collect();
    assert!(bp::match_query(&many).is_err());
}

#[test]
fn match_results_accept_only_an_exact_or_near_match_and_offer_the_rest() {
    let lines = [
        line("Spider-Man", Some(7), None),
        line("Ico", Some(8), None),
        line("Nothing", None, None),
    ];
    let body = r#"[
        {"name":"p0","result":[{"id":10,"name":"Spider-Man","first_release_date":967766400,"platforms":[7,23],"game_type":0,"cover":{"image_id":"co10"}}]},
        {"name":"a0","result":[{"id":11,"name":"Spider-Man","first_release_date":1020211200,"platforms":[8,11],"game_type":0},
                               {"id":10,"name":"Spider-Man","platforms":[7],"game_type":0},
                               {"id":12,"name":"Spider-Man DLC","platforms":[7],"game_type":1}]},
        {"name":"a1","result":[{"id":20,"name":"ICO","platforms":[8],"game_type":0,"first_release_date":1000000000},
                               {"id":21,"name":"Ico","platforms":[9],"game_type":9,"first_release_date":1300000000},
                               {"id":22,"name":"Icon Quest","platforms":[6],"game_type":0}]},
        {"name":"a2","result":[]}]"#;
    let r = bp::match_results(body, &lines).unwrap();
    assert_eq!(r[0].pick, Some(10));
    assert_eq!(
        r[0].candidates.iter().map(|c| c.id).collect::<Vec<_>>(),
        [10, 11],
        "the DLC is never offered"
    );
    assert_eq!(r[1].pick, Some(20), "two exact names, narrowed by the line's platform");
    assert_eq!(r[1].candidates[0].id, 20);
    assert_eq!(r[2].pick, None);
    assert!(r[2].candidates.is_empty());
    assert_eq!(bp::match_results("{}", &lines), None);
}

#[test]
fn ambiguous_lines_keep_candidates_but_no_pick() {
    let body = r#"[{"name":"a0","result":[{"id":1,"name":"Hades","platforms":[6],"game_type":0,"first_release_date":800000000},
        {"id":2,"name":"Hades","platforms":[6],"game_type":0,"first_release_date":1600000000}]}]"#;
    let r = bp::match_results(body, &[line("Hades", None, None)]).unwrap();
    assert_eq!(r.len(), 1);
    assert_eq!(r[0].pick, None);
    assert_eq!(r[0].candidates.len(), 2);
}

#[test]
fn saves_are_validated() {
    let ok = bp::saves(&obj(
        r#"{"save":[{"id":7,"platforms":[8]},{"id":"9","completed":true},{"id":7,"platforms":[11],"completed":false}]}"#,
    ))
    .unwrap();
    assert_eq!(
        ok,
        vec![
            Save {
                id: 9,
                platforms: vec![],
                completed: true
            },
            Save {
                id: 7,
                platforms: vec![11],
                completed: false
            },
        ]
    );
    for bad in [
        r#"{}"#,
        r#"{"save":[{"id":7,"completed":"yes"}]}"#,
        r#"{"save":[]}"#,
        r#"{"save":[{"id":0}]}"#,
        r#"{"save":[{"id":7,"platforms":[12345]}]}"#,
        r#"{"save":["x"]}"#,
    ] {
        assert!(bp::saves(&obj(bad)).is_err(), "{bad}");
    }
    let many: Vec<String> = (1..=bp::MAX_SAVE + 1).map(|i| format!(r#"{{"id":{i}}}"#)).collect();
    assert!(bp::saves(&obj(&format!(r#"{{"save":[{}]}}"#, many.join(",")))).is_err());
}

#[test]
fn browse_and_paste_cards_escape_and_group_choices() {
    use playd_core::{igdb::IgdbCandidate, report::bulk_played_view as view};
    let games = vec![
        IgdbCandidate {
            id: 7,
            name: "<b>Ico</b>".into(),
            year: Some(2001),
            platforms: vec![8],
            type_: 0,
            dated: true,
            cover_id: Some("co7".into()),
        },
        IgdbCandidate {
            id: 8,
            name: "Owned".into(),
            year: Some(2002),
            platforms: vec![8],
            type_: 0,
            dated: true,
            cover_id: Some("../bad".into()),
        },
    ];
    let owned = [(8, "Played".into())].into();
    let html = view::browse(&games, 8, &owned);
    for part in [
        r#"data-id="7" data-name="&lt;b&gt;Ico&lt;/b&gt;" data-platforms="8"><button type="button" class="bulk-pick" aria-pressed="false">"#,
        r#"class="bulk-done" aria-pressed="false" aria-label="&lt;b&gt;Ico&lt;/b&gt;: completed""#,
        "co7.jpg",
        r#"<i class="bulk-badge">Played</i>"#,
    ] {
        assert!(html.contains(part), "{part}")
    }
    assert!(!html.contains("<b>Ico</b>") && !html.contains("../bad") && !html.contains("data-id=\"8\""));
    let results = [
        bp::LineMatch {
            line: line("Ico", Some(8), None),
            candidates: games.clone(),
            pick: Some(7),
        },
        bp::LineMatch {
            line: line("Owned", None, None),
            candidates: games.into_iter().rev().collect(),
            pick: Some(8),
        },
        bp::LineMatch {
            line: line("Zzz", None, None),
            candidates: vec![],
            pick: None,
        },
    ];
    let html = view::matches(&results, 5, &owned);
    for part in [
        r#"data-group="g5"><button type="button" class="bulk-pick" aria-pressed="true">"#,
        r#"data-group="g6"><button type="button" class="bulk-pick" aria-pressed="false">"#,
        "Matched",
        "Already played",
        "No match on IGDB",
    ] {
        assert!(html.contains(part), "{part}")
    }
}

#[test]
fn dialog_lists_igdb_platforms_starting_at_the_top() {
    use playd_core::report::{bulk_played_view, played_platforms};
    let html = bulk_played_view::dialog();
    assert!(
        html.contains(r#"<option value="8">PS2</option>"#)
            && html.contains(r#"<option value="">Default platform: none</option>"#)
    );
    assert!(!html.contains(" selected>") && !html.contains("value=\"-1\""));
    let first = html
        .split("id=\"bulk-platform\"")
        .nth(1)
        .unwrap()
        .split("option value=\"")
        .nth(1)
        .unwrap()
        .split('"')
        .next()
        .unwrap()
        .parse()
        .unwrap();
    assert_eq!(played_platforms::name(first), "NES");
}
