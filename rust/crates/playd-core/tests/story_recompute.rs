//! `StoryStage2Test.kt`'s recompute and decision tests ported (WP16 R2c), over an in-memory store as in the Kotlin. The
//! route, card and page tests are R3's and R4's.

use playd_core::ach::items::AchItem;
use playd_core::ach::story_override::{
    self as overrides, AchRef, Campaign, StoredStoryOverride, StoryAction, StoryOverride,
};
use playd_core::ach::story_results::{
    self, IgdbMark, KeyStat, StoryGameRef, StoryMemberRow, StoryResult, StoryState, StoryStore,
};
use playd_core::model::{GameKey, Kind};
use playd_core::zone::Instant;
use std::cell::Cell;
use std::collections::{BTreeSet, HashMap};
use std::convert::Infallible;

#[derive(Default)]
struct Mem {
    games: Vec<StoryGameRef>,
    items: HashMap<GameKey, Vec<AchItem>>,
    ov: Vec<StoredStoryOverride>,
    igdb: HashMap<i32, IgdbMark>,
    sigs: HashMap<i32, String>,
    results: HashMap<i32, StoryResult>,
    writes: usize,
    item_reads: usize,
}

impl StoryStore for Mem {
    type Error = Infallible;
    fn games(&mut self) -> Result<Vec<StoryGameRef>, Infallible> {
        Ok(self.games.clone())
    }
    fn key_stats(&mut self) -> Result<HashMap<GameKey, KeyStat>, Infallible> {
        Ok(self
            .items
            .iter()
            .map(|(k, v)| {
                let fetched = v.iter().map(|i| i.fetched_at.clone()).max().unwrap_or_default();
                let earned = v.iter().filter(|i| i.earned).count() as i32;
                (
                    k.clone(),
                    KeyStat {
                        count: v.len() as i32,
                        earned,
                        fetched_at: fetched,
                    },
                )
            })
            .filter(|(_, s)| s.count > 0)
            .collect())
    }
    fn igdb_marks(&mut self) -> Result<HashMap<i32, IgdbMark>, Infallible> {
        Ok(self.igdb.clone())
    }
    fn overrides(&mut self) -> Result<Vec<StoredStoryOverride>, Infallible> {
        Ok(self.ov.clone())
    }
    fn stored_sigs(&mut self) -> Result<HashMap<i32, String>, Infallible> {
        Ok(self.sigs.clone())
    }
    fn items(&mut self, key: &GameKey) -> Result<Vec<AchItem>, Infallible> {
        self.item_reads += 1;
        Ok(self.items.get(key).cloned().unwrap_or_default())
    }
    fn igdb_json(&mut self, _id: i64) -> Result<Option<String>, Infallible> {
        Ok(None)
    }
    fn write(&mut self, rows: &[(i32, String, StoryResult)], remove: &BTreeSet<i32>) -> Result<(), Infallible> {
        self.writes += 1;
        for id in remove {
            self.sigs.remove(id);
            self.results.remove(id);
        }
        for (id, sig, r) in rows {
            self.sigs.insert(*id, sig.clone());
            self.results.insert(*id, r.clone());
        }
        Ok(())
    }
}

impl Mem {
    fn add(mut self, id: i32, name: &str, keys: &[GameKey], list: Vec<AchItem>) -> Mem {
        self.games.push(StoryGameRef {
            id,
            name: name.into(),
            keys: keys.to_vec(),
        });
        for i in list {
            self.items
                .entry(GameKey::new(&i.source, &i.source_game_id))
                .or_default()
                .push(i);
        }
        self
    }
}

thread_local! { static N: Cell<usize> = const { Cell::new(0) }; }

#[allow(clippy::too_many_arguments)]
fn item_f(
    src: &str,
    game: &str,
    name: &str,
    desc: &str,
    earned: bool,
    at: Option<&str>,
    rarity: Option<f64>,
    fetched: &str,
) -> AchItem {
    let n = N.with(|c| {
        let v = c.get();
        c.set(v + 1);
        v
    });
    AchItem {
        fetched_at: fetched.into(),
        ..AchItem::new(
            src,
            game,
            &format!("a{n}"),
            name,
            Some(desc),
            earned,
            if earned { at } else { None },
            rarity,
            false,
        )
    }
}

