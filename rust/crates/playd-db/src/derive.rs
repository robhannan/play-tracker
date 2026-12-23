//! Derive's reads and writes from `Db.kt` (WP16 R2a): [`read_derive_input`] (`Db.readDeriveInput`), [`replace_derived`]
//! (`Db.replaceDerived`), [`signature`] and [`derived_signature`] (`Db.signature`, `Db.derivedSignature`). The derive
//! rules themselves are `playd_core::derive`.

use playd_core::derive::{DeriveResult, KINDS, session_sql};
use playd_core::json::{JsonObject, OrgJson, org_json_string};
use playd_core::model::{Kind, Observation};
use rusqlite::{Connection, params};
use serde_json::Value;

use crate::{Result, Tx, query};

/// `'total','daily','session','alias','visibility'`.
fn kinds_sql(kinds: &[Kind]) -> String {
    kinds
        .iter()
        .map(|k| format!("'{}'", k.wire()))
        .collect::<Vec<_>>()
        .join(",")
}

/// The observations derive needs (totals, dailies, sessions, alias and visibility decisions), in id order. As the Kotlin
/// code reads them: one text a row with the fields joined by U+001F, an empty id, title or platform read as null, no
/// dedupe key, and a row whose kind is unknown or whose payload is not a JSON object skipped.
pub fn read_derive_input(conn: &Connection) -> Result<Vec<Observation>> {
    read_kinds(conn, &kinds_sql(&KINDS))
}

/// `Db.visibilityDecisions`: every `visibility` observation, read as [`read_derive_input`] reads.
pub fn visibility_decisions(conn: &Connection) -> Result<Vec<Observation>> {
    read_kinds(conn, "'visibility'")
}

pub(crate) fn read_kinds(conn: &Connection, kinds_sql: &str) -> Result<Vec<Observation>> {
    let sql = format!(
        "SELECT source||char(31)||kind||char(31)||observed_at||char(31)||ifnull(source_game_id,'')||char(31)||ifnull(title,'')||char(31)||ifnull(platform,'')||char(31)||payload \
         FROM observations WHERE kind IN ({kinds_sql}) ORDER BY id"
    );
    let mut out = Vec::new();
    for r in query(conn, &sql, &[])? {
        let Some(row) = r.string(0) else { continue };
        // The first six separators split the fields, so a separator inside a field shifts the rest, as in Kotlin.
        let fields: Vec<&str> = row.splitn(7, '\u{1f}').collect();
        if fields.len() < 7 {
            continue;
        }
        let Some(kind) = Kind::parse(fields[1]) else { continue };
        let Ok(Value::Object(payload)) = serde_json::from_str::<Value>(fields[6]) else {
            continue;
        };
        let opt = |s: &str| (!s.is_empty()).then(|| s.to_string());
        out.push(Observation {
            source: fields[0].to_string(),
            kind,
            observed_at: fields[2].to_string(),
            source_game_id: opt(fields[3]),
            title: opt(fields[4]),
            platform: opt(fields[5]),
            payload,
            dedupe_key: None,
        });
    }
    Ok(out)
}

/// `Db.signature`: the derive inputs' count and largest id (`v3:<count>:<max id>`; v3 = stale `last_played` dated by the snapshot, 2026-12-23), so a change rebuilds.
pub fn signature(conn: &Connection) -> Result<String> {
    let r = query(
        conn,
        &format!(
            "SELECT COUNT(*), COALESCE(MAX(id), 0) FROM observations WHERE kind IN ({})",
            kinds_sql(&KINDS)
        ),
        &[],
    )?;
    Ok(format!("v3:{}:{}", r[0].long(0), r[0].long(1)))
}

/// `Db.derivedSignature`: the signature the derived tables were built at (`source_state` row `derive`), `""` when its JSON
/// has none, `None` when there is no row or its JSON is not an object.
pub fn derived_signature(conn: &Connection) -> Result<Option<String>> {
    let rows = query(conn, "SELECT state FROM source_state WHERE source = 'derive'", &[])?;
    let Some(r) = rows.first() else { return Ok(None) };
    Ok(match serde_json::from_str::<Value>(&r.string(0).unwrap_or_default()) {
        Ok(Value::Object(o)) => Some(o.opt_string("sig")),
        _ => None,
    })
}

/// `Db.replaceDerived`: the derived tables replaced by `r` (only derive's own `exact` rows of `sessions`; WP8's stay) and
/// the signature stored, in the caller's transaction.
pub fn replace_derived(tx: &Tx, r: &DeriveResult, signature: &str) -> Result<()> {
    tx.nested(|tx| -> Result<()> {
        for t in ["games", "game_aliases", "play_days", "lifetime_totals"] {
            tx.execute(&format!("DELETE FROM {t}"), [])?;
        }
        tx.execute(session_sql::DELETE_DERIVED, [])?;
        {
            let mut st = tx.prepare("INSERT INTO games(id, name) VALUES(?, ?)")?;
            for g in &r.games {
                st.execute(params![g.id, g.name])?;
            }
            let mut st = tx.prepare("INSERT INTO game_aliases(source, source_game_id, game_id, how) VALUES(?, ?, ?, ?)")?;
            for a in &r.aliases {
                st.execute(params![a.source, a.source_game_id, a.game_id, a.how])?;
            }
        }
        // The big table goes in as multi-row literal statements, as in Kotlin.
        for chunk in r.play_days.chunks(200) {
            let mut sql = String::from("INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis) VALUES ");
            for (i, d) in chunk.iter().enumerate() {
                if i > 0 {
                    sql.push(',');
                }
                sql.push_str(&format!(
                    "({},{},{},{},{},{})",
                    d.game_id,
                    session_sql::quote(&d.platform),
                    session_sql::quote(&d.date),
                    d.minutes,
                    i32::from(d.minutes_known),
                    session_sql::quote(&d.basis)
                ));
            }
            tx.execute_batch(&sql)?;
        }
        {
            let mut st = tx.prepare(
                "INSERT INTO lifetime_totals(game_id, platform, minutes, first_played, as_of, at_least) VALUES(?, ?, ?, ?, ?, ?)",
            )?;
            for l in &r.lifetime {
                st.execute(params![l.game_id, l.platform, l.minutes, l.first_played, l.as_of, i32::from(l.at_least)])?;
            }
        }
        for sql in session_sql::inserts(&r.sessions, session_sql::CHUNK) {
            tx.execute_batch(&sql)?;
        }
        let mut state = JsonObject::new();
        state.insert("sig".into(), Value::String(signature.into()));
        tx.execute(
            "INSERT INTO source_state(source, state) VALUES('derive', ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
            params![org_json_string(&Value::Object(state))],
        )?;
        Ok(())
    })
}
