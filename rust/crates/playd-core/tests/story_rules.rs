//! `StoryTest.kt` ported (WP16 R2c): the story classifier, the decisions and the coverage report. Every achievement set is
//! made up, as in the Kotlin.

use playd_core::ach::items::AchItem;
use playd_core::ach::story::{self, Confidence, Found, StoryGame, StoryIgdb, StoryOutcome};
use playd_core::ach::story_coverage;
use playd_core::ach::story_override::{self as overrides, AchRef, StoredStoryOverride, StoryAction, StoryOverride};
use playd_core::model::{GameKey, Kind};
use playd_core::zone::Instant;
use serde_json::{Value, json};
use std::cell::Cell;
use std::collections::BTreeSet;

thread_local! { static N: Cell<usize> = const { Cell::new(0) }; }

/// `a(name, desc, earned, at, rarity, src, game, grp)` with the Kotlin defaults.
#[derive(Clone)]
struct A {
    name: String,
    desc: String,
    earned: bool,
    at: Option<String>,
    rarity: Option<f64>,
    src: String,
    game: String,
    grp: Option<String>,
}

fn a(name: &str, desc: &str) -> A {
    A {
        name: name.into(),
        desc: desc.into(),
        earned: false,
        at: None,
        rarity: None,
        src: "steam".into(),
        game: "1".into(),
        grp: None,
    }
}

impl A {
    fn earned(mut self, at: Option<&str>) -> A {
        self.earned = true;
        self.at = at.map(str::to_string);
        self
    }
    fn rarity(mut self, r: f64) -> A {
        self.rarity = Some(r);
        self
    }
    fn src(mut self, src: &str, game: &str) -> A {
        self.src = src.into();
        self.game = game.into();
        self
    }
    fn grp(mut self, g: &str) -> A {
        self.grp = Some(g.into());
        self
    }
    fn i(self) -> AchItem {
        let n = N.with(|c| {
            let v = c.get();
            c.set(v + 1);
            v
        });
        AchItem {
            group: self.grp,
            ..AchItem::new(
                &self.src,
                &self.game,
                &format!("a{n}"),
                &self.name,
                Some(&self.desc),
                self.earned,
                if self.earned { self.at.as_deref() } else { None },
                self.rarity,
                false,
            )
        }
    }
}

fn game(items: Vec<A>) -> StoryGame {
    StoryGame {
        name: "G".into(),
        items: items.into_iter().map(A::i).collect(),
        ..StoryGame::default()
    }
}

fn game_items(items: &[AchItem], igdb: Option<StoryIgdb>, ov: Option<StoryOverride>) -> StoryGame {
    StoryGame {
        name: "G".into(),
        items: items.to_vec(),
        igdb,
        decision: ov,
        other_picks: Vec::new(),
    }
}

fn with_igdb(items: Vec<A>, igdb: StoryIgdb) -> StoryGame {
    StoryGame {
        igdb: Some(igdb),
        ..game(items)
    }
}

fn named(name: &str, items: Vec<A>) -> StoryGame {
    StoryGame {
        name: name.into(),
        ..game(items)
    }
}

fn classify(g: StoryGame) -> StoryOutcome {
    story::classify(&g)
}

fn story(o: StoryOutcome) -> Box<Found> {
    match o {
        StoryOutcome::Story(f) => f,
        other => panic!("not a story: {other:?}"),
    }
}

fn ref_name(f: &Found) -> &str {
    f.story_ref.as_ref().and_then(|r| r.name.as_deref()).unwrap_or("")
}

fn is_unknown(o: &StoryOutcome) -> bool {
    matches!(o, StoryOutcome::Unknown { .. })
}

fn is_no_story(o: &StoryOutcome) -> bool {
    matches!(o, StoryOutcome::NoStory { .. })
}

fn unknown_or_not(o: &StoryOutcome) -> bool {
    !matches!(o, StoryOutcome::Story(_))
}

fn names(f: &Found) -> BTreeSet<String> {
    f.members.iter().filter_map(|m| m.story_ref.name.clone()).collect()
}

fn set(v: &[&str]) -> BTreeSet<String> {
    v.iter().map(|s| s.to_string()).collect()
}

fn igdb(modes: &[&str], genres: &[&str], ttb: Option<i32>) -> StoryIgdb {
    StoryIgdb {
        modes: modes.iter().map(|s| s.to_string()).collect(),
        genres: genres.iter().map(|s| s.to_string()).collect(),
        ttb_normally: ttb,
        has_details: true,
    }
}

fn coins() -> A {
    a("Coins", "Collect.")
}

#[test]
fn campaign_game() {
    let o = story(classify(game(vec![
        a("First Steps", "Complete the tutorial.")
            .earned(Some("2024-01-01T10:00:00Z"))
            .rarity(90.0),
        a("The End", "Complete the campaign.")
            .earned(Some("2024-02-10T20:00:00Z"))
            .rarity(40.0),
        a("Hard Hero", "Finish the campaign on Hard.").rarity(3.0),
        a("Coins", "Collect 100 coins.")
            .earned(Some("2024-01-05T10:00:00Z"))
            .rarity(60.0),
    ])));
    assert_eq!(ref_name(&o), "The End");
    assert!(o.earned);
    assert_eq!(o.earned_at.as_deref(), Some("2024-02-10T20:00:00Z"));
    assert_eq!(o.confidence, Confidence::High);
}

