//! `DlcTest.kt` (all but the rendering, R3's) and `StoryMergeTest.kt` ported (WP16 R2c).

use playd_core::ach::dlc::{self, DlcChoice, DlcMode, DlcProgress};
use playd_core::ach::items::AchItem;
use playd_core::ach::story::StoryOutcome;
use playd_core::ach::story_override::{self as overrides, AchRef, StoredStoryOverride, StoryAction, StoryOverride};
use playd_core::ach::story_results::{self, StoryResult, StoryState};
use playd_core::model::GameKey;
use serde_json::json;
use std::cell::Cell;
use std::collections::HashMap;

thread_local! { static N: Cell<usize> = const { Cell::new(0) }; }

fn key() -> GameKey {
    GameKey::new("psn", "NPWR1")
}

fn item(name: &str, desc: &str, earned: bool, at: Option<&str>, group: Option<&str>) -> AchItem {
    let n = N.with(|c| {
        let v = c.get();
        c.set(v + 1);
        v
    });
    AchItem {
        group: group.map(str::to_string),
        ..AchItem::new(
            "psn",
            "NPWR1",
            &format!("a{n}"),
            name,
            Some(desc),
            earned,
            if earned { at } else { None },
            None,
            false,
        )
    }
}

fn plain(name: &str, desc: &str) -> AchItem {
    item(name, desc, false, None, None)
}

fn r(i: &AchItem) -> AchRef {
    AchRef::new(&i.source, &i.source_game_id, &i.ach_id)
}

fn decision(
    id: i64,
    name: &str,
    mode: DlcMode,
    ach: Option<AchRef>,
    also: Vec<AchRef>,
    all: bool,
    date: Option<&str>,
) -> StoredStoryOverride {
    StoredStoryOverride {
        id,
        observed_at: format!("2026-12-17T10:00:0{id}Z"),
        decision: StoryOverride {
            ach,
            date: date.map(str::to_string),
            also,
            need_all: all,
            dlc: Some(DlcChoice {
                name: name.into(),
                mode,
            }),
            ..StoryOverride::new(key(), StoryAction::Dlc)
        },
    }
}

fn mode(id: i64, name: &str, m: DlcMode) -> StoredStoryOverride {
    decision(id, name, m, None, vec![], false, None)
}

const IGDB: &str =
    r#"{"n":"Mass Effect 2","dlc":[[1,"Mass Effect 2: Arrival"],[2,"Mass Effect 2: Lair of the Shadow Broker"]]}"#;

fn names(rows: &[DlcProgress]) -> Vec<&str> {
    rows.iter().map(|r| r.name.as_str()).collect()
}

fn resolve(items: &[AchItem], igdb: Option<&str>, decisions: &[StoredStoryOverride]) -> Vec<DlcProgress> {
    dlc::resolve(items, igdb, decisions, true)
}

#[test]
fn detects_named_campaign_endings_and_uses_igdb_spelling() {
    let arrival = item(
        "Last Stand",
        "Complete the Arrival campaign",
        true,
        Some("2014-03-02T20:00:00Z"),
        Some("1"),
    );
    let lair = plain("Shadow Broker", "Finish the Lair of the Shadow Broker expansion");
    let rows = resolve(
        &[arrival, lair, plain("Gunner", "Complete all missions on Insanity")],
        Some(IGDB),
        &[],
    );
    assert_eq!(names(&rows), ["Arrival", "Lair of the Shadow Broker"]);
    assert!(rows[0].finished);
    assert_eq!(rows[0].date.as_deref(), Some("2014-03-02T20:00:00Z"));
    assert_eq!(rows[0].evidence.as_deref(), Some("Last Stand"));
    assert!(!rows[1].finished);
    assert_eq!(rows[1].evidence.as_deref(), Some("Shadow Broker"));
    let events = [item(
        "Beep Beep",
        "Complete the Unleashed Goal of an Event of the HOT WHEELS - Looney Tunes expansion",
        true,
        Some("2022-01-01T00:00:00Z"),
        Some("1"),
    )];
    assert!(resolve(&events, None, &[]).is_empty());
}

