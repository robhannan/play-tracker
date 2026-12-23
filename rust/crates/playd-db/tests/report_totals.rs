//! A game's totals as the Library reads them: imported days (the 3DS's history) aren't tracked time, but their last day
//! is the game's last play, so "last played" sorts it where "first played" does.
mod common;

use playd_core::zone::{Instant, Zone};
use playd_db::{Error, report_queries};

#[test]
fn imported_days_set_last_played_but_not_tracked_time() {
    let (_scratch, db) = common::build("handmade");
    db.write(|tx| {
        tx.execute_batch(
            "INSERT INTO games(id, name) VALUES(9001, 'Pilotwings Resort');
             INSERT INTO lifetime_totals(game_id, platform, minutes, first_played, as_of, at_least)
                VALUES(9001, 'nintendo3ds', 95, '2026-03-01T00:00:00Z', '2026-12-20T12:00:00Z', 0);
             INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis)
                VALUES(9001, 'nintendo3ds', '2026-03-01', 45, 1, 'import'), (9001, 'nintendo3ds', '2026-12-20', 50, 1, 'import');",
        )?;
        Ok::<_, Error>(())
    })
    .unwrap();
    let zone = Zone::region("Europe/London").unwrap();
    let now = Instant::parse("2026-12-23T12:00:00Z").unwrap();
    let data = db
        .read(|c| -> Result<_, Error> { report_queries::load(c, now, &zone, &[]) })
        .unwrap();
    let t = data
        .totals
        .iter()
        .find(|t| t.game_id == 9001)
        .expect("the 3DS game's total");
    assert_eq!(t.last_played.as_deref(), Some("2026-12-20"));
    assert_eq!(t.first_played.as_deref(), Some("2026-03-01T00:00:00Z"));
    assert_eq!(t.lifetime_minutes, Some(95));
    assert_eq!(
        (t.tracked_minutes, t.tracked_days, t.tracked_since.as_deref()),
        (0, 0, None)
    );
}