#[test]
fn unearned_story_is_still_story() {
    let o = story(classify(game(vec![
        a("Fin", "Complete the main story."),
        a("Other", "Jump."),
    ])));
    assert!(!o.earned);
    assert_eq!(o.earned_at, None);
    assert_eq!(o.confidence, Confidence::High);
}

#[test]
fn chapter_numbered_game() {
    let mut items: Vec<A> = (1..=9)
        .map(|i| {
            a(&format!("Chapter {i}"), &format!("Complete Chapter {i}."))
                .earned(Some(&format!("2024-03-0{i}T10:00:00Z")))
                .rarity(95.0 - f64::from(i) * 8.0)
        })
        .collect();
    items.push(a("Collector", "Find all hats."));
    let o = story(classify(game(items)));
    assert_eq!(ref_name(&o), "Chapter 9");
    assert_eq!(o.confidence, Confidence::Medium);
    assert!(is_unknown(&classify(game(vec![
        a("Chapter 1", "Complete Chapter 1."),
        a("Chapter 2", "Complete Chapter 2."),
        a("Coins", "Collect.")
    ]))));
    let roman = classify(game(vec![
        a("Act I", "Finish Act I."),
        a("Act II", "Finish Act II."),
        a("Act III", "Finish Act III."),
        a("Act IV", "Finish Act IV."),
    ]));
    assert_eq!(ref_name(&story(roman)), "Act IV");
}

#[test]
fn chapter_rarity_lowers_confidence() {
    let items = vec![
        a("Chapter 1", "Complete Chapter 1.").rarity(40.0),
        a("Chapter 2", "Complete Chapter 2.").rarity(50.0),
        a("Chapter 3", "Complete Chapter 3.").rarity(70.0),
    ];
    assert_eq!(story(classify(game(items))).confidence, Confidence::Low);
}

#[test]
fn difficulty_trap() {
    let o = story(classify(game(vec![
        a("Legend", "Finish the game on Legendary.").rarity(1.0),
        a("Nightmare Done", "Complete the campaign on Nightmare difficulty.").rarity(0.8),
        a("The End", "Finish the game on any difficulty.")
            .earned(Some("2024-05-01T10:00:00Z"))
            .rarity(35.0),
        a("No Hit", "Complete the game without taking damage."),
    ])));
    assert_eq!(ref_name(&o), "The End");
    assert_eq!(o.confidence, Confidence::Medium);
    let low = story(classify(game(vec![
        a("Hard End", "Finish the campaign on Hard."),
        coins(),
    ])));
    assert_eq!(low.confidence, Confidence::Low);
    let odd = story(classify(game(vec![
        a("Story", "Complete the campaign.").rarity(0.5),
        a("Hardest", "Complete the game on Insane.").rarity(2.0),
    ])));
    assert_eq!(odd.confidence, Confidence::Medium);
}

#[test]
fn tutorial_trap() {
    let o = story(classify(game(vec![
        a("Training Day", "Complete the tutorial campaign."),
        a("Prologue", "Finish the prologue story chapter."),
        a("Real End", "Finish the story."),
    ])));
    assert_eq!(ref_name(&o), "Real End");
    let none = classify(game(vec![
        a("Training Day", "Complete the tutorial campaign."),
        a("Prologue", "Finish the prologue."),
        a("Chapter 1", "Complete chapter 1."),
        coins(),
    ]));
    assert!(is_unknown(&none));
}

#[test]
fn dlc_trap() {
    let o = story(classify(game(vec![
        a("Frozen Finale", "Finish the DLC story.").earned(Some("2024-06-01T10:00:00Z")),
        a("Peak Story", "Complete the story of the Frozen Peaks expansion."),
        a("Main End", "Complete the story."),
    ])));
    assert_eq!(ref_name(&o), "Main End");
    let psn = story(classify(game(vec![
        a("Epilogue End", "Finish the story.").src("psn", "1").grp("001"),
        a("End", "Finish the story.").src("psn", "1"),
    ])));
    assert_eq!(ref_name(&psn), "End");
}

#[test]
fn multiplayer_only() {
    let mp = igdb(&["Multiplayer"], &["Shooter"], None);
    assert!(is_no_story(&classify(with_igdb(
        vec![a("Win 10", "Win 10 matches.")],
        mp.clone()
    ))));
    assert!(is_no_story(&classify(with_igdb(
        vec![a("Win 10", "Win 10 matches.")],
        igdb(&["Massively Multiplayer Online (MMO)"], &[], None)
    ))));
    assert!(is_unknown(&classify(with_igdb(
        vec![a("End", "Complete the campaign.")],
        mp
    ))));
    assert!(matches!(
        classify(with_igdb(
            vec![a("End", "Complete the campaign.")],
            igdb(&["Single player", "Multiplayer"], &[], None)
        )),
        StoryOutcome::Story(_)
    ));
    assert!(is_unknown(&classify(with_igdb(
        vec![a("Win", "Win.")],
        igdb(&["Multiplayer", "Co-operative"], &[], Some(600))
    ))));
}