#[test]
fn detects_episode_endings_only_in_dlc_groups() {
    let aw2 = r#"{"n":"Alan Wake 2","dlc":[[2,"Alan Wake 2: The Lake House",1729555200],[1,"Alan Wake 2: Night Springs",1717804800]]}"#;
    let items = vec![
        item(
            "Love Always Wins!",
            "Complete Episode 1: Number One Fan",
            true,
            Some("2024-06-10T20:00:00Z"),
            Some("001"),
        ),
        item(
            "You Are Coffee",
            "Complete Episode 2: North Star",
            true,
            Some("2024-06-11T20:00:00Z"),
            Some("001"),
        ),
        item(
            "Multiversal Agent",
            "Complete Episode 3: Time Breaker",
            true,
            Some("2024-06-12T20:00:00Z"),
            Some("001"),
        ),
        item(
            "Lake House",
            "Complete The Lake House",
            true,
            Some("2024-11-01T20:00:00Z"),
            Some("002"),
        ),
    ];
    let rows = resolve(&items, Some(aw2), &[]);
    assert_eq!(names(&rows), ["Night Springs", "The Lake House"]);
    assert!(rows[0].finished);
    assert_eq!(rows[0].date.as_deref(), Some("2024-06-12T20:00:00Z"));
    assert_eq!(rows[0].evidence.as_deref(), Some("3/3 episodes"));
    assert_eq!(
        rows[0].endings,
        ["Love Always Wins!", "You Are Coffee", "Multiversal Agent"]
    );
    assert_eq!(rows[1].endings, ["Lake House"]);
    assert_eq!(
        dlc::decode(Some(&json!({ "dlc": dlc::encode(&rows) }).to_string())),
        rows
    );
    let mut partly_items = items.clone();
    partly_items[2] = AchItem {
        earned: false,
        earned_at: None,
        ..items[2].clone()
    };
    let partly = resolve(&partly_items, Some(aw2), &[]);
    assert_eq!(
        names(&partly),
        ["Night Springs", "The Lake House"],
        "release order, finished or not"
    );
    assert!(!partly[0].finished);
    assert_eq!(partly[0].evidence.as_deref(), Some("2/3 episodes"));
    let two = r#"{"n":"Alan Wake 2","dlc":[[1,"Alan Wake 2: Night Springs"],[3,"Alan Wake 2: Something Else"]]}"#;
    assert_eq!(
        names(&resolve(&items[..3], Some(two), &[])),
        [
            "Night Springs",
            "Something Else",
            "Episode 1: Number One Fan",
            "Episode 2: North Star",
            "Episode 3: Time Breaker"
        ]
    );
    assert_eq!(resolve(&items[..3], None, &[]).len(), 3);
    assert!(
        resolve(
            &[item(
                "Chrysalis",
                "Complete Episode 1: Chrysalis",
                true,
                Some("2015-01-30T00:00:00Z"),
                None
            )],
            None,
            &[]
        )
        .is_empty()
    );
}

#[test]
fn igdb_lists_every_add_on_but_never_finishes_one() {
    let rows = resolve(
        &[item(
            "Kill 100",
            "Defeat 100 enemies",
            true,
            Some("2014-01-01T00:00:00Z"),
            None,
        )],
        Some(IGDB),
        &[],
    );
    assert_eq!(names(&rows), ["Arrival", "Lair of the Shadow Broker"]);
    assert!(rows.iter().all(|r| !r.finished));
}

#[test]
fn drops_the_games_name_from_add_on_names_and_matches_endings_that_repeat_it() {
    let nv = r#"{"n":"Fallout: New Vegas","dlc":[[1,"Fallout: New Vegas - Honest Hearts"],[2,"Fallout: New Vegas - Old World Blues"],[3,"Fallout: New Vegas – Dead Money"]]}"#;
    assert_eq!(dlc::canon(Some(nv)), ["Honest Hearts", "Old World Blues", "Dead Money"]);
    let owb = item(
        "Outsmarted",
        "Completed Old World Blues.",
        true,
        Some("2012-04-23T00:00:00Z"),
        None,
    );
    let done: Vec<DlcProgress> = resolve(&[owb], Some(nv), &[])
        .into_iter()
        .filter(|r| r.finished)
        .collect();
    assert_eq!(names(&done), ["Old World Blues"]);
    let kh = r#"{"n":"Kingdom Hearts III","dlc":[[1,"Kingdom Hearts III Re Mind"]]}"#;
    assert_eq!(dlc::canon(Some(kh)), ["Kingdom Hearts III Re Mind"]);
    let kh2 = r#"{"n":"Kingdom Hearts III","dlc":[[1,"Kingdom Hearts III: Re Mind"]]}"#;
    let clear = item(
        "Behind the Curtain",
        "Clear KINGDOM HEARTS Ⅲ Re Mind.",
        true,
        Some("2020-02-01T00:00:00Z"),
        Some("001"),
    );
    let rows = resolve(&[clear], Some(kh2), &[]);
    assert_eq!(rows.len(), 1);
    assert!(rows[0].finished);
    let me3 = r#"{"n":"Mass Effect 3","dlc":[[1,"Mass Effect 3: Earth"]]}"#;
    let rows = resolve(
        &[item(
            "x",
            "Complete Middle Earth",
            true,
            Some("2012-01-01T00:00:00Z"),
            Some("1"),
        )],
        Some(me3),
        &[],
    );
    assert_eq!(rows.len(), 1);
    assert!(!rows[0].finished);
}

