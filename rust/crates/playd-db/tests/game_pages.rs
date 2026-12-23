//! Render the eight game routes from the rebuilt handmade database, including stored story answers.
mod common;
use playd_core::{
    ach::story_results,
    report::{game_key, game_page},
    zone::{Instant, Zone},
};
use playd_db::{report_queries, story::DbStoryStore};
use playd_golden::{assert_html, read_json};

#[test]
fn game_pages_match_kotlin() {
    let ctx = read_json("pages/context.json");
    let (_scratch, db) = common::build("handmade");
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))
        .unwrap();
    let now = Instant::parse(ctx["now"].as_str().unwrap()).unwrap();
    let zone = Zone::region(ctx["zone"].as_str().unwrap()).unwrap();
    let mut count = 0;
    for (file, page) in ctx["pages"].as_object().unwrap() {
        if !file.starts_with("game-") {
            continue;
        }
        let key = game_key::parse_path(page["route"].as_str().unwrap()).unwrap();
        assert_eq!(key.source, page["key"]["source"]);
        assert_eq!(key.source_game_id, page["key"]["source_game_id"]);
        let detail = db.read(|c| report_queries::load_game(c, now, &key)).unwrap().unwrap();
        let html = game_page::render(&detail, ctx["csrf"].as_str().unwrap(), &zone);
        assert_html(&format!("pages/{file}"), &html);
        count += 1;
    }
    assert_eq!(count, 8);
}

#[test]
fn aliases_follow_regrouping_and_only_the_newest_200_sessions_are_loaded() {
    use playd_core::model::GameKey;
    let scratch = common::Scratch::new("game-aliases");
    let db = scratch.open();
    let now = Instant::parse("2026-12-18T21:00:00Z").unwrap();
    let key = GameKey::new("mac", "example");
    let load = || db.read(|c| report_queries::load_game(c, now, &key)).unwrap();
    assert!(load().is_none());
    db.write(|tx| -> playd_db::Result<()> {
        tx.execute_batch(
            "INSERT INTO games VALUES(1,'Merged'),(2,'Separate');
             INSERT INTO game_aliases VALUES('mac','example',1,'user'),('steam','1',1,'user');
             WITH RECURSIVE n(i) AS (VALUES(0) UNION ALL SELECT i+1 FROM n WHERE i<204)
             INSERT INTO sessions(game_id,platform,start,basis)
             SELECT 1,'mac',strftime('%Y-%m-%dT%H:%M:%SZ','2026-12-01',i||' minutes'),'exact' FROM n;",
        )?;
        Ok(())
    })
    .unwrap();
    let d = load().unwrap();
    assert_eq!(d.game.name, "Merged");
    assert_eq!(d.game.keys.len(), 2);
    assert_eq!(d.session_count, 205);
    assert_eq!(d.sessions.len(), 200);
    assert_eq!(d.sessions[0].start, "2026-12-01T03:24:00Z");
    assert_eq!(d.sessions[199].start, "2026-12-01T00:05:00Z");
    db.write(|tx| -> playd_db::Result<()> {
        tx.execute("UPDATE game_aliases SET game_id=2 WHERE source='mac'", [])?;
        Ok(())
    })
    .unwrap();
    let d = load().unwrap();
    assert_eq!(d.game.name, "Separate");
    assert!(d.sessions.is_empty());
}

#[test]
fn igdb_uses_the_pin_and_links_related_games_only_once_outside_the_current_game() {
    use playd_core::model::GameKey;
    let scratch = common::Scratch::new("game-igdb");
    let db = scratch.open();
    db.write(|tx| -> playd_db::Result<()> {
        tx.execute_batch(
            r#"INSERT INTO games VALUES (1,'Main'), (2,'Related'), (3,'Unmatched');
               INSERT INTO game_aliases VALUES
                 ('steam','1',1,'user'), ('psn','A',1,'user'), ('steam','2',2,'exact'),
                 ('psn','B',2,'exact'), ('steam','3',3,'exact');
               INSERT INTO igdb_game(source,source_game_id,igdb_id,how,status) VALUES
                 ('steam','1',11,'steam','ok'), ('psn','A',12,'user','ok'), ('steam','2',22,'steam','ok'),
                 ('psn','B',22,'psn','ok'), ('steam','3',33,'failed','failed');
               INSERT INTO igdb_meta(id,json,fetched_at) VALUES
                 (12,'{"n":"Pinned","sim":[[22,"Related"],[33,"Unmatched"]],"dlc":[[11,"This game"]]}','');"#,
        )?;
        Ok(())
    })
    .unwrap();
    let d = db.read(|c| report_queries::igdb_detail(c, 1)).unwrap().unwrap();
    assert_eq!(d.selected.unwrap().igdb_id, Some(12));
    assert_eq!(d.info.unwrap().name, "Pinned");
    assert_eq!(d.matches.len(), 2);
    assert_eq!(d.library.len(), 1);
    assert_eq!(d.library[&22], GameKey::new("psn", "B"));
    let saved = db.read(|c| report_queries::saved_igdb_detail(c, 12)).unwrap();
    assert_eq!(saved.library[&11], GameKey::new("steam", "1"));
    assert!(saved.selected.is_none());
}

#[test]
fn merge_candidates_are_the_other_games_by_their_first_key() {
    use playd_core::model::GameKey;
    let scratch = common::Scratch::new("merge-candidates");
    let db = scratch.open();
    db.write(|tx| -> playd_db::Result<()> {
        tx.execute_batch(
            "INSERT INTO games VALUES(1,'This'),(2,'Other');
             INSERT INTO game_aliases VALUES('steam','1',1,'name'),('mac','this',1,'name'),('xbox','9',2,'auto'),('psn','2',2,'name');",
        )?;
        Ok(())
    })
    .unwrap();
    let choices = db
        .read(|c| report_queries::merge_candidates(c, &GameKey::new("steam", "1")))
        .unwrap();
    assert_eq!(choices.len(), 1);
    assert_eq!(
        (choices[0].name.as_str(), &choices[0].key),
        ("Other", &GameKey::new("psn", "2"))
    );
    assert!(!choices[0].played && choices[0].art.is_none());
}