#[test]
fn no_story_from_genres_and_time_to_beat() {
    assert!(is_no_story(&classify(with_igdb(
        vec![a("Goal", "Score a goal.")],
        igdb(&["Single player"], &["Sport"], None)
    ))));
    assert!(is_no_story(&classify(with_igdb(
        vec![a("Goal", "Do a thing.")],
        igdb(&["Multiplayer", "Co-operative"], &["Puzzle"], None)
    ))));
    assert!(is_unknown(&classify(with_igdb(
        vec![a("Goal", "Do a thing.")],
        igdb(&["Single player"], &["Puzzle"], None)
    ))));
    assert!(is_unknown(&classify(with_igdb(
        vec![a("Goal", "Do a thing.")],
        igdb(&["Single player"], &["Adventure"], Some(36000))
    ))));
}

#[test]
fn roguelike_final_boss_counts_once() {
    let plain = story(classify(game(vec![
        a("Victory", "Defeat the final boss.").earned(Some("2024-07-02T10:00:00Z")),
        a("Knight Wins", "Defeat the final boss as the Knight.").earned(Some("2024-07-01T10:00:00Z")),
        a("Mage Wins", "Defeat the final boss as the Mage."),
    ])));
    assert_eq!(ref_name(&plain), "Victory");
    assert_eq!(plain.confidence, Confidence::Medium);
    let variants = story(classify(game(vec![
        a("Knight Wins", "Defeat the final boss as the Knight.").earned(Some("2024-07-09T10:00:00Z")),
        a("Mage Wins", "Defeat the final boss as the Mage.").earned(Some("2024-07-03T10:00:00Z")),
        a("Rogue Wins", "Defeat the final boss as the Rogue."),
    ])));
    assert!(variants.earned);
    assert_eq!(variants.earned_at.as_deref(), Some("2024-07-03T10:00:00Z"));
    assert_eq!(variants.confidence, Confidence::Medium);
}

#[test]
fn ties_are_unknown_unless_rarity_breaks_them() {
    let tie = story(classify(game(vec![
        a("Solo Run", "Complete the campaign."),
        a("Story Done", "Finish the story.").earned(Some("2024-04-01T00:00:00Z")),
    ])));
    assert_eq!(tie.members.len(), 2);
    assert!(tie.earned);
    assert_eq!(tie.earned_at.as_deref(), Some("2024-04-01T00:00:00Z"));
    assert_eq!(tie.confidence, Confidence::Medium);
    let broken = story(classify(game(vec![
        a("Chapter 1", "Complete the first chapter.").rarity(80.0),
        a("A", "Complete the campaign.").rarity(30.0),
        a("B", "Finish the story.").rarity(95.0),
    ])));
    assert_eq!(ref_name(&broken), "A");
    assert_eq!(broken.confidence, Confidence::Medium);
    assert_eq!(
        ref_name(&story(classify(game(vec![
            a("S", "Finish the story."),
            a("G", "Finish the game.")
        ])))),
        "S"
    );
}

#[test]
fn several_platforms_earliest_earned_counts() {
    let o = story(classify(game(vec![
        a("The End", "Complete the story.")
            .earned(Some("2024-09-10T10:00:00Z"))
            .src("steam", "10"),
        a("Roll Credits", "Finish the story.")
            .earned(Some("2024-08-01T10:00:00Z"))
            .src("psn", "PPSA1"),
        a("Credits", "Watch the credits roll.").src("xbox", "55"),
    ])));
    assert_eq!(o.story_ref.as_ref().unwrap().source, "psn");
    assert_eq!(o.earned_at.as_deref(), Some("2024-08-01T10:00:00Z"));
    let one = story(classify(game(vec![
        a("End", "Finish the story.").src("steam", "10"),
        a("End", "Finish the story.")
            .earned(Some("2024-01-01T00:00:00Z"))
            .src("xbox", "55"),
    ])));
    assert!(one.earned);
    assert_eq!(one.story_ref.as_ref().unwrap().source, "xbox");
}

#[test]
fn earned_with_unknown_time() {
    let o = story(classify(game(vec![
        a("Credits", "Watch the credits roll.").earned(None),
    ])));
    assert!(o.earned);
    assert_eq!(o.earned_at, None);
}

#[test]
fn nothing_fetched_is_unknown() {
    assert!(is_unknown(&classify(game(vec![]))));
    assert!(story::has_candidate(&[a("End", "Finish the story.").i()]));
    assert!(!story::has_candidate(&[coins().i()]));
}

// ---- overrides ----

fn key() -> GameKey {
    GameKey::new("steam", "1")
}

fn r(i: &AchItem) -> AchRef {
    AchRef::new(&i.source, &i.source_game_id, &i.ach_id)
}

fn ov(action: StoryAction) -> StoryOverride {
    StoryOverride::new(key(), action)
}

fn pin(ach: AchRef) -> StoryOverride {
    StoryOverride {
        ach: Some(ach),
        ..ov(StoryAction::StoryAch)
    }
}

fn finished(date: Option<&str>) -> StoryOverride {
    StoryOverride {
        date: date.map(str::to_string),
        ..ov(StoryAction::Finished)
    }
}

fn stored(id: i64, at: &str, o: StoryOverride) -> StoredStoryOverride {
    StoredStoryOverride {
        id,
        observed_at: at.into(),
        decision: o,
    }
}

