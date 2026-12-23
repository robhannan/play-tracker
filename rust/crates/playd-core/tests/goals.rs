//! `GoalsTest.kt`'s logic tests (the route and game-page tests are R3's and R4's). Ids are made up.

use playd_core::goals::{self, GoalDecision, GoalGroup, StoredGoal, icons, text};
use playd_core::model::{GameKey, Kind};
use playd_core::zone::{Instant, Zone};

fn key() -> GameKey {
    GameKey::new("nintendo", "0100000000000001")
}

fn oot() -> &'static text::Template {
    text::suggest("The Legend of Zelda: Ocarina of Time").unwrap()
}

fn stored(ds: Vec<(&str, GoalDecision)>) -> Vec<StoredGoal> {
    ds.into_iter()
        .enumerate()
        .map(|(i, (at, d))| StoredGoal {
            id: i as i64 + 1,
            observed_at: at.into(),
            decision: d,
        })
        .collect()
}

fn list(t: &str) -> GoalDecision {
    GoalDecision::SetList {
        game: key(),
        goals: text::parse(t).unwrap(),
    }
}

fn progress(goal: &str, done: bool) -> GoalDecision {
    GoalDecision::Progress {
        game: key(),
        goal: goal.into(),
        done,
        count: None,
        total: None,
        at: None,
        time_unknown: false,
    }
}

#[test]
fn the_ocarina_template_assigns_icons_to_story_and_completion_goals() {
    let goals = text::parse(oot().text).unwrap();
    assert_eq!(goals.len(), 12);
    assert_eq!(goals[0].group, GoalGroup::Story);
    assert_eq!(goals[0].name, "Defeat Ganon and save Hyrule");
    assert_eq!(goals[0].icon, "story");
    assert_eq!(goals.iter().filter(|g| g.group == GoalGroup::Full).count(), 11);
    assert_eq!(
        goals[1..].iter().map(|g| g.icon.as_str()).collect::<Vec<_>>(),
        [
            "heart",
            "skull",
            "bean",
            "upgrade",
            "fairy",
            "hole",
            "scarecrow",
            "scrub",
            "chest",
            "poe",
            "fishing"
        ]
    );
    assert_eq!(goals[10].id, "sell-every-big-poe-soul");
    assert_eq!(goals.last().unwrap().name, "Catch the Hylian Loach");
    assert_eq!(icons::guess("Fishing Hole", GoalGroup::Full), "fishing");
    assert_eq!(icons::guess("Fishing Pond", GoalGroup::Full), "fishing");
    assert_eq!(icons::guess("Ghost Shop", GoalGroup::Full), "poe");
    assert_eq!(goals[1].id, "find-all-pieces-of-heart");
    assert!(goals.iter().all(|g| g.total.is_none()));
    assert_eq!(text::format(&goals), oot().text);
}

#[test]
fn the_text_format_takes_totals_icons_comments_and_repeated_names() {
    let g =
        text::parse("# comment\n\nstory : Beat the last boss\n[chest] Find all Korok seeds / 900\nFind it\nFind it\n")
            .unwrap();
    assert_eq!(
        g.iter().map(|x| x.id.as_str()).collect::<Vec<_>>(),
        ["beat-the-last-boss", "find-all-korok-seeds", "find-it", "find-it-2"]
    );
    assert_eq!(g[0].group, GoalGroup::Story);
    assert_eq!(g[1].total, Some(900));
    assert_eq!(g[1].icon, "chest");
    assert_eq!(g[2].icon, "star");
    assert_eq!(
        text::format(&g),
        "Story: Beat the last boss\n[chest] Find all Korok seeds / 900\nFind it\nFind it"
    );
    for bad in ["[nope] A", "A / 0", "/ 5", &"x".repeat(81)] {
        assert!(text::parse(bad).is_err(), "{bad}");
    }
    let many = (1..=41).map(|i| format!("Goal {i}")).collect::<Vec<_>>().join("\n");
    assert!(text::parse(&many).is_err());
    assert!(text::suggest("Some Other Game").is_none());
    assert!(icons::svg("fairy").starts_with("<svg class=\"gi\""));
}