#[test]
fn a_game_without_a_story_lists_only_its_endings_and_decisions() {
    let arrival = item(
        "Last Stand",
        "Complete the Arrival campaign",
        true,
        Some("2014-03-02T20:00:00Z"),
        Some("1"),
    );
    assert_eq!(names(&dlc::resolve(&[arrival], Some(IGDB), &[], false)), ["Arrival"]);
    assert!(dlc::resolve(&[], Some(IGDB), &[], false).is_empty());
    assert_eq!(
        names(&dlc::resolve(
            &[],
            Some(IGDB),
            &[mode(1, "Lair of the Shadow Broker", DlcMode::Open)],
            false
        )),
        ["Lair of the Shadow Broker"]
    );
}

#[test]
fn undated_add_ons_follow_the_dated_ones_and_hand_added_campaigns_come_last() {
    let j = r#"{"n":"G","dlc":[[1,"G: Undated A"],[2,"G: Newer",1700000000],[3,"G: Undated B"],[4,"G: Older",1600000000]]}"#;
    assert_eq!(dlc::canon(Some(j)), ["Older", "Newer", "Undated A", "Undated B"]);
    let rows = resolve(
        &[],
        Some(j),
        &[
            mode(1, "Something Else", DlcMode::Finished),
            mode(2, "Newer", DlcMode::Finished),
        ],
    );
    assert_eq!(
        names(&rows),
        ["Older", "Newer", "Undated A", "Undated B", "Something Else"]
    );
}

#[test]
fn covers_are_keyed_by_the_row_name() {
    let j = r#"{"n":"Destiny 2","dlc":[[1,"Destiny 2: Forsaken",1536019200,"co1z9s"],[2,"Destiny 2: Warmind",1525737600],[3,"Destiny 2: Shadowkeep",0,"co1p7h"]]}"#;
    let covers: HashMap<String, String> = dlc::covers(Some(j)).into_iter().collect();
    let want: HashMap<String, String> = [("Forsaken", "co1z9s"), ("Shadowkeep", "co1p7h")]
        .into_iter()
        .map(|(a, b)| (a.into(), b.into()))
        .collect();
    assert_eq!(covers, want);
    assert_eq!(
        dlc::canon(Some(j)),
        ["Warmind", "Forsaken", "Shadowkeep"],
        "a cover with no date sorts as undated"
    );
    assert!(dlc::covers(None).is_empty());
}

#[test]
fn store_items_in_igdb_are_not_campaigns() {
    let me2 = r#"{"n":"Mass Effect 2","dlc":[[1,"Mass Effect 2: Firepower Pack"],[2,"Mass Effect 2: Kasumi - Stolen Memory"],[3,"Mass Effect 2: Alternate Appearance Pack 1"],[4,"Mass Effect 2 Original Soundtrack"],[5,"Mass Effect 2: Digital Deluxe Edition"],[6,"Season Pass"]]}"#;
    assert_eq!(dlc::canon(Some(me2)), ["Kasumi - Stolen Memory"]);
}

#[test]
fn ignores_challenge_and_mode_statements() {
    let items = [
        item(
            "a",
            "Complete the main campaign",
            true,
            Some("2014-01-01T00:00:00Z"),
            None,
        ),
        plain("b", "Complete the campaign on Veteran difficulty"),
        plain("c", "Finish every challenge"),
    ];
    assert!(resolve(&items, None, &[]).is_empty());
}