#[test]
fn overrides_apply_over_the_rules() {
    let items = [
        a("The End", "Complete the campaign.")
            .earned(Some("2024-02-10T20:00:00Z"))
            .i(),
        a("Odd One", "Do something odd.")
            .earned(Some("2024-03-01T10:00:00Z"))
            .i(),
    ];
    let odd = &items[1];
    let p = story(classify(game_items(&items, None, Some(pin(r(odd))))));
    assert_eq!(ref_name(&p), "Odd One");
    assert!(p.manual);
    assert_eq!(p.earned_at.as_deref(), Some("2024-03-01T10:00:00Z"));
    assert!(is_no_story(&classify(game_items(
        &items,
        None,
        Some(ov(StoryAction::NoStory))
    ))));
    let by = story(classify(game_items(
        &[a("Fin", "Complete the campaign.").i()],
        None,
        Some(finished(Some("2023-12-24"))),
    )));
    assert!(by.earned);
    assert_eq!(by.earned_at.as_deref(), Some("2023-12-24"));
    assert_eq!(ref_name(&by), "Fin");
    let not = story(classify(game_items(&items, None, Some(ov(StoryAction::NotFinished)))));
    assert!(!not.earned);
    assert_eq!(not.earned_at, None);
    let bare = story(classify(game_items(&[coins().i()], None, Some(finished(None)))));
    assert!(bare.story_ref.is_none());
    assert!(bare.earned);
    assert!(is_unknown(&classify(game_items(
        &items,
        None,
        Some(pin(AchRef::new("steam", "1", "missing")))
    ))));
    assert_eq!(
        ref_name(&story(classify(game_items(&items, None, Some(ov(StoryAction::Reset)))))),
        "The End"
    );
}

fn obj(v: Value) -> serde_json::Map<String, Value> {
    v.as_object().cloned().unwrap()
}

#[test]
fn any_of_pin() {
    let items = [
        a("House", "Complete All or Nothing.").i(),
        a("Legion", "Complete Veni.").earned(Some("2024-04-02T10:00:00Z")).i(),
        a("Republic", "Complete Eureka.")
            .earned(Some("2024-03-01T10:00:00Z"))
            .i(),
        coins().i(),
    ];
    let o = StoryOverride {
        also: vec![r(&items[1]), r(&items[2]), AchRef::new("steam", "1", "missing")],
        ..pin(r(&items[0]))
    };
    let s = story(classify(game_items(&items, None, Some(o.clone()))));
    assert!(s.manual && s.earned);
    assert_eq!(ref_name(&s), "Republic");
    assert_eq!(s.earned_at.as_deref(), Some("2024-03-01T10:00:00Z"));
    assert_eq!(
        s.members
            .iter()
            .map(|m| m.story_ref.name.clone().unwrap())
            .collect::<Vec<_>>(),
        ["House", "Legion", "Republic"]
    );
    assert_eq!(overrides::parse(&o.payload()).as_ref(), Some(&o));
    let mut no_story = o.payload();
    no_story.insert("action".into(), json!("no_story"));
    assert!(overrides::parse(&no_story).unwrap().also.is_empty());
    let mut dup = o.payload();
    let ach = dup["ach"].clone();
    dup.insert("also".into(), json!([ach]));
    assert!(overrides::parse(&dup).unwrap().also.is_empty());
}

#[test]
fn all_of_pin() {
    let items = [
        a("One", "Complete one.").earned(Some("2024-01-01T00:00:00Z")).i(),
        a("Two", "Complete two.").earned(Some("2024-05-01T00:00:00Z")).i(),
        a("Three", "Complete three.").i(),
    ];
    let o = StoryOverride {
        also: vec![r(&items[1]), r(&items[2])],
        need_all: true,
        ..pin(r(&items[0]))
    };
    assert_eq!(overrides::parse(&o.payload()).as_ref(), Some(&o));
    let open = story(classify(game_items(&items, None, Some(o.clone()))));
    assert!(!open.earned);
    assert_eq!(open.earned_at, None);
    assert_eq!(ref_name(&open), "Three");
    assert_eq!(open.members.len(), 3);
    let three = AchItem {
        ach_id: items[2].ach_id.clone(),
        ..a("Three", "Complete three.").earned(Some("2024-03-01T00:00:00Z")).i()
    };
    let done = story(classify(game_items(
        &[items[0].clone(), items[1].clone(), three],
        None,
        Some(o.clone()),
    )));
    assert!(done.earned);
    assert_eq!(done.earned_at.as_deref(), Some("2024-05-01T00:00:00Z"));
    assert_eq!(ref_name(&done), "Two");
    assert!(!story(classify(game_items(&items[..2], None, Some(o)))).earned);
}

#[test]
fn override_replay_latest_wins_per_game() {
    let other = GameKey::new("psn", "PPSA9");
    let keys = vec![key(), GameKey::new("psn", "PPSA1")];
    let all = vec![
        stored(1, "2026-12-16T10:00:00Z", ov(StoryAction::NoStory)),
        stored(
            2,
            "2026-12-16T11:00:00Z",
            StoryOverride {
                game: GameKey::new("psn", "PPSA1"),
                ..finished(Some("2024-01-02"))
            },
        ),
        stored(
            3,
            "2026-12-16T12:00:00Z",
            StoryOverride {
                game: other.clone(),
                ..ov(StoryAction::NotFinished)
            },
        ),
    ];
    assert_eq!(
        overrides::latest_for(&all, &keys).unwrap().action,
        StoryAction::Finished
    );
    assert_eq!(
        overrides::latest_for(&all, std::slice::from_ref(&other))
            .unwrap()
            .action,
        StoryAction::NotFinished
    );
    let mut reset = all.clone();
    reset.push(stored(4, "2026-12-16T13:00:00Z", ov(StoryAction::Reset)));
    assert!(overrides::latest_for(&reset, &keys).is_none());
    let same = vec![
        stored(5, "t", ov(StoryAction::Finished)),
        stored(6, "t", ov(StoryAction::NoStory)),
    ];
    assert_eq!(
        overrides::latest_for(&same, &keys).unwrap().action,
        StoryAction::NoStory
    );
    assert!(overrides::latest_for(&all, &[GameKey::new("xbox", "1")]).is_none());
}

