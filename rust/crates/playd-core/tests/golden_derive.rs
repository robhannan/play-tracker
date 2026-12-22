//! Derive against the golden corpus (WP16 R2a): `rust/golden/derive/{synthetic,handmade}`, the Kotlin server's derived tables
//! for the same observations. `story_result` is not derive's (R2's achievements and story port compares it).

use playd_core::derive::{self, DeriveResult, KINDS};
use playd_core::model::Observation;
use playd_core::zone::Zone;
use playd_golden::{Row, TableRules, Value, assert_table, read_jsonl};

/// The observations as derive reads them from the database (`Db.readDeriveInput`): only derive's kinds, in id order (file
/// order), an empty id, title or platform as null, no dedupe key.
fn input(set: &str) -> Vec<Observation> {
    read_jsonl(&format!("derive/{set}/observations.jsonl"))
        .iter()
        .map(|r| Observation::from_json(r).unwrap_or_else(|e| panic!("{set}: {e}")))
        .filter(|o| KINDS.contains(&o.kind))
        .map(|mut o| {
            for f in [&mut o.source_game_id, &mut o.title, &mut o.platform] {
                if f.as_deref() == Some("") {
                    *f = None;
                }
            }
            o.dedupe_key = None;
            o
        })
        .collect()
}

fn row(pairs: Vec<(&str, Value)>) -> Row {
    pairs.into_iter().map(|(k, v)| (k.to_string(), v)).collect()
}

fn opt(v: &Option<String>) -> Value {
    v.clone().map_or(Value::Null, Value::String)
}

/// The rows as `Db.replaceDerived` writes them (`sessions.id` 1, 2, … in insert order, on a fresh table).
pub fn tables(r: &DeriveResult) -> Vec<(&'static str, Vec<Row>)> {
    vec![
        (
            "games",
            r.games
                .iter()
                .map(|g| row(vec![("id", g.id.into()), ("name", g.name.clone().into())]))
                .collect(),
        ),
        (
            "game_aliases",
            r.aliases
                .iter()
                .map(|a| {
                    row(vec![
                        ("source", a.source.clone().into()),
                        ("source_game_id", a.source_game_id.clone().into()),
                        ("game_id", a.game_id.into()),
                        ("how", a.how.clone().into()),
                    ])
                })
                .collect(),
        ),
        (
            "play_days",
            r.play_days
                .iter()
                .map(|d| {
                    row(vec![
                        ("game_id", d.game_id.into()),
                        ("platform", d.platform.clone().into()),
                        ("date", d.date.clone().into()),
                        ("minutes", d.minutes.into()),
                        ("minutes_known", i32::from(d.minutes_known).into()),
                        ("basis", d.basis.clone().into()),
                    ])
                })
                .collect(),
        ),
        (
            "lifetime_totals",
            r.lifetime
                .iter()
                .map(|l| {
                    row(vec![
                        ("game_id", l.game_id.into()),
                        ("platform", l.platform.clone().into()),
                        ("minutes", l.minutes.map_or(Value::Null, Value::from)),
                        ("first_played", opt(&l.first_played)),
                        ("as_of", l.as_of.clone().into()),
                        ("at_least", i32::from(l.at_least).into()),
                    ])
                })
                .collect(),
        ),
        (
            "sessions",
            r.sessions
                .iter()
                .enumerate()
                .map(|(i, s)| {
                    row(vec![
                        ("id", (i as i64 + 1).into()),
                        ("game_id", s.game_id.into()),
                        ("platform", s.platform.clone().into()),
                        ("start", s.start.clone().into()),
                        ("end", s.end.clone().into()),
                        ("basis", s.basis.clone().into()),
                    ])
                })
                .collect(),
        ),
    ]
}

fn key(table: &str) -> &'static [&'static str] {
    match table {
        "games" => &["id"],
        "game_aliases" => &["source", "source_game_id"],
        "play_days" => &["game_id", "platform", "date"],
        "lifetime_totals" => &["game_id", "platform"],
        _ => &["id"],
    }
}

fn check(set: &str) {
    let obs = input(set);
    let mut logs = Vec::new();
    let r = derive::run(&obs, &mut |l| logs.push(l.to_string()), &Zone::london());
    for (table, rows) in tables(&r) {
        assert_table(
            &format!("derive/{set}/{table}.jsonl"),
            &rows,
            &TableRules {
                key: key(table),
                ..Default::default()
            },
        );
    }
    // Rebuilding in another order gives the same tables.
    let mut reversed = obs.clone();
    reversed.reverse();
    let again = derive::run(&reversed, &mut |_| {}, &Zone::london());
    assert_eq!(again.games, r.games);
    assert_eq!(again.aliases, r.aliases);
    assert_eq!(again.sessions, r.sessions);
}

#[test]
fn synthetic_matches_the_kotlin_tables() {
    check("synthetic");
}

#[test]
fn handmade_matches_the_kotlin_tables() {
    check("handmade");
}
