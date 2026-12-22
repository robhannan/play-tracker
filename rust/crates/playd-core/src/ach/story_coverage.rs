//! `StoryCoverage.kt`: the measurement report of `tools/story-coverage` (personal output, printed to the terminal only).
//!
//! Input: `{"games":[{"id","name","keys":[["steam","620"],…],"igdb":"<igdb_meta json>"|null}], "items":[{"source",
//! "source_game_id","ach_id","name","description","earned","earned_at","rarity","hidden","grp"}], "overrides":[{"id",
//! "observed_at","payload"}]}`.

use super::items::AchItem;
use super::story::{self, Confidence, StoryGame, StoryIgdb, StoryOutcome};
use super::story_override::{self, StoredStoryOverride};
use super::story_results::outcome_for;
use crate::json::{JsonObject, OrgJson, java_double_string};
use crate::model::GameKey;
use crate::text::cmp_utf16;
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};

fn label(o: &StoryOutcome, no_data: bool) -> String {
    match o {
        StoryOutcome::Story(f) => format!("story-{}", f.confidence.wire()),
        StoryOutcome::NoStory { .. } => "no-story".into(),
        StoryOutcome::Unknown { .. } => if no_data { "unknown (no data)" } else { "unknown" }.into(),
    }
}

const ORDER: [&str; 6] = [
    "story-high",
    "story-medium",
    "story-low",
    "no-story",
    "unknown",
    "unknown (no data)",
];

/// `getString`: org.json's text of a present value; `Err` when missing (Kotlin's `JSONException`).
fn get_string(o: &JsonObject, k: &str) -> Result<String, String> {
    match o.get(k) {
        None | Some(Value::Null) => Err(format!("JSONObject[\"{k}\"] not a string.")),
        Some(v) => Ok(super::value_text(v)),
    }
}

fn items(a: &[Value]) -> Result<Vec<AchItem>, String> {
    a.iter()
        .map(|v| {
            let o = v.as_object().ok_or("not an object")?;
            let some = |k: &str| Some(o.opt_string_or(k, "")).filter(|s| !s.is_empty());
            let rarity = if o.is_null("rarity") || !o.has("rarity") {
                None
            } else {
                Some(o.opt_double("rarity"))
            };
            Ok(AchItem {
                group: some("grp"),
                ..AchItem::new(
                    &get_string(o, "source")?,
                    &get_string(o, "source_game_id")?,
                    &get_string(o, "ach_id")?,
                    &o.opt_string("name"),
                    some("description").as_deref(),
                    o.opt_int_or("earned", 0) == 1,
                    some("earned_at").as_deref(),
                    rarity,
                    o.opt_int_or("hidden", 0) == 1,
                )
            })
        })
        .collect()
}

fn bump(m: &mut HashMap<String, i32>, k: String) {
    *m.entry(k).or_insert(0) += 1;
}