fn item(src: &str, game: &str, name: &str, desc: &str, earned: bool, at: Option<&str>, rarity: Option<f64>) -> AchItem {
    item_f(src, game, name, desc, earned, at, rarity, "2026-12-16T08:00:00Z")
}

fn open(src: &str, game: &str, name: &str, desc: &str) -> AchItem {
    item(src, game, name, desc, false, None, None)
}

fn k(src: &str, id: &str) -> GameKey {
    GameKey::new(src, id)
}

fn k1() -> GameKey {
    k("steam", "1")
}

fn k2() -> GameKey {
    k("steam", "2")
}

fn campaign_done() -> Vec<AchItem> {
    vec![
        item(
            "steam",
            "1",
            "First Steps",
            "Complete the tutorial.",
            true,
            Some("2026-01-01T10:00:00Z"),
            Some(90.0),
        ),
        item(
            "steam",
            "1",
            "The End",
            "Complete the campaign.",
            true,
            Some("2026-02-10T20:00:00Z"),
            Some(40.0),
        ),
        open("steam", "1", "Coins", "Collect 100 coins."),
    ]
}

fn recompute(m: &mut Mem) -> story_results::StoryStats {
    let mut clock = || 0;
    story_results::recompute(m, &mut clock, None, None).unwrap()
}

fn stored(id: i64, at: &str, o: StoryOverride) -> StoredStoryOverride {
    StoredStoryOverride {
        id,
        observed_at: at.into(),
        decision: o,
    }
}

fn r(i: &AchItem) -> AchRef {
    AchRef::new(&i.source, &i.source_game_id, &i.ach_id)
}

#[test]
fn states_come_from_the_classifier_and_only_high_and_medium_count() {
    let chapters: Vec<AchItem> = (1..=9)
        .map(|i| {
            item(
                "steam",
                "3",
                &format!("Chapter {i}"),
                &format!("Complete Chapter {i}."),
                true,
                Some(&format!("2026-03-0{i}T10:00:00Z")),
                Some(95.0 - f64::from(i) * 8.0),
            )
        })
        .collect();
    let mut m = Mem::default()
        .add(1, "Finished Game", &[k1()], campaign_done())
        .add(
            2,
            "Open Game",
            &[k2()],
            vec![
                open("steam", "2", "Fin", "Complete the main story."),
                open("steam", "2", "Jump", "Jump once."),
            ],
        )
        .add(3, "Chapter Game", &[k("steam", "3")], chapters)
        .add(
            4,
            "Hard Only",
            &[k("steam", "4")],
            vec![
                item(
                    "steam",
                    "4",
                    "Nightmare Done",
                    "Complete the campaign on Nightmare difficulty.",
                    true,
                    Some("2026-04-01T10:00:00Z"),
                    Some(1.0),
                ),
                open("steam", "4", "Coins", "Collect 100 coins."),
            ],
        )
        .add(
            5,
            "Nothing Clear",
            &[k("steam", "5")],
            vec![open("steam", "5", "Coins", "Collect 100 coins.")],
        )
        .add(6, "No Data Yet", &[k("steam", "6")], vec![]);
    let s = recompute(&mut m);
    assert_eq!((s.games, s.stale, s.computed, s.deferred), (6, 6, 6, 0));
    let f = &m.results[&1];
    assert_eq!(
        (
            f.state,
            f.confidence.as_deref(),
            f.ach_name.as_deref(),
            f.finished_at.as_deref(),
            f.manual
        ),
        (
            StoryState::Finished,
            Some("high"),
            Some("The End"),
            Some("2026-02-10T20:00:00Z"),
            false
        )
    );
    let o = &m.results[&2];
    assert_eq!(
        (o.state, o.finished_at.as_deref(), o.ach_name.as_deref()),
        (StoryState::NotFinished, None, Some("Fin"))
    );
    let ch = &m.results[&3];
    assert_eq!(
        (ch.state, ch.confidence.as_deref()),
        (StoryState::Finished, Some("medium"))
    );
    let low = &m.results[&4];
    assert_eq!(
        (low.state, low.confidence.as_deref()),
        (StoryState::Unknown, Some("low"))
    );
    assert!(low.suggestion());
    assert_eq!(
        (low.ach_name.as_deref(), low.finished_at.as_deref()),
        (Some("Nightmare Done"), None)
    );
    assert_eq!(
        low.members,
        [StoryMemberRow {
            name: "Nightmare Done".into(),
            source: "steam".into(),
            earned: true,
            at: Some("2026-04-01T10:00:00Z".into()),
            campaign: None,
            missing: false
        }]
    );
    assert!(low.why.starts_with("low-confidence guess"), "{}", low.why);
    assert_eq!(m.results[&5].state, StoryState::Unknown);
    assert!(!m.results[&5].suggestion());
    assert_eq!(m.results[&6].state, StoryState::Unknown);
    assert_eq!(m.results[&6].why, "no achievement data fetched yet");
}