#[test]
fn overrides_survive_export_and_restore() {
    let o = pin(AchRef::new("steam", "1", "ACH_X"));
    let obs = overrides::to_observation(&o, Instant::parse("2026-12-16T10:00:00Z").unwrap(), || "uuid-1".into());
    assert_eq!(
        (obs.kind, obs.dedupe_key.as_deref(), obs.source.as_str()),
        (Kind::Story, Some("story:uuid-1"), "manual")
    );
    assert_eq!(overrides::parse(&obs.payload).as_ref(), Some(&o));
    let game = json!({"source": "steam", "source_game_id": "1"});
    assert!(overrides::parse(&obj(json!({"action": "story_ach", "game": game}))).is_none());
    assert!(overrides::parse(&obj(json!({"action": "finished", "game": game, "date": "yesterday"}))).is_none());
    assert!(overrides::parse(&obj(json!({"action": "nope", "game": game}))).is_none());
}

// ---- the measurement report ----

#[test]
fn coverage_report() {
    let item = |src: &str, gid: &str, id: &str, name: &str, desc: &str, earned: i32, at: Option<&str>| json!({"source": src, "source_game_id": gid, "ach_id": id, "name": name, "description": desc, "earned": earned, "earned_at": at, "rarity": null, "hidden": 0, "grp": null});
    let input = obj(json!({
        "games": [
            {"id": 1, "name": "Story Game", "keys": [["steam", "1"]]},
            {"id": 2, "name": "Tie Game", "keys": [["psn", "P2"]]},
            {"id": 3, "name": "Empty Game", "keys": [["xbox", "3"]]},
        ],
        "items": [
            item("steam", "1", "A", "The End", "Complete the campaign.", 1, Some("2024-02-10T20:00:00Z")),
            item("psn", "P2", "1", "Solo", "Complete the campaign.", 0, None),
            item("psn", "P2", "2", "Duo", "Finish the story.", 0, None),
        ],
        "overrides": [],
    }));
    let text = story_coverage::report(&input).unwrap();
    assert!(
        text.contains("Overall: story-high 1, story-medium 1, unknown (no data) 1"),
        "{text}"
    );
    assert!(
        text.contains("steam: story-high 1") && text.contains("psn: story-medium 1"),
        "{text}"
    );
    assert!(
        text.contains("Story Game | story-high | The End | earned | 2024-02-10T20:00:00Z"),
        "{text}"
    );
    assert!(text.contains("Tie Game | story-medium | any of: Solo, Duo"), "{text}");
    assert!(text.contains("1 are ending groups"), "{text}");
}

// ---- v2: patterns from the first coverage run ----

#[test]
fn challenge_variants_are_never_the_story_end_alone() {
    let cases = [
        (
            "Scavenger hunt",
            "Completed the Main Campaign in 1999 Mode without purchasing anything from a Dollar Bill machine.",
        ),
        (
            "The One Free Bullet",
            "Finish the game firing exactly one bullet. Grenade, crowbar, rocket, and Gravity Gun kills are okay!",
        ),
        (
            "No Point in Dying",
            "Complete the game in one sitting with five or less deaths",
        ),
        (
            "Battle Royale",
            "While using the Mantis Cruiser, kill the last enemy with your last crewmember on their ship.",
        ),
        ("Dark Horse", "Win the game while in a Dark Age"),
        ("Less than 100 deaths", "Complete the game with less than 100 deaths"),
    ];
    for (n, d) in cases {
        assert!(
            unknown_or_not(&classify(game(vec![
                a(n, d).earned(Some("2024-01-01T00:00:00Z")),
                coins()
            ]))),
            "{n}"
        );
    }
    let o = story(classify(game(vec![
        a("The End", "Complete the game."),
        a("The One Free Bullet", "Finish the game firing exactly one bullet.").earned(Some("2024-02-02T00:00:00Z")),
        a(
            "Scavenger hunt",
            "Completed the Main Campaign in 1999 Mode without purchasing anything from a Dollar Bill machine.",
        ),
    ])));
    assert_eq!(ref_name(&o), "The One Free Bullet");
    assert_eq!(names(&o), set(&["The End", "The One Free Bullet", "Scavenger hunt"]));
    assert!(o.earned);
    assert_eq!(o.earned_at.as_deref(), Some("2024-02-02T00:00:00Z"));
}

#[test]
fn ship_variant_alone_is_not_the_end_but_a_group_is() {
    assert!(is_unknown(&classify(game(vec![
        a("Pilot of Ferox", "Complete the game with Ferox"),
        coins()
    ]))));
    let o = story(classify(game(vec![
        a("Pilot of Ferox", "Complete the game with Ferox").earned(Some("2024-03-03T00:00:00Z")),
        a("Pilot of Velocity", "Complete the game with Velocity"),
        a("Pilot of Phoenix", "Complete the game with Phoenix"),
    ])));
    assert_eq!(o.members.len(), 3);
    assert!(o.earned);
    assert_eq!(o.confidence, Confidence::Medium);
}