#[test]
fn text_edge_cases_follow_the_java_patterns() {
    // `$` also matches before a final U+0085, which Kotlin's trim leaves
    let g = text::parse("Find it / 5\u{85}").unwrap();
    assert_eq!((g[0].name.as_str(), g[0].total), ("Find it", Some(5)));
    // seven digits are not a total; a slash inside the name stays
    let g = text::parse("A/B / 1234567\nC/D").unwrap();
    assert_eq!((g[0].name.as_str(), g[0].total), ("A/B / 1234567", None));
    assert_eq!(g[1].name, "C/D");
    assert_eq!(text::slug("Pokémon Café!"), "pokemon-cafe");
    assert_eq!(text::slug("!!!"), "goal");
    assert_eq!(text::slug(&format!("{}b", "a-".repeat(20))).len(), 39);
    assert_eq!(text::parse("STORY:[heart]  Love").unwrap()[0].icon, "heart");
    // the svg wraps a marker, and an unknown name draws a star
    let fairy = icons::svg("fairy");
    assert!(fairy.contains(
        r##"<g fill="#491f12" stroke="#491f12" stroke-width="1.4" stroke-linejoin="round"><path fill="#ffe1a0""##
    ));
    assert!(fairy.ends_with("</g></svg>"));
    assert_eq!(icons::svg("nope"), icons::svg("star"));
    assert!(icons::svg("star").contains(r##"fill="#f2c94c""##));
    assert_eq!(icons::names().count(), 14);
}

#[test]
fn progress_replays_by_time_keeps_progress_across_list_edits_and_a_clear_starts_over() {
    let l = list(oot().text);
    let hearts = "find-all-pieces-of-heart";
    let s = goals::sheet(&stored(vec![
        ("2026-12-17T10:00:00Z", l.clone()),
        (
            "2026-12-17T15:56:00Z",
            GoalDecision::Progress {
                game: key(),
                goal: hearts.into(),
                done: true,
                count: None,
                total: None,
                at: Some("2026-12-17T15:55:00Z".into()),
                time_unknown: false,
            },
        ),
        (
            "2026-12-17T15:57:00Z",
            GoalDecision::Progress {
                game: key(),
                goal: "lift-the-curse-of-the-gold-skulltula".into(),
                done: false,
                count: Some(57),
                total: Some(100),
                at: None,
                time_unknown: false,
            },
        ),
        (
            "2026-12-17T15:58:00Z",
            GoalDecision::Progress {
                game: key(),
                goal: "plant-every-magic-bean".into(),
                done: false,
                count: Some(10),
                total: Some(10),
                at: None,
                time_unknown: false,
            },
        ),
    ]))
    .unwrap();
    assert_eq!(s.done(), 2);
    assert!(!s.complete());
    let h = s.goals.iter().find(|g| g.def.id == hearts).unwrap();
    assert!(h.done);
    assert_eq!(h.at.as_deref(), Some("2026-12-17T15:55:00Z"));
    let sk = s
        .goals
        .iter()
        .find(|g| g.def.id == "lift-the-curse-of-the-gold-skulltula")
        .unwrap();
    assert_eq!((sk.count, sk.total, sk.done), (Some(57), Some(100), false));
    assert_eq!(
        s.goals
            .iter()
            .find(|g| g.def.id == "plant-every-magic-bean")
            .unwrap()
            .at
            .as_deref(),
        Some("2026-12-17T15:58:00Z")
    );

    let edited = list("Story: Defeat Ganon and save Hyrule\nFind all Pieces of Heart / 36");
    let s2 = goals::sheet(&stored(vec![
        ("2026-12-17T10:00:00Z", l.clone()),
        ("2026-12-17T11:00:00Z", progress(hearts, true)),
        ("2026-12-17T12:00:00Z", edited),
    ]))
    .unwrap();
    assert_eq!(s2.goals.len(), 2);
    assert!(s2.goals[1].done);
    assert_eq!(s2.goals[1].total, Some(36));

    assert!(
        goals::sheet(&stored(vec![
            ("2026-12-17T10:00:00Z", l.clone()),
            ("2026-12-17T11:00:00Z", GoalDecision::Clear { game: key() }),
        ]))
        .is_none()
    );
    let again = goals::sheet(&stored(vec![
        ("2026-12-17T10:00:00Z", l.clone()),
        ("2026-12-17T11:00:00Z", progress(hearts, true)),
        ("2026-12-17T12:00:00Z", GoalDecision::Clear { game: key() }),
        ("2026-12-17T13:00:00Z", l.clone()),
    ]))
    .unwrap();
    assert_eq!(again.done(), 0);
    let un = goals::sheet(&stored(vec![
        ("2026-12-17T10:00:00Z", l.clone()),
        ("2026-12-17T11:00:00Z", progress(hearts, true)),
        ("2026-12-17T12:00:00Z", progress(hearts, false)),
    ]))
    .unwrap();
    assert_eq!(un.done(), 0);
}

#[test]
fn the_story_goal_drives_the_story_decision_and_a_finished_list_is_a_100_percent_list() {
    let london = Zone::london();
    let l = list("Story: Defeat Ganon\nFind all Pieces of Heart");
    let open = goals::sheet(&stored(vec![("2026-12-17T10:00:00Z", l.clone())])).unwrap();
    let d = goals::story_decision(&open, &key(), &london).unwrap();
    assert_eq!((d.action(), d.date.clone()), ("not_finished", None));
    // 23:30 UTC on 17 June is 18 June in London (summer time)
    let done = goals::sheet(&stored(vec![
        ("2026-06-17T10:00:00Z", l.clone()),
        (
            "2026-06-17T23:40:00Z",
            GoalDecision::Progress {
                game: key(),
                goal: "defeat-ganon".into(),
                done: true,
                count: None,
                total: None,
                at: Some("2026-06-17T23:30:00Z".into()),
                time_unknown: false,
            },
        ),
    ]))
    .unwrap();
    let want = goals::story_decision(&done, &key(), &london).unwrap();
    assert_eq!(want.action(), "finished");
    assert_eq!(want.date.as_deref(), Some("2026-06-18"));
    assert!(!goals::story_differs(&want, Some(("finished", Some("2026-06-18")))));
    assert!(goals::story_differs(&want, Some(("not_finished", None))));
    assert!(goals::story_differs(&want, None));
    assert!(
        goals::story_decision(
            &goals::sheet(&stored(vec![("2026-12-17T10:00:00Z", list("Find things"))])).unwrap(),
            &key(),
            &london
        )
        .is_none()
    );
    assert!(goals::touches_story(&progress("defeat-ganon", true), Some(&open)));
    assert!(!goals::touches_story(
        &progress("find-all-pieces-of-heart", true),
        Some(&open)
    ));

    let row = goals::ach_row(&open, &GameKey::new("game", "1"));
    assert_eq!((row.source, row.earned, row.total), (goals::SOURCE, 0, 2));
    assert_eq!(row.source_game_id, "game|1");
    let all = goals::sheet(&stored(vec![
        ("2026-06-17T10:00:00Z", l.clone()),
        ("2026-06-17T11:00:00Z", progress("defeat-ganon", true)),
        ("2026-06-17T12:00:00Z", progress("find-all-pieces-of-heart", true)),
    ]))
    .unwrap();
    assert!(all.complete());
    let r = goals::ach_row(&all, &GameKey::new("game", "1"));
    assert_eq!(r.earned, r.total);
    assert_eq!(r.last_unlock.as_deref(), Some("2026-06-17T12:00:00Z"));
}

#[test]
fn bodies_are_validated_and_stored_as_manual_goal_observations() {
    let g = r#""game":{"source":"nintendo","source_game_id":"0100000000000001"}"#;
    let l = goals::parse_body(&format!(
        r#"{{{g},"action":"list","text":"Story: Beat it\nFind all / 10"}}"#
    ))
    .unwrap();
    let GoalDecision::SetList { goals: gl, .. } = &l else {
        panic!()
    };
    assert_eq!(gl.len(), 2);
    let p = goals::parse_body(&format!(
        r#"{{{g},"action":"progress","goal":"find-all","done":true,"count":10,"at":"2026-12-17T15:55:30.123Z"}}"#
    ))
    .unwrap();
    let GoalDecision::Progress { at, count, .. } = &p else {
        panic!()
    };
    assert_eq!(at.as_deref(), Some("2026-12-17T15:55:30Z"));
    assert_eq!(*count, Some(10));
    let q = goals::parse_body(&format!(
        r#"{{{g},"action":"progress","goal":"find-all","done":false,"at":"2026-12-17T15:55:00Z"}}"#
    ))
    .unwrap();
    assert!(matches!(q, GoalDecision::Progress { at: None, .. }));
    // Rows from the game page: a kept goal sends its id (so a rename keeps progress); a new one is named from its words.
    let rows = goals::parse_body(&format!(
        r#"{{{g},"action":"list","goals":[{{"id":"find-all","name":"Find every one","total":10}},{{"name":"Find all","group":"story"}},{{"name":"Find all"}}]}}"#
    ))
    .unwrap();
    let GoalDecision::SetList { goals: rl, .. } = &rows else {
        panic!()
    };
    let ids: Vec<_> = rl.iter().map(|d| d.id.as_str()).collect();
    assert_eq!(ids, ["find-all", "find-all-2", "find-all-3"]);
    assert_eq!((rl[0].name.as_str(), rl[0].total), ("Find every one", Some(10)));
    assert_eq!(rl[1].group, GoalGroup::Story);
    for bad in [
        "nope".to_string(),
        format!(r#"{{{g},"action":"list","goals":[{{"id":"Bad Id","name":"A"}}]}}"#),
        format!(r#"{{{g},"action":"list","goals":[{{"name":"  "}}]}}"#),
        "{}".into(),
        format!(r#"{{{g},"action":"burn"}}"#),
        format!(r#"{{{g},"action":"list","goals":[]}}"#),
        format!(r#"{{{g},"action":"progress","goal":"Bad Id"}}"#),
        format!(r#"{{{g},"action":"progress","goal":"a","count":-1}}"#),
        format!(r#"{{{g},"action":"progress","goal":"a","count":1.5}}"#),
        format!(r#"{{{g},"action":"progress","goal":"a","at":"yesterday","done":true}}"#),
        r#"{"action":"clear"}"#.into(),
    ] {
        assert!(goals::parse_body(&bad).is_err(), "{bad}");
    }
    let o = goals::to_observation(&l, Instant::parse("2026-12-17T16:00:00Z").unwrap(), "u1");
    assert_eq!(o.source, "manual");
    assert_eq!(o.kind, Kind::Goal);
    assert_eq!(o.dedupe_key.as_deref(), Some("goal:u1"));
    assert_eq!(o.observed_at, "2026-12-17T16:00:00Z");
    assert_eq!(goals::parse(&o.payload), Some(l));
    assert_eq!(goals::parse(&p.payload()), Some(p));
    assert_eq!(Kind::parse("goal"), Some(Kind::Goal));
}

#[test]
fn a_goal_can_be_done_at_an_unknown_time() {
    let g = r#""game":{"source":"nintendo","source_game_id":"1"}"#;
    let p = goals::parse_body(&format!(
        r#"{{{g},"action":"progress","goal":"plant-every-magic-bean","done":true,"time_unknown":true,"at":"2026-12-17T11:00:00Z"}}"#
    ))
    .unwrap();
    assert!(matches!(
        p,
        GoalDecision::Progress {
            time_unknown: true,
            at: None,
            ..
        }
    ));
    assert_eq!(goals::parse(&p.payload()), Some(p));
    let q = goals::parse_body(&format!(
        r#"{{{g},"action":"progress","goal":"a","done":false,"time_unknown":true}}"#
    ))
    .unwrap();
    assert!(matches!(
        q,
        GoalDecision::Progress {
            time_unknown: false,
            ..
        }
    ));
    let unknown = |goal: &str| GoalDecision::Progress {
        game: key(),
        goal: goal.into(),
        done: true,
        count: None,
        total: None,
        at: None,
        time_unknown: true,
    };
    let s = goals::sheet(&stored(vec![
        (
            "2026-12-17T10:00:00Z",
            list("Story: Defeat Ganon\nPlant every Magic Bean"),
        ),
        ("2026-12-17T16:00:00Z", unknown("plant-every-magic-bean")),
        ("2026-12-17T16:01:00Z", unknown("defeat-ganon")),
    ]))
    .unwrap();
    assert!(s.complete());
    assert!(s.goals.iter().all(|x| x.at.is_none()));
    let d = goals::story_decision(&s, &key(), &Zone::london()).unwrap();
    assert_eq!((d.action(), d.date), ("finished", None));
}