#[test]
fn a_hand_decision_always_counts_and_wins_over_the_rules() {
    let mut m = Mem::default().add(1, "Finished Game", &[k1()], campaign_done());
    let decide = |m: &mut Mem, a: StoryAction, date: Option<&str>, at: &str| {
        let id = m.ov.len() as i64 + 1;
        m.ov.push(stored(
            id,
            at,
            StoryOverride {
                date: date.map(str::to_string),
                ..StoryOverride::new(k1(), a)
            },
        ));
    };
    recompute(&mut m);
    assert_eq!(m.results[&1].state, StoryState::Finished);
    decide(&mut m, StoryAction::NotFinished, None, "2026-12-16T09:00:00Z");
    recompute(&mut m);
    assert_eq!(m.results[&1].state, StoryState::NotFinished);
    assert!(m.results[&1].manual);
    assert_eq!(m.results[&1].finished_at, None);
    decide(&mut m, StoryAction::NoStory, None, "2026-12-16T09:01:00Z");
    recompute(&mut m);
    assert_eq!(m.results[&1].state, StoryState::NoStory);
    assert!(m.results[&1].manual);
    decide(
        &mut m,
        StoryAction::Finished,
        Some("2026-12-01"),
        "2026-12-16T09:02:00Z",
    );
    recompute(&mut m);
    let fin = &m.results[&1];
    assert_eq!(
        (
            fin.state,
            fin.manual,
            fin.finished_at.as_deref(),
            fin.confidence.as_deref()
        ),
        (StoryState::Finished, true, Some("2026-12-01"), Some("high"))
    );
    decide(&mut m, StoryAction::Reset, None, "2026-12-16T09:03:00Z");
    recompute(&mut m);
    assert!(!m.results[&1].manual);
    assert_eq!(m.results[&1].finished_at.as_deref(), Some("2026-02-10T20:00:00Z"));
}

#[test]
fn any_of_takes_the_earliest_date_and_all_of_the_latest() {
    let ending = vec![
        item(
            "steam",
            "1",
            "Ending A",
            "Reach ending A.",
            true,
            Some("2026-06-03T10:00:00Z"),
            None,
        ),
        item(
            "steam",
            "1",
            "Ending B",
            "Reach ending B.",
            true,
            Some("2026-05-01T10:00:00Z"),
            None,
        ),
        open("steam", "1", "Ending C", "Reach ending C."),
    ];
    let pin = |also: Vec<AchRef>, all: bool| StoryOverride {
        ach: Some(r(&ending[0])),
        also,
        need_all: all,
        ..StoryOverride::new(k1(), StoryAction::StoryAch)
    };
    let mut any_of = Mem::default().add(1, "Branches", &[k1()], ending.clone());
    any_of.ov.push(stored(
        1,
        "2026-12-16T09:00:00Z",
        pin(vec![r(&ending[1]), r(&ending[2])], false),
    ));
    recompute(&mut any_of);
    let a = &any_of.results[&1];
    assert_eq!(
        (a.state, a.finished_at.as_deref(), a.all_of, a.members.len()),
        (StoryState::Finished, Some("2026-05-01T10:00:00Z"), false, 3)
    );
    assert_eq!(
        a.members.iter().map(|m| m.earned).collect::<Vec<_>>(),
        [true, true, false]
    );
    let mut all_of = Mem::default().add(1, "Collection", &[k1()], ending.clone());
    all_of
        .ov
        .push(stored(1, "2026-12-16T09:00:00Z", pin(vec![r(&ending[1])], true)));
    recompute(&mut all_of);
    let b = all_of.results[&1].clone();
    assert_eq!(
        (b.state, b.finished_at.as_deref(), b.all_of),
        (StoryState::Finished, Some("2026-06-03T10:00:00Z"), true)
    );
    let mut half = Mem::default().add(1, "Collection", &[k1()], ending.clone());
    half.ov
        .push(stored(1, "2026-12-16T09:00:00Z", pin(vec![r(&ending[2])], true)));
    recompute(&mut half);
    assert_eq!(
        (half.results[&1].state, half.results[&1].finished_at.as_deref()),
        (StoryState::NotFinished, None)
    );
    let back = StoryResult::parse_members(b.members_json().as_deref());
    assert!(back.0);
    assert_eq!(back.1, b.members);
    assert_eq!(StoryResult::parse_members(Some("not json")), (false, vec![]));
}