#[test]
fn any_level_and_coop_are_never_the_end() {
    let cases = [
        (
            "Demon",
            "Complete any campaign level without dying once on Normal, Heroic, or Legendary",
        ),
        ("Backscratcher", "Completed any Campaign Mission in Co-op Mode"),
        ("Whatever", "Finish any chapter of the story"),
    ];
    for (n, d) in cases {
        assert!(unknown_or_not(&classify(game(vec![a(n, d), coins()]))), "{n}");
    }
    let mw = story(classify(game(vec![a(
        "For the Record",
        "Complete the Single Player campaign on any difficulty.",
    )])));
    assert_eq!(ref_name(&mw), "For the Record");
    assert_eq!(mw.confidence, Confidence::High);
}

#[test]
fn difficulty_names_are_recognised() {
    let cases = [
        (
            "Insanity",
            "Complete the game on the \"Insanity\" difficulty level without changing the setting",
        ),
        (
            "Insanity",
            "Finish the game on Insanity without changing difficulty after leaving Earth.",
        ),
        ("Ironman", "Finish the game in Ironman mode."),
        ("Honor", "Complete the campaign on Honour mode."),
        ("Tactician", "Beat the game on Tactician."),
        ("Crushing", "Finish the story on Crushing."),
        ("Deity", "Complete the game on Deity difficulty."),
    ];
    for (n, d) in cases {
        let o = story(classify(game(vec![a("The End", "Complete the game."), a(n, d)])));
        assert_eq!(ref_name(&o), "The End", "{n} {d}");
        assert_eq!(o.confidence, Confidence::Medium, "{n} {d}");
        let alone = story(classify(game(vec![a(n, d)])));
        assert_eq!(alone.confidence, Confidence::Low, "{n} {d}");
    }
    assert!(is_unknown(&classify(game(vec![
        a("Insanity", "Achieved all other achievements."),
        coins()
    ]))));
}

#[test]
fn difficulty_ladder_is_a_group() {
    let o = story(classify(game(vec![
        a("Normal", "Complete the campaign on Normal."),
        a("Heroic", "Complete the campaign on Heroic.").earned(Some("2024-05-05T00:00:00Z")),
        a("Legendary", "Complete the campaign on Legendary."),
    ])));
    assert_eq!(o.members.len(), 3);
    assert!(o.earned);
    assert_eq!(o.earned_at.as_deref(), Some("2024-05-05T00:00:00Z"));
    assert_eq!(o.confidence, Confidence::Medium);
    let high = story(classify(game(vec![
        a("Hard", "Complete the campaign on Hard."),
        a("Nightmare", "Complete the campaign on Nightmare."),
    ])));
    assert_eq!(high.confidence, Confidence::Low);
    assert_eq!(high.members.len(), 2);
}

#[test]
fn counts_and_multiplayer_are_not_story() {
    let cases = [
        ("ONE MAN ARMY", "COMPLETE 25 KILLING SPREES DURING THE CAMPAIGN."),
        (
            "World Traveler",
            "Play a complete game on 2Fort, Dustbowl, Gravel Pit and Badwater.",
        ),
        (
            "World Traveler",
            "Complete a match on at least 8 different multiplayer maps.",
        ),
    ];
    for (n, d) in cases {
        assert!(unknown_or_not(&classify(game(vec![a(n, d), coins()]))), "{n}");
    }
}

#[test]
fn numbered_mission_heuristic_needs_a_clear_sequence() {
    let ac = classify(game(vec![
        a("Bunker Buddies", "Complete present day mission 4."),
        a("Sequence", "Complete mission 1."),
        a("Sequence 2", "Complete mission 2."),
        coins(),
    ]));
    assert!(is_unknown(&ac));
    let gaps = classify(game(vec![
        a("M1", "Complete mission 1."),
        a("M2", "Complete mission 2."),
        a("M3", "Complete mission 3."),
        a("M9", "Complete mission 9."),
    ]));
    assert!(is_unknown(&gaps));
    assert!(is_unknown(&classify(game(vec![
        a("M2", "Complete mission 2."),
        a("M4", "Complete mission 4."),
        a("M5", "Complete mission 5.")
    ]))));
    let clean = classify(game(vec![
        a("Mission 1", "Complete mission 1."),
        a("Mission 2", "Complete mission 2."),
        a("Mission 3", "Complete mission 3."),
        a("Mission 4", "Complete mission 4."),
    ]));
    assert_eq!(ref_name(&story(clean)), "Mission 4");
}

#[test]
fn story_words_far_from_the_verb_are_not_the_story() {
    for d in [
        "Kill 50 enemies in the campaign.",
        "Complete the Ultimate Stunt Challenge from the story missions.",
        "Destroy every statue in the story.",
    ] {
        assert!(unknown_or_not(&classify(game(vec![a("Unrelated", d), coins()]))), "{d}");
    }
}