/// `StoryCoverage.report`. `Err` for input the Kotlin would throw on (a game or item without its required fields).
pub fn report(input: &JsonObject) -> Result<String, String> {
    let empty = Vec::new();
    let all = items(input.opt_array("items").unwrap_or(&empty))?;
    let mut by_key: HashMap<GameKey, Vec<AchItem>> = HashMap::new();
    for i in &all {
        by_key
            .entry(GameKey::new(&i.source, &i.source_game_id))
            .or_default()
            .push(i.clone());
    }
    let stored: Vec<StoredStoryOverride> = input
        .opt_array("overrides")
        .unwrap_or(&empty)
        .iter()
        .filter_map(Value::as_object)
        .filter_map(|o| {
            let d = story_override::parse(o.opt_object("payload")?)?;
            Some(StoredStoryOverride {
                id: o.opt_long("id"),
                observed_at: o.opt_string("observed_at"),
                decision: d,
            })
        })
        .collect();
    let games = input.opt_array("games").unwrap_or(&empty);
    let mut overall: HashMap<String, i32> = HashMap::new();
    let mut per_source: BTreeMap<String, HashMap<String, i32>> = BTreeMap::new();
    let mut lines: Vec<String> = Vec::new();
    let mut group_count = 0;
    let mut detail: Vec<String> = Vec::new();
    for g in games {
        let g = g.as_object().ok_or("a game is not an object")?;
        let keys: Vec<GameKey> = g
            .opt_array("keys")
            .ok_or("a game has no keys")?
            .iter()
            .map(|k| {
                let k = k.as_array().ok_or("a key is not an array")?;
                let part = |i: usize| {
                    k.get(i)
                        .filter(|v| !v.is_null())
                        .map(super::value_text)
                        .ok_or("a key part is missing")
                };
                Ok(GameKey::new(part(0)?, part(1)?))
            })
            .collect::<Result<_, String>>()?;
        let game_items: Vec<AchItem> = keys
            .iter()
            .flat_map(|k| by_key.get(k).into_iter().flatten().cloned())
            .collect();
        let igdb_json = Some(g.opt_string_or("igdb", "")).filter(|s| !s.is_empty());
        let igdb = StoryIgdb::from_json(igdb_json.as_deref());
        let name = g.opt_string("name");
        let outcome = outcome_for(&name, &keys, &by_key, igdb_json.as_deref(), &stored);
        let lab = label(&outcome, game_items.is_empty());
        bump(&mut overall, lab.clone());
        if let StoryOutcome::Story(f) = &outcome
            && f.members.len() > 1
        {
            group_count += 1;
        }
        let mut sources: Vec<&str> = Vec::new();
        for i in &game_items {
            if !sources.contains(&i.source.as_str()) {
                sources.push(&i.source);
            }
        }
        for src in sources {
            let o = story::classify_auto(&StoryGame {
                name: name.clone(),
                items: game_items.iter().filter(|i| i.source == src).cloned().collect(),
                igdb: igdb.clone(),
                ..StoryGame::default()
            });
            bump(per_source.entry(src.to_string()).or_default(), label(&o, false));
        }
        lines.push(match &outcome {
            StoryOutcome::Story(f) => {
                let what = if f.members.len() > 1 {
                    let names: Vec<String> = f
                        .members
                        .iter()
                        .map(|m| m.story_ref.name.clone().unwrap_or_else(|| m.story_ref.ach_id.clone()))
                        .collect();
                    format!(
                        "{}{}",
                        if f.why.contains("all of") {
                            "all of: "
                        } else {
                            "any of: "
                        },
                        names.join(", ")
                    )
                } else {
                    f.story_ref
                        .as_ref()
                        .and_then(|r| r.name.clone())
                        .unwrap_or_else(|| "(by hand)".into())
                };
                format!(
                    "{name} | {lab} | {what} | {} | {}{}",
                    if f.earned { "earned" } else { "not earned" },
                    f.earned_at.as_deref().unwrap_or("-"),
                    if f.manual { " | manual" } else { "" }
                )
            }
            StoryOutcome::NoStory { why, .. } | StoryOutcome::Unknown { why, .. } => format!("{name} | {lab} | {why}"),
        });
        let (cands, why) = match &outcome {
            StoryOutcome::Story(f) => (
                if f.confidence == Confidence::Low {
                    f.candidates.as_slice()
                } else {
                    &[]
                },
                f.why.as_str(),
            ),
            StoryOutcome::Unknown { candidates, why } => (candidates.as_slice(), why.as_str()),
            StoryOutcome::NoStory { .. } => (&[][..], ""),
        };
        if !cands.is_empty() {
            detail.push(format!("{name}  [{lab}]: {why}"));
            for c in cands.iter().take(3) {
                let rarity = c
                    .item
                    .rarity
                    .map(|r| format!("; rarity {}%", java_double_string(r)))
                    .unwrap_or_default();
                detail.push(format!(
                    "    - {}: \"{}\" (tier {}; {}{rarity})",
                    c.item.source,
                    c.item.name,
                    c.tier,
                    c.reasons.join(", ")
                ));
            }
        }
    }
    let counts = |m: &HashMap<String, i32>| {
        let s: Vec<String> = ORDER
            .iter()
            .filter_map(|k| m.get(*k).map(|n| format!("{k} {n}")))
            .collect();
        if s.is_empty() { "none".to_string() } else { s.join(", ") }
    };
    let mut sb = String::new();
    sb.push_str(&format!(
        "Games: {}  (with achievement items: {})\n",
        games.len(),
        lines.len() as i32 - overall.get("unknown (no data)").copied().unwrap_or(0)
    ));
    sb.push_str(&format!("Overall: {}\n", counts(&overall)));
    if group_count > 0 {
        sb.push_str(&format!(
            "  of the story results, {group_count} are ending groups (any of several achievements)\n"
        ));
    }
    // toSortedMap: String's natural order (UTF-16)
    let mut srcs: Vec<(&String, &HashMap<String, i32>)> = per_source.iter().collect();
    srcs.sort_by(|a, b| cmp_utf16(a.0, b.0));
    for (src, m) in srcs {
        sb.push_str(&format!("  {src}: {}\n", counts(m)));
    }
    sb.push_str("\nPer game (name | outcome | achievement | earned | date)\n");
    lines.sort_by(|a, b| cmp_utf16(a, b));
    for l in &lines {
        sb.push_str(l);
        sb.push('\n');
    }
    if !detail.is_empty() {
        sb.push_str("\nUnknown or low confidence: top candidates\n");
        for d in &detail {
            sb.push_str(d);
            sb.push('\n');
        }
    }
    Ok(sb)
}