#[test]
fn named_campaigns_count_once_across_platforms_and_keep_unknown_dates_unknown() {
    let a = item("steam", "1", "End A", "Win", true, Some("2026-02-03T10:00:00Z"), None);
    let b = item("steam", "1", "End B", "Win", true, Some("2026-04-01T10:00:00Z"), None);
    let alt = item("xbox", "9", "Other A", "Win", true, Some("2025-01-01T10:00:00Z"), None);
    let pin = StoryOverride {
        ach: Some(r(&a)),
        also: vec![r(&b)],
        need_all: true,
        campaigns: vec![
            Campaign {
                name: "First <game>".into(),
                proof_only: false,
                alternate: Some(r(&alt)),
            },
            Campaign {
                name: "Second".into(),
                proof_only: true,
                alternate: None,
            },
        ],
        ..StoryOverride::new(k1(), StoryAction::StoryAch)
    };
    let text = playd_core::json::org_json_string(&serde_json::Value::Object(pin.payload()));
    let restored = overrides::parse_body(&text).unwrap();
    assert_eq!(restored, pin);
    assert!(
        overrides::parse(
            &StoryOverride {
                campaigns: pin.campaigns[..1].to_vec(),
                ..pin.clone()
            }
            .payload()
        )
        .is_none()
    );
    let result = |items: Vec<AchItem>, rule: &StoryOverride| {
        let mut by_key: HashMap<GameKey, Vec<AchItem>> = HashMap::new();
        for i in items {
            by_key
                .entry(GameKey::new(&i.source, &i.source_game_id))
                .or_default()
                .push(i);
        }
        story_results::from_outcome(&story_results::outcome_for(
            "Collection",
            &[k1(), k("xbox", "9")],
            &by_key,
            None,
            &[stored(1, "2026-10-01T12:00:00Z", rule.clone())],
        ))
    };
    let full = result(vec![a.clone(), b.clone(), alt.clone()], &restored);
    assert_eq!(full.state, StoryState::Finished);
    assert_eq!(
        full.members.iter().map(|m| m.at.clone()).collect::<Vec<_>>(),
        [alt.earned_at.clone(), None]
    );
    assert_eq!(full.finished_at, None);
    assert_eq!(
        StoryResult::parse_members(full.members_json().as_deref()).1,
        full.members
    );
    let plain = StoryOverride {
        campaigns: vec![
            Campaign {
                name: "One".into(),
                proof_only: false,
                alternate: None,
            },
            Campaign {
                name: "Two".into(),
                proof_only: false,
                alternate: None,
            },
        ],
        ..pin.clone()
    };
    assert_eq!(result(vec![a.clone(), b.clone()], &plain).finished_at, b.earned_at);
    let incomplete = result(vec![a, alt], &restored);
    assert_eq!(incomplete.state, StoryState::NotFinished);
    assert_eq!(incomplete.members.len(), 2);
    assert!(incomplete.members.last().unwrap().missing);
}