#[test]
fn manual_decisions_override_detection_and_the_latest_wins() {
    let arrival = item(
        "Last Stand",
        "Complete the Arrival campaign",
        true,
        Some("2014-03-01T00:00:00Z"),
        Some("1"),
    );
    let rows = resolve(
        std::slice::from_ref(&arrival),
        Some(IGDB),
        &[
            decision(1, "Arrival", DlcMode::Finished, None, vec![], false, Some("2014-03-02")),
            mode(2, "The Taken King", DlcMode::Finished),
            mode(3, "Taken King", DlcMode::Remove),
        ],
    );
    assert_eq!(names(&rows), ["Arrival", "Lair of the Shadow Broker"]);
    assert!(rows[0].manual);
    assert_eq!(rows[0].date.as_deref(), Some("2014-03-02"));
    assert_eq!(
        names(&resolve(
            std::slice::from_ref(&arrival),
            Some(IGDB),
            &[mode(1, "Lair of the Shadow Broker", DlcMode::Remove)]
        )),
        ["Arrival"]
    );
    let reset = resolve(
        &[arrival],
        Some(IGDB),
        &[
            mode(1, "Arrival", DlcMode::Finished),
            mode(2, "arrival", DlcMode::Reset),
        ],
    );
    assert_eq!(reset.iter().filter(|r| !r.manual && r.finished).count(), 1);
}

#[test]
fn tracked_endings_need_all_when_asked() {
    let a = item("Ending A", "Beat A", true, Some("2015-09-20T10:00:00Z"), None);
    let b = item("Ending B", "Beat B", true, Some("2015-09-15T10:00:00Z"), None);
    let c = plain("Ending C", "Beat C");
    let items = [a.clone(), b.clone(), c.clone()];
    let any = resolve(
        &items,
        None,
        &[decision(
            1,
            "Rise of Iron",
            DlcMode::Track,
            Some(r(&a)),
            vec![r(&c)],
            false,
            None,
        )],
    );
    assert_eq!(any.len(), 1);
    assert!(any[0].finished);
    assert_eq!(any[0].date.as_deref(), Some("2015-09-20T10:00:00Z"));
    let all = resolve(
        &items,
        None,
        &[decision(
            1,
            "Rise of Iron",
            DlcMode::Track,
            Some(r(&a)),
            vec![r(&c)],
            true,
            None,
        )],
    );
    assert!(!all[0].finished);
    assert_eq!(all[0].evidence.as_deref(), Some("1/2 endings"));
    let both = resolve(
        &items,
        None,
        &[decision(
            1,
            "Rise of Iron",
            DlcMode::Track,
            Some(r(&a)),
            vec![r(&b)],
            true,
            None,
        )],
    );
    assert!(both[0].finished);
    assert_eq!(both[0].date.as_deref(), Some("2015-09-20T10:00:00Z"));
}

