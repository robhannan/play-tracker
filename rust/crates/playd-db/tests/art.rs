//! The art, SteamGridDB and IGDB tables through a real database (WP16 R2d): `replay_art` applies pins and choices once,
//! automatic matching never overwrites the user's, `stamp_after` orders decisions, and the IGDB plan and details reads.
//! (Kotlin tests these through `ArtDecisionTest`'s in-memory tables and the SHIELD build; here the SQL itself runs.)

use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};

use playd_core::art::decision;
use playd_core::art::sgdb::{SgdbStored, SgdbWrite};
use playd_core::art::{ArtHint, ArtRole, ArtShape, ArtStatus};
use playd_core::goals::{GoalDecision, GoalDef, GoalGroup};
use playd_core::igdb::IgdbRef;
use playd_core::igdb::pin as igdb_pin;
use playd_core::igdb::run::IgdbWrite;
use playd_core::model::{GameKey, Kind, Observation};
use playd_core::prefs::{Pref, PrefDecision};
use playd_core::zone::Instant;
use playd_db::art::*;
use playd_db::rusqlite::params;
use playd_db::{Db, Error, query};

struct Scratch(PathBuf);

impl Scratch {
    fn new(name: &str) -> Scratch {
        static N: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "playd-db-art-{}-{}-{name}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Scratch(dir)
    }

