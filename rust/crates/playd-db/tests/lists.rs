//! The list decisions (WP16 R4d) on the handmade database: one transaction each, stamped after the latest decision of
//! their kind, with the caller's ids. The receiver suite compares the same writes with Kotlin's.
mod common;
use playd_core::{
    report::{
        continue_playing::ContinueChoice,
        played_choice::PlayedChoice,
        report_data::KeyRef,
        want_to_play::{Move, WantToPlay},
    },
    zone::Instant,
};
use playd_db::{
    Db,
    lists::{self, StoreError},
    report_queries,
};
use std::collections::HashSet;

fn now() -> Instant {
    Instant::parse("2026-12-18T21:00:00Z").unwrap()
}

fn ids() -> impl FnMut() -> String {
    let mut n = 0;
    move || {
        n += 1;
        format!("id-{n}")
    }
}

fn rows(db: &Db, kind: &str) -> Vec<(String, String)> {
    db.query(
        "SELECT observed_at, dedupe_key FROM observations WHERE kind = ? ORDER BY id",
        &[kind],
    )
    .unwrap()
    .iter()
    .map(|r| (r.string(0).unwrap(), r.string(1).unwrap()))
    .collect()
}

fn played(id: i64) -> PlayedChoice {
    PlayedChoice {
        igdb_id: id,
        title: format!("Game {id}"),
        played: true,
        cover_id: None,
        platforms: vec![],
    }
}

#[test]
fn continue_stores_every_key_of_the_game_and_the_next_decision_a_second_later() {
    let (_scratch, db) = common::build("handmade");
    let mut id = ids();
    let choice = ContinueChoice {
        game: KeyRef::new("psn", "PPSA90001_00"),
        drop: true,
    };
    db.write(|tx| lists::store_continue(tx, &choice, now(), &mut id))
        .unwrap();
    db.write(|tx| lists::store_continue(tx, &choice, now(), &mut id))
        .unwrap();
    let got = rows(&db, "drop");
    assert_eq!(got.len(), 6, "three keys, twice");
    assert!(got[..3].iter().all(|r| r.0 == "2026-12-18T21:00:00Z"));
    assert!(got[3..].iter().all(|r| r.0 == "2026-12-18T21:00:01Z"));
    assert_eq!(got[0].1, "drop:id-1");
    let dropped = db.read(report_queries::dropped_keys).unwrap();
    assert!(dropped.contains_key(&KeyRef::new("steam", "900001")));

    let unknown = ContinueChoice {
        game: KeyRef::new("steam", "999"),
        drop: true,
    };
    let err = db
        .write(|tx| lists::store_continue(tx, &unknown, now(), &mut id))
        .unwrap_err();
    assert!(matches!(err, StoreError::Invalid(e) if e.0 == "unknown game key"));
    assert_eq!(rows(&db, "drop").len(), 6);
}

#[test]
fn played_many_skips_played_and_repeated_games_and_adds_completions_after_them() {
    let (_scratch, db) = common::build("handmade");
    let mut id = ids();
    db.write(|tx| lists::store_played(tx, &played(1), now(), &mut id))
        .unwrap();
    let choices = [
        played(1),
        played(2),
        PlayedChoice {
            title: "Again".into(),
            ..played(2)
        },
        played(3),
    ];
    let completed = HashSet::from([1, 2]);
    let n = db
        .write(|tx| lists::store_played_many(tx, &choices, &completed, now(), &mut id))
        .unwrap();
    assert_eq!(n, 2);
    let got = rows(&db, "played");
    assert_eq!(
        got,
        [
            ("2026-12-18T21:00:00Z".into(), "played:id-1".into()),
            ("2026-12-18T21:00:01Z".into(), "played:id-2".into()),
            ("2026-12-18T21:00:01Z".into(), "played:id-3".into()),
        ]
    );
    let story = db
        .query(
            "SELECT dedupe_key, payload FROM observations WHERE kind = 'story' AND dedupe_key LIKE 'story:id-%'",
            &[],
        )
        .unwrap();
    assert_eq!(story.len(), 1, "only the new completed game");
    assert_eq!(story[0].string(0).unwrap(), "story:id-4");
    assert!(story[0].string(1).unwrap().contains(r#""source_game_id":"2""#));
    let titles: Vec<String> = db
        .read(report_queries::played_games)
        .unwrap()
        .into_iter()
        .map(|e| e.1.title)
        .collect();
    assert_eq!(titles, ["Game 1", "Game 2", "Game 3"]);
}

#[test]
fn a_refused_move_takes_its_id_and_stores_nothing() {
    let (_scratch, db) = common::build("handmade");
    let mut id = ids();
    let want = |t: &str, n: i64| WantToPlay {
        igdb_id: Some(n),
        ..WantToPlay::new(t)
    };
    db.write(|tx| lists::store_want(tx, &want("A", 10), now(), &mut id))
        .unwrap();
    db.write(|tx| lists::store_want(tx, &want("B", 11), now(), &mut id))
        .unwrap();
    let refused = Move {
        move_: "12".into(),
        before: None,
    };
    let err = db
        .write(|tx| lists::move_want(tx, &refused, now(), &mut id))
        .unwrap_err();
    assert!(matches!(err, StoreError::Invalid(e) if e.0 == "List changed. Refresh and try again."));
    let ok = Move {
        move_: "11".into(),
        before: Some("10".into()),
    };
    db.write(|tx| lists::move_want(tx, &ok, now(), &mut id)).unwrap();
    let got = rows(&db, "want");
    assert_eq!(got.len(), 3);
    assert_eq!(got[2], ("2026-12-18T21:00:02Z".into(), "want:id-4".into()));
    let order: Vec<Option<i64>> = db
        .read(report_queries::wanted_games)
        .unwrap()
        .iter()
        .map(|w| w.igdb_id)
        .collect();
    assert_eq!(order.len(), 2);
}

#[test]
fn discover_reads_platforms_names_and_no_tastes_without_ratings() {
    let (_scratch, db) = common::build("handmade");
    let platforms = db.read(lists::platforms).unwrap();
    assert!(platforms.contains(&6) && platforms.contains(&167), "{platforms:?}");
    let (ids, names) = db.read(lists::matched_ids_and_names).unwrap();
    assert!(ids.is_empty());
    assert!(names.contains("lantern keep"));
    let unmatched = db
        .read(|c| lists::unmatched_games(c, &HashSet::from(["lantern keep".to_string()])))
        .unwrap();
    assert_eq!(unmatched.len(), 1);
    // No IGDB match or played game has details yet, so ratings say nothing.
    assert!(db.read(lists::tastes).unwrap().is_empty());
}
