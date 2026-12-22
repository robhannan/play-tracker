//! The story recompute through a real database (WP16 R2c): the golden observations and seed rows go into a fresh file,
//! derive runs as the server runs it, then `StoryResults.recompute` with no time budget, and `story_result` must match
//! the Kotlin server's row for row, `sig` included (`rust/golden/derive/{synthetic,handmade}/story_result.jsonl`).

mod common;

use std::collections::BTreeSet;

use common::{build, select};

use playd_core::ach::story_results::{self, StoryState};
use playd_db::story::{self, DbStoryStore};
use playd_db::{Db, Error};
use playd_golden::{TableRules, assert_table};

fn recompute(db: &Db) -> story_results::StoryStats {
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))
        .unwrap()
}

fn check(set: &str) {
    let (_scratch, db) = build(set);
    let first = recompute(&db);
    assert_eq!(first.computed, first.games, "every game classified");
    let again = recompute(&db);
    assert_eq!(
        (again.stale, again.computed),
        (0, 0),
        "a second recompute finds nothing changed: the signatures were stored"
    );
    let rows = db
        .read(|c| -> Result<_, Error> { Ok(select(c, "story_result")) })
        .unwrap();
    assert_table(
        &format!("derive/{set}/story_result.jsonl"),
        &rows,
        &TableRules {
            json_columns: &["members"],
            key: &["game_id"],
        },
    );
}

#[test]
fn synthetic_story_results_match_the_kotlin_table() {
    check("synthetic");
}

#[test]
fn handmade_story_results_match_the_kotlin_table() {
    check("handmade");
}

#[test]
fn a_stored_result_reads_back_and_a_removed_game_is_dropped() {
    let (_scratch, db) = build("handmade");
    recompute(&db);
    let ids: BTreeSet<i32> = db
        .read(|c| -> Result<_, Error> { Ok(select(c, "story_result")) })
        .unwrap()
        .iter()
        .map(|r| r["game_id"].as_i64().unwrap() as i32)
        .collect();
    for id in &ids {
        let r = db.read(|c| story::result(c, *id)).unwrap().unwrap();
        assert!(!r.why.is_empty());
    }
    let manual = db.read(|c| story::result(c, 1)).unwrap().unwrap();
    assert_eq!(
        (manual.state, manual.manual, manual.finished_at.as_deref()),
        (StoryState::Finished, true, Some("2026-12-09"))
    );
    assert!(db.read(|c| story::result(c, 99_999)).unwrap().is_none());
    db.write(|tx| -> Result<(), Error> {
        tx.execute(
            "INSERT INTO story_result(game_id, state, manual, why, sig) VALUES(99999, 'unknown', 0, 'x', 's')",
            [],
        )?;
        Ok(())
    })
    .unwrap();
    let s = recompute(&db);
    assert_eq!((s.removed, s.computed), (1, 0));
    assert!(db.read(|c| story::result(c, 99_999)).unwrap().is_none());
}

#[test]
fn a_hand_finish_on_a_played_page_carries_over_to_the_matched_library_game() {
    let (_scratch, db) = build("handmade");
    recompute(&db);
    // Example Quest (steam 480) matched to IGDB 7; a "finished" on the played page for 7.
    db.write(|tx| -> Result<(), Error> {
        tx.execute(
            "INSERT INTO igdb_meta(id, json, fetched_at) VALUES(7, '{\"id\":7,\"name\":\"Example Quest\"}', '2026-12-18T20:00:00Z')",
            [],
        )?;
        tx.execute(
            "INSERT INTO igdb_game(source, source_game_id, igdb_id, status, how, checked_at) \
             VALUES('steam', '480', 7, 'ok', 'auto', '2026-12-18T20:00:00Z')",
            [],
        )?;
        tx.execute(
            "INSERT INTO observations(source, kind, observed_at, payload, dedupe_key) VALUES('manual', 'story', '2026-12-19T10:00:00Z', \
             '{\"game\":{\"source\":\"played\",\"source_game_id\":\"7\"},\"action\":\"finished\",\"date\":\"2026-12-18\"}', 'story:p7')",
            [],
        )?;
        Ok(())
    })
    .unwrap();
    let game = db
        .query(
            "SELECT game_id FROM game_aliases WHERE source = 'steam' AND source_game_id = '480'",
            &[],
        )
        .unwrap()[0]
        .int(0);
    let before = db.read(|c| story::result(c, game)).unwrap().unwrap();
    assert!(!before.manual);
    db.write(|tx| {
        story_results::recompute(
            &mut DbStoryStore::with_played(tx, BTreeSet::from([7])),
            &mut || 0,
            None,
            None,
        )
    })
    .unwrap();
    let after = db.read(|c| story::result(c, game)).unwrap().unwrap();
    assert_eq!(
        (after.state, after.manual, after.finished_at.as_deref()),
        (StoryState::Finished, true, Some("2026-12-18"))
    );
    // Not marked played: nothing carries over.
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))
        .unwrap();
    assert!(!db.read(|c| story::result(c, game)).unwrap().unwrap().manual);
}
