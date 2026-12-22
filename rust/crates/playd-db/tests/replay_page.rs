mod common;
use playd_core::ach::story_results;
use playd_core::report::{replay, replay_page};
use playd_core::zone::{Instant, Zone};
use playd_db::{report_queries, story::DbStoryStore};
use playd_golden::{assert_html, read_json};

#[test]
fn replay_matches_kotlin() {
    let ctx = read_json("pages/context.json");
    let (_scratch, db) = common::build("handmade");
    db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None))
        .unwrap();
    let zone = Zone::region(ctx["zone"].as_str().unwrap()).unwrap();
    let now = Instant::parse(ctx["now"].as_str().unwrap()).unwrap();
    let year = ctx["replay_year"].as_i64().unwrap() as i32;
    let input = db.read(|c| report_queries::load_replay(c, now, year, &zone)).unwrap();
    let stats = replay::compute(&input, &zone);
    assert_html("pages/replay.html", &replay_page::render(&stats, &input, &zone));
}

#[test]
fn status_reads_recent_tracked_rows_without_loading_the_library() {
    let (_scratch, db) = common::build("handmade");
    let zone = Zone::london();
    let now = Instant::parse("2026-12-18T21:00:00Z").unwrap();
    let data = db
        .read(|c| report_queries::load_status(c, now, &zone, &["steam", "psn"]))
        .unwrap();
    assert!(!data.games.is_empty() && !data.sources.is_empty());
    assert!(
        data.games
            .iter()
            .all(|g| g.keys.is_empty() && data.days.iter().any(|d| d.game_id == g.id))
    );
    assert!(data.days.iter().all(|d| d.date.as_str() >= "2026-12-07"));
    assert_eq!(
        data.days.len() as i32,
        db.query(
            "SELECT COUNT(*) FROM play_days WHERE basis <> 'import' AND date >= '2026-12-07'",
            &[]
        )
        .unwrap()[0]
            .int(0)
    );
    assert!(data.art.is_empty() && data.sessions.is_empty() && data.totals.is_empty());
}

#[test]
fn saved_art_keeps_retry_state_and_flags_posters_missing_a_full_url() {
    use playd_core::{art::ArtRole, report::want_to_play::WantToPlay};
    let scratch = common::Scratch::new("saved-art");
    let db = scratch.open();
    let entry = WantToPlay {
        igdb_id: Some(7),
        ..WantToPlay::new("Saved")
    };
    let load = || {
        db.read(|c| report_queries::saved_art(c, &entry, Some("https://store.steampowered.com/app/42/")))
            .unwrap()
    };
    assert!(load().0.match_.is_none());
    db.write(|tx| -> Result<(), playd_db::Error> {
        tx.execute_batch(
            "INSERT INTO sgdb_game(source,source_game_id,sgdb_id,name,tries) VALUES('start','7',10,'Saved',2);
INSERT INTO art(source,source_game_id,role,origin,url,shape,w,h,status,tries) VALUES
('start','7','poster','sgdb','https://cdn2.steamgriddb.com/grid/p.png','portrait',600,900,'ok',0),
('start','7','logo','sgdb','','landscape',0,0,'failed',3);",
        )?;
        Ok(())
    })
    .unwrap();
    let (work, art) = load();
    assert_eq!(work.steam_app_id.as_deref(), Some("42"));
    assert_eq!(work.match_.unwrap().tries, 2);
    assert!(work.roles[&ArtRole::Poster].needs_full);
    assert_eq!(work.roles[&ArtRole::Logo].tries, 3);
    assert_eq!(art.poster.unwrap().width, 600);
    assert!(art.logo.is_none());
}