#[test]
fn an_automatic_ending_group_keeps_its_members() {
    let items = vec![
        item(
            "steam",
            "1",
            "Solo Run",
            "Complete the campaign solo.",
            true,
            Some("2026-03-02T10:00:00Z"),
            None,
        ),
        open("steam", "1", "Duo Run", "Complete the campaign in co-op."),
    ];
    let mut m = Mem::default().add(1, "Tie Game", &[k1()], items);
    recompute(&mut m);
    let r = &m.results[&1];
    assert_eq!(
        (r.state, r.members.len(), r.all_of, r.finished_at.as_deref()),
        (StoryState::Finished, 2, false, Some("2026-03-02T10:00:00Z"))
    );
}

#[test]
fn nothing_changed_means_no_work_and_no_write() {
    let mut m = Mem::default().add(1, "Finished Game", &[k1()], campaign_done()).add(
        2,
        "Open",
        &[k2()],
        vec![open("steam", "2", "Fin", "Complete the main story.")],
    );
    recompute(&mut m);
    let (writes, reads) = (m.writes, m.item_reads);
    let again = recompute(&mut m);
    assert_eq!((again.stale, again.computed), (0, 0));
    assert_eq!(m.writes, writes, "no write");
    assert_eq!(m.item_reads, reads, "no item read");
}

#[test]
fn only_the_games_whose_inputs_changed_are_classified_again() {
    let mut m = Mem::default().add(1, "Finished Game", &[k1()], campaign_done()).add(
        2,
        "Open",
        &[k2()],
        vec![open("steam", "2", "Fin", "Complete the main story.")],
    );
    recompute(&mut m);
    assert_eq!(m.results[&2].state, StoryState::NotFinished);
    m.items.insert(
        k2(),
        vec![item_f(
            "steam",
            "2",
            "Fin",
            "Complete the main story.",
            true,
            Some("2026-12-16T10:00:00Z"),
            None,
            "2026-12-16T11:00:00Z",
        )],
    );
    let s = recompute(&mut m);
    assert_eq!((s.stale, s.computed), (1, 1));
    assert_eq!(m.results[&2].state, StoryState::Finished);
    m.ov.push(stored(
        7,
        "2026-12-16T12:00:00Z",
        StoryOverride::new(k1(), StoryAction::NotFinished),
    ));
    assert_eq!(recompute(&mut m).computed, 1);
    m.igdb.insert(
        2,
        IgdbMark {
            id: 55,
            fetched_at: "2026-12-16T12:30:00Z".into(),
        },
    );
    assert_eq!(recompute(&mut m).computed, 1);
    m.games[1] = StoryGameRef {
        id: 2,
        name: "Open".into(),
        keys: vec![k2(), k("psn", "NPWR1")],
    };
    assert_eq!(recompute(&mut m).computed, 1);
    assert_eq!(recompute(&mut m).computed, 0);
}

#[test]
fn a_time_budget_defers_the_rest_and_the_next_call_finishes() {
    let mut m = Mem::default();
    for i in 1..=6 {
        m = m.add(
            i,
            &format!("Game {i}"),
            &[k("steam", &i.to_string())],
            vec![open("steam", &i.to_string(), "The End", "Complete the campaign.")],
        );
    }
    let mut t = 0;
    let mut clock = || {
        t += 100;
        t
    };
    let first = story_results::recompute(&mut m, &mut clock, Some(250), None).unwrap();
    assert!(
        (1..=5).contains(&first.computed) && first.deferred == first.stale - first.computed,
        "some work was deferred: {} done",
        first.computed
    );
    assert_eq!(m.results.len(), first.computed);
    let second = recompute(&mut m);
    assert_eq!(second.computed, first.deferred);
    assert_eq!(m.results.len(), 6);
}

