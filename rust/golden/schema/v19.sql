-- The Kotlin home server's schema at Db.VERSION 19: sqlite_master of a database it made on an empty data directory.
-- Made by rust/golden/schema/make.sh (sqlite3 3.54.0 2026-04-09); do not edit by hand.

PRAGMA user_version = 19;
-- index sqlite_autoindex_ach_dates_1 on ach_dates
-- index sqlite_autoindex_achievements_1 on achievements
-- index sqlite_autoindex_art_1 on art
-- index sqlite_autoindex_game_aliases_1 on game_aliases
-- index sqlite_autoindex_igdb_game_1 on igdb_game
-- index sqlite_autoindex_lifetime_totals_1 on lifetime_totals
-- index sqlite_autoindex_observations_1 on observations
-- index sqlite_autoindex_play_days_1 on play_days
-- index sqlite_autoindex_sgdb_game_1 on sgdb_game
-- index sqlite_autoindex_source_state_1 on source_state
-- table ach_dates on ach_dates
CREATE TABLE ach_dates (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, status TEXT NOT NULL,
              first_unlock TEXT, last_unlock TEXT, unlock_days INTEGER NOT NULL DEFAULT 0,
              fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            );
-- table ach_items on ach_items
CREATE TABLE ach_items (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, ach_id TEXT NOT NULL,
              name TEXT NOT NULL, description TEXT,
              earned INTEGER NOT NULL DEFAULT 0, earned_at TEXT, rarity REAL, hidden INTEGER NOT NULL DEFAULT 0,
              grp TEXT, fetched_at TEXT NOT NULL, icon TEXT, icon_locked TEXT,
              PRIMARY KEY (source, source_game_id, ach_id)
            ) WITHOUT ROWID;
-- table achievements on achievements
CREATE TABLE achievements (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, total INTEGER, points_earned INTEGER, points_total INTEGER,
              completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT, detail_json TEXT,
              fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',
              PRIMARY KEY (source, source_game_id)
            );
-- table android_icons on android_icons
CREATE TABLE android_icons (package TEXT PRIMARY KEY, png BLOB NOT NULL) WITHOUT ROWID;
-- table art on art
CREATE TABLE "art" (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              origin TEXT NOT NULL DEFAULT 'platform',
              url TEXT NOT NULL DEFAULT '', shape TEXT NOT NULL DEFAULT 'square', w INTEGER, h INTEGER,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT, full_url TEXT,
              PRIMARY KEY (source, source_game_id, role, origin)
            );
-- table game_aliases on game_aliases
CREATE TABLE game_aliases (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
              how TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            );
-- table games on games
CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
-- table igdb_game on igdb_game
CREATE TABLE igdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              igdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            );
-- table igdb_meta on igdb_meta
CREATE TABLE igdb_meta (
              id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL,
              genres TEXT, released TEXT
            , cover_id TEXT);
-- table lifetime_totals on lifetime_totals
CREATE TABLE lifetime_totals (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL, at_least INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (game_id, platform)
            );
-- table observations on observations
CREATE TABLE observations (
              id          INTEGER PRIMARY KEY,
              source      TEXT NOT NULL,
              kind        TEXT NOT NULL,
              observed_at TEXT NOT NULL,
              source_game_id TEXT,
              title       TEXT,
              platform    TEXT,
              payload     TEXT NOT NULL,
              dedupe_key  TEXT UNIQUE
            );
-- table play_days on play_days
CREATE TABLE play_days (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
              minutes INTEGER NOT NULL,
              minutes_known INTEGER NOT NULL,
              basis TEXT NOT NULL,
              PRIMARY KEY (game_id, platform, date)
            );
-- table runs on runs
CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                               error TEXT, count INTEGER, cpu_ms INTEGER, rx_bytes INTEGER, tx_bytes INTEGER);
-- table sessions on sessions
CREATE TABLE sessions (
              id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
              basis TEXT NOT NULL
            );
-- table sgdb_game on sgdb_game
CREATE TABLE sgdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              sgdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            );
-- table source_state on source_state
CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL);
-- table story_result on story_result
CREATE TABLE story_result (
              game_id INTEGER PRIMARY KEY,
              state TEXT NOT NULL, confidence TEXT, manual INTEGER NOT NULL DEFAULT 0,
              ach_name TEXT, finished_at TEXT, members TEXT, why TEXT NOT NULL DEFAULT '', sig TEXT NOT NULL
            );