    fn open(&self) -> Db {
        Db::open(self.0.join("play.db")).unwrap()
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn t0() -> Instant {
    Instant::parse("2026-12-16T10:00:00Z").unwrap()
}

fn ids() -> impl FnMut() -> String {
    let mut n = 0;
    move || {
        n += 1;
        format!("id{n}")
    }
}

fn sgdb_rows(db: &Db) -> Vec<(String, Option<i64>, String, String)> {
    db.query(
        "SELECT source_game_id, sgdb_id, how, status FROM sgdb_game ORDER BY source, source_game_id",
        &[],
    )
    .unwrap()
    .iter()
    .map(|r| {
        let id = (!r.is_null(1)).then(|| r.long(1));
        (
            r.string(0).unwrap(),
            id,
            r.string(2).unwrap_or_default(),
            r.string(3).unwrap(),
        )
    })
    .collect()
}

#[test]
fn replay_applies_pins_and_choices_once_and_marks_what_it_applied() {
    let s = Scratch::new("replay");
    let db = s.open();
    let psn = GameKey::new("psn", "PPSA1");
    let steam = GameKey::new("steam", "620");
    let xbox = GameKey::new("xbox", "T1");
    let mut id = ids();
    db.write(|tx| {
        // An old automatic image that a pin drops.
        tx.execute(
            "INSERT INTO art(source, source_game_id, role, origin, url, shape, status) VALUES('steam', '620', 'poster', 'sgdb', 'u', 'portrait', 'ok')",
            [],
        )?;
        let mut obs = decision::to_observations(&[psn.clone(), steam.clone()], false, Some(4242), t0(), &mut id);
        obs.extend(decision::to_observations(std::slice::from_ref(&xbox), true, None, Instant { second: t0().second + 60, nano: 0 }, &mut id));
        obs.extend(decision::to_observations(std::slice::from_ref(&steam), false, Some(99), Instant { second: t0().second + 120, nano: 0 }, &mut id));
        obs.extend(igdb_pin::to_observations(
            std::slice::from_ref(&psn),
            &IgdbRef::Slug("astro-bot".into()),
            Instant { second: t0().second + 180, nano: 0 },
            &mut id,
        ));
        insert_rows(tx, &obs)?;
        Ok::<_, Error>(())
    })
    .unwrap();
    assert_eq!(
        db.write(|tx| replay_art(tx, t0())).unwrap(),
        4,
        "psn, steam, xbox and the IGDB pin"
    );
    assert_eq!(
        sgdb_rows(&db),
        [
            ("PPSA1".into(), Some(4242), "user".into(), "ok".into()),
            ("620".into(), Some(99), "user".into(), "ok".into()),
            ("T1".into(), None, "user".into(), "cleared".into()),
        ]
    );
    assert!(
        db.query("SELECT 1 FROM art WHERE origin = 'sgdb'", &[])
            .unwrap()
            .is_empty(),
        "the pin dropped old images"
    );
    let igdb = db
        .query("SELECT source, igdb_id, name, how, status FROM igdb_game", &[])
        .unwrap();
    assert_eq!(igdb.len(), 1);
    assert_eq!(igdb[0].string(2).as_deref(), Some("astro-bot"));
    assert!(igdb[0].is_null(1));
    // Idempotent: nothing newer than the markers.
    assert_eq!(db.write(|tx| replay_art(tx, t0())).unwrap(), 0);
    let marker = db.read(|c| get_state(c, ART_APPLIED)).unwrap().unwrap();
    assert_eq!(marker.get("id").and_then(|v| v.as_i64()), Some(4));
    // Choosing SteamGridDB again puts a matched row back to ok and forgets one without a match.
    db.write(|tx| {
        store_art_choice(tx, t0(), |start| {
            decision::to_observations(std::slice::from_ref(&xbox), false, None, start, &mut id)
        })
    })
    .unwrap();
    assert!(sgdb_rows(&db).iter().all(|r| r.0 != "T1"));
}

#[test]
fn automatic_matching_never_overwrites_the_users_choice() {
    let s = Scratch::new("user");
    let db = s.open();
    let key = GameKey::new("steam", "620");
    let auto = |id: i64| SgdbWrite::Match {
        key: key.clone(),
        status: ArtStatus::Ok,
        sgdb_id: Some(id),
        name: Some("Portal 2".into()),
        how: "steam".into(),
        tries: 0,
        next_try: None,
        at: "2026-12-16T10:00:00Z".into(),
    };
    let poster = SgdbWrite::Art {
        key: key.clone(),
        role: ArtRole::Poster,
        status: ArtStatus::Ok,
        stored: Some(SgdbStored {
            url: "thumb".into(),
            shape: ArtShape::Portrait,
            width: 600,
            height: 900,
            full: None,
        }),
        tries: 0,
        next_try: None,
        at: "2026-12-16T10:00:00Z".into(),
    };
    db.write(|tx| commit_sgdb(tx, &[auto(17830), poster.clone()])).unwrap();
    let full = db.query("SELECT full_url FROM art WHERE origin = 'sgdb'", &[]).unwrap();
    assert_eq!(
        full[0].string(0).as_deref(),
        Some(""),
        "a poster with no full image settles as empty"
    );
    // A changed automatic match drops the old images.
    db.write(|tx| commit_sgdb(tx, &[auto(5)])).unwrap();
    assert!(db.query("SELECT 1 FROM art", &[]).unwrap().is_empty());
    db.write(|tx| pin_sgdb(tx, std::slice::from_ref(&key), 777, t0()).map(|_| ()))
        .unwrap();
    db.write(|tx| commit_sgdb(tx, &[auto(17830)])).unwrap();
    assert_eq!(sgdb_rows(&db), [("620".into(), Some(777), "user".into(), "ok".into())]);
    // A cleared row is not updated by a run either.
    db.write(|tx| set_art_choice(tx, std::slice::from_ref(&key), true, t0()).map(|_| ()))
        .unwrap();
    db.write(|tx| {
        commit_sgdb(
            tx,
            &[SgdbWrite::Match {
                key: key.clone(),
                status: ArtStatus::Ok,
                sgdb_id: Some(777),
                name: None,
                how: "user".into(),
                tries: 0,
                next_try: None,
                at: "x".into(),
            }],
        )
    })
    .unwrap();
    assert_eq!(sgdb_rows(&db)[0].3, "cleared");
    // IGDB: the same rule.
    let igdb = |how: &str, id: i64| IgdbWrite::Match {
        key: key.clone(),
        status: ArtStatus::Ok,
        igdb_id: Some(id),
        name: None,
        how: how.into(),
        tries: 0,
        next_try: None,
        at: "2026-12-16T10:00:00Z".into(),
    };
    db.write(|tx| pin_igdb(tx, std::slice::from_ref(&key), &IgdbRef::Id(72), t0()).map(|_| ()))
        .unwrap();
    db.write(|tx| commit_igdb(tx, &[igdb("exact", 1)])).unwrap();
    let r = db.query("SELECT igdb_id, how FROM igdb_game", &[]).unwrap();
    assert_eq!((r[0].long(0), r[0].string(1).as_deref()), (72, Some("user")));
}

#[test]
fn decisions_are_stamped_after_the_latest_one() {
    let s = Scratch::new("stamp");
    let db = s.open();
    let now = Instant {
        second: t0().second,
        nano: 500_000_000,
    };
    assert_eq!(db.read(|c| stamp_after(c, Kind::Goal, now)).unwrap(), now);
    let game = GameKey::new("steam", "1");
    let d = GoalDecision::SetList {
        game: game.clone(),
        goals: vec![GoalDef {
            id: "a".into(),
            name: "A".into(),
            group: GoalGroup::Story,
            icon: "star".into(),
            total: None,
        }],
    };
    let later = Instant {
        second: t0().second + 5,
        nano: 0,
    };
    db.write(|tx| insert_rows(tx, &[playd_core::goals::to_observation(&d, later, "g1")]).map(|_| ()))
        .unwrap();
    assert_eq!(
        db.read(|c| stamp_after(c, Kind::Goal, now)).unwrap(),
        Instant {
            second: later.second + 1,
            nano: 0
        },
        "a later stored decision pushes the new one after it"
    );
    assert_eq!(db.read(|c| stamp_after(c, Kind::Pref, now)).unwrap(), now, "per kind");
    let goals = db.read(goal_decisions).unwrap();
    assert_eq!(goals.len(), 1);
    assert_eq!(goals[0].decision, d);
    let p = PrefDecision::new(game, Pref::Rating, 4);
    db.write(|tx| {
        tx.execute(
            "INSERT INTO observations(source, kind, observed_at, payload, dedupe_key) VALUES('manual', 'pref', ?, 'not json', 'pref:bad')",
            params![later.iso()],
        )?;
        insert_rows(tx, &[playd_core::prefs::to_observation(&p, later, "p1")]).map(|_| ())
    })
    .unwrap();
    let prefs = db.read(pref_decisions).unwrap();
    assert_eq!(prefs.len(), 1, "an unreadable payload is skipped");
    assert_eq!(prefs[0].decision, p);
    // Inserting the same dedupe key twice stores it once.
    let again = playd_core::prefs::to_observation(&p, later, "p1");
    assert_eq!(
        db.write(|tx| insert_rows(tx, &[again.clone(), again])).unwrap(),
        IngestResult {
            stored: 0,
            duplicates: 2
        }
    );
}

#[test]
fn the_igdb_plan_reads_merged_games_and_their_details() {
    let s = Scratch::new("igdb");
    let db = s.open();
    db.write(|tx| {
        tx.execute_batch(
            "INSERT INTO games(id, name) VALUES(1, 'Portal 2'), (2, 'Astro Bot'), (3, 'No keys');
             INSERT INTO game_aliases(source, source_game_id, game_id, how) VALUES('steam', '620', 1, 'exact'), ('psn', 'PPSA1', 2, 'exact'), ('xbox', '1313671226', 2, 'exact');
             INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis) VALUES(1, 'pc', '2026-12-14', 10, 1, 'x'), (2, 'ps5', '2026-12-15', 10, 1, 'x');
             INSERT INTO igdb_meta(id, json, fetched_at, genres, released) VALUES(72, '{\"v\":3,\"n\":\"Portal 2\"}', '2026-12-10T00:00:00Z', 'Puzzle', '2011-04-18'),
                (5, '{\"v\":2,\"n\":\"Old\"}', '2026-12-10T00:00:00Z', NULL, NULL), (9, '{}', '2026-12-10T00:00:00Z', NULL, NULL);",
        )?;
        let psn = Observation {
            source: "psn".into(),
            kind: Kind::Total,
            observed_at: "2026-12-15T00:00:00Z".into(),
            source_game_id: Some("PPSA1".into()),
            title: Some("Astro Bot".into()),
            platform: Some("ps5".into()),
            payload: serde_json::from_str(r#"{"minutes":60,"concept_id":10002684}"#).unwrap(),
            dedupe_key: Some("t1".into()),
        };
        insert_rows(tx, &[psn])?;
        pin_igdb(tx, &[GameKey::new("steam", "620")], &IgdbRef::Id(72),t0())?;
        Ok::<_, Error>(())
    })
    .unwrap();
    let now = Instant::parse("2026-12-16T12:00:00Z").unwrap();
    let plan = db.read(|c| igdb_plan(c, now, &[5, 9, 5, 404])).unwrap();
    assert!(plan.pinned_details.is_empty(), "72's details are fresh");
    assert_eq!(
        plan.details,
        [5, 404],
        "an older VERSION counts as never fetched; a {{}} keeps its time"
    );
    assert_eq!(plan.psn.len(), 1);
    assert_eq!(plan.psn[0].psn_concept_id, Some(10002684));
    assert_eq!(plan.psn[0].xbox_title_id, Some(1313671226));
    assert_eq!(plan.psn[0].key, GameKey::new("psn", "PPSA1"));
    let briefs = db.read(igdb_briefs).unwrap();
    assert_eq!(briefs[&1].genres, ["Puzzle"]);
    assert_eq!(briefs[&1].released.as_deref(), Some("2011-04-18"));
    assert!(!briefs.contains_key(&2));
    assert_eq!(
        db.read(|c| igdb_meta_missing(c, &[404, 72, 9, 404, 7])).unwrap(),
        [404, 7]
    );
    assert_eq!(db.read(|c| played_briefs(c, &[72, 1])).unwrap().len(), 1);
    // SteamGridDB's view of the same games: the Steam app id, the best key.
    let tables = db.read(sgdb_tracked).unwrap();
    assert_eq!(tables.tracked.len(), 2);
    assert_eq!(tables.tracked[0].steam_app_id.as_deref(), Some("620"));
    assert_eq!(tables.tracked[1].key, GameKey::new("psn", "PPSA1"));
    assert_eq!(tables.tracked[1].last_played.as_deref(), Some("2026-12-15"));
    // Hints: an unchanged URL is not written again.
    let hint = ArtHint {
        source: "steam".into(),
        source_game_id: "620".into(),
        role: ArtRole::Poster,
        url: "https://cdn.cloudflare.steamstatic.com/a.jpg".into(),
        shape: ArtShape::Portrait,
    };
    db.write(|tx| upsert_art_hints(tx, std::slice::from_ref(&hint)))
        .unwrap();
    db.write(|tx| upsert_art_hints(tx, &[hint])).unwrap();
    assert_eq!(
        db.query("SELECT COUNT(*) FROM art WHERE origin = 'platform'", &[])
            .unwrap()[0]
            .long(0),
        1
    );
    assert!(db.read(|c| artwork_game(c, 1)).unwrap().is_none());
    let _ = query;
}
