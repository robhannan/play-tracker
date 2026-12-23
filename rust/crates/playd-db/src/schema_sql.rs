// The schema's SQL, copied verbatim from the Kotlin `Db.kt` (`SCHEMA_V1`, `MIGRATION_V<n>_SQL`; removed after R8).
// The text is part of the contract: SQLite keeps each CREATE statement as written (and ALTER TABLE ADD COLUMN edits
// that text), so `sqlite_master` of a database the Kotlin code made matches only if these strings match byte for byte
// (rust/golden/schema/v19.sql). Do not reformat; add a migration for a change.

/// Version 1: the tables up to `source_state`.
pub(crate) const SCHEMA_V1: &[&str] = &[
    r#"CREATE TABLE observations (
              id          INTEGER PRIMARY KEY,
              source      TEXT NOT NULL,
              kind        TEXT NOT NULL,
              observed_at TEXT NOT NULL,
              source_game_id TEXT,
              title       TEXT,
              platform    TEXT,
              payload     TEXT NOT NULL,
              dedupe_key  TEXT UNIQUE
            )"#,
    r#"CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL)"#,
    r#"CREATE TABLE game_aliases (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
              how TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            )"#,
    r#"CREATE TABLE play_days (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
              minutes INTEGER NOT NULL,
              minutes_known INTEGER NOT NULL,
              basis TEXT NOT NULL,
              PRIMARY KEY (game_id, platform, date)
            )"#,
    r#"CREATE TABLE lifetime_totals (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL,
              PRIMARY KEY (game_id, platform)
            )"#,
    r#"CREATE TABLE sessions (
              id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
              basis TEXT NOT NULL
            )"#,
    r#"CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                               error TEXT, count INTEGER, cpu_ms INTEGER)"#,
    r#"CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL)"#,
];

/// The SQL of migrations 2 to 19, in order. Version 11 is Kotlin code (`Db.migrateV11`), not SQL: see `schema::create`.
pub(crate) const MIGRATIONS: &[(u32, &[&str])] = &[
    (
        2,
        &[
            r#"DELETE FROM observations WHERE source = 'fake'"#,
            r#"DELETE FROM observations WHERE kind = 'alias' AND dedupe_key LIKE 'wp7-debounce-test:%'"#,
            r#"DELETE FROM runs WHERE source = 'fake'"#,
            r#"DELETE FROM source_state WHERE source IN ('fake', 'derive')"#,
        ],
    ),
    (
        3,
        &[
            r#"ALTER TABLE runs ADD COLUMN rx_bytes INTEGER"#,
            r#"ALTER TABLE runs ADD COLUMN tx_bytes INTEGER"#,
        ],
    ),
    (
        4,
        &[
            r#"ALTER TABLE lifetime_totals ADD COLUMN at_least INTEGER NOT NULL DEFAULT 0"#,
            r#"DELETE FROM source_state WHERE source = 'derive'"#,
        ],
    ),
    (
        5,
        &[r#"CREATE TABLE IF NOT EXISTS art (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              url TEXT NOT NULL, shape TEXT NOT NULL,
              status TEXT NOT NULL DEFAULT 'pending',
              file TEXT, bytes INTEGER, w INTEGER, h INTEGER, fetched_at TEXT,
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT,
              PRIMARY KEY (source, source_game_id, role)
            )"#],
    ),
    (
        6,
        &[r#"CREATE TABLE IF NOT EXISTS achievements (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, total INTEGER, points_earned INTEGER, points_total INTEGER,
              completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT, detail_json TEXT,
              fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',
              PRIMARY KEY (source, source_game_id)
            )"#],
    ),
    (
        7,
        &[
            r#"CREATE TABLE art_v7 (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              origin TEXT NOT NULL DEFAULT 'platform',
              url TEXT NOT NULL DEFAULT '', shape TEXT NOT NULL DEFAULT 'square', w INTEGER, h INTEGER,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id, role, origin)
            )"#,
            r#"INSERT INTO art_v7(source, source_game_id, role, origin, url, shape, status) SELECT source, source_game_id, role, 'platform', url, shape, 'ok' FROM art"#,
            r#"DROP TABLE art"#,
            r#"ALTER TABLE art_v7 RENAME TO art"#,
            r#"DELETE FROM runs WHERE source = 'art'"#,
            r#"CREATE TABLE IF NOT EXISTS sgdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              sgdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            )"#,
        ],
    ),
    (
        8,
        &[r#"CREATE TABLE IF NOT EXISTS ach_dates (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, status TEXT NOT NULL,
              first_unlock TEXT, last_unlock TEXT, unlock_days INTEGER NOT NULL DEFAULT 0,
              fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            )"#],
    ),
    (9, &[r#"DELETE FROM ach_dates WHERE status = 'none'"#]),
    (
        10,
        &[
            r#"DELETE FROM observations WHERE source = 'mac' AND dedupe_key = 'acc-test-1'"#,
            r#"DELETE FROM source_state WHERE source = 'derive'"#,
        ],
    ),
    (11, &[]),
    (
        12,
        &[
            r#"CREATE TABLE IF NOT EXISTS igdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              igdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            )"#,
            r#"CREATE TABLE IF NOT EXISTS igdb_meta (
              id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL,
              genres TEXT, released TEXT
            )"#,
        ],
    ),
    (
        13,
        &[r#"CREATE TABLE IF NOT EXISTS ach_items (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, ach_id TEXT NOT NULL,
              name TEXT NOT NULL, description TEXT,
              earned INTEGER NOT NULL DEFAULT 0, earned_at TEXT, rarity REAL, hidden INTEGER NOT NULL DEFAULT 0,
              grp TEXT, fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id, ach_id)
            ) WITHOUT ROWID"#],
    ),
    (
        14,
        &[r#"CREATE TABLE IF NOT EXISTS story_result (
              game_id INTEGER PRIMARY KEY,
              state TEXT NOT NULL, confidence TEXT, manual INTEGER NOT NULL DEFAULT 0,
              ach_name TEXT, finished_at TEXT, members TEXT, why TEXT NOT NULL DEFAULT '', sig TEXT NOT NULL
            )"#],
    ),
    (
        15,
        &[
            r#"ALTER TABLE ach_items ADD COLUMN icon TEXT"#,
            r#"ALTER TABLE ach_items ADD COLUMN icon_locked TEXT"#,
        ],
    ),
    (16, &[r#"DELETE FROM source_state WHERE source = 'derive'"#]),
    (
        17,
        &[
            r#"ALTER TABLE igdb_meta ADD COLUMN cover_id TEXT"#,
            r#"UPDATE igdb_meta SET fetched_at = '' WHERE id IN (SELECT igdb_id FROM igdb_game WHERE source = 'android')"#,
            r#"DELETE FROM igdb_game WHERE source = 'android' AND how IS NOT 'user'"#,
        ],
    ),
    (
        18,
        &[r#"CREATE TABLE IF NOT EXISTS android_icons (package TEXT PRIMARY KEY, png BLOB NOT NULL) WITHOUT ROWID"#],
    ),
    (19, &[r#"ALTER TABLE art ADD COLUMN full_url TEXT"#]),
];