#[test]
fn a_single_game_recompute_leaves_the_others_alone() {
    let mut m = Mem::default().add(1, "A", &[k1()], campaign_done()).add(
        2,
        "B",
        &[k2()],
        vec![open("steam", "2", "The End", "Complete the campaign.")],
    );
    let mut clock = || 0;
    let s = story_results::recompute(&mut m, &mut clock, None, Some(2)).unwrap();
    assert_eq!(s.computed, 1);
    assert_eq!(m.results.keys().copied().collect::<BTreeSet<_>>(), BTreeSet::from([2]));
    m.sigs.insert(9, "old".into());
    let two = m.results[&2].clone();
    m.results.insert(9, two);
    story_results::recompute(&mut m, &mut clock, None, Some(1)).unwrap();
    assert!(m.results.contains_key(&9));
    let full = recompute(&mut m);
    assert_eq!(full.removed, 1);
    assert!(!m.results.contains_key(&9));
    assert_eq!(
        m.results.keys().copied().collect::<BTreeSet<_>>(),
        BTreeSet::from([1, 2])
    );
}

/// `java.util.Random`, so the library below is the Kotlin test's own.
struct JavaRandom(i64);

impl JavaRandom {
    fn new(seed: i64) -> JavaRandom {
        JavaRandom((seed ^ 0x5DEE_CE66D) & ((1 << 48) - 1))
    }
    fn next(&mut self, bits: u32) -> i32 {
        self.0 = (self.0.wrapping_mul(0x5DEE_CE66D).wrapping_add(0xB)) & ((1 << 48) - 1);
        (self.0 >> (48 - bits)) as i32
    }
    fn next_int(&mut self, bound: i32) -> i32 {
        if bound.isolate_lowest_one() == bound {
            return ((i64::from(bound) * i64::from(self.next(31))) >> 31) as i32;
        }
        loop {
            let bits = self.next(31);
            let val = bits % bound;
            if bits - val + (bound - 1) >= 0 {
                return val;
            }
        }
    }
    fn next_double(&mut self) -> f64 {
        (((i64::from(self.next(26))) << 27) + i64::from(self.next(27))) as f64 * (1.0 / (1_i64 << 53) as f64)
    }
}

#[test]
fn the_library_sized_recompute_is_fast_enough_for_a_job() {
    let mut rnd = JavaRandom::new(42);
    let filler = [
        "Collect %d coins",
        "Defeat %d enemies in a row",
        "Win a match with the %s",
        "Find the hidden %s",
        "Reach level %d",
        "Open %d chests",
        "Craft a %s",
        "Visit the %s district",
    ];
    let words = [
        "Falcon", "Harbor", "Ember", "Lantern", "Marble", "Orchid", "Summit", "Quartz",
    ];
    let mut m = Mem::default();
    let mut total = 0;
    for g in 1..=350 {
        let src = if g % 3 == 0 {
            "psn"
        } else if g % 3 == 1 {
            "steam"
        } else {
            "xbox"
        };
        let gid = format!("g{g}");
        let mut list = Vec::new();
        let count = 35 + rnd.next_int(40);
        for i in 1..=count {
            let f = filler[rnd.next_int(filler.len() as i32) as usize];
            let f = if f.contains("%d") {
                f.replace("%d", &(1 + rnd.next_int(500)).to_string())
            } else {
                f.replace("%s", words[rnd.next_int(words.len() as i32) as usize])
            };
            let earned = rnd.next_int(3) == 0;
            let at = format!("2026-0{}-1{}T10:00:00Z", 1 + rnd.next_int(9), rnd.next_int(9));
            let rarity = rnd.next_double() * 100.0;
            list.push(item(
                src,
                &gid,
                &format!("Achievement {i}"),
                &format!("{f} and then keep going until the end of the area."),
                earned,
                Some(&at),
                Some(rarity),
            ));
        }
        match g % 5 {
            0 => list.push(item(
                src,
                &gid,
                "The End",
                "Complete the campaign.",
                g % 2 == 0,
                Some("2026-09-09T10:00:00Z"),
                Some(30.0),
            )),
            1 => {
                for c in 1..=8 {
                    list.push(item(
                        src,
                        &gid,
                        &format!("Chapter {c}"),
                        &format!("Complete Chapter {c}."),
                        c < 5,
                        Some(&format!("2026-08-0{c}T10:00:00Z")),
                        Some(90.0 - f64::from(c) * 8.0),
                    ));
                }
            }
            2 => list.push(item(
                src,
                &gid,
                "Legend",
                "Finish the game on Legendary.",
                false,
                None,
                Some(1.0),
            )),
            3 => list.push(item(
                src,
                &gid,
                "Credits",
                "Roll the credits.",
                true,
                Some("2026-07-07T10:00:00Z"),
                Some(35.0),
            )),
            _ => {}
        }
        total += list.len();
        m = m.add(g, &format!("Library Game {g}"), &[k(src, &gid)], list);
    }
    let t0 = std::time::Instant::now();
    let s = recompute(&mut m);
    let ms = t0.elapsed().as_millis();
    println!(
        "story recompute: {} games, {total} items, {} classified in {ms} ms",
        s.games, s.computed
    );
    assert_eq!(s.computed, 350);
    assert!(
        (15_000..=25_000).contains(&total),
        "about the real library's size: {total} items"
    );
    let finished = m.results.values().filter(|r| r.state == StoryState::Finished).count();
    assert!((50..=300).contains(&finished), "some finished, some not: {finished}");
    // The Kotlin bound is for the JVM; a debug build is slower, a release build far faster.
    assert!(ms < 20_000, "a full recompute took {ms} ms");
    assert_eq!(recompute(&mut m).computed, 0);
}