#[test]
fn correct_picks_stay_correct() {
    let pick = |n: &str, d: &str| story(classify(game(vec![a(n, d), a("Coins", "Collect 10 coins.")])));
    let cases = [
        ("Beat the game", "Complete The Stanley Parable."),
        ("A Survivor Is Born", "Complete the game."),
        ("Rebirth", "Finish the game and return to the beginning."),
        ("She's Ready", "Complete the story of inFAMOUS First Light\u{2122}"),
        (
            "For the Record",
            "Complete the Single Player campaign on any difficulty.",
        ),
        ("End of line", "Completed The Game"),
        ("Closure", "Complete the game."),
        ("Completed!", "Complete the entire game"),
        ("Throw The Book At Them", "Complete the story"),
        ("Old Stancher", "Complete the Single Player Campaign."),
        (
            "Ivory League Of Jerks",
            "Complete the campaign. Take that Ivory League!",
        ),
        ("Whodunnit?", "Watch the credits."),
        ("Game over", "Finish the game."),
    ];
    for (n, d) in cases {
        assert_eq!(ref_name(&pick(n, d)), n, "{n}: {d}");
    }
    let gr = story(classify(game(vec![
        a("Master of the Dungeon", "Complete the game"),
        a("Hard Boiled", "Complete the game on Hard").earned(Some("2024-06-06T00:00:00Z")),
        a("Doin' It Old School", "Complete the game without using the automap"),
    ])));
    assert_eq!(ref_name(&gr), "Hard Boiled");
    assert!(gr.earned);
    assert_eq!(gr.members.len(), 3);
    let sc = story(classify(game(vec![
        a("Reconciliation", "Finish the story with Good Karma").earned(Some("2024-07-07T00:00:00Z")),
        a("Atonement", "Finish the story with Evil Karma"),
    ])));
    assert_eq!(names(&sc), set(&["Reconciliation", "Atonement"]));
    assert!(sc.earned);
    assert!(is_unknown(&classify(game(vec![
        a("Reconciliation", "Finish the story with Good Karma"),
        coins()
    ]))));
}

#[test]
fn several_endings_are_a_group_with_a_cap() {
    let big = story(classify(game(vec![
        a("Big Goodbye", "Finish the game."),
        a("Big Game", "Finish the game.").earned(Some("2024-08-08T00:00:00Z")),
    ])));
    assert_eq!(big.members.len(), 2);
    assert!(big.earned);
    let credits = story(classify(game(vec![
        a("A", "Watch the credits."),
        a("B", "Roll the credits."),
        a("C", "See the credits."),
    ])));
    assert_eq!(credits.members.len(), 3);
    assert_eq!(credits.confidence, Confidence::Medium);
    let watch = story(classify(game(
        ["a", "b", "c", "d"]
            .iter()
            .enumerate()
            .map(|(i, r)| {
                a(
                    &format!("F{}", i + 1),
                    &format!("Complete the final mission of region {r}."),
                )
            })
            .collect(),
    )));
    assert_eq!(watch.members.len(), 4);
    assert_eq!(watch.confidence, Confidence::Low);
    assert!(is_unknown(&classify(game(
        (1..=10)
            .map(|i| a(&format!("End {i}"), &format!("Defeat the final boss in run type {i}.")))
            .collect()
    ))));
    let d = story(classify(game(vec![
        a("A", "Finish the story.").earned(Some("2024-09-09T00:00:00Z")),
        a("B", "Complete the campaign.").earned(Some("2024-01-01T00:00:00Z")),
    ])));
    assert_eq!(d.earned_at.as_deref(), Some("2024-01-01T00:00:00Z"));
}

#[test]
fn strategy_game_victories_are_not_a_story() {
    let civ = igdb(
        &["Single player", "Multiplayer"],
        &["Turn-based strategy (TBS)", "Strategy"],
        Some(100000),
    );
    assert!(is_unknown(&classify(with_igdb(
        vec![
            a("Science", "Win the game with a Science Victory."),
            a("Culture", "Win the game with a Cultural Victory.")
        ],
        civ.clone()
    ))));
    assert!(matches!(
        classify(with_igdb(vec![a("Campaign", "Complete the campaign.")], civ)),
        StoryOutcome::Story(_)
    ));
}

#[test]
fn third_run_misfires() {
    let dai = story(classify(game(vec![
        a(
            "Herald",
            "Finish the single-player campaign on at least Hard without lowering the difficulty.",
        )
        .earned(Some("2024-02-01T00:00:00Z")),
        a(
            "Inquisitor",
            "Finish the single-player campaign on Nightmare without lowering the difficulty.",
        ),
        coins(),
    ])));
    let mut all = names(&dai);
    all.extend(dai.story_ref.as_ref().and_then(|r| r.name.clone()));
    assert_eq!(all, set(&["Herald", "Inquisitor"]));
    assert!(unknown_or_not(&classify(game(vec![
        a("Back for More", "Halo 2: Complete the LASO campaign playlist."),
        a(
            "Because It Wasn't Hard Enough",
            "Halo: Reach: Complete a Legendary campaign mission with 3 or more skulls enabled (Scoring Only)."
        ),
        coins(),
    ]))));
}

