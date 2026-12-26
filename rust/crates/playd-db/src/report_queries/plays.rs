//! The reads of `GET /v1/plays` (`playd_core::report::plays`): the play days and closed sessions of a range, and the
//! names, keys, art and prefs of only the games played in it.
use super::*;
use playd_core::report::plays::{PlaysInput, Range};

pub fn load_plays(conn: &Connection, range: Range) -> Result<PlaysInput> {
    let (from, to) = (range.from.to_string(), range.to.to_string());
    let days: Vec<ReportDay> = query(
        conn,
        "SELECT game_id, platform, date, minutes, minutes_known, basis FROM play_days WHERE date >= ? AND date <= ?",
        &[&from, &to],
    )?
    .iter()
    .map(|r| ReportDay {
        game_id: r.int(0),
        platform: text(r, 1),
        date: text(r, 2),
        minutes: r.int(3),
        known: r.int(4) == 1,
        basis: text(r, 5),
    })
    .collect();
    let (after, before) = range.session_bounds();
    let sessions: Vec<ReportSession> = query(
        conn,
        "SELECT game_id, platform, start, end, basis FROM sessions \
         WHERE game_id IS NOT NULL AND end IS NOT NULL AND start >= ? AND start < ?",
        &[&after, &before],
    )?
    .iter()
    .map(|r| ReportSession {
        game_id: opt_int(r, 0),
        platform: text(r, 1),
        start: text(r, 2),
        end: r.string(3),
        basis: text(r, 4),
    })
    .collect();
    // Only the games with play in the range (a session's own day is checked by the caller).
    let ids: BTreeSet<i32> = days.iter().map(|d| d.game_id).collect();
    if ids.is_empty() {
        return Ok(PlaysInput {
            sessions,
            ..PlaysInput::default()
        });
    }
    let mut games: Vec<ReportGame> = Vec::new();
    let mut keys: HashMap<i32, Vec<ReportKey>> = HashMap::new();
    let list: Vec<String> = ids.iter().map(i32::to_string).collect();
    let list = list.join(",");
    for r in query(
        conn,
        &format!(
            "SELECT game_id, source, source_game_id, how FROM game_aliases WHERE game_id IN ({list}) \
             ORDER BY game_id, source, source_game_id"
        ),
        &[],
    )? {
        keys.entry(r.int(0))
            .or_default()
            .push(ReportKey::new(&text(&r, 1), &text(&r, 2), &text(&r, 3)));
    }
    for r in query(
        conn,
        &format!("SELECT id, name FROM games WHERE id IN ({list}) ORDER BY id"),
        &[],
    )? {
        let id = r.int(0);
        games.push(ReportGame::new(id, &text(&r, 1), keys.remove(&id).unwrap_or_default()));
    }
    let picks = image_choices(conn)?;
    // A few games are read one by one; past that, one read of all the art is cheaper than many small ones.
    let art = if games.len() > 16 {
        let mut all = load_art(conn, None, &picks)?;
        all.retain(|id, _| ids.contains(id));
        all
    } else {
        let mut art = BTreeMap::new();
        for g in &games {
            art.extend(load_art(conn, Some(g.id), &picks)?);
        }
        art
    };
    let by_key = prefs_by_key(conn)?;
    let prefs = games
        .iter()
        .filter_map(|g| {
            let decisions: Vec<StoredPref> = g
                .keys
                .iter()
                .flat_map(|k| by_key.get(&k.key_ref()).cloned().unwrap_or_default())
                .collect();
            (!decisions.is_empty()).then(|| (g.id, prefs::current(&decisions)))
        })
        .collect();
    Ok(PlaysInput {
        games,
        days,
        sessions,
        seen_at: load_seen_at(conn, &range.from.plus_days(-1).to_string())?,
        art,
        prefs,
    })
}