#[test]
fn a_stored_decision_is_an_observation_stamped_after_the_earlier_ones() {
    let body = r#"{"game":{"source":"steam","source_game_id":"1"},"action":"story_ach","ach":{"source":"steam","source_game_id":"1","ach_id":"A1"},"also":[{"source":"steam","source_game_id":"1","ach_id":"A2"}],"need":"all"}"#;
    let o = overrides::parse_body(body).unwrap();
    let obs = overrides::to_observation(&o, Instant::parse("2026-12-16T10:00:01Z").unwrap(), || "u1".into());
    assert_eq!(
        (
            obs.source.as_str(),
            obs.kind,
            obs.dedupe_key.as_deref(),
            obs.observed_at.as_str()
        ),
        ("manual", Kind::Story, Some("story:u1"), "2026-12-16T10:00:01Z")
    );
    assert_eq!(overrides::parse(&obs.payload).as_ref(), Some(&o));
    let older = stored(
        1,
        "2026-12-16T10:00:00Z",
        StoryOverride::new(k1(), StoryAction::NoStory),
    );
    let newer = stored(2, "2026-12-16T10:00:01Z", o.clone());
    assert_eq!(overrides::latest_for(&[older, newer.clone()], &[k1()]), Some(&o));
    let reset = stored(3, "2026-12-16T10:00:02Z", StoryOverride::new(k1(), StoryAction::Reset));
    assert!(
        overrides::latest_for(&[newer, reset], &[k1()]).is_none(),
        "a reset is the latest word: no override"
    );
}

#[test]
fn trophy_and_story_decisions_are_independent_across_aliases() {
    let other = k("nintendo", "2");
    let keys = [k1(), other.clone()];
    let now = Instant::parse("2026-12-16T12:00:00Z").unwrap();
    let row = |id: i64, key: GameKey, action: StoryAction, date: Option<&str>| {
        let choice = StoryOverride {
            date: date.map(str::to_string),
            ..StoryOverride::new(key, action)
        };
        let obs = overrides::to_observation(&choice, now, || "x".into());
        let text = playd_core::json::org_json_string(&serde_json::Value::Object(obs.payload));
        stored(id, &now.iso(), overrides::parse_body(&text).unwrap())
    };
    let story = row(1, k1(), StoryAction::Finished, Some("2026-01-01"));
    let marked = vec![row(2, other, StoryAction::Perfect, None), story.clone()];
    assert!(overrides::manual_perfect(&marked, &keys));
    assert!(!overrides::manual_perfect(&marked, &[k1()]));
    assert_eq!(overrides::latest_for(&marked, &keys), Some(&story.decision));
    let mut reset = marked.clone();
    reset.push(row(3, k1(), StoryAction::Reset, None));
    assert!(overrides::manual_perfect(&reset, &keys));
    let mut cleared = marked.clone();
    cleared.push(row(3, k1(), StoryAction::ResetPerfect, None));
    assert!(!overrides::manual_perfect(&cleared, &keys));
    assert_eq!(overrides::latest_for(&cleared, &keys), Some(&story.decision));
}