#[test]
fn full_library_run() {
    let reach = story(classify(game(vec![
        a("Last Page", "Reach the end."),
        a("Boss", "Defeat the first boss."),
        coins(),
    ])));
    assert_eq!(ref_name(&reach), "Last Page");
    for (n, d) in [
        ("Halfway", "Reach the end of the second chapter."),
        (
            "World",
            "Reach the end of the north game world (complete the onboarding)",
        ),
        ("Licence", "Reach the end-boss of a level using boost"),
        ("Scroller", "Scroll through the whole feed at the end of the story."),
        ("Once", "Complete a MOUNTAIN STORY in the north."),
        ("One Down", "Complete a campaign."),
        ("Gold", "Complete all chapters with a gold medal."),
        ("Pick Up", "Collect every item in all chapters."),
    ] {
        assert!(unknown_or_not(&classify(game(vec![a(n, d), coins()]))), "{n}");
    }
    let mut chapters: Vec<A> = (1..=16)
        .map(|i| a(&format!("C{i}"), &format!("Complete chapter {i}")))
        .collect();
    chapters.push(
        a("Everything", "Complete all chapters")
            .earned(Some("2024-05-01T00:00:00Z"))
            .rarity(36.0),
    );
    let all = story(classify(game(chapters)));
    assert_eq!(ref_name(&all), "Everything");
    assert!(all.earned);
    let n = story(classify(named(
        "Some Saga™ II (2013)",
        vec![
            a("Fin", "Complete SOME SAGA II"),
            a("Boss", "Defeat the dragon"),
            coins(),
        ],
    )));
    assert_eq!(ref_name(&n), "Fin");
    assert!(unknown_or_not(&classify(named(
        "Some Saga II",
        vec![a("Other", "Complete Some Saga III"), coins()]
    ))));
    let outer = story(classify(named(
        "The Far Worlds",
        vec![
            a("Any", "Completed The Far Worlds on any difficulty."),
            a("Hard", "Completed The Far Worlds on hard difficulty."),
            coins(),
        ],
    )));
    assert_eq!(ref_name(&outer), "Any");
    assert_eq!(names(&outer), set(&["Any", "Hard"]));
    let mut seqs: Vec<A> = (1..=13)
        .map(|i| a(&format!("S{i}"), &format!("Complete memory sequence {i}.")))
        .collect();
    seqs.push(a("PD", "Complete present day mission 5."));
    assert_eq!(ref_name(&story(classify(game(seqs)))), "S13");
    let chapter = story(classify(named(
        "Model",
        vec![
            a("Chapter", "Completed The Model."),
            a("End", "Completed Model."),
            coins(),
        ],
    )));
    assert_eq!(ref_name(&chapter), "End");
    assert!(
        chapter
            .members
            .iter()
            .all(|m| m.story_ref.name.as_deref() != Some("Chapter"))
    );
    let aw = story(classify(named(
        "Wake",
        vec![
            a("Map", "Nightmare Territory: pick up a map").rarity(85.0),
            a("Done", "Complete Wake").rarity(24.0),
            coins(),
        ],
    )));
    assert_eq!(aw.confidence, Confidence::Medium);
    let mut worlds: Vec<A> = (1..=9)
        .map(|i| {
            a(
                &format!("W{i}"),
                &format!("Adventure through world {i} and complete the story."),
            )
        })
        .collect();
    worlds.push(a("Closed", "Finish the game and view the ending.").earned(Some("2024-06-01T00:00:00Z")));
    worlds.push(a("Books", "Complete the Game Records section of the phone."));
    let kh = story(classify(game(worlds)));
    assert_eq!(ref_name(&kh), "Closed");
    assert!(kh.members.iter().all(|m| m.story_ref.name.as_deref() != Some("Books")));
}

#[test]
fn second_run_misfires() {
    let jc = story(classify(game(vec![
        a("Casino Bust", "Complete story mission 2."),
        a("The White Tiger", "Complete story mission 3.").earned(Some("2024-01-03T00:00:00Z")),
        a("Three Kings", "Complete story mission 4."),
        a("Into the Den", "Complete story mission 5."),
        a("A Just Cause", "Complete story mission 7."),
        coins(),
    ])));
    assert_eq!(ref_name(&jc), "A Just Cause");
    assert!(jc.members.is_empty());
    assert_eq!(jc.confidence, Confidence::Medium);
    assert!(unknown_or_not(&classify(game(vec![
        a("Just Like Real Life", "Complete the game without getting killed once."),
        coins()
    ]))));
    assert!(unknown_or_not(&classify(game(vec![
        a(
            "Obliterate the Odds",
            "Win a campaign battle in which you are outnumbered 10-to-1."
        ),
        coins()
    ]))));
    assert!(unknown_or_not(&classify(game(vec![
        a("Last of Your Line", "Completed the Human Noble origin story"),
        a(
            "Bloodied",
            "Completed an origin story without the main character ever falling in battle"
        ),
    ]))));
    assert!(unknown_or_not(&classify(game(
        (1..=5)
            .map(|i| a(&format!("Chapter {i}"), &format!("Completed Chapter {i} of Episode 1.")))
            .collect()
    ))));
    assert!(unknown_or_not(&classify(game(vec![
        a("The Lost", "Finish the game's final secret"),
        coins()
    ]))));
    let eg = story(classify(game(vec![
        a("Emma", "Complete the Game as Emma on any Difficulty"),
        a("Zalika", "Complete the Game as Zalika on any Difficulty"),
    ])));
    assert_eq!(eg.members.len(), 2);
    let bastion = story(classify(game(vec![
        a("Calamity Kid", "Complete the story in New Game Plus"),
        a("Done", "Complete the story."),
    ])));
    assert_eq!(bastion.members.len(), 2);
}