#[test]
fn parses_dlc_decisions_and_keeps_them_out_of_the_story_decision() {
    let p = |s: &str| {
        let text = format!(r#"{{"game":{{"source":"psn","source_game_id":"NPWR1"}},"action":"dlc",{s}}}"#);
        overrides::parse(
            serde_json::from_str::<serde_json::Value>(&text)
                .unwrap()
                .as_object()
                .unwrap(),
        )
    };
    assert!(p(r#""dlc":"Arrival","mode":"finished","date":"2014-03-02""#).is_some());
    assert!(p(r#""dlc":"Arrival","mode":"not_finished","date":"2014-03-02""#).is_none());
    assert!(p(r#""dlc":"Arrival","mode":"track""#).is_none());
    assert!(p(r#""dlc":"  ","mode":"finished""#).is_none());
    assert!(p(r#""dlc":"Arrival","mode":"bogus""#).is_none());
    let t =
        p(r#""dlc":"Arrival","mode":"track","ach":{"source":"psn","source_game_id":"NPWR1","ach_id":"7"}"#).unwrap();
    assert_eq!(overrides::parse(&t.payload()).as_ref(), Some(&t));
    let stored = [StoredStoryOverride {
        id: 1,
        observed_at: "2026-12-17T10:00:00Z".into(),
        decision: t,
    }];
    assert!(overrides::latest_for(&stored, &[key()]).is_none());
    assert!(!overrides::manual_perfect(&stored, &[key()]));
}

#[test]
fn stored_rows_round_trip() {
    let rows = vec![
        DlcProgress {
            name: "Arrival".into(),
            finished: true,
            date: Some("2014-03-02".into()),
            evidence: Some("Last Stand".into()),
            manual: false,
            missing: false,
            endings: vec![],
        },
        DlcProgress {
            name: "Lair".into(),
            finished: false,
            date: None,
            evidence: None,
            manual: true,
            missing: true,
            endings: vec![],
        },
    ];
    let r = StoryResult {
        state: StoryState::Finished,
        confidence: Some("high".into()),
        manual: false,
        ach_name: Some("x".into()),
        finished_at: None,
        members: vec![],
        all_of: false,
        why: String::new(),
        dlc: rows.clone(),
    };
    assert_eq!(dlc::decode(r.members_json().as_deref()), rows);
    assert!(dlc::decode(None).is_empty());
}

// ---- StoryMergeTest ----

fn merge_item(k: &GameKey, id: &str, name: &str, earned: bool, at: Option<&str>) -> AchItem {
    AchItem::new(
        &k.source,
        &k.source_game_id,
        id,
        name,
        Some("Read the scroll."),
        earned,
        at,
        None,
        false,
    )
}

fn orig() -> GameKey {
    GameKey::new("steam", "72850")
}

fn se() -> GameKey {
    GameKey::new("steam", "489830")
}

fn pick(id: i64, at: &str, k: GameKey, ach: &str) -> StoredStoryOverride {
    let a = AchRef::new(&k.source, &k.source_game_id, ach);
    StoredStoryOverride {
        id,
        observed_at: at.into(),
        decision: StoryOverride {
            ach: Some(a),
            ..StoryOverride::new(k, StoryAction::StoryAch)
        },
    }
}

fn outcome(o: &[StoredStoryOverride]) -> playd_core::ach::story::Found {
    let mut by_key = HashMap::new();
    by_key.insert(
        orig(),
        vec![
            merge_item(&orig(), "A8", "Dragonslayer", true, Some("2012-11-01T10:00:00Z")),
            merge_item(&orig(), "A9", "Legend", true, Some("2013-01-01T10:00:00Z")),
        ],
    );
    by_key.insert(
        se(),
        vec![
            merge_item(&se(), "A8", "Dragonslayer", false, None),
            merge_item(&se(), "A9", "Legend", false, None),
        ],
    );
    match story_results::outcome_for("Skyrim", &[orig(), se()], &by_key, None, o) {
        StoryOutcome::Story(f) => *f,
        other => panic!("{other:?}"),
    }
}

#[test]
fn the_same_ending_picked_on_each_edition_still_counts_after_a_merge() {
    let o = outcome(&[
        pick(1, "2026-12-16T21:47:02Z", orig(), "A8"),
        pick(2, "2026-12-16T22:19:48Z", se(), "A8"),
    ]);
    assert!(o.earned);
    assert_eq!(o.earned_at.as_deref(), Some("2012-11-01T10:00:00Z"));
    assert_eq!(o.story_ref.as_ref().unwrap().source_game_id, "72850");
    assert!(o.manual);
}

#[test]
fn a_different_ending_picked_later_is_not_widened_by_an_older_pick() {
    assert!(
        !outcome(&[
            pick(1, "2026-12-16T21:47:02Z", orig(), "A8"),
            pick(2, "2026-12-20T10:00:00Z", se(), "A9")
        ])
        .earned
    );
}

#[test]
fn a_later_not_finished_on_the_other_key_still_wins() {
    let nf = StoredStoryOverride {
        id: 2,
        observed_at: "2026-12-20T10:00:00Z".into(),
        decision: StoryOverride::new(se(), StoryAction::NotFinished),
    };
    assert!(!outcome(&[pick(1, "2026-12-16T21:47:02Z", orig(), "A8"), nf]).earned);
}

#[test]
fn an_older_pick_on_the_same_key_is_replaced_not_added() {
    assert!(
        !outcome(&[
            pick(1, "2026-12-16T22:00:00Z", se(), "A8"),
            pick(2, "2026-12-17T10:00:00Z", se(), "A9")
        ])
        .earned
    );
}
