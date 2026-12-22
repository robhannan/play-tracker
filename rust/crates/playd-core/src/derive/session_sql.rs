//! `core/derive/SessionSql.kt`: the SQL that keeps derive's rows of the `sessions` table (4.2) in step. Derive owns only the
//! rows of basis `exact`; WP8's `inferred` and `unknown_game` rows are not from derive's input, so a rebuild leaves them.

use super::SessionRow;

/// Clears derive's rows only.
pub const DELETE_DERIVED: &str = "DELETE FROM sessions WHERE basis = 'exact'";

/// What the report reads for its session list; `?` is the earliest start, a date or time.
pub const REPORT_SELECT: &str =
    "SELECT game_id, platform, start, end, basis FROM sessions WHERE game_id IS NOT NULL AND start >= ?";

/// Multi-row literal INSERTs of `rows`, `chunk` rows a statement.
pub fn inserts(rows: &[SessionRow], chunk: usize) -> Vec<String> {
    rows.chunks(chunk.max(1))
        .map(|part| {
            let mut sql = String::from("INSERT INTO sessions(game_id, platform, start, end, basis) VALUES ");
            for (i, s) in part.iter().enumerate() {
                if i > 0 {
                    sql.push(',');
                }
                sql.push_str(&format!(
                    "({},{},{},{},{})",
                    s.game_id,
                    quote(&s.platform),
                    quote(&s.start),
                    quote(&s.end),
                    quote(&s.basis)
                ));
            }
            sql
        })
        .collect()
}

/// The Kotlin default chunk.
pub const CHUNK: usize = 200;

/// An SQL string literal (`DatabaseUtils.sqlEscapeString`: single quotes doubled).
pub fn quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "''"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(game_id: i32, platform: &str, start: &str, end: &str) -> SessionRow {
        SessionRow {
            game_id,
            platform: platform.into(),
            start: start.into(),
            end: end.into(),
            basis: "exact".into(),
        }
    }

    #[test]
    fn quotes_are_escaped() {
        assert_eq!(quote("it's"), "'it''s'");
        assert_eq!(
            inserts(&[row(1, "mac", "a", "b"), row(2, "android", "c", "d")], CHUNK),
            [
                "INSERT INTO sessions(game_id, platform, start, end, basis) VALUES (1,'mac','a','b','exact'),(2,'android','c','d','exact')"
            ]
        );
        let five: Vec<SessionRow> = (0..5).map(|i| row(i, "mac", "a", "b")).collect();
        assert_eq!(inserts(&five, 2).len(), 3);
        assert!(inserts(&[], CHUNK).is_empty());
    }
}
