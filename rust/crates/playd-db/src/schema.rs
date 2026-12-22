//! The schema (PLAN.md 4.2) and its version: `Db.create`, `Db.upgrade` and `JdbcOpener.migrate` of the Kotlin code.

use rusqlite::Connection;

use crate::schema_sql::{MIGRATIONS, SCHEMA_V1};
use crate::{Error, Result};

/// The schema version (`Db.VERSION`), kept in SQLite's `user_version`.
pub const VERSION: u32 = 19;

/// What opening a database at `found` means for this build.
pub(crate) enum Plan {
    /// `user_version` 0: a new database, made by [`create`].
    Create,
    /// Already at [`VERSION`].
    Ready,
}

/// The Kotlin opener's rule, except for older versions: the Rust server starts from version 19 (decision in PLAN.md
/// section 8, "WP16 · R1"), so a database at 1 to 18 is refused and the Kotlin image upgrades it, as it always has.
pub(crate) fn plan(found: u32) -> Result<Plan> {
    match found {
        0 => Ok(Plan::Create),
        VERSION => Ok(Plan::Ready),
        v if v > VERSION => Err(Error::TooNew { found: v }),
        v => Err(Error::TooOld { found: v }),
    }
}

/// A new database at [`VERSION`]: version 1, then every migration, exactly as `Db.create` runs them, so `sqlite_master`
/// holds the same text as a database the Kotlin code made (ALTER TABLE ADD COLUMN rewrites the stored CREATE statement,
/// so the end state can't be written as one CREATE per table). The caller's transaction holds it and sets `user_version`.
///
/// Version 11 is Kotlin code (`Db.migrateV11`): it turns `sgdb_game` rows the user decided into `art` observations. On a
/// new database there are none, so it does nothing; this checks that rather than assuming it.
pub(crate) fn create(conn: &Connection) -> Result<()> {
    for sql in SCHEMA_V1 {
        conn.execute_batch(sql)?;
    }
    for (version, statements) in MIGRATIONS {
        if *version == 11 {
            let decided: i64 = conn.query_row(
                "SELECT COUNT(*) FROM sgdb_game WHERE how = 'user' OR status = 'cleared'",
                [],
                |r| r.get(0),
            )?;
            if decided != 0 {
                return Err(Error::Schema(
                    "version 11 needs the Kotlin image: sgdb_game has decided rows".into(),
                ));
            }
        }
        for sql in *statements {
            conn.execute_batch(sql)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn migrations_run_in_order_to_the_version() {
        let versions: Vec<u32> = MIGRATIONS.iter().map(|(v, _)| *v).collect();
        assert_eq!(versions, (2..=VERSION).collect::<Vec<_>>());
    }

    #[test]
    fn plan_follows_the_kotlin_opener_and_refuses_older_versions() {
        assert!(matches!(plan(0), Ok(Plan::Create)));
        assert!(matches!(plan(VERSION), Ok(Plan::Ready)));
        assert!(matches!(plan(20), Err(Error::TooNew { found: 20 })));
        assert!(matches!(plan(18), Err(Error::TooOld { found: 18 })));
        assert!(matches!(plan(1), Err(Error::TooOld { found: 1 })));
    }

    #[test]
    fn the_refusal_says_how_to_upgrade() {
        let text = Error::TooOld { found: 18 }.to_string();
        assert!(text.contains("version 18"), "{text}");
        assert!(text.contains("start the Kotlin image once to upgrade"), "{text}");
    }
}
