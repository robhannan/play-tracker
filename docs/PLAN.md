# Playd: plan

A personal record of video game play across PS5, Switch 2, Xbox Series S, Mac and Steam Deck, kept in one place: what was
played, on which platform, on which day, for how long, and (where it can be known) when each session started and stopped.
Trakt does this for TV; nothing does it for games across all five platforms, so this repo builds it.

**Where it runs.** The user's Mac is off most of the day, so the always-on part runs on the NVIDIA SHIELD (Android TV
11, 4 cores, 3 GB RAM, set to stay awake while plugged in; reached with adb over the network at `<shield-ip>:5555`). It
must not noticeably affect the SHIELD: see the performance budget in section 3.

**Status (2026-12-17).** Built and running on the SHIELD: WP0 to WP5, WP7, WP9 to WP12 (see section 6 for what is left in each), plus
artwork, IGDB details, achievements and story completion (section 8). Open: WP6 (TV watcher), WP8 (console sessions), WP13 (TV card), WP14 (Android phone and Google Play Games achievements, planned 2026-12-17). Install and
day-to-day use are in `README.md`; this file is the design and the log.

This plan is written to be handed out in pieces. Each work package (WP) below says what it needs, what it must produce,
how to check it, and what it must not do. **Read section 3 (Shared rules) and section 4 (Contracts) before any WP**:
every package depends on them. Record findings and decisions in this file (your WP's part of section 8), not only in a
reply.

## Contents

1. Goal and non-goals
2. How it works
3. Shared rules (all WPs), including the SHIELD performance budget
4. Contracts: 4.1 repo layout, 4.2 data model (schema version 15), 4.3 source interface, 4.4 receiver API, 4.4a Doze allowlist and job schedule,
   4.5 secrets
5. Work packages (WP0 to WP17)
6. Order of work, and which packages are done or open
7. Decisions from the user
8. Findings (a log, one subsection per WP or feature; filled in by WPs)

---

## 1. Goal and non-goals

**Goal.** A daily diary of play, per game and platform, built automatically from the platforms' own records, plus exact
session times wherever a device can tell us when play started and stopped.

What the user should be able to answer from it:
- What did I play this week, and for how long, on each platform?
- When did I last play X, and how much in total?
- The same game on two platforms (Steam Deck and Mac, or PS5 and Switch 2) counts as one game. Merges made only on a
  name match are applied automatically but tagged, so the user can see and undo them (decided 2026-12-15).

**Non-goals (for now).**
- No ratings, reviews or backlog. (Can come later; don't design them out.) Story completion and achievement completion were added later (section 8) and are
  derived, never typed in, except for the user's own overrides.
- No public sharing or social features. All data stays on the user's devices and home network.
- No writing to any platform; every source is read-only.
- Only the user's own accounts.

## 2. How it works

```
 remote sources (read-only)              SHIELD app "Playd" (Rust core, Kotlin shell)       viewers
 ──────────────────────────              ────────────────────────────────────────────       ───────
 Steam Web API         ── totals ─┐
 PSN played games      ── totals ─┤ hourly job ─▶ observations (raw, append-only, SQLite)
 Xbox titles + stats   ── totals ─┤  (sources)          │
 Nintendo Parental Ctl ── daily ──┘                     ▼
                                                 derive ─▶ play_days, sessions, games
 enrichment (same job, after the sources)               │
 ────────────────────────────────────────               │
 Steam / PSN / Xbox achievements ─▶ achievements, ach_items, ach_dates ─▶ story_result
 SteamGridDB ── artwork links ───▶ art, sgdb_game          │
 IGDB ── game details ───────────▶ igdb_game, igdb_meta    ▼
 home-network senders                                 report page + game pages ──▶ phone / Mac browser
 ────────────────────                                 (receiver, port 8473)
 Mac agent (Swift)  ── sessions ──▶ receiver (LAN HTTP) ─┘
 Mac agent ◀── daily backup (GET /v1/export) ── receiver; tools/restore ──▶ POST /v1/restore
 TV watcher (webOS, tv/) ── console stopped ──▶ POST /v1/refresh ─▶ early collect run (console_on intervals: WP6, not built)
```

Three kinds of source data, and how each becomes play:

| Kind | Sources | What we get | How it becomes play |
|---|---|---|---|
| **Cumulative totals** | PSN, Xbox, Steam | Per game: total minutes so far, last played time | Snapshot hourly; the difference between snapshots is play in that window, dated by "last played" |
| **Daily totals** | Nintendo Parental Controls | Per game per day: minutes | Used as is |
| **Sessions** | Mac agent; TV watcher | Start and stop times | Mac: per game directly. TV: which console was on screen when, no game named; combined with the console account's per-game minutes to place sessions in time |

Pieces and where they run:

| Piece | Runs on | Language | Role |
|---|---|---|---|
| Playd app | SHIELD | Rust library (`rust/`, WP16) under a Kotlin shell with no third-party libraries | Hourly collection, database, derive, receiver, report (the shell: the foreground service, JobScheduler, Keystore, status screen) |
| Playd server | Docker on any always-on machine (optional, WP15) | Rust, the same code as the SHIELD's library (`playd` binary) | The same, with its own scheduler and key-file secrets |
| Mac agent | Mac | Swift, no packages | Records Mac game sessions; sends them to the SHIELD when it can; pulls a backup |
| TV watcher | LG TV (rooted webOS 5) | JavaScript for Node 8 | Records which console is on screen; sends intervals to the SHIELD |
| Auth helpers | Mac, run by hand | TypeScript (Node 26) | One-time sign-ins (Nintendo, PSN, Xbox) whose results are pushed to the SHIELD |

The TV watcher is what turns "Saturday: 2 h 10 m of a PS5 game" into "Saturday 19:40–21:50". It is optional, **not built**, and
everything else works without it.

**The jobs (`rust/crates/playd-host/src/collect.rs`, scheduled by `android/CollectJob.kt` on the SHIELD and `scheduler.rs` on a server).** The hourly job (JobScheduler id 1, periodic 60 min with 15 min flex, any network, persisted) runs each
enabled source with a 20 s limit inside a 60 s wall cap, writes its observations, then runs the enrichment phases in this order: achievements and
trophies (with their items, icons and Xbox unlock dates), derive (followed by the story results, `derive.rs`'s story runner), SteamGridDB, IGDB. A phase starts only
if enough of the 60 s cap is left, and each has its own request and byte caps.
If an app is actually playing audio (a started player, not just an open output) the run is deferred 15 minutes by a one-off job (id 2), at most 8 times
in a row. While achievement items or icons are still being backfilled, a run books a catch-up run 10 minutes later (ids 3 and 4 take turns) until
the fill is done. The app is on the Doze allowlist (4.4a). The receiver runs in a foreground service started by `MainActivity` and at boot
and after an update (`BootReceiver`).

## 3. Shared rules (all WPs)

### Performance budget on the SHIELD (hard limits; WP12 measures them)

| Measure | Limit |
|---|---|
| Hourly job, CPU time | ≤ 5 s per run (expected well under 1 s: ~10 HTTPS requests and a few SQLite writes) |
| Hourly job, wall time | ≤ 60 s, then it gives up and retries next hour |
| Network | ≤ 1 MB per run on average (cache anything static: titles; artwork is stored as links and never downloaded by the app, 4.2 `art`) |
| Receiver idle | 0 % CPU (blocked in `accept`), no timers, no wake locks |
| App memory (PSS, idle, receiver running) | ≤ 40 MB |
| Database | ≤ 50 MB after a year; observations trimmed of everything not in 4.2 |
| Wake-ups | Only the hourly job and incoming requests. No `AlarmManager` repeating alarms, no polling loops, no `WakeLock` held outside a job |

And it should defer to the user: when the job starts while audio is playing (`AudioManager.isMusicActive()`, which needs
no permission, true during video or game audio), it reschedules itself 15 minutes later, at most 8 times in a row; the
data sources are cumulative, so nothing is lost by waiting.
Since 2026-12-17 it also needs a started player (`AudioManager.getActivePlaybackConfigurations()`, which for an ordinary app
lists only active players): Kodi keeps a silent track open after playback stops ("keep audio device alive"), which made
`isMusicActive()` true for hours with nothing playing.

### Code

- **SHIELD app.** Since WP16 R8 (2026-12-23) a Kotlin shell, **no third-party Kotlin libraries** (`JobScheduler`, Keystore, `org.json`,
  native views), over the Rust library `rust/crates/playd-android` (`libplayd_android.so`: the receiver, collect run, derive and the
  database with `rusqlite` on the same `databases/play.db`; its crates are WP16's list, decision D2), joined by a hand-written JNI surface.
  Before R8: Kotlin with Android's own SQLite, `org.json`, `HttpURLConnection`,
  `JobScheduler`, Keystore. Same build as `~/dev/tv-scrobbler/android`, copied from it: Gradle 9.9.1 wrapper, AGP
  9.5.1 with built-in Kotlin, Kotlin plugin 2.4.21, compileSdk 36, minSdk 28, targetSdk 36, Java 17. Unit tests: JUnit
  4.13.2 and `org.json:json:20240303` (test-only), run on the Mac with `./gradlew --console=plain -q testDebugUnitTest` (`:phone`'s;
  `:app` has none: its logic is the Rust library's, tested with `cargo test`).
  Package `io.github.robhannan.playtracker`. A separate app from the scrobbler.
- **Keep logic off Android.** Parsing, derive, merge, the report and the receiver live in the Rust workspace (`rust/`), which has no
  Android code: `playd-core` does no I/O, `playd-db` and `playd-host` hold the database, HTTP, secrets and scheduling, and the SHIELD-only
  part is `playd-android`. Everything but the JNI surface is tested on the Mac with `cargo test`. The Kotlin `:core` module (WP15) that
  held this until WP16 was removed with the Kotlin home server after R8 (2026-12-23, section 8 "WP16 · Cleanup").
- **Report page scripts.** All TypeScript, in `rust/crates/playd-core/web/ts/` (2026-12-18; in `android/app` until 2026-12-22, `android/core`
  until WP16's cleanup). There is one file per script, and each is a classic script, not a module: its own IIFE, so top-level names
  are global and must not repeat. The few shared globals are `key`/`post` (`api.ts`) and `sgid`/`igid` (`sgdb-id.ts`, `igdb-id.ts`). Shared
  types are in `shared.d.ts`. The report joins `API + SGDB_ID + IGDB_ID + REPORT + GAME_FILTER`, in that order. Values a script needs travel
  in the page (the heatmap's CDN host, game page prefix and row cap are in its JSON).
  `web/package.json` pins one build-time dev dependency, `typescript` 7.1.2 exactly, with its lockfile. This is the npm dependency the rule
  below asks to justify: the user asked for real type-checking (2026-12-18), and Node's built-in type stripping does none. Nothing from npm
  ships, only the compiled JavaScript. `playd-core`'s `build.rs` runs `npm ci` into Cargo's `OUT_DIR`, then `tsc -p web/tsconfig.json`
  (strict, ES2022 with DOM libs, `noEmitOnError`, so any type error fails the build) and writes one `&str` constant per script
  (`game-header.ts` becomes `web_scripts::GAME_HEADER`; `.d.ts` files emit nothing). Cargo reruns it when a script, the tsconfig or the
  lockfile changes. Building needs `node` and `npm` on the PATH. `npm run check` (in `rust/crates/playd-core/web`) type-checks without
  building. The brand SVGs and the report's base colours reach the pages the same way: `build.rs` writes `brand.rs` from `brand/*.svg`
  and the `report_*` colours in `android/app/src/main/res/values{,-night}/colors.xml` (one source of truth: Android's resources need them
  there, and the Rust build reads them). The web app icons and platform logos are `web/assets/`, embedded with `include_bytes!`.
- **Rust (WP16, decision 11).** A Cargo workspace in `rust/` (stable toolchain, edition 2024). Only the crates WP16 lists, at exact versions,
  `Cargo.lock` committed, `cargo deny` in CI; a new crate is justified in WP16 first. `cargo test`, `cargo clippy -- -D warnings` and
  `cargo fmt --check` pass. No `android.*`-style platform code in `playd-core`: I/O lives in `playd-db` and `playd-host`. Behaviour is checked
  against `rust/golden/` (first written by the Kotlin code, Rust-owned since the cleanup after R8): a change on purpose is blessed
  (`PLAYD_BLESS=1 cargo test`, `run.py --bless`; rust/golden/README.md) and the diff committed with it. New features are written in Rust
  only. The Kotlin-compatibility rules the port followed (JSON numbers and key order, `payload.toString()` ties, Kotlin string order,
  whitespace and regex meanings) are in section 8, "WP16 · R2a"; they still matter for databases the Kotlin code wrote.
- **Mac agent.** Swift 6.4, no third-party packages.
- **TV watcher.** Plain JavaScript for webOS 5's Node 8 (no TypeScript, nothing newer than Node 8 supports).
- **Auth helpers.** TypeScript run with Node 26 on the Mac, no npm dependencies unless one is justified here.
- **Event-driven on devices.** The Mac agent and TV watcher listen for events (NSWorkspace notifications, luna
  subscriptions); never poll the device. The SHIELD app's only timer is the hourly `JobScheduler` job.

### Data and secrets

- **Secrets** live only in the SHIELD app's private storage, encrypted with an Android Keystore key (4.5), and, for the
  Mac agent's receiver token, in the Mac Keychain. Never in the repo, logs, test fixtures, commit messages or replies.
  If you need a credential from the user, stop and ask the coordinator (it uses a secret prompt). Never ask the user to
  paste a token into chat. Don't pass secrets on an `adb shell` command line (it can show in the process list); push
  them through stdin as 4.5 describes.
- **Personal data.** Real API responses contain account IDs and play history. Fixtures committed to the repo must be
  trimmed and anonymised (replace account IDs, online IDs, gamertags and avatar URLs). Raw captures go in `data/`
  (gitignored).
- **Pages and the outside.** The report pages make no external requests except images: `img-src` in the CSP lists the exact image hosts of `core/art/ArtUrls` (SteamGridDB's CDN and the platforms' image servers) and `'self'` (only for `/favicon.svg`; `manifest-src 'self'` for the web app manifest), nothing else (no script, style, font or frame from outside), every `<img>` has `referrerpolicy="no-referrer"` and the pages send `Referrer-Policy: no-referrer`, so the receiver's address and token never reach an image host (decision 6 in section 7).
- **Read-only.** Never call an endpoint that changes anything on an account.
- **Rate limits.** At most one request a second to any unofficial API; on 429, honour `Retry-After` or give up until the
  next run.
- **Unofficial APIs break.** PSN and Nintendo routes are reverse-engineered. Each source fails alone: one broken source
  records an error and the others still run. A failure never writes zero-minute or negative play.

### Devices

- **SHIELD.** adb over the network (`ANDROID_SERIAL=<shield-ip>:5555`); adb and Gradle need the Bash sandbox off. The
  SHIELD also runs the tv-scrobbler app and back-to-tv; don't touch their settings, files or accessibility entries.
- **TV.** Root SSH (`TV_HOST`, optional `TV_KEY`). Never call `luna://com.webos.service.eim/getHDMISignalInfo` (it
  leaks memory in LG's `eim` and rebooted the TV; see `~/dev/input-home/README.md`). Never grab input devices
  (`EVIOCGRAB`). Follow the foreground app and `luna://com.webos.service.videooutput/getStatus` by subscription, as
  `~/dev/input-home/input-home.js` does.

### Process

- **Tests.** Every parser and derive rule gets unit tests from fixtures; no test calls a real API.
- **Commits** only when the coordinator asks.
- **Done means verified.** Each WP lists acceptance checks; run them and put the evidence (commands and output, secrets
  removed) in your WP's Findings.

## 4. Contracts

Fixed by WP0. Later WPs may add (columns, tables, endpoints) but must not change existing meanings without recording it
here.

### 4.1 Repo layout

```
play-tracker/
  docs/PLAN.md              this file
  README.md  CLAUDE.md      install guide and usage; rules for agents
  brand/                    Playd logo and report SVGs (inlined into playd-core's brand.rs at build time)
  compose.yaml              playd (built from docker/rust/Dockerfile; volumes data and keys, port 8473, mem_limit 128m, init) and an
                            optional Caddy proxy (profile https, docker/Caddyfile)
  docker/rust/              the home server's image (WP16 R6): Dockerfile (+ Dockerfile.dockerignore), build.sh and zig-cc/zig-ar (static
                            musl cross builds), smoke/ (smoke.py, the image's smoke test and measurements; seed.py, a made-up history)
  .github/workflows/        rust.yml: the Rust workspace's fmt, clippy, tests, the recorded API and host suites, the JNI check and cargo deny;
                            rust-image.yml: the image for amd64 and arm64, smoke-tested, published to GHCR as playd:latest (main),
                            :<version> (v* tags), :sha-<sha> and :rust-<sha>; android-apps.yml: the SHIELD APK with its Rust library and :phone
  android/                  the Kotlin build (Gradle 9.9.1 wrapper, AGP 9.5.1, Kotlin 2.4.21; no libraries): modules :app and :phone
    app/src/main/java/io/github/robhannan/playtracker/   :app, the SHIELD app: a Kotlin shell over the Rust library (WP16 R8)
      android/              Android glue
        Native.kt           the JNI surface: `Native` (calls into libplayd_android.so) and `NativeShell` (what the library asks of Android:
                            Keystore secrets, JobScheduler bookings, the log, the uid's traffic, the PNG codec)
        Secrets.kt          Keystore-encrypted store (4.5): tokens, the debug token export
        CollectJob.kt       JobService: scheduling, audio deferral, catch-up and early-run bookings; the run is Native.collect
        Receiver.kt         foreground service around Native.startReceiver; BootReceiver
        MainActivity.kt     status screen on the TV (own :ui process, native views) drawn from Native.status (TvStatus) and Native.qr
        TokenExportActivity.kt   debug-only, DUMP-guarded token export for the tools
        Journal.kt          FileJournal: the log (files/log.txt, logcat), the library's lines included
    app/src/main/res/values{,-night}/colors.xml   the report's base colours too (read by playd-core's build.rs)
    phone/                  the Android phone app (WP14 part A; package io.github.robhannan.playtracker.phone, minSdk 29, same toolchain, no libraries)
      src/main/java/io/github/robhannan/playtracker/phone/
        core/               plain Kotlin, unit-tested on the Mac: SessionMachine (+ events), GameRules, PhoneState (state, spool, gaps) and PhoneRun, Wire, Send, PairLink
        android/            glue: PhoneJob (JobService, Runner, Http), Usage (UsageStatsManager, PackageManager), Storage (SecretStore, Store, Log), MainActivity
  rust/                     Playd itself (WP16): Cargo workspace (rust-toolchain.toml pins 1.100.0, edition 2024; Cargo.lock, deny.toml); `cargo test`
    crates/playd-core/      no I/O: model, json (org.json's meanings), zone, text, sources/ (parsers and diffs), derive/, ach/ (achievements,
                            story, story_coverage), goals/, art/, igdb/, report/ (the report, game pages, Replay, Settings), receiver rules
      build.rs              compiles web/ts with tsc into web_scripts.rs; brand.rs from brand/*.svg and the app's report colours
      web/                  the report's page scripts (package.json, package-lock.json, tsconfig.json, ts/) and assets/ (web app icons,
                            platforms/ logos), embedded in the binary and the SHIELD library
      examples/story_coverage.rs   tools/story-coverage's classifier run
    crates/playd-db/        the database: open with JdbcSql's meanings, schema and migrations (schema_sql.rs), every read and write
    crates/playd-golden/    dev-dependency only: reads rust/golden/ and compares with readable diffs; PLAYD_BLESS=1 rewrites (README there)
    crates/playd-host/      collect run, phases, receiver and routes, secrets, scheduler behind a Host trait; ServerHost is the server's;
                            examples/golden_api.rs and host_probe.rs are the hosts of the recorded suites
    crates/playd/           the server binary: serve, token, setup-code, secret set|list|delete
    crates/playd-3ds/       the 3DS play history (WP17): containers, play-time rules, names, observations, uploads after the
                            first; std only, no I/O, built for the 3DS too; bin `playd-3ds` (Mac only) runs tools/import-3ds
    crates/playd-android/   the SHIELD library (R8): AndroidHost, the app's state, the status screen's JSON, jni.rs (the one module with
                            unsafe code); build-android.sh (the NDK build :app runs), jvm-check/ (the JNI layer on a JVM, -Xcheck:jni)
    golden/                 expected output for fixed inputs, Rust-owned (README.md: layout, formats, comparison rules, blessing)
      fixtures/             trimmed, anonymised API answers the tests and corpus read
      parsers/ derive/ pages/   R0's corpus, compared by cargo test
      schema/               v19.sql and kotlin-v19.db (made by the Kotlin server in R1; Rust must keep opening them); vN.sql for later versions
      api/                  the receiver suite: run.py, seed/*.sql, expected/<mode>.jsonl (R4)
      host/                 the host suite: run.py, expected/<section>.json, kotlin-secrets/ (R5)
  mac-agent/                Swift package: play-tracker-agent, Makefile, LaunchAgent template (WP5, backup in WP10)
  apps/3ds/                 the 3DS uploader (WP17): its own Cargo project (nightly, armv6k-nintendo-3ds, ctru-rs), build.sh → .3dsx and .cia;
                            uses crates/playd-3ds; on the Mac its binary is a runner for e2e.py (the flow against a local playd serve);
                            README.md has the build, the system access, how uploads work and the on-device checklist
  tools/                    Mac-side tools: push-secret, get-receiver-token, set-mac-agent-token, open-report, restore, story-pin, story-coverage (cargo),
                            import-psn-gdpr, import-play-activity.ts, auth-nintendo.ts, auth-ea.swift, psn-spike.ts, perf-check, keychain.swift
  tv/                       webOS watcher: play-tracker-tv.js (asks for an early run when a console stops; WP6 step 5), install.sh, start.sh, test.js
  data/                     gitignored: captures, backups
```

### 4.2 Data model (SQLite in the app's private storage, `databases/play.db`)

**Schema version 18** (`Db.VERSION`; migrations are additive and run at app start). v1 the tables below up to `source_state`; v3 `runs.rx_bytes`/`tx_bytes`;
v4 `lifetime_totals.at_least`; v6 `achievements`; v7 `art` rebuilt as links, `sgdb_game`; v8 `ach_dates`; v9 and v10 data fixes; v11 `art` observations (art
choices survive a restore); v12 `igdb_game`, `igdb_meta`; v13 `ach_items`; v14 `story_result`; v15 `ach_items.icon`, `icon_locked`; v16 no schema change, one forced derive rebuild so the `exact` rows of `sessions` appear. v17 adds `igdb_meta.cover_id` and rechecks automatic Android matches. v18 adds the local Android icon cache.

All times are stored as UTC ISO-8601 strings. A "date" is the local calendar date in the local zone (`core/LocalZone.kt`), computed when
deriving (a session after midnight belongs to the day it started). The local zone is `Europe/London` on the SHIELD. On the home server it is
Settings' time zone, else the machine's `TZ` (WP15). The derived tables are rebuilt when it changes; `daily` observations keep the dates their
source gave.

```sql
-- what a source reported, trimmed to these fields, append-only: the only source of truth
CREATE TABLE observations (
  id          INTEGER PRIMARY KEY,
  source      TEXT NOT NULL,      -- 'psn' | 'xbox' | 'steam' | 'ea' (EA app) | 'nintendo' | 'mac' | 'tv' | 'android' (phone app, WP14 A) | 'gpg' (Google Play Games, WP14 B) | 'manual' | 'import:<name>'
  kind        TEXT NOT NULL,      -- 'total' | 'daily' | 'session' | 'console_on' | 'alias' | 'assign' | 'art' | 'story' | 'visibility' | 'goal' | 'pref'
  observed_at TEXT NOT NULL,      -- when fetched or received
  source_game_id TEXT,            -- platform's ID: PSN titleId, Xbox titleId, Steam appid, Nintendo applicationId, Mac bundle id, Android package name
  title       TEXT,               -- name as the source gives it
  platform    TEXT,               -- 'ps5' | 'ps4' | 'switch2' | 'switch' | 'xbox' | 'pc' | 'steam' | 'mac' | 'deck' | 'android' (labelled "Android"; WP14)
                                    -- | 'nintendo3ds' (labelled "3DS"; the 3DS import, WP11)
                                    -- 'steam' = Steam play not on the Deck or Mac (Steam total - Deck - Mac); shown as PC.
                                    -- 'pc' = Xbox/Game Pass PC play. Ids stay distinct (play_days key); only the label changes (see WP1 Findings)
  payload     TEXT NOT NULL,      -- JSON, by kind (below)
  dedupe_key  TEXT UNIQUE         -- set by senders/sources so a resend or re-fetch is a no-op
);
-- payload by kind:
--   total:      { "minutes": 1234 | null, "last_played": "…Z" | null, "first_played": "…Z" | null, "at_least"?: true }
--               (imports: at_least = minutes is a lower bound; null minutes = played, how long unknown. An import:<name>
--               series gives a lifetime row from its latest snapshot and never a delta or play_days row.)
--               (android, from the Mac's Google Play Games push (WP14 B, `POST /v1/gpg`): { "minutes": null, "last_played": "…Z", "first_played": null }, the Xbox
--                unknown-minutes shape (decision 7), dedupe_key `gpg:<package>:<last_played>`; it shares the phone sessions' series, so sessions outrank its marker days.)
--               (psn adds "category", "play_count", and "concept_id": the PSN concept id | null — the same for the PS4 and PS5
--                versions and the regional titleIds of one game; derive links keys sharing it as how='exact'. Added in WP7.)
--   daily:      { "date": "2026-12-14", "minutes": 95 }   (imports may add "sessions"; an import:<name> daily is dated, approximate time inside the lifetime: see WP11, Sony data report)
--   session:    { "start": "…Z", "end": "…Z" | null }
--   console_on: { "device": "PS5", "input": "hdmi2", "start": "…Z", "end": "…Z" | null }
--   drop:       { "game": "/game/steam%7C1", "drop": true } for Continue Playing. Source 'manual', dedupe_key `drop:<uuid>`. False restores the entry.
--   played:     { "igdbId": 7, "title": "Example", "played": true } from Discover. Manual, dedupe_key `played:<uuid>`. False unmarks. Optional `coverId` stores the IGDB cover reference. Optional `platforms` lists IGDB platform ids. Missing or empty means unknown.
--   want:       { "title": "Outer Wilds", "add": true } from Start Playing. Source 'manual', dedupe_key `want:<uuid>`, no source game id. False removes the entry. Optional `igdbId` identifies an edition, with optional `year` and `coverId`.
--   goal:       a game's custom goals (`core/goals/Goals.kt`, `POST /v1/goals`); source 'manual', dedupe_key `goal:<uuid>`, derive never reads it; the game is named by any of its keys:
--                 { "game": KEY, "action": "list", "goals": [{"id","name","group": "story"|"full","icon","total"?}, …] }   the list (the latest wins; progress is kept by goal id)
--                 { "game": KEY, "action": "progress", "goal": id, "done": bool, "count"?: n, "total"?: n, "at"?: "…Z", "time_unknown"?: true }   latest per goal wins; done also when count >= total; time_unknown: done, when not known
--                 { "game": KEY, "action": "clear" }                                                                     removes the list and its progress
--   pref:       the person's rating, favourite or bookmark of a game (`core/prefs/Prefs.kt`, `POST /v1/prefs`); source 'manual', dedupe_key `pref:<uuid>`, derive never reads it;
--               the latest decision per pref across the game's current keys wins (value 0 clears):
--                 { "game": KEY, "pref": "rating" | "favourite" | "bookmark", "value": 0-5 (rating) | 0-1 }
--   visibility: { "hidden": true | false, "keys": [{"source":"android","source_game_id":"…"}, …] }
--               Manual report decision. The latest decision per key wins. A hide stores the display name in title.
--   alias:      a user decision on game grouping, from the report (WP9, via POST /v1/resolve); source 'manual', no source_game_id,
--               dedupe_key set by the sender. Defined in WP7:
--                 { "action": "merge", "a": {"source": "psn", "source_game_id": "PPSA…"}, "b": {"source": "steam", "source_game_id": "123"} }
--                    join the games of keys a and b (confirming a "merged by name" tag is a merge of the two keys it joined)
--                 { "action": "split", "a": {"source": "…", "source_game_id": "…"} }
--                    detach key a from every automatic link and every earlier merge: it becomes a game of its own
--                 { "action": "reset", "a": {"source": "…", "source_game_id": "…"} }     (added in WP9)
--                    forget every earlier user decision about key a: the automatic rules apply to it again (the undo)
--                 { "action": "primary", "a": {"source": "…", "source_game_id": "…"} }   (added 2026-12-22)
--                    the game key a belongs to takes its name from a (not from its earliest-seen key); no regrouping, how unchanged
--               Applied in observed_at order, the latest word wins; keys named in merge, split or reset get how='user'.
--   assign:     user decisions on unknown-game intervals from the report (WP8/WP9); source 'manual', dedupe_key set by the receiver. Shape fixed in WP9:
--                 { "interval": { "device": "PS5", "start": "…Z" }, "game": {"source": "…", "source_game_id": "…"} }
--               derive ignores it until WP8
--   art:        a user's artwork choice from the report (POST /v1/art; added in WP10, schema v11); source 'manual', one per game key, dedupe_key `art:<uuid>` (a new id per decision;
--               the latest per key by observed_at wins). Derive never reads it (not in Derive.KINDS). Db.replayArt applies the latest decision per key to the art tables.
--                 { "key": {"source": "…", "source_game_id": "…"}, "use": "platform" | "sgdb", "sgdb_id"?: 123 }   (sgdb_id = the hand pin; only with use sgdb)
--   story:      a manual story-completion decision (schema v13, `core/ach/StoryOverride.kt`); source 'manual', dedupe_key `story:<uuid>`, derive never reads it, the latest per game wins:
--                 { "game": {"source": "…", "source_game_id": "…"}, "action": "story_ach" | "no_story" | "finished" | "not_finished" | "reset" | "perfect" | "reset_perfect" | "dlc", "ach"?: {"source","source_game_id","ach_id"}, "date"?: "YYYY-MM-DD" }
--               action=dlc also carries "dlc" (campaign name, 1-120 chars) and "mode": "track" (needs ach, optional also and need=all) | "finished" (optional date) | "not_finished" | "remove" | "reset";
--               the latest dlc decision per campaign name (case and punctuation ignored) applies; dlc rows never change the story or 100% decision.
--               For need=all, optional campaigns entries correspond to ach followed by also, in order.
--               Each has a unique name, an optional alternate achievement reference and an optional proof_only boolean.
--               The latest perfect/reset_perfect across game keys sets or clears a manual 100% trophy independently of the story and platform lists.
--               ("ach" only with story_ach, "date" only with finished; "reset" is the undo.)
--               IGDB pins use the same kind and key (schema v12, `core/igdb/IgdbPin.kt`), told apart by `use`: { "key": {…}, "use": "igdb", "igdb_id": 123 } or "igdb_slug": "portal-2" (an igdb.com/games/<slug> address,
--               looked up by the next IGDB run). Latest per key wins; `Db.replayArt` applies them too (marker `igdb_applied`); the art code ignores them and they ignore art decisions.

-- derived: dropped and rebuilt from observations by derive
CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
CREATE TABLE game_aliases (
  source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
  how TEXT NOT NULL,              -- 'exact' (same platform ID) | 'name' (merged automatically on a name match: tagged) |
                                  -- 'user' (the user merged or kept it); only 'name' shows the "merged by name" tag
  PRIMARY KEY (source, source_game_id)
);
CREATE TABLE play_days (
  game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
  minutes INTEGER NOT NULL,
  minutes_known INTEGER NOT NULL, -- 0 when the source said "played" but not how long (some Xbox titles)
  basis TEXT NOT NULL,            -- 'daily' | 'delta' | 'sessions' | 'import' (an approximate dated day from an import:<name> `daily`; part of the lifetime, never tracked)
  PRIMARY KEY (game_id, platform, date)
);
CREATE TABLE lifetime_totals (    -- the first total seen for a game: play from before tracking began, undated (v4 adds at_least INTEGER NOT NULL DEFAULT 0)
  game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL,
  PRIMARY KEY (game_id, platform)
);
CREATE TABLE sessions (
  id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
  basis TEXT NOT NULL             -- 'exact' (Mac agent, phone app) | 'inferred' (TV interval + per-game minutes) | 'unknown_game'
);
-- sessions: derive owns only the 'exact' rows (since 2026-12-17, schema v16): every rebuild deletes them and writes one row per closed
--   `session` observation (game_id through game_aliases, like play_days; times whole-second UTC; open sessions are not listed until their
--   closed copy arrives, so derive never writes a NULL end). 'inferred' and 'unknown_game' rows are WP8's and a rebuild leaves them alone
--   (`core/derive/SessionSql.kt`). See "WP7/WP14 · Exact sessions in the sessions table" in section 8.

-- operational, not derived
CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                   error TEXT, count INTEGER, cpu_ms INTEGER,
                   rx_bytes INTEGER, tx_bytes INTEGER);  -- rx/tx: bytes the app's uid received/sent during the run (TrafficStats), null before v3 (added in WP12, schema v3)
CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL);  -- JSON: cursors, last totals seen
CREATE TABLE art (                -- game artwork as image URLs only (schema v7, "Game artwork" in section 8): nothing is downloaded; not observations, not exported, not derived (the user's choices are: kind `art`)
  source TEXT NOT NULL, source_game_id TEXT NOT NULL,   -- platform rows: the source key that reported the image; sgdb rows: the key the SteamGridDB match is stored under (sgdb_game)
  role TEXT NOT NULL,             -- 'poster' | 'backdrop' | 'logo' | 'icon' (icon: sgdb origin only, no schema change: the column has no CHECK)
  origin TEXT NOT NULL DEFAULT 'platform',               -- 'platform' (hint from the source's own data) | 'sgdb' (SteamGridDB, preferred)
  url TEXT NOT NULL DEFAULT '', shape TEXT NOT NULL DEFAULT 'square',   -- public https URL on an allow-listed image host, no token ('' for status none); 'portrait' | 'square' | 'landscape'
  w INTEGER, h INTEGER,           -- sgdb: the original image's size (the ratio matters; the stored URL is the thumb); platform: NULL (shape says it)
  full_url TEXT,                  -- schema v19: sgdb posters only, the full-size image for the game page's big poster ('' none to be had; NULL other roles, or not backfilled yet)
  status TEXT NOT NULL DEFAULT 'ok',                     -- platform: 'ok'. sgdb: 'ok' | 'none' (nothing for this role, rechecked after 30 days) | 'failed' (backoff)
  tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
  PRIMARY KEY (source, source_game_id, role, origin)
);
CREATE TABLE sgdb_game (          -- the SteamGridDB game of a merged game (schema v7), stored under one of its keys; a table, but the user's pins and "platform art" choices in it are also `art` observations (schema v11) and come back by `Db.replayArt` after a restore
  source TEXT NOT NULL, source_game_id TEXT NOT NULL,
  sgdb_id INTEGER, name TEXT, how TEXT,                   -- how: 'steam' (appid lookup) | 'exact' | 'near' (name match) | 'none' | 'ambiguous' | 'failed' | 'user'
  status TEXT NOT NULL DEFAULT 'ok',                      -- 'ok' | 'none' (no confident match, rechecked after 30 days) | 'failed' (backoff) | 'cleared' (the user chose the platforms' art; SteamGridDB not asked)
  tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
  PRIMARY KEY (source, source_game_id)
);
CREATE TABLE igdb_game (          -- the IGDB game of a merged game (schema v12), stored under one of its keys like sgdb_game; the user's pins in it are also `art` observations (use igdb) and come back by `Db.replayArt`
  source TEXT NOT NULL, source_game_id TEXT NOT NULL,
  igdb_id INTEGER, name TEXT, how TEXT,                   -- how: 'steam' | 'psn' | 'xbox' (external id) | 'exact' | 'near' (name) | 'none' | 'ambiguous' | 'failed' | 'user'. A user row with no igdb_id and a slug in `name` waits for its lookup
  status TEXT NOT NULL DEFAULT 'ok',                      -- 'ok' | 'none' (no confident match, rechecked after 30 days) | 'failed' (backoff, or a pin IGDB does not know)
  tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
  PRIMARY KEY (source, source_game_id)
);
CREATE TABLE android_icons (package TEXT PRIMARY KEY, png BLOB NOT NULL) WITHOUT ROWID;  -- local cache, excluded from exports
CREATE TABLE igdb_meta (          -- one trimmed JSON per IGDB id (schema v12, `core/igdb/IgdbMeta.kt`); '{}' when IGDB has no such game; refetched after 180 days; not observations, not exported
  id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL,
  cover_id TEXT,                                         -- IGDB cover image id for the Android fallback (v17)
  genres TEXT, released TEXT                              -- genre names joined with '|' and the first release date YYYY-MM-DD: the Games list's genre filter and release sort read these, no JSON parsed
);
CREATE TABLE ach_dates (          -- rough "when played" for Xbox titles of unknown play time (schema v8, "Xbox: unknown time and 360 dates" in section 8): not observations, not exported, not derived, never play days
  source TEXT NOT NULL, source_game_id TEXT NOT NULL,   -- 'xbox' | titleId
  earned INTEGER NOT NULL,                              -- earned achievements at the fetch: a refetch happens only when titleHistory's currentAchievements rises
  status TEXT NOT NULL,                                 -- 'ok' | 'none' (answered, no dated unlock) | 'failed' (retried after 3 days or when earned rises)
  first_unlock TEXT, last_unlock TEXT,                  -- ISO UTC
  unlock_days INTEGER NOT NULL DEFAULT 0,               -- distinct unlock days, Europe/London
  fetched_at TEXT NOT NULL,
  PRIMARY KEY (source, source_game_id)
);
CREATE TABLE ach_items (          -- one row per achievement / trophy of a source key (schema v13, "Story completion (stage 1)" in section 8): not observations, not exported (a restore refetches), not derived
  source TEXT NOT NULL, source_game_id TEXT NOT NULL, ach_id TEXT NOT NULL,   -- steam apiname | psn trophyId | xbox achievement id | 'android' package + Play Games achievement id (WP14 B; unlocked ones only)
  name TEXT NOT NULL, description TEXT,                 -- description trimmed to 300 characters
  earned INTEGER NOT NULL DEFAULT 0, earned_at TEXT,    -- ISO UTC; NULL when not earned, or earned at an unknown time (Xbox 360 offline unlocks)
  rarity REAL, hidden INTEGER NOT NULL DEFAULT 0,       -- percent of players who earned it | NULL
  grp TEXT,                                             -- PSN trophy group; NULL = base game, anything else is DLC
  icon TEXT, icon_locked TEXT,                          -- image URLs on allow-listed hosts (schema v15, "Achievement icons" in section 8); icon_locked is Steam's grey variant; NULL until fetched. Never downloaded
  fetched_at TEXT NOT NULL,
  PRIMARY KEY (source, source_game_id, ach_id)
) WITHOUT ROWID;
CREATE TABLE story_result (       -- the story answer per derived game id (schema v14, "Story completion (stage 2)" in section 8): not observations, not exported, not touched by derive; rebuilt per game when `sig` (a hash of the game's inputs) changes
  game_id INTEGER PRIMARY KEY,
  state TEXT NOT NULL, confidence TEXT, manual INTEGER NOT NULL DEFAULT 0,   -- 'finished' | 'not_finished' | 'no_story' | 'unknown'; 'high' | 'medium' | 'low' | NULL (a low automatic pick is stored as unknown)
  ach_name TEXT, finished_at TEXT,                      -- the representative achievement; ISO UTC, a manual YYYY-MM-DD, or NULL
  members TEXT, why TEXT NOT NULL DEFAULT '',           -- JSON {"all":bool,"m":[{"n","s","e","d"?}]} for any-of / all-of groups and low suggestions
  sig TEXT NOT NULL
);
CREATE TABLE achievements (       -- achievements / trophies (schema v6, "Achievements" in section 8): not observations, not exported (a restore refetches), not derived, never play days
  source TEXT NOT NULL, source_game_id TEXT NOT NULL,   -- one row per source key: 'steam' appid | 'psn' titleId | 'xbox' titleId | 'android' package (Google Play Games, WP14 B, from POST /v1/gpg)
  earned INTEGER NOT NULL, total INTEGER,               -- achievements / trophies; total NULL when the source does not say (Xbox quirk)
  points_earned INTEGER, points_total INTEGER,          -- Xbox gamerscore; NULL elsewhere
  completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT,   -- ISO UTC or NULL
  detail_json TEXT,                                     -- PSN {pct,np,plat,b,s,g,p,db,ds,dg,dp}; Xbox {pct,base_done}; Google Play Games {xp} (sum of the unlocked ones' XP) or NULL; Steam NULL
  fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',   -- 'ok' | 'none' (the game has none; hidden)
  PRIMARY KEY (source, source_game_id)
);
``` **Chips (user decision, 2026-12-16):** "✓ Completed" (green) now means the story is finished; all achievements is "🏆 100%" (accent colour) on cards and the game page ("N of M at 100%"); the achievement filter is "Achievements: 100%", the story filter "Completed / Not completed", the sort "Completed (story)", and the Games tracked tile says "N completed".

### 4.3 Source interface (`core/Model.kt`, `android/CollectJob.kt`)

```kotlin
enum class Kind { TOTAL, DAILY, SESSION, CONSOLE_ON, ALIAS, ASSIGN, ART, STORY, VISIBILITY, GOAL }   // wire names are lowercase; ART, STORY and GOAL are user decisions derive never reads
data class Observation(
    val source: String, val kind: Kind, val observedAt: String,
    val sourceGameId: String?, val title: String?, val platform: String?,
    val payload: JSONObject, val dedupeKey: String?,
)
interface RemoteSource {
    val name: String                         // "steam", "psn", …
    /** Fetch and return new observations, and the state to keep for next time. Must not touch the database. */
    fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject>
}
class SourceContext(val http: Http, val secrets: Secrets, val log: (String) -> Unit, val now: () -> Instant)
```

`CollectJob` runs each enabled source in turn with a 20 s timeout, writes its observations and new state in one
transaction, records a `runs` row (including CPU time from `Process.getElapsedCpuTime()` deltas), then runs derive.
The diffing that turns "the current totals" into "totals that changed" happens in `core/sources/*` against `state`, so
it's unit-testable.

### 4.4 Receiver API (LAN and optional Tailscale)

A tiny HTTP/1.1 server on port **8473**, in a foreground service started at boot (`RECEIVE_BOOT_COMPLETED`). One thread
blocked in `ServerSocket.accept()`; each request handled on a short-lived thread; requests over 1 MB refused.

| Method, path | Auth | Body / result |
|---|---|---|
| `POST /v1/setup` | bearer token, or the page's cookie plus same-origin and `X-CSRF` (as `/v1/goals`) | Settings saves one integration value: `{"key","value"}` with a key from `Setup.INTEGRATIONS` (`steam.id`, `steam.apikey`, `psn.npsso`, `xbox.openxbl`, `igdb.clientid`, `igdb.secret`, `steamgriddb.apikey`, `tailscale.host`; nothing else, tokens the app makes included) and a value of that field's shape. Kept in the Keystore store; a new `psn.npsso` removes `psn.refresh`, a new IGDB id or secret removes `igdb.token`/`igdb.token.expires`; books the catch-up run. Answers `{"stored":1,"key","shown"}`, `shown` being the plain value or, for a secret, `••••` and its last four characters; 400 with the field's expected shape (never the value) |
| `POST /v1/setup/nintendo` | as `/v1/setup` | Settings' Nintendo sign-in. `{"action":"start"}` (no request to Nintendo) answers `{"url"}`, the PKCE authorize address; verifier and state stay in the receiver's memory for 15 minutes. `{"action":"finish","link":"npf54789befb391a838://auth#…"}` checks the state, exchanges the code at Nintendo's session_token endpoint and keeps `nintendo.session`; answers as `/v1/setup`. A finished or failed exchange needs a new start |
| `POST /v1/ea-session` | Phone bearer token only (the receiver token and a cookie get 401) | The phone app's EA sign-in (`core/sources/EaSignIn.kt`): a JSON object of the accounts.ea.com cookies `sid`, `remid`, `_nx_mpcid` (strings; `sid` or `remid` required; nothing else; at most 4 KiB, `Content-Length` required). The receiver tries them once at EA's token endpoint and stores them in the Keystore store (`ea.session`, with any cookie EA rotated) only if EA gave a token, records a good `ea` run and books a catch-up run. Answers `{"stored":1}`; 400 bad body, 422 EA refused, 502 EA not reachable. Never echoes the cookies. The only route that writes a secret over the network |
| `GET /ea-signin` | none (no data) | Where the report's Settings "Sign in to EA" button points. The phone app's report screen catches it and opens its EA sign-in screen; a browser gets a page saying to use the phone app or `tools/auth-ea.swift` |
| `POST /v1/sign-in` | none (same-origin only; the home server only, a 404 on the SHIELD) | The home server's sign-in page (`Html.signIn`, `sign-in.ts`; WP15 step 4): `{"code":"ABCD-EFGH"}`, a code from `playd setup-code` (`core/setup/SignInCode.kt`; `Content-Length` required, at most 1 KB). A right code answers 200 with the report's cookie, as the token link sets it, and `{"first":true,"token":<receiver token>}` the first time ever (for the Mac agent), `{"first":false}` after. Wrong, expired, used or never made: the same 403. 503 before there is a receiver token. On the home server a browser without the cookie gets this sign-in page where the SHIELD shows its access-link page |
| `POST /v1/server` | the report cookie, same-origin and `X-CSRF`, as every report action (the home server only, a 404 on the SHIELD) | Settings' "This server" buttons (`ServerActions`, `settings.ts`; WP15 step 6): `{"action":"sign-in"\|"pair","origin":<the address the browser used>}`. `sign-in` makes a new one-time code ([SignInCode], replacing any other) and answers `{"code","link","svg","minutes"}`: the link opens the sign-in page with the code filled in (`/?code=…`; `sign-in.ts` takes it out of the address and signs in), at `PLAYD_URL`'s first address, else the browser's; `svg` is that link as a QR code. `pair` answers `{"svg","address"}`: the phone app's pairing code (`PhonePair`, the phone token) for the first `http://<private IPv4>:<port>` among `PLAYD_URL`'s addresses and the browser's. 400 with a message when no address fits, or the phone token is not made yet. `pair-3ds` (WP17) answers `{"code","address","minutes"}`: a new 3DS pairing code (replacing any other) and the first such address as `host:port`, to type on the 3DS; 400 when no address fits (no code is made then). The log says which was made, never a code or token |
| `POST /v1/pair-3ds` | none (the code is the credential) | The 3DS uploader pairs (WP17): `{"code":"ABCD-EFGH"}` (`Content-Length` required, at most 1 KiB; case, spaces and dashes ignored) answers `{"token":<3ds.token>}` and uses the code up. Wrong, expired, used, replaced or never made: a bare 401 (`{"error":"unauthorized"}`). Over 10 tries in a minute while a code exists: 429. 400 for a body that is not `{"code":<string>}`. The log says only "3DS paired". See "3DS token" below |
| `POST /v1/report-session` | Phone bearer token only (the receiver token gets 401) | The phone app's report screen signs in: no body read; answers `{"cookie":"pt_session","session":<value>,"max_age":2592000}`, the value the report link's cookie holds (derived from the receiver token, never the token). 401 before there is a receiver token. WP14 "Report screen in the phone app" |
| `POST /v1/android-icon/<package>` | Phone bearer token | One 144×144 PNG up to 96 KiB for a known Android game |
| `GET /v1/android-icon/<package>` | Report session cookie | Cached PNG, private for one hour |
| `POST /v1/observations` | `Authorization: Bearer <receiver token>`, or the phone-only token (`phone.token`, 4.5) for a batch of `android` sessions only, or the 3DS token (`3ds.token`) for a batch of `import:3ds` `daily` `nintendo3ds` rows only (anything else with either: 403) | JSON array of observations (4.3 shape, `source` `mac`, `tv` or `android`, or `import:<name>` (`[a-z0-9-]{1,32}`) with kind `total` or `daily`; each with a `dedupe_key`). Returns `{ "stored": n, "duplicates": m }`. Senders delete from their spool only after a 200 |
| `GET /` | `?t=<token>` (answered with an HttpOnly, SameSite=Lax cookie and a 303 to `/`) or that cookie; otherwise a 401 page with no data | The report page (WP9) |
| `POST /v1/resolve` | bearer token, or the page's cookie plus same-origin and `X-CSRF` | A user decision from the report (merge, split, primary, reset, assign, hide, restore; body in `core/report/Resolve.kt`) → `alias`/`assign`/`visibility` observations, then a synchronous derive; answers `{"stored":n}` |
| `GET /v1/export?since=<id>&limit=<n>` | bearer token only (no cookie) | Observations with id > since in id order as JSON Lines (`application/x-ndjson`), one line per stored row: `id, source, kind, observed_at, source_game_id, title, platform, payload (object), dedupe_key`. A page holds at most `limit` (default and cap 5000) rows and about 2 MB; `X-Last-Id` (id of the last row sent, or `since` when none), `X-More` (`1` when more rows follow) and `X-Count` say how to ask for the next. Streamed from a cursor, no `Content-Length`. WP10 backup |
| `POST /v1/restore` | bearer token only | JSON array (at most 5000 rows, 1 MB) of rows as `/v1/export` writes them (`id` ignored): any stored source (`psn xbox steam ea nintendo mac tv android gpg manual import:<name>`) and kind, same field checks and `INSERT OR IGNORE` on `dedupe_key` (a row without one gets `restore:<sha256>`); answers `{stored, duplicates}`, then derive is requested as after any write. `tools/restore` |
| `POST /v1/story` | bearer token, or the page's cookie plus same-origin and `X-CSRF` (as `/v1/art`) | A story-completion decision from the game page's Advanced section: the payload of a `story` observation (4.2), validated by `StoryOverrides.parseBody` (64 KB, `Content-Length` required); stored after every earlier `story` row, then that one game's `story_result` is recomputed for story changes. Active Discover Played keys accept `finished` and `reset` directly and read the decision without a derived game row. Trophy changes are read directly by the report. Answers `{"stored":1}`; 400 for a bad payload or an unknown game or achievement. `tools/story-pin` sends the same payloads through `/v1/restore` instead |
| `POST /v1/continue` | same as `/v1/want` | A game page path in `game` and a boolean `drop`. The receiver resolves the path and records the choice for every linked source key in one transaction. |
| `POST /v1/want/move` | same as `/v1/want` | Send `{"move":"14","before":"12"}` using saved page IDs, or set `before` to null to move to the end. Both IDs must be current and distinct. Records one manual `want` observation with that payload. |
| `POST /v1/discover` | same as `/v1/want` | Send `{}` to read cached shelves or an IGDB id in `played`, `unplay`, `dismiss` or `restore` to update Discover preferences. The `played` action accepts an optional `platforms` array. Returns escaped markup in `html`. Send `editPlayed` with the IGDB id and `platforms` to replace the selection on an active Played entry, returning empty `html`. |
| `POST /v1/played/bulk` | same as `/v1/want` | Add played games (Library). `{"browse":<IGDB platform id>,"offset":0,"filter":""}` answers a page of 40 of the platform's most-rated games as escaped markup (`{html, more}`); `{"match":"<pasted text>","platform":"<default id or empty>","start":0}` matches 5 of the pasted lines from `start` in one IGDB multiquery (`{html, total, next}`, `next` null at the end); `{"save":[{"id":7,"platforms":[8],"completed":true}]}` (at most 200) stores one `played` observation per game not already played, plus the game page's undated `finished` story decision for each new game marked `completed`, in one transaction (`{stored}`). A save may name only games a browse or match answer showed (kept in memory, 2000 at most). 400 with a message for a bad body, an unknown platform, too many lines, or IGDB unavailable, busy or unconfigured. |
| `POST /v1/merge-options` | same as `/v1/want` | The game page's "Merge with another game" choices. `{"key":"<source>|<source_game_id>"}` (one of the game's keys) answers the search list's rows in `html` (`<li hidden>` around a `.merge-hit` button with `data-k` and `data-name`, the report's tile and the name): every other tracked game by name with its first key, and the games added by hand ("Added by hand"), sorted by name. Reads only. 400 for a body without a key. |
| `POST /v1/want/search` | same as `/v1/want` | Send `{"title":"Outer Wilds"}` to search IGDB. Returns JSON containing escaped result markup in `html` for up to ten choices. No play or list writes. |
| `POST /v1/want` | bearer token, or the page's cookie plus same-origin and `X-CSRF` | A `want` decision with a title of 1–512 characters and a boolean `add`. A selection may also include the IGDB fields above. Same body limits as goals. Returns `{"stored":1}` or 400 for invalid input. |
| `POST /v1/goals` | bearer token, or the page's cookie plus same-origin and `X-CSRF` (as `/v1/story`) | A goal decision (`Goals.parseBody`, 64 KB, `Content-Length` required): the payload of a `goal` observation (4.2), where a list may be sent as `"text"` (one goal per line, `GoalText`). `Db.storeGoal` requires a known game key and, for progress, a goal of the current list (400 otherwise); a new list, or progress on a story goal, also stores the `story` decision the list implies (`finished` on the day of the last story goal, else `not_finished`) when it differs from the one in force, then recomputes that game's story. Answers `{"stored":1}` |
| `POST /v1/prefs` | as `/v1/goals` | A rating, favourite or bookmark (`Prefs.parseBody`): the payload of a `pref` observation (4.2). `Db.storePref` requires a known game key (400 otherwise). Answers `{"stored":1}` |
| `GET /game/<source>%7C<source_game_id>` | the page's cookie only (not `?t=`); otherwise a 401 page with no data | One game's detail page (`core/report/GamePage.kt`). The key is any source key of the game, resolved through `game_aliases`, so links survive merges and rebuilds; an unknown or malformed key gives a 404 page with a link back. Same CSP and headers as `GET /` (CSP `img-src` lists the exact image hosts of `ArtUrls.IMG_HOSTS`, plus `*.nintendo.net`/`*.nintendo.com` until Nintendo's real host is seen, plus `'self'` for the page's own `/favicon.svg`; `Referrer-Policy: no-referrer`) |
| `POST /v1/art` | bearer token, or the page's cookie plus same-origin and `X-CSRF` (as `/v1/resolve`) | `{"use":"platform"|"sgdb","keys":[KEY,...]}` (body parsed by `Resolve.parseArt`; `use` may also be `sgdb` with `sgdbId`, or `igdb` with `igdbId` (a number or an igdb.com/games/ address), to pin a match by hand): "platform" makes the game of those keys use the platforms' images instead of its SteamGridDB match (`sgdb_game.status = 'cleared'`), "sgdb" undoes it; answers `{"changed":n}`. Each key's decision is stored as an `art` observation (kept in the backup), then applied to `sgdb_game` and the art rows (`Db.storeArtChoice`). The earlier `GET /art/...` image route is gone: images are links, not files (schema v7) |
| `GET /replay`, `GET /replay?y=<year>` | the page's cookie only (as `/game/…`); otherwise a 401 page with no data | The year's Replay (`core/report/ReplayPage.kt`), a story of full-screen slides in the manner of the year-end recaps of music and video services. Without `y` (or with an unreadable one) the default year: this year, last year until 14 January. Same CSP and headers as `GET /` |
| `GET /favicon.svg` | none | The Playd mark as an SVG (`core/report/Favicon.kt`; the pages link it with `<link rel="icon" type="image/svg+xml" href="/favicon.svg">`, including the 401 and 404 pages). A constant string with no data, `Cache-Control: public, max-age=604800`, its own CSP (`default-src 'none'; style-src 'unsafe-inline'`), `nosniff`, no cookie. Only a GET of this exact path |
| `GET /manifest.webmanifest`, `GET /app-icon-{192,512}.png`, `GET /app-icon-maskable-{192,512}.png` | none | The web app manifest (`core/report/WebApp.kt`; linked from every page next to the favicon, `<link rel="manifest" href="/manifest.webmanifest">`) and its PNG icons, class-path resources: `any` (`brand/playd-icon.png` scaled) and `maskable` (the mark at 80 % on a full-bleed square of its purple). Constants with no data, `Cache-Control: public, max-age=604800` (the manifest: a day), CSP `default-src 'none'`, `nosniff`, no cookie. Manifest is `application/manifest+json`: name Playd, start URL and scope `/`, `display: standalone`. Only a GET of these exact paths |
| `POST /v1/gpg` | bearer receiver token only (no cookie; the phone token gets 401) | The Mac's Google Play Games push (WP14 part B, `tools/gpg.ts push`, daily by launchd): `{"player_id","gamer_tag","fetched_at","games":[{"app_id","package","name","last_played","unlocked","total","icon"}],"achievements":[{"app_id","package","id","unlocked_at","xp","name","description","icon","rarity"}]}` (unlocked achievements only; any field may be null; `player_id`/`gamer_tag` ignored). `Content-Length` required (411), at most 1 MB (413), at most 2000 games and 20000 achievements (400). Parsed by `core/ach/AchGpg.kt`; stored in one transaction (`Db.commitGpg`: `achievements` and `ach_items` rows keyed `('android', <package>)`, and one `total` observation per game with a last played), then a `runs` row (source `gpg`, count = achievements new to the db) and a derive request. Answers `{"games":n,"achievements":n,"skipped":n,"stored":n}` (games and achievements accepted, entries skipped for having no package / id / name or being duplicates, new `total` observations); 400 `{"error":…}` for a bad payload |
| `POST /v1/refresh` | none (a nudge: it carries and reveals nothing and only books a run) | From the TV watcher (`tv/`) when a console's input stops being used after play: `{"console":"ps5"|"xbox"|"switch"}` (`core/Refresh.kt`; `Content-Length` required, at most 1 KB). Books the early collect run (job 5 or 6, `CollectJob.bookRefresh`) 3 minutes on, never sooner than 10 minutes after the last early run started; a second request moves it, never adds one. A PS5 nudge (or one already booked) forces the PSN titles fetch unless they were fetched in the last 10 minutes. Answers `{"console","run_at"}`; 400 for an unknown console |
| `GET /v1/plays?from=<date>&to=<date>` | bearer receiver token only (no cookie; the phone and 3DS tokens get 401) | The play of a range of local days (`YYYY-MM-DD`, inclusive; `to` defaults to today, `from` to `to`; at most 366 days; 400 for a bad date, `from` after `to` or a longer range), for clients on the TV: Rewind's games mode, a "last played" rating card (`playd_core::report::plays`, `report_queries::load_plays`). Answers `{from, to, today, zone, games, days, sessions}`. `games` holds each game with play in the range, the one played last first (by last day, then the latest moment known that day, as the report's banner orders them): `key` (`source|source_game_id`, the page's link key), `game` (the same as `{source, source_game_id}`, ready for `POST /v1/prefs`), `url` (`/game/…`), `name`, `minutes` (known minutes, null when none known), `days`, `first_day`, `last_day`, `last_played` (the last session's end, else when a day-only source's play arrived that day or the next, else null), `platforms` (`{id, label, minutes, days}`), `art` (`poster`, `backdrop`, `logo`, `icon`, `landscape`: image URLs or null, the large size where there is one; `landscape` is Continue Playing's lead image, the user's thumbnail pick else the landscape art, never a backdrop), `rating` (1–5 or null), `favourite`, `bookmark`. `days`: `{date, key, platform, minutes (null if unknown), approx (an import's approximate day)}`, newest first. `sessions`: closed sessions starting in the range, `{key, platform, start, end}`, newest first. Hidden games are not in it (derive leaves them out). Reads only |
| `GET /v1/health` | none | `{ "ok": true }` only, no data |
| `GET /v1/time` | none | `{"today":"YYYY-MM-DD"}`: today in Playd's time zone, no data (WP17). The 3DS app compares its clock with it before an upload |

The receiver token is a random 32-byte value generated by the app on first start, stored like other secrets, and read
once by the coordinator with `tools/get-receiver-token` (a debug-only export the app writes to `files/outbox/`, read once over `run-as` and deleted; `run-as cat` can't read the Keystore-encrypted `secrets/receiver.token.enc` directly) to configure the Mac agent and TV watcher. Plain HTTP on the home network is
accepted; the token keeps other devices on the LAN out.

**Phone-only token (WP14 part A, 2026-12-17).** `phone.token` (32 random bytes, hex) is generated beside the receiver token on first start. The receiver
accepts it for Android icon uploads and on `POST /v1/observations` for a batch whose every observation is source `android`, kind `session`
(`ReceiverLogic.phoneMayStore`): any other batch is a 403; `POST /v1/report-session` gives it the report's session cookie value (2026-12-19, so a paired phone opens the report); every other route
(report, export, restore, resolve, art, story) treats it as a wrong token (401).
It reaches the phone only in the pairing QR code (TV screen, "Pair Android phone", hidden after 60 s, window marked secure), as
`playd-pair://pair?h=<private IPv4>&p=<port>[&ts=<MagicDNS name>]&t=<token>` (`core/report/PhonePair.kt`). Each accepted batch with `android`
observations also writes a `runs` row (source `android`, ok, count = stored), which the report's Sources section shows as the phone's "Last send".

**3DS token (WP17 S1, 2026-12-23).** `3ds.token` (32 random bytes, hex) is made with the first 3DS pairing code, on either host
(`playd_core::setup::pair_3ds`, `playd_host::pair_3ds`). The receiver accepts it only on `POST /v1/observations` for a batch whose every
observation is source `import:3ds`, kind `daily`, platform `nintendo3ds` (what `tools/import-3ds` makes): any other batch is a 403; every
other route (restore, export, report, report-session, setup, icons, decisions) treats it as a wrong token (401). Each accepted batch writes
a `runs` row (source `import:3ds`, ok, count = stored), shown as the 3DS's "Last send" in Sources and on the TV screen; the receiver
token's batches (`tools/import-3ds`) write none. The 3DS cannot read a QR code well and 64 hex digits are too many to type, so it pairs by
a short code: Settings "This server", "Pair a 3DS" on the home server (`POST /v1/server`, `pair-3ds`), or "Pair 3DS" on the SHIELD's
status screen (`Native.qr(…, "3ds", lan)`, made in Rust), each showing the code with the address to type (the same private IPv4 rule as
the phone's pairing). A code is 8 characters from `ABCDEFGHJKMNPQRSTUVWXYZ23456789` (no 0/O/1/I/L), shown `ABCD-EFGH`, valid 10
minutes, one use; a new code replaces the old. Only its hash is kept (secret `3ds.pair.code`, with its expiry and wrong tries); 5 wrong
tries void it, and at most 10 tries a minute count across codes (`3ds.pair.limit`), so 31⁸ codes cannot be guessed. A try with no code
made counts and writes nothing. The 3DS sends `POST /v1/pair-3ds` and keeps the token (in its own save data). Neither a code nor the
token is ever logged: the log says "3DS pairing code made", "3ds token generated" and "3DS paired". A new code pairs the same token; to
revoke it, push a new 64-hex value (`tools/push-secret 3ds.token` on the SHIELD, `playd secret set 3ds.token` on the home server) and
pair the 3DS again.

### 4.4a Doze allowlist (set once per install)

The SHIELD goes into deep doze when idle, and deep doze holds the hourly job until a maintenance window and cancels forced runs. That was seen 2026-12-16. The app is on the user doze allowlist, so it runs on time:
`adb shell dumpsys deviceidle whitelist +io.github.robhannan.playtracker`
This survives reboots and `adb install -r`, but not an uninstall. Check it with `adb shell dumpsys deviceidle whitelist | grep playtracker`, and remove it with `whitelist -io.github…`. The job's own limits (audio deferral, CPU, network) still apply.

JobScheduler ids (`CollectJob`): 1 the hourly periodic job; 2 the one-off audio deferral (15 minutes, at most 8 in a row); 3 and 4 the one-off catch-up runs
(10 minutes apart, booked while achievement items or icons are still to be fetched, taking turns because a running job counts as pending); 5 and 6 the early run
the TV asks for (`POST /v1/refresh`; taking turns like 3 and 4; extra `force_psn`, carried into an audio deferral; retried after a 60 s linear backoff when another run is in progress). A stale periodic job
(no start for 2 hours) is cancelled and scheduled again. Forcing the periodic job with `cmd jobscheduler run -f … 1` moves its next window a whole period on, so
do not force it repeatedly.

Debug builds only act on these files in `files/` (made with `run-as`, never in a release build): `debug-ignore-audio` (a forced run ignores playback),
`debug-force-psn` (fetch the PSN titles now, one-shot), `debug-force-derive` (rebuild the derived tables, one-shot), `debug-fake-source` (enable the dummy source).

### 4.5 Secrets on the SHIELD (`android/Secrets.kt`)

- An AES-GCM key in the Android Keystore (alias `play-tracker`), non-exportable.
- Each secret is a file `files/secrets/<key>.enc` holding IV + ciphertext.
- **Setting one from the report:** Settings, "Accounts and keys" (`core/setup/Setup.kt`, `POST /v1/setup`, `POST /v1/setup/nintendo`): see the
  findings entry "Settings: Accounts and keys". The keys and the Keystore store are the same as below.
- **Setting one from the Mac:** the value is pushed through stdin into an inbox the app ingests on its next start or job:
  `tools/push-secret <key>` (reads the value from the Mac's stdin without echo, then
  `adb shell "run-as io.github.robhannan.playtracker sh -c 'umask 077; cat > files/inbox/<key>'"`); the app encrypts
  each inbox file into `secrets/` and deletes it (since WP16 R8 the Rust library reads the inbox and hands each value to the Keystore
  store through `NativeShell.secretPut`; it never writes a value anywhere else).
- Keys:

| Key | Holds | Set by |
|---|---|---|
| `steam.apikey` | Steam Web API key | user → push-secret |
| `steamgriddb.apikey` | SteamGridDB API key (steamgriddb.com/profile/preferences/api); without it artwork comes from the platforms only | user → push-secret |
| `igdb.clientid`, `igdb.secret` | Twitch application client id and secret for IGDB (dev.twitch.tv/console; client credentials); without them there are no game details | user → push-secret |
| `igdb.token`, `igdb.token.expires` | IGDB access token (about 60 days) and its end time (epoch seconds) | the app, renewed a day before it ends or on a 401 |
| `psn.npsso` | PSN NPSSO value (from a signed-in browser) | user → push-secret |
| `psn.refresh` | PSN refresh token (rotates) | the app |
| `tailscale.host` | the SHIELD's full MagicDNS name (exactly four labels ending `.ts.net`, no scheme or port), for the "Show Tailscale link" QR code | user → push-secret |
| `xbox.openxbl` | OpenXBL API key (from xbl.io, signed in with the user's Xbox account) | user → push-secret |
| `nintendo.session` | Nintendo Account session token for Parental Controls (about 2 years) | `node tools/auth-nintendo.ts start` then `finish` on the Mac: keeps it in the Keychain and pushes it |
| `ea.session` | EA app sign-in: the accounts.ea.com cookies `sid`, `remid`, `_nx_mpcid` as a JSON object (remid lasts months) | the phone app's EA sign-in screen (report Settings, Accounts) through `POST /v1/ea-session`; or `swift tools/auth-ea.swift` on the Mac (Keychain copy, then push-secret). Afterwards the app saves the cookies EA rotates on each run |
| `receiver.token` | token for 4.4 | the app, on first start; read with `tools/get-receiver-token` (debug build) |
| `phone.token` | the phone app's token for icon uploads and Android sessions (4.4) | the app, on first start; shown only in the TV's pairing QR code. Revoke by pushing a new 64-hex value with `tools/push-secret phone.token` and pairing again |
| `3ds.token` | the 3DS uploader's token for its `import:3ds` play days (4.4, WP17) | the app, with the first 3DS pairing code; given to the 3DS only by `POST /v1/pair-3ds`. Revoke by pushing a new 64-hex value with `tools/push-secret 3ds.token` (home server: `playd secret set 3ds.token`) and pairing again |
| `3ds.pair.code`, `3ds.pair.limit` | the current 3DS pairing code's hash, expiry and wrong tries; the tries this minute | the app; never set by hand |

Where each credential comes from: Steam steamcommunity.com/dev/apikey (the profile's Game details must be Public); SteamGridDB, profile preferences, API;
IGDB a Twitch application at dev.twitch.tv/console; PSN the `npsso` value shown at `https://ca.account.sony.com/api/v1/ssocookie` when signed in at playstation.com;
Xbox an API key from xbl.io; Nintendo the sign-in flow above. The `steamId` is not a secret: it is `steam.id` in the store, set in Settings (2026-12-21); the build property is only the fallback: `playtracker.steamId` in
`android/local.properties` or `~/.gradle/gradle.properties` (with neither, the Steam source is off, run error `steam id not set`).

---

## 5. Work packages

Each: **Needs** · **Do** · **Produces** · **Accept when** · **Don't** · **Findings** (in section 8).

### WP0 · SHIELD app skeleton and contracts

- **Needs:** nothing. Read `~/dev/tv-scrobbler/android` (build files, `Journal.kt`, `MainActivity.kt`) and copy its
  setup.
- **Do:** the Gradle project in `android/`; `Db.kt` with schema 4.2 and versioned migrations; `Model.kt` (4.3);
  `Secrets.kt` with the inbox (4.5); `Http.kt`; `CollectJob.kt` scheduled with `JobScheduler` (periodic 1 h, flex 15
  min, requires network, persisted across reboot), including the audio-playing deferral (section 3); `Receiver.kt` with
  `/v1/health` and `/v1/observations`; `MainActivity` showing receiver address, each source's last run, and the job's
  next time; a fake source that emits one observation; `tools/push-secret`. `.gitignore`: `data/`, build outputs,
  `local.properties`.
- **Produces:** an installable debug APK; unit tests for `Model` and the inbox file format.
- **Accept when:** installed on the SHIELD, the fake source writes one observation per job run (`adb shell cmd jobscheduler
  run -f io.github.robhannan.playtracker <id>` forces one); a `curl` POST from the Mac with the token stores an
  observation, a resend is counted as a duplicate, a wrong token gets 401; after `adb reboot` the receiver and the job
  come back by themselves; `tools/push-secret test.key` round-trips (a debug-only screen shows its first 2 characters)
  and no plaintext remains in `files/inbox/`.
- **Don't:** add real sources.

### WP1 · Steam (Steam Deck, Steam on Mac)

- **Needs:** WP0. A Steam Web API key (`steam.apikey`) and the user's SteamID64 (not secret; a build or config value).
  The Steam profile's "Game details" must be readable by the key's owner; if the API returns no games, ask the
  coordinator to have the user change it.
- **Do:**
  1. Spike (from the Mac, with `curl` or a tool script, key from the coordinator): `IPlayerService/GetOwnedGames/v1`
     (`include_appinfo=1&include_played_free_games=1`) and `IPlayerService/GetRecentlyPlayedGames/v1`. Record which
     fields exist on real data (expected: `playtime_forever`, `playtime_2weeks`, `rtime_last_played`, and per-OS splits
     like `playtime_mac_forever`, `playtime_linux_forever`, `playtime_deck_forever`).
  2. `core/sources/SteamParse.kt`: from a response and the previous state, the `total` observations for games whose
     total or last-played changed. Separate totals per platform from the per-OS fields (`deck`, `mac`), remainder as
     `steam`.
  3. `android/sources/SteamSource.kt`: one or two requests per run. Use `GetRecentlyPlayedGames` each hour and
     `GetOwnedGames` once a day (it's large), to keep within the network budget.
  4. Note in Findings: non-Steam games on the Deck (emulators, shortcuts) aren't visible here.
- **Accept when:** with fixtures, a played game produces exactly one new total and unplayed games none; live, after the
  user plays on the Deck, the per-OS split matches the Deck's own playtime for that game.
- **Don't:** use Steam store or community HTML pages.

### WP2 · PlayStation (PS5)

- **Needs:** WP0. The user's NPSSO: signed in at playstation.com, the `npsso` value from
  `https://ca.account.sony.com/api/v1/ssocookie`, collected by the coordinator with a secret prompt and pushed as
  `psn.npsso`.
- **Do:**
  1. Spike: the community-documented flow (the `psn-api` npm package's source is the reference; read it, don't depend
     on it): NPSSO → authorization code → access and refresh tokens; then the played-games list for `me`
     (`gamelist/v2/users/me/titles`, categories `ps4_game,ps5_native_game`). Expected per title: `titleId`, `name`,
     `category`, `playCount`, `firstPlayedDateTime`, `lastPlayedDateTime`, `playDuration` (ISO-8601 duration). Confirm
     each on real data; record token lifetimes seen.
  2. `PsnSource`: keep the refresh token in `psn.refresh`, refresh before expiry, fall back to NPSSO when it's
     rejected; when both fail, record the run error `PSN needs a new NPSSO` and write nothing.
  3. `PsnParse`: one `total` per title whose `playDuration` or `lastPlayedDateTime` changed. Platform from `category`
     (`ps5_native_game` → `ps5`, `ps4_game` → `ps4`, keeping the category in the payload).
  4. Schedule (decision 2026-12-15): the titles list (about 692 KB) is fetched at most every 3 h, not every hourly run
     (`PsnSchedule`, details in section 8). Skipped runs make no Sony request.
- **Accept when:** after the user plays a PS5 game for a known time, the next run's delta is within a few minutes; a
  deliberately broken refresh token recovers through NPSSO.
- **Don't:** call friends or presence endpoints. Don't log tokens or `accountId`. (User decision 2026-12-15, "Achievements" in section 8: the trophy summary, list and mapping endpoints are allowed now; friends and presence still are not.)

### WP3 · Xbox (Series S)

- **Needs:** WP0. The user's OpenXBL API key (`xbox.openxbl`): the user signs in at `xbl.io` with their Xbox account
  and creates a key; the coordinator collects it with a secret prompt. **Route decided by the user (2026-12-15):
  OpenXBL.**
- **Do:**
  1. Spike with OpenXBL: title history (`/api/v2/player/titleHistory`, with `lastTimePlayed`) and per-title
     `MinutesPlayed` from its stats endpoint. Record the exact endpoints, response fields and the free tier's request
     limits, and fit the schedule to them (e.g. title history hourly, stats only for titles whose `lastTimePlayed`
     moved). Only if OpenXBL can't give usable data, write up the direct Xbox Live route (Microsoft OAuth → XSTS →
     `titlehub`/`userstats`) as a fallback and ask the coordinator before building it.
  2. `XboxSource`/`XboxParse`: `total` observations as in WP1/WP2. Requests go to `xbl.io` with the key in the
     `X-Authorization` header (confirm in the spike). Titles without `MinutesPlayed` give
     `minutes: null` with `last_played`, so derive can still mark the day as played.
- **Accept when:** a known Series S session appears with sensible minutes, or is clearly marked minutes-unknown.
- **Don't:** use social endpoints. (Achievements: the title history's `achievement` block is used since 2026-12-15, no extra requests; see "Achievements" in section 8.)

### WP4 · Nintendo (Switch 2) via Parental Controls

The riskiest source: unofficial, and Switch 2 support is unverified. Do the spike first and stop if it fails.

- **Needs:** WP0. The user installs the **Nintendo Switch Parental Controls** phone app and links the Switch 2 with no
  restrictions set (agreed by the user, 2026-12-15). A one-time Nintendo Account sign-in in a browser on the Mac.
- **Do:**
  1. Spike from the Mac (`tools/`, TypeScript): the reverse-engineered Parental Controls API, with `nxapi` (its `pctl`
     commands: auth, devices, daily and monthly summaries) as the reference. Find out:
     - whether a **Switch 2** appears as a device and returns daily summaries (crucial unknown),
     - what a daily summary holds per game (expected: application ID, title, minutes that day) and how far back it goes,
     - how the session token is obtained (sign-in, a redirect URL the user copies back once) and how long it lasts.
     **If the Switch 2 isn't supported, stop, write it up, and tell the coordinator.** The fallback is the TV watcher
     (WP6) giving "Switch 2 on, game unknown" intervals that the user names in the report (WP9).
  2. `tools/auth-nintendo`: the one-time sign-in on the Mac; pushes `nintendo.session` to the SHIELD.
  3. `NintendoSource`/`NintendoParse` in the app: token exchange and daily summaries (reimplemented in Kotlin; record the
     endpoints in Findings). One `daily` observation per (game, date), re-emitted when a day's minutes grow
     (`dedupe_key` includes the minutes). On first run, fetch as many past days as the API gives.
- **Accept when:** after a known Switch 2 session, that day's minutes match the Parental Controls app.
- **Don't:** change any parental-control setting; only read summaries.

### WP5 · Mac agent (games on the Mac, exact sessions)

- **Needs:** WP0 (receiver API and token).
- **Do:**
  1. A Swift command-line agent run by launchd at login (`~/Library/LaunchAgents/io.github.robhannan.play-tracker.plist`,
     `KeepAlive`). It listens to `NSWorkspace` notifications (launch, terminate, activate, deactivate, `willSleep`,
     `didWake`, screen lock and unlock). No polling.
  2. "Is it a game": the app's `LSApplicationCategoryType` is `public.app-category.games` or a
     `public.app-category.*-games` subtype, plus allow/deny lists in a config file (Steam itself isn't a game; a game
     run through Steam or CrossOver is).
  3. A session is the time a game is running **and** frontmost, with the Mac awake and unlocked; switching away for
     under 2 minutes doesn't split it. Sessions go to a spool file
     (`~/Library/Application Support/play-tracker/spool.jsonl`), the open one written at start with `end: null`.
  4. Sending: on session end, on wake, and at agent start, POST the spool to the SHIELD receiver; remove entries only
     after a 200. If the SHIELD is unreachable, try again at the next of those events (no timer).
  5. Steam games on the Mac also show in WP1's `mac` totals. Mark sessions whose app is inside a Steam library
     (`payload.via: "steam"`) so derive (WP7) uses these exact sessions and drops Steam's `mac` delta for those days.
- **Produces:** `mac-agent/` with `make install`/`make uninstall`; the receiver token in the Mac Keychain (service
  `play-tracker`, account `receiver.token`).
- **Accept when:** playing a game 5 minutes, switching away 1 minute and back, then quitting gives one ~6-minute session
  on the SHIELD; with the SHIELD unplugged the session waits in the spool and arrives after it's back and the Mac next
  wakes or ends a session.
- **Don't:** take screenshots, read other apps' windows, or need Screen Recording or Accessibility permission.

### WP6 · TV console-on watcher (optional; exact times for console play)

- **Needs:** WP0 (receiver). SSH to the TV. Read `~/dev/input-home/` first: it already follows the foreground HDMI app
  and picture state by subscription.
- **Do:**
  1. Spike on the TV: which HDMI input each console uses, and whether the TV knows device names over HDMI-CEC from a
     method that **isn't** `getHDMISignalInfo`. If names aren't available, a fixed map in config (`hdmi2: PS5`, …).
  2. A watcher service installed like input-home (`/media/developer/play-tracker-tv`, init script in
     `/var/lib/webosbrew/init.d/`): a `console_on` interval starts when a console's input is on screen **with a
     picture** and the TV is on, and ends on picture loss, input change or TV off. Same dwell rules as input-home.
  3. Sending: append intervals to a spool file on the TV and POST them to the SHIELD receiver when each interval ends
     (and at start-up for anything left); remove only after a 200.
  4. Ask the coordinator whether to add this to input-home or run separately with its own subscriptions. Either way
     don't change input-home's behaviour.
  5. **Built (2026-12-17, `tv/`, see section 8):** when the watcher sees the PS5 input go off, request an immediate PSN fetch (later also Xbox and
     Nintendo), so console play shows up soon after it ends instead of up to 3 h later. The hook exists: set
     `force_next: true` in the psn `source_state` (`PsnSchedule.withForceNext`); the trigger (receiver endpoint or job
     reschedule) is for this WP to design.
- **Accept when:** 10 minutes on the PS5, then back to TV, gives one ~10-minute PS5 interval on the SHIELD; turning
  the console off ends the interval when the picture went.
- **Don't:** poll `eim/getHDMISignalInfo`, grab input devices, or touch the scrobbler's or input-home's files.

### WP7 · Derive: totals → days, one game across platforms

**Platform tags (2026-12-21).** Recognised trailing tags such as `(PC)` are removed from the display title and name matching key. Raw source titles remain available for platform detection and source details. Explicit splits keep the source title. Multiple Xbox aliases can contribute distinct detected platforms to the same game. The v2 derive signature triggers one rebuild of existing libraries. Verified with `:app:testDebugUnitTest :app:assembleDebug` (715 passed, 11 skipped). A local replay of the SHIELD observations changed only the Halo 2 title and preserved the game count, aliases and total minutes.

- **Needs:** WP0; fixtures from WP1 and WP2 (live sources not required). All in `core/derive/`, tested on the Mac.
- **Do:**
  1. `Totals.kt`: for each (source, game), walk `total` observations in time order; minutes added between two
     snapshots are play on the local date of the later `last_played`. If the window spans several days (the SHIELD was
     off, the API was down), spread the delta evenly over the dates from the earlier `last_played` to the later one.
     Ignore and log negative deltas. A game's first snapshot is a **lifetime total** (`lifetime_totals`), not play that
     day. A `last_played` that is missing, or no later than the earlier snapshot's observation, is stale: the whole delta
     goes on the local date of the later snapshot (2026-12-23, see "Derive: stale Steam last played" in section 8).
  2. `daily` observations map straight to `play_days`. `session` observations sum into `play_days`
     (`basis = 'sessions'`); where a day has both sessions and a delta for the same game and platform, sessions win
     (covers Steam-on-Mac, WP5 step 5).
  3. Minutes-unknown totals give a `play_days` row with `minutes = 0`, `minutes_known = 0`.
  4. `Games.kt`: canonical games. Exact rules first (same Steam appid across `deck`/`mac`/`steam`; PS4 and PS5 versions
     when the API links them) → `how = 'exact'`. Then normalised names (case, punctuation, ™/®, suffixes like "Deluxe
     Edition", "PS5", "Nintendo Switch 2 Edition", "Remastered" only when both sides have it): equal normalised names
     **are merged automatically** with `how = 'name'`, which the report tags "merged by name" with a one-click split
     (user decision, 2026-12-15). Only equal normalised names merge; similar-but-different names (edit distance,
     subtitles) never do. `alias` observations (the user's merges and splits, `how = 'user'`) override both.
  5. Derive drops and rebuilds all derived tables in one transaction. It runs after each job and after each receiver
     write that changes data, debounced to once a minute.
- **Accept when:** tests pass for: a normal hour, two days without runs, a total corrected downward, a first sighting,
  one game on two platforms (exact ID), the same name on PS5 and Switch 2 (merged, tagged `name`), a user split that
  survives a rebuild, a Steam `mac` delta superseded by Mac sessions; rebuilding twice gives identical tables; a
  rebuild over a year of synthetic data takes under 2 s on the SHIELD.
- **Don't:** make network calls.

### WP8 · Console sessions (needs WP6)

- **Needs:** WP6 data, WP7.
- **Do:** `core/derive/Sessions.kt`: for each `console_on` interval, find the games played on that console that day
  (WP7). One game: the interval is its session (`basis = 'inferred'`), trimmed toward the game's minutes when the
  interval is more than 10 minutes longer (menus, store). Several games: split by their `last_played` times where the
  source gives them (PSN, Xbox); otherwise leave the interval as `unknown_game` with the day's games as candidates.
  Switch 2 without Nintendo data: `unknown_game` for the user to name. `assign` observations (user decisions) override.
- **Accept when:** one PS5 game and one 2-hour interval → one 2-hour session; two games are split by last-played times
  or left unassigned, never guessed.

### WP9 · Report

- **Needs:** WP7 (WP8 optional).
- **Do:**
  1. `GET /` on the receiver serves one self-contained page (`core/report/Html.kt`; no external requests except artwork images, see section 3): this week and
     last week by day (game, platform, minutes, session times where known); per-game totals (lifetime plus tracked
     since); last played per game; each source's status (last good run, error such as "PSN needs a new NPSSO", with
     the fix); a "merged by name" tag on games merged with `how = 'name'`; items to resolve: unknown-game intervals.
  2. Actions on the page: split a merged game, merge two games by hand, name an unknown interval's game. Each
     `POST /v1/resolve` and is stored as an `alias`/`assign` observation so rebuilds keep it.
  3. `MainActivity` on the SHIELD shows the page's address and a one-line summary of this week.
- **Accept when:** a name-merged game shows its tag and splitting it survives a rebuild; the page loads on a phone on
  the home network, works at phone width and desktop, in light and dark;
  resolving an item survives a full rebuild; rendering a year of data takes under 300 ms on the SHIELD.
- **Don't:** publish the page anywhere; it holds personal data.

### WP10 · Operation, backup, failure notices

- **Needs:** WP0, any real source.
- **Do:**
  1. Backup: the Mac agent, when the Mac wakes and at most once a day, pulls `GET /v1/export?since=<last id>` into
     `~/Library/Application Support/play-tracker/backup/observations.jsonl`. (Observations are the source of truth, so
     this file plus a reinstall restores everything: add `tools/restore` that POSTs it back.)
  2. Failure notices: a source failing for 24 hours shows on the report and in `MainActivity`; the Mac agent also posts
     one macOS notification per day per failing source when the Mac is on.
  3. Log rotation for the app's journal (cap 256 KB, as in tv-scrobbler).
  4. `README.md`: install the app, set secrets, install the Mac agent and TV watcher, restore from backup, uninstall.
- **Accept when:** uninstalling and reinstalling the app, then `tools/restore`, gives an identical report; a revoked
  key produces one notice a day, not one an hour.

### WP11 · Backfill

- **Needs:** WP1–WP4, WP7.
- **Do:** Document what each source gives on first run: Steam, PSN and Xbox give lifetime totals and last-played dates
  only (no history) → `lifetime_totals`; Nintendo gives daily history as far back as its API allows (record how far).
  Optionally, importers for personal-data exports the user requests from Sony, Microsoft or Nintendo (check what play
  history each holds, as was done for Disney+ in `~/dev/tv-scrobbler`): Mac-side scripts in `tools/` that POST
  `import:<name>` observations with stable `dedupe_key`s.
- **Accept when:** running a backfill or import twice adds nothing the second time.
- **Later:** older consoles (3DS, Wii U, Switch 1, PS2/PS1 cards, Analogue Pocket, Xbox 360, Wii): unverified notes in
  `docs/LEGACY-CONSOLES.md` (2026-12-23). The 3DS is verified and its importer started: see section 8, "WP11 · Backfill:
  3DS play history".

### WP12 · Performance check on the SHIELD

- **Needs:** WP0, and again after WP1–WP4 and WP9 land.
- **Do:** Measure against the budget in section 3, for a week of normal use:
  - CPU and wall time per run from the `runs` table;
  - `adb shell dumpsys meminfo io.github.robhannan.playtracker` (PSS) at idle and just after a run;
  - `adb shell dumpsys batterystats` / `dumpsys jobscheduler` for wake-ups and job timing;
  - network per run (`dumpsys netstats detail` for the app's uid);
  - database size.
  Also check by hand that a 4K video and a GeForce NOW session started at a job's scheduled time aren't affected (job
  deferred, no stutter).
- **Accept when:** every measure is inside the budget, with the numbers in Findings. If not, fix or report to the
  coordinator before more sources are added.

### WP13 · "Last played" card on the TV's Home (later; potential)

- **Needs:** WP9. Read `~/dev/tv-scrobbler/cleanyourtv/` (the Trakt "last watched" card) first: the TV's Home is
  CleanYourTV's launcher (theme Horizon), so a Home widget is a CleanYourTV add-on card, and card files must be inlined
  into `card.html` (Chromium 68's sandboxed card frame refuses files beside it).
- **Do:** add `GET /v1/card` to the receiver (token required): the last game played, platform, when, and this week's
  minutes, as small JSON. A CleanYourTV add-on card that fetches it, styled like the Trakt card. Store the receiver
  token where the Trakt card keeps its config.
- **Accept when:** the card shows the latest game within an hour of play and stays blank (no error box) when the SHIELD
  is off.
- **Don't:** change the Trakt card or the scrobbler. Only start when the user asks for it.

### WP14 · Android phone: Google Play games (exact sessions and Play Games achievements)

The user plays Google Play games on an Android phone. There are two parts, and **both are required** (decision 9 in section 7):
a phone app for exact sessions, and Google Play Games achievements. Part B is unofficial and the riskiest, so its spike (B1) starts
at once, alongside part A.

Researched 2026-12-17 (documentation only; nothing run against Google):
- **Official Play Games Services API: no.** `GET games/v1/players/me/achievements` returns only the calling game's own
  achievements, and the cross-game call (`multipleApplicationPlayerIds`) covers only one developer's games. Nothing lists the
  player's games or when they were last played.
- **Takeout and the Data Portability API:** the Play schema (`play.installs`, `play.library`, …) has install and update times
  only, and `myactivity.play` has dated "Installed…" and "Visited…" entries. No Play Games schema page was found (no
  achievements, last played or play time). Not yet checked against a real export.
- **The Play Games profile** (Play Games app, Play Store, `play.google.com/games/profile`) has, since the late-2025 update,
  the games played, how long, recent play and achievements, across the account's Android devices (and probably Google Play
  Games on PC). There is no public API for it.
- **Android usage events** (`UsageStatsManager`) give exact foreground times per app on the device itself. Any app can read
  them once the user turns on Usage access in Settings. Event-level data is kept only for a short time (believed to be
  about a week; check it on the phone).

- **Needs:** WP0 (receiver API), WP7 (derive sessions), the achievements phase (section 8, Achievements). The user's
  Android phone (Android 17, told 2026-12-17; part A needs Android 10 or later for the activity resumed and paused events)
  with Usage access granted to the app. For B, the user signs in to Google once in a browser on the Mac.

**Part A · phone app (sessions)**
- **Do:**
  1. A second application module in `android/` (`phone/`, package `io.github.robhannan.playtracker.phone`, minSdk 29,
     same toolchain, **no third-party libraries**). The pure logic (event stream to sessions, game detection rules, spool,
     wire JSON) goes in a `core/` folder with no `android.*` imports, unit-tested on the Mac like the SHIELD app's.
  2. **Reading play:** a periodic `JobScheduler` job (about 60 minutes, persisted; no service, no wake lock, no alarms) reads
     `UsageStatsManager.queryEvents` from its stored cursor to now. Events used: `ACTIVITY_RESUMED`, `ACTIVITY_PAUSED`,
     `ACTIVITY_STOPPED`, `SCREEN_NON_INTERACTIVE`, `KEYGUARD_SHOWN`, `DEVICE_SHUTDOWN`. The open session and cursor live
     in the job's state, so a session can span runs.
  3. **Session rules = the Mac agent's (WP5 Findings):** a game in front with the screen on and unlocked; away for 2 minutes
     or less doesn't split; a longer away closes the session at the moment it went away; sessions under 10 s dropped. Port
     `SessionMachine`'s rules and its tests' cases, not the Swift code.
  4. **What counts as a game:** `ApplicationInfo.category == CATEGORY_GAME`, plus allow and deny lists set on the app's
     screen. Built-in non-games: Play Games, Play Store, launchers, the phone app itself. Every package seen by part B is a
     game too.
  5. **Sending:** only closed sessions, as `POST /v1/observations` (4.4) observations: `source` `android`, `kind`
     `session`, `platform` `android`, `source_game_id` the package name, `title` the app label, `payload`
     `{start, end}`, `dedupe_key` `android:<uuid>`, removed from the spool only after a 200. Send at the end of each job
     run when the receiver answers: on the home network (LAN address) or over Tailscale if the phone has it. Otherwise
     sessions wait.
  6. **Pairing:** the receiver address and a token reach the phone without chat or an adb command line. For example, the user
     opens a link from the SHIELD's QR code on the phone and hands it to the app. The token is stored encrypted with the
     phone's Keystore. Decide whether this is the receiver token or a new phone-only token (a new key in 4.5 that the
     receiver accepts only for `POST /v1/observations`), and record why.
  7. **The app's one screen:** Usage access status with a button to the system setting, receiver reachable or not,
     sessions waiting, last send, the allow and deny lists, and the oldest event the phone still holds.
- **Gaps:** if the job hasn't run for longer than the phone keeps events, play is lost. The app records the gap (`android gap`
  in its next send's log line, and on its screen), never invents time.

**Part B · Google Play Games achievements (required)**
- **Do:**
  1. **Spike first** (Mac, `tools/gpg-spike.ts`, raw responses only in `data/`). Try the routes in this order and record
     each in Findings:
     - **Takeout:** the user exports everything Play-related once. Record what it holds. If it has achievements, play time
       or last played, it becomes a WP11-style import (`import:gpg`) for the history before the phone app, whatever the
       live route turns out to be.
     - **Web profile:** with the user signed in on the Mac, capture which requests `play.google.com/games/profile` (and the
       Play Store web profile) make for the games list, last played, play time and per-game achievements, with names,
       descriptions, unlock times and icons. Record the endpoint, request shape and how it is authenticated (cookies,
       `SAPISIDHASH`, anything bound to the browser).
     - **App endpoints**, if the web route lacks achievements: the Play Games and Play Store apps' calls, found by static
       analysis of their APKs (pulled from the phone with the user's OK), not by tampering with the apps.
  2. **Choose the credential, with the user** (record it in section 7). Candidates:
     - (a) browser cookies from a signed-in Google session, pushed with `tools/push-secret` like the PSN NPSSO. These are
       short-lived or rotating, and Google may flag them when used from the SHIELD's address.
     - (b) an Android sign-in "master token" exchanged for tokens scoped to Google's own app. Long-lived, but it equals
       access to the whole Google account, so the Findings must say so plainly before the user decides.
     - (c) anything narrower the spike finds.

     Whatever is chosen: Keystore only, never logged, and the source stops with a run error (no retry storm) when it is
     rejected.
  3. **Amended 2026-12-17 (decision 9a): the Mac fetches, the SHIELD consumes.** The credential stays on the Mac, so there is no SHIELD source
     and no `AchPhase` part: `tools/gpg.ts push` (launchd, daily) fetches and sends the normalised payload to `POST /v1/gpg` (4.4), parsed by
     `core/ach/AchGpg.kt` and stored by `Db.commitGpg`. The bullets below still hold for what is stored; the planner and request limits are the Mac
     tool's (it makes a handful of requests a day, ≤ 1 a second), and the SHIELD makes no Google request at all. See "WP14 · Part B: SHIELD consumer"
     in section 8. Originally: *build it as a SHIELD source* (`core/sources/GpgParse.kt`, `android/sources/GpgSource.kt`, source `gpg`), and its
     achievements as a part of `AchPhase` (`core/ach/AchGpg.kt`):
     - `achievements` and `ach_items` rows keyed `('android', <package>)`, the same key as part A's sessions, so they land
       on the same game. If the profile doesn't give package names, map its game ids to packages and record how.
     - Unlock times go in `earned_at`, icons in `icon` (their host is added to `ArtUrls.IMG_HOSTS`).
     - Like the Steam planner: seed every game once, newest first, over several runs. After that, ask only for games whose
       last played or earned count changed.
     - If the profile also gives per-game play time and last played, emit them as `total` observations (`platform`
       `android`) for each game. Derive already prefers sessions on days that have both, and the first total gives the
       lifetime from before part A.
  4. **Limits:** at most one request a second, a per-run cap on requests and bytes inside the 1 MB run budget (measure the
     seed and the steady state), a 401/403 backs off 12 h like PSN, and a 429 ends the part for the run.
- **If no route works**, stop and tell the coordinator with what each route gave. Don't drop the part or ship a guess.

**Both parts**
- **SHIELD changes (record in 4.2 and 4.4):**
  - `android` in `Observation.RECEIVER_SOURCES` and `RESTORE_SOURCES`; `gpg` in `RESTORE_SOURCES`.
  - Platform `android`, labelled "Android", with its own colour in the shared platform palette.
  - Art and IGDB matched by name, as for Nintendo.
  - The Sources section shows the phone's last send and the `gpg` source.
- **Accept when:**
  - **A:** playing a phone game 5 minutes, switching away 1 minute, back, then closing it gives one ~6-minute `android`
    session in the report. Off the home network the session waits on the phone and arrives after it's back.
  - **B:** for three games with Play Games achievements, the game page's earned and total match the Play Games profile.
    After unlocking one, the count and last unlock update within two hourly runs.
  - **Both:** a game's sessions and achievements show on one game page. `tools/perf-check` shows the SHIELD still inside the
    budget on a `gpg` seeding run and on a steady run.
  - **Phone:** battery use is negligible (the phone's battery page after a day).
- **Don't:**
  - Call any Play Games Services write: `applications/played`, achievement reveal, unlock, increment or set steps, scores,
    events or snapshots. `applications/played` looks harmless but is a write.
  - Read friends, social or presence.
  - Install, update or uninstall anything through the Play Store.
  - Use Accessibility, screenshots, notification access or reading other apps' screens on the phone.
  - Put the Google credential anywhere but the Keystore and the Mac Keychain.

### WP15 · Home server: Playd in Docker on any always-on machine

The SHIELD is one user's always-on device. Other people have a different one: a home server or NAS, a Raspberry Pi, or a
Windows PC that stays on. WP15 makes the same app run there as a Docker container (amd64 and arm64). It keeps the SHIELD
build working.

- **Needs:** nothing new from the user until step 6.
- **Why it is mostly glue.** `core/` (about 16k lines) never imports `android.*`. The receiver is a `ServerSocket`
  (`core/ReceiverHttp.kt`) and outgoing HTTP is `HttpURLConnection`, so both run on a plain JVM as they are. The
  Android-only part is about 5.5k lines in `android/`, and most of it is easy to replace:

  | Piece | On the SHIELD | On a server |
  |---|---|---|
  | Database (`Db.kt`, `ReportQueries.kt`, `StoryRunner.kt`, `DiscoverStore.kt`) | Android `SQLiteDatabase`; nearly all raw SQL (118 `rawQuery`, 43 `execSQL`, 10 `compileStatement`, 3 `ContentValues` counted 2026-12-22) | The same SQL through a small `Sql` interface in `core/`, implemented over Android SQLite and over JDBC |
  | Jobs | `JobScheduler` ids 1 to 6 (4.4a), Doze allowlist | One scheduled executor: the hourly run, the catch-up runs and the early run for `/v1/refresh`, with the same caps |
  | Secrets (4.5) | Keystore AES-GCM key, `files/inbox` through `adb run-as` | AES-GCM files in the data volume, with the key from a Docker secret or a file outside the volume; set through Settings, or `docker exec -i playd playd secret set <key>` with the value on stdin |
  | Receiver token | `tools/get-receiver-token` (debug export through `run-as`) | `docker exec playd playd token`, printed once to that terminal, never logged |
  | Audio deferral | `AudioManager` | Dropped: a server plays no media |
  | Status screen (`MainActivity`) | This week, sources, log, phone pairing QR on the TV | A Settings page in the report (pairing QR included) |
  | Phone icons (`PhoneIcons.kt`) | `BitmapFactory` decode check | `javax.imageio`, headless |
  | Advertised address | The private IPv4 the app sees | `PLAYD_URL`: inside a container the app sees the container's address, not the host's |

- **Do, in order** (each step is its own change, and the SHIELD build keeps passing after each):
  1. **Gradle split.** Move `core/` (sources, class-path resources, the TypeScript build that writes `WebScripts`, and the brand SVGs and report colours
     that now reach `core/` through `BuildConfig`) into a plain Kotlin JVM module `:core`. `:app` depends on it; its APK is unchanged. Core tests
     move with it and run with `./gradlew :core:test`. Tests that need `android/` classes stay in `:app`.
  2. **`Sql` interface.** Move the schema, migrations and queries of `Db.kt` and `ReportQueries.kt` into `:core` behind it, with the Android
     implementation in `:app`. Then install on the SHIELD and check that the database opens, a run completes and the report matches (one install,
     asked for first).
  3. **`:server` module**, in two changes:
     - **3a. The glue into core, behind `Host`.** The receiver, the collect run, the phases, the runners and the sources move from `android/` to
       `core/host/` and `core/sources/`, and reach the platform only through a `Host` (db, secret store, files dir, build flags, booking runs,
       re-encoding a phone icon) and `Platform` (clock, CPU time, network bytes). The SHIELD app keeps the service, the JobScheduler code, the Keystore
       store, the status screen and `AndroidHost`. It changes the SHIELD app a lot, so it gets its own PR and install check, like steps 1 and 2.
     - **3b. `:server`.** A `main()` that opens `/data/play.db` over JDBC, starts the receiver and runs the scheduler. Run it on the Mac against a
       copy of the SHIELD's observations loaded through `POST /v1/restore`, and compare the report with the SHIELD's.
  4. **Secrets, token and CLI** as in the table.
  5. **Image and docs.** A multi-arch Dockerfile (slim JRE base), one volume `/data`, port 8473, a `docker-compose.yml` with an optional Caddy
     sidecar for HTTPS (the installable report needs it), and a README section that covers Docker Desktop on Windows.
  6. **Settings status page and pairing,** using `PLAYD_URL` for the pairing QR and the report link.
- **Accept when:** on the Mac, `docker compose up` with a restored backup serves a report that matches the SHIELD's for the same observations. A
  collect run there stores observations from every configured source. The Mac agent and the phone app send to it after only their address is
  changed. The SHIELD build still passes its tests and runs inside the section 3 budget.
- **Don't:**
  - Break the SHIELD build, or change the meaning of the HTTP API (4.4) or the schema (4.2). They are the contract that WP16 relies on.
  - Put a secret in an image, an environment variable that `docker inspect` shows, a log or a compose file. The secrets key comes from a Docker
    secret or a mounted file.
  - Build TLS into the app.
  - Install to the SHIELD without asking.
- **Decisions (user, 2026-12-22; decision 10):**
  - **Libraries.** The "no third-party libraries" rule is for the SHIELD only. `:server` may use `org.xerial:sqlite-jdbc` (it bundles native SQLite for
    amd64 and arm64) and `org.json:json`, pinned exactly. `:core` and `:app` stay without libraries.
  - **Server budget.** Taken from the SHIELD's (section 3) where it is about the work, and set for a JVM where it is about memory. To be measured in
    step 5 with `docker stats` and the `runs` table, and revised here if a measured number says so:

    | Measure | Limit |
    |---|---|
    | Hourly run: CPU time, wall time, network | as on the SHIELD: ≤ 5 s, ≤ 60 s, ≤ 1 MB on average |
    | Receiver idle | 0 % CPU (blocked in `accept`), no polling |
    | Memory, idle after a run (RSS of the container) | ≤ 128 MB, with `-Xmx64m -XX:+UseSerialGC` and a small thread stack |
    | Memory, peak during a run | ≤ 192 MB; the compose file sets `mem_limit: 256m` so a leak stops the container, not the host |
    | Start-up to a served report | ≤ 10 s on a Raspberry Pi 4 |
    | Image size (uncompressed) | ≤ 150 MB (a `jlink` runtime of only the JDK modules used, on a slim base) |
    | Database | as on the SHIELD: ≤ 50 MB after a year |

    If the idle limit cannot be met on a JVM, GraalVM native-image is the next step, not a looser limit.
  - **Secrets key** (suggested and accepted). The key is a separate file, never inside `/data`: `/run/secrets/playd_key` when the user supplies one
    (a compose `secrets:` file), else `/keys/playd.key`, which the app makes on first start (32 random bytes, mode 0600) in its own small volume.
    The secrets are AES-GCM files in `/data/secrets/` as on the SHIELD. So a copy or backup of `/data` alone gives away no secret, and people who
    never think about it still get that, because the default compose file has the two volumes. Losing `/keys` loses only the secrets (re-enter them in
    Settings), never play data. No key in an environment variable, an image or a log.
  - **For other people.** Playd on a server is meant for people other than the user, so WP15 also has to cover what the SHIELD build assumes about the
    user. Steps 3 to 6 include:
    - **First-run setup without a Mac or adb.** On first start, before there is an owner, the report shows only a setup page that asks for a
      one-time code, which `docker exec playd playd setup-code` prints (never the logs). Entering it sets the report cookie, shows the receiver token
      once for the Mac agent, and leads to Settings, "Accounts and keys", which already takes every key. Design it in step 4.
    - **Time zone.** "A date" is the local day in `Europe/London` (4.2), hard-coded in `Totals.LONDON`, the heatmap, Nintendo and Xbox dates. It
      becomes a setting (default: the container's `TZ`), with the SHIELD keeping London. Changing it later needs a derive rebuild; say so in Settings.
      Done 2026-12-22 (`LocalZone`, see "WP15 · Time zone" in section 8).
    - **Published image.** Built by CI and pushed to GHCR as a multi-arch image, so people run `docker compose up` without a JDK, Gradle or Node.
    - **README** with Docker first: compose file, Windows (Docker Desktop), NAS and Raspberry Pi notes, HTTPS with Caddy or Tailscale, and each
      account key. Nothing in it may name the user's devices or accounts.
    - **Nothing personal in defaults:** no Steam id, host, time zone or account in the image or compose file.

### WP16 · Rust rewrite (later; only when the user asks)

Decided 2026-12-22 (decision 10): Playd stays Kotlin for WP15. The user wants a Rust version at some point, as a separate job. The work is
network-bound (about 10 HTTPS requests an hour, with the unofficial APIs at one request a second), so the gain is idle memory (about 5 to 15 MB
against a JVM's 80 to 150 MB), not speed.

- **Needs:** WP15. The HTTP API (4.4) and the SQLite schema (4.2) are the contract, so a Rust server can take over one piece at a time (for
  example the receiver and the report first, with collection still in Kotlin) without changing the phone app, the Mac agent, the TV watcher or
  backups.
- **Do:** port behind that contract, reusing the existing test fixtures (`android/core/src/testFixtures/resources`) as the acceptance tests.
- **Don't:** start before the user asks.

**Plan (2026-12-22; started the same day, decision 11).** The steps below are the order of work. Steps R0 to R7 replace the home server only and
need no SHIELD change. R8 moves the SHIELD to the same Rust code (D1).

**What there is to port** (counted 2026-12-22). `:core` is 21.0k lines of Kotlin: report 8.1k, achievements and story 2.6k, db 2.5k, host
1.7k, sources 1.5k, IGDB 1.2k, top level 1.2k, art 0.9k, derive 0.8k, goals 0.4k, setup 0.3k, prefs 0.1k. `:server` is 1.3k. There are 14.0k
lines of tests in 67 files, with fixtures for steam, psn, xbox, nintendo, ea, igdb, sgdb and ach. The 2.4k lines of page TypeScript, the brand
SVGs and the class-path icons are not ported: the Rust build embeds the same compiled JavaScript and files. Expect about 18k to 22k lines of
Rust and 3 to 5 weeks of agent work, most of it in the report.

**How it stays safe: differential tests against the Kotlin server, not trust in a reread.**
- **Golden corpus** (R0). A Kotlin tool, `:server`'s `playd golden`, writes what the Kotlin code produces for fixed inputs into
  `rust/golden/`: each parser fixture's observations and new state; the derived tables (`games`, `game_aliases`, `play_days`,
  `lifetime_totals`, exact `sessions`, `story_result`) for the `Synthetic` data set and for anonymised fixtures; the report, a game page per
  kind of game, Replay and Settings at a fixed clock and time zone. The Rust tests read the same files. When Kotlin behaviour changes on purpose,
  the corpus is regenerated in the same change. No real play data goes in it (section 3).
- **Comparison rules.** Tables are compared as sorted rows. JSON is compared parsed, not as text: `org.json` on the JVM orders keys by
  `HashMap`, Android's by insertion, so byte order already differs between the SHIELD and the server. HTML is compared byte for byte after
  normalising only the CSP nonce and the CSRF value, so a difference in spacing or number format shows.
- **Black-box API suite** (R4). One request script, run against both servers on copies of the same database: every 4.4 route, each auth
  case (bearer, phone token, cookie, CSRF, same-origin), each limit (411, 413, 1 MB, 5000 rows), and the database after each write. The same
  suite then guards the Rust server alone.
- **Shadow run** (R7). Before the switch, the Rust image runs beside the Kotlin one for a week on a restored copy, with its sources on, and
  the reports are compared each day.

**Shape.**
- A Cargo workspace in `rust/`, beside `android/`: `playd-core` (no I/O: model, parsers, derive, achievements, story, goals, prefs, art and
  IGDB matching, the report's HTML), `playd-db` (schema, migrations, every query; `Db.kt` and `ReportQueries.kt`), `playd-host` (the collect
  run, phases, runners, receiver, secrets, scheduler, behind a `Host` trait like 3a's) and `playd` (the binary: `serve`, `setup-code`,
  `token`, `secret set|list|delete`, the same environment variables as `server/Main.kt`).
- **Threads, not async.** The Kotlin receiver is one thread in `accept` and a short thread per request, and the collect run is one thread.
  The Rust server does the same with `std::net` and `std::thread`: no async runtime, nothing awake while idle, and an obvious line-by-line
  mapping from the Kotlin.
- **Same files on disk.** The database stays `/data/play.db` at the same `user_version` (19 today), with migrations written to produce the
  same `sqlite_master`; the secrets stay AES-GCM files in `/data/secrets/` in the SHIELD's format, with the key from `/run/secrets/playd_key`
  or `/keys/playd.key`; the report cookie is derived from the receiver token the same way. So switching image keeps play data, secrets, report
  sign-ins and phone pairings, and switching back is only changing the image tag.
- **Crates** (proposed, decision D2): `rusqlite` (`bundled`), `serde_json`, `ureq` with `rustls` and `webpki-roots` (HTTPS without the
  system's OpenSSL), `flate2` (gzip responses), `aes-gcm`, `sha2`, `hmac`, `getrandom`, `jiff` with its bundled time-zone data (the image
  has no `/usr/share/zoneinfo`), `unicode-normalization` (the NFKD/NFD name matching in `Games`, `Sgdb` and `GoalText`), `png` (the phone-icon
  check, ImageIO today). Exact versions, `Cargo.lock` committed, `cargo deny` in CI. The QR code (`Qr.kt`) and the HTTP server are ported, not
  taken from a crate. *In use since R2a (2026-12-22):* `serde_json` =1.0.157 with `arbitrary_precision` and without `preserve_order`; `jiff`
  =1.1.1 with only `std` and `tzdb-bundle-always`; `unicode-normalization` =0.1.26. Their own dependencies: `zmij`, `itoa`, `memchr`,
  `serde_core`, `jiff-core`, `jiff-tzdb`, `tinyvec`. No regex crate: the few Java regexes are matchers in `playd-core::text::pat`.
  *Added in R5a (2026-12-23):* `ureq` =3.6.0 without default features, with `rustls-no-provider` and `rustls-webpki-roots`; `rustls`
  =0.23.49 with only `ring`, `std` and `tls12` (not `aws-lc-rs`, which needs CMake and a C toolchain for musl); `aes-gcm` =0.11.1 with
  `aes` and `alloc`; `getrandom` =0.2.17 (the version `ring` already brings, so no duplicate). `deny.toml` now also allows ISC (`ring`,
  `rustls-webpki`, `untrusted`), BSD-3-Clause (`subtle`) and CDLA-Permissive-2.0 (`webpki-roots`). No duplicate versions.

**Steps** (each its own PR; the Kotlin server keeps shipping until R7):
- **R0. Freeze and corpus.** Add `playd golden` and the first corpus; a CI job that fails when `rust/golden/` is stale. Agree D3 (how
  features land during the port).
- **R1. Workspace and database.** Cargo workspace, CI job (`cargo test`, `clippy -D warnings`, `cargo deny`). `playd-db`: create, upgrade
  from every version a restore can meet, and the reads and writes. Accept when a fresh Rust database and a Kotlin one have the same
  `sqlite_master` and `user_version`, and Rust opens a copy of the Kotlin server's database and reads it back the same.
  *Amended in R1 (2026-12-22, section 8):* no upgrades (a database older than v19 is refused: "start the Kotlin image once to upgrade"), and
  the reads and writes of `Db.kt` and `ReportQueries.kt` port with their callers in R2 to R5; R1 is the connection, schema and a thin query API.
- **R2. Pure core.** Model, the parsers of every source (steam, psn, xbox, nintendo, ea, gpg, imports), derive (`Derive`, `Totals`,
  `Games`, `ImportDays`, `Debounce`, `SessionSql`), `LocalZone`, achievements, story, goals, prefs, art and IGDB matching. Port each Kotlin
  unit test that pins a rule, not only the corpus. Accept when every parser and derive file in the corpus matches.
  *Amended in R2a (2026-12-22, section 8):* R2 is split. **R2a** (done first): the crates, `model`, `json`, `zone`, `text`, the golden
  harness (`playd-golden`) and derive with its database reads and writes. Then three parts that can run in parallel on R2a: **R2b** the parsers
  of every source; **R2c** achievements and story (`story_result` in the derive corpus is R2c's); **R2d** goals, prefs, art and IGDB matching.
- **R3. Report.** `Html`, `GamePage`, `Replay`/`ReplayPage`, Settings, Discover, Add played games and the rest of `core/report/`, with
  `WebScripts` and `Brand` made by `build.rs` from the same TypeScript build output and SVGs (Node stays a build-time tool). The biggest step;
  split into PRs by page. Accept when every page in the corpus matches byte for byte after the normalising above.
  R3a covers both main reports, R3b the eight game pages and R3c Replay and the remaining views. See section 8 for the split.
- **R4. Receiver.** The HTTP/1.1 server and every 4.4 route with its limits, auth and headers (CSP, `no-referrer`, cookie flags), plus the
  black-box suite. Accept when the suite gives the same responses and database on both servers.
  R4a starts the receiver and suite with the read routes. See section 8 for the R4b to R4e split and write comparisons.
- **R5. Host and sources.** HTTP client (gzip, timeouts, the 20 s source limit, one request a second to PSN and Nintendo, `Retry-After`),
  the collect run and its phases (achievements, SteamGridDB, IGDB, story, derive), `runs` rows with CPU time and bytes from
  `/proc/self/net/dev`, the scheduler (hourly, catch-up, early runs; same caps), the secrets store and CLI, `ReplayCover`, sign-in codes and
  the first-run setup page. Every source tested with the fixtures through a fake HTTP, never a real API (section 3).
  *Split in R5a (2026-12-23, section 8):* **R5a** (done first) the HTTP client, secrets store and CLI, the collect run's skeleton
  (`RemoteSource`, `SourceContext`, the 20 s limit, `runs` rows) with EA and the fake source, the scheduler, the production host and the
  `playd` binary. Then two parts that can run in parallel on R5a: **R5b** the Steam, PSN, Nintendo and Xbox runs behind the stubs in
  `playd-host::sources`; **R5c** the phases (achievements, SteamGridDB, IGDB) behind `playd-host::phases`, the real `Catalogue` and
  `ReplayCover`.
- **R6. Image.** A static `musl` build for amd64 and arm64 on a small base (`FROM scratch` or distroless; user 10001, `/data`, `/keys`,
  port 8473), published to the same GHCR name under a new tag first (`playd:rust-<sha>`), same `compose.yaml`. Measure the Rust budget below.
- **R7. Shadow run and switch.** A week beside the Kotlin image (above), then `latest` points at the Rust image. The Kotlin `:server`
  module and its Dockerfile stay one release for rollback, then are removed. README and 4.1 updated.
  *Shortened by the user (2026-12-23, decision 12):* no Raspberry Pi is available and the week-long side-by-side run is dropped. Instead:
  back up the database, switch the home server to the `rust-<sha>` image, watch a day of hourly runs and the report, then move `latest` to
  the Rust image. Rollback is pointing compose at the Kotlin image's sha tag; the database and secrets are shared formats. R8 runs
  alongside R7 rather than after it.
  *Replaced (2026-12-23, decision 13):* no shadow run and no home-server switch (there is no home server); the Rust image took `latest` and
  the version tags in the cleanup after R8, and the Kotlin `:server` and its Dockerfile were removed then, not kept for rollback.
- **R8. The SHIELD** (after D1). With D1's recommendation: build `playd-core`, `-db` and `-host` as a library for `aarch64-linux-android`
  (NDK, no other change to the toolchain), and cut `:app` down to a Kotlin shell: the foreground service, `JobScheduler` and audio deferral,
  the Keystore store (it decrypts a secret when the Rust side asks for it, through a small hand-written JNI surface), the status screen fed
  by Rust's `TvStatus`, and `BootReceiver`. The receiver socket, the collect run and the database move into the library (`rusqlite`
  instead of Android's SQLite, same file). Then `:core` is deleted and there is one implementation. Its own PR, install asked for first, and
  `tools/perf-check` inside the section 3 budget, as for 3a.
  *Done in code 2026-12-23 (section 8, "WP16 · R8"); the install is the user's.* `:core` and `:server` were deleted in the cleanup after
  R8 (decision 13; section 8, "WP16 · Cleanup"): there is one implementation.

**Rust server budget** (proposed; measured in R6 the way WP15 step 5 was):

| Measure | Limit |
|---|---|
| Hourly run: CPU, wall time, network | as now: ≤ 5 s, ≤ 60 s, ≤ 1 MB on average |
| Receiver idle | 0 % CPU, no timers besides the scheduler's one sleep |
| Memory idle after a run (container) | ≤ 20 MB (Kotlin measured 63 MiB) |
| Memory peak, report and Replay rendering | ≤ 48 MB; `mem_limit` lowered from 256m to 128m (done in the cleanup after R8) |
| Start-up to a served report | ≤ 1 s on a Raspberry Pi 4 |
| Image | ≤ 25 MB (Kotlin 78 MB) |

**Decisions** (user, 2026-12-22, decision 11: the recommended option of each):
- **D1. The SHIELD.** (a) *Recommended:* R8, one Rust core on both, the SHIELD keeping a thin Kotlin shell for what only Android can do.
  (b) Keep the SHIELD on Kotlin for good: two implementations of everything, every feature written twice or the SHIELD frozen. (c) Run the
  Rust server binary as a child process of the SHIELD app (no JNI, but a second process to keep alive and secrets passed over a pipe).
- **D2. Libraries.** The crates above, which relaxes "no third-party libraries" for the SHIELD too if D1 is (a) or (c). HTTPS is the one
  that cannot reasonably be written by hand.
- **D3. Features during the port.** (a) *Recommended:* a module is frozen in Kotlin from the day its Rust port starts until R7 (R8 for the
  SHIELD), except fixes, which land in both with a corpus update. (b) No freeze: every core change during the port is made twice.
- **Not ported:** the phone app (`:phone`, its own small Kotlin core), the Mac agent (Swift), the TV watcher (Node 8), the Mac-side tools
  (TypeScript), and the report's page scripts (TypeScript, embedded as now).
- **Why not mix in production.** The earlier note above suggested a Rust receiver beside a Kotlin collector. Both would write one SQLite file
  from two processes, and `JdbcSql` assumes it is the only writer, so the plan compares the two servers side by side instead and switches
  the whole server at once.

### WP17 · 3DS uploader

A homebrew app on the Nintendo 3DS (installed as a CIA) reads the console's play history and posts the same `import:3ds` `daily`
observations as `tools/import-3ds` straight to the receiver (docs/LEGACY-CONSOLES.md, "Ongoing uploads"). It never gets the receiver
token: it pairs for a narrow 3DS token instead (4.4, "3DS token").

- **S1 · Server token and pairing.** `3ds.token`, accepted only for `import:3ds` daily `nintendo3ds` batches (anything else 403, other
  routes 401), a `runs` row per accepted batch ("Last send"); pairing by a short typed code from Settings "This server" (home server) or
  the SHIELD's status screen, exchanged at `POST /v1/pair-3ds`; tests and golden suites. Done 2026-12-23 (section 8, "WP17 · S1").
- **S2 · Shared Rust crate for the 3DS logic.** The parsing of `PlayHistory.dat` and the title cache and the day building of
  `tools/import-3ds`, in a `no_std`-friendly crate the 3DS app and a Mac test share, checked against `tools/import-3ds` on the same input.
  Done 2026-12-23 (section 8, "WP17 · S2").
- **S3 · The 3DS app.** Enter the address and code once, keep the token in the app's own save data, send only days after the last upload
  (not the current day), refuse while the clock looks wrong; plain `http://` on the LAN. S3a (skeleton, system access) and S3b (the upload
  over the shared crate, run end to end on the Mac against a real server) done 2026-12-23 (section 8, "WP17 · S3a", "WP17 · S3b").
- **S4 · On-device check with the user.** Install the CIA, pair, send, and see the days and the 3DS's "Last send" in the report.

## 6. Order of work

```
WP0 ──┬─ WP1 Steam ─────┐
      ├─ WP2 PSN ───────┤
      ├─ WP3 Xbox ──────┼─ WP7 derive ─┬─ WP9 report ─ WP10 operation ─ WP11 backfill
      ├─ WP4 Nintendo ──┤              │
      ├─ WP5 Mac agent ─┘              │
      └─ WP6 TV watcher ──────── WP8 console sessions
WP14 Android phone (sessions + Play Games achievements): after WP7 and the achievements phase; its B1 spike can start at once
WP12 performance: after WP0, and again after the sources and report
WP13 TV Home card: later, only when the user asks
WP15 home server (Docker): any time; its steps go in order
WP16 Rust rewrite: after WP15, only when the user asks
WP17 3DS uploader: after WP11's 3DS import; S1 to S4 in order
```

- WP0 first, alone: it fixes the contracts.
- WP1–WP6 can run in parallel; each needs the user only for a credential or a short test session. Collect all
  credentials in one round so the user isn't interrupted six times.
- WP7 can start on fixtures as soon as WP1's and WP2's exist.
- Only one agent at a time may install to the SHIELD or restart its app (they'd collide); others work in `core/` and
  tests until it's their turn.
- Suggested first milestone: WP0, WP12 (baseline), WP1, WP2, WP7, WP9: Steam and PS5 in a report on the SHIELD. Then
  WP4 (the Switch 2 spike decides how much WP6 matters), WP5, WP3, WP10, WP6/WP8, WP11, WP12 again.

**Status by WP (2026-12-17, from section 8).**

| WP | State |
|---|---|
| WP0 skeleton and contracts | Done, running on the SHIELD |
| WP1 Steam, WP2 PSN, WP3 Xbox, WP4 Nintendo | Done and collecting hourly (Nintendo history starts at the link date; the Play Activity and GDPR imports cover the time before) |
| WP5 Mac agent | Built and tested (Swift tests with a stub receiver); the Keychain fixes of 2026-12-16 came from running it, but no live acceptance (a real session in the report) is recorded |
| WP6 TV watcher | Open, not started (no `tv/` directory) |
| WP7 derive | Done |
| WP8 console sessions | Open (needs WP6) |
| WP9 report | Done and extended well beyond the first plan (game pages, artwork, IGDB, achievements, story, heatmap, charts) |
| WP10 backup, failure notices | Backup, restore and journal rotation done; **failure notices are open**: the report's Sources section and the TV screen show each source's last error with the fix, but there is no "failing for 24 hours" rule and the Mac agent posts no macOS notification |
| WP11 backfill | Done: Switch Play Activity and Sony GDPR importers; the Nintendo GDPR export is not imported |
| WP12 performance | Measured twice (after WP0, after the sources and report) and inside budget then; not re-measured since artwork, IGDB, achievements and story were added: run `tools/perf-check` |
| WP13 TV Home card | Open, only on request |
| WP14 Android phone | Part A built and unit-tested 2026-12-17 (`android/phone`, SHIELD accepts `android` sessions with a phone-only token; see "WP14 · Part A" in section 8); **not yet installed or checked live** on the phone and SHIELD. Part B: spike done (only the own-account master token works); per decision 9a the Mac fetches and pushes (`tools/gpg.ts push`) and the SHIELD consumes it (`POST /v1/gpg`, built, installed and pushed live 2026-12-17: 37 games, 245 achievements; see "WP14 · Part B: SHIELD consumer"); daily launchd push (`tools/gpg.plist`) to install after merge |
| WP15 home server (Docker) | Planned 2026-12-22. Step 1 (Gradle split, `:core` module) done and running on the SHIELD (PR #78). Step 2 (`SqlDb` interface, the database in core) done and running on the SHIELD (PR #81). Step 3a (the glue into core behind `Host`) done and running on the SHIELD (PR #82). Step 3b (`:server`) built, tested and run on the Mac against the SHIELD's observations (PR #85). Step 4 (sign-in codes, secrets CLI) built and tested on the Mac (PR #86). Step 5 (image, compose file, CI, README) built and run in Docker on the Mac against the SHIELD's observations, inside the server budget (PR #87). Step 6 (Settings "This server", sign-in and pairing codes, `PLAYD_URL`, neutral wording) built and tested on the Mac. Step 6 merged (PR #88). The time zone setting built and tested on the Mac. Still open: checking the phone app and the Mac agent against a server |
| WP16 Rust rewrite | Started 2026-12-22 (decisions 10 and 11). R0 to R6 and R8 merged 2026-12-23; R7 replaced by decision 13; the Kotlin `:core` and `:server` deleted in the cleanup after R8 (tests and golden files Rust-owned, the Rust image is `latest`). The R8 SHIELD install is the user's |
| WP17 3DS uploader | S1 (server token and pairing code), S2 (shared crate) and S3 (the app: `out/Playd.cia`, the upload flow run end to end on the Mac against a real server, also with the real backup) built and tested on the Mac 2026-12-23; S4 (on the console, with the user: `apps/3ds/README.md`'s checklist) open |

What needs the user, by WP: Steam key and profile visibility (WP1); NPSSO (WP2); OpenXBL key (WP3);
Parental Controls app linked plus a Nintendo sign-in (WP4); a short test session per platform (WP1–WP6); whether the TV
watcher joins input-home (WP6).

## 7. Decisions from the user (2026-12-15)

1. The Mac is off most of the day: the collector runs on the SHIELD.
2. Linking the Switch 2 to the Parental Controls app (no restrictions) is fine.
3. Xbox via OpenXBL.
4. Games with the same normalised name are merged automatically, tagged "merged by name", and can be split.
5. A "last played" card on the TV's Home: potentially, later (WP13, only on request).
6. Artwork (2026-12-15, later): the SHIELD does not download images; the stored URLs are loaded by the browser straight from the image hosts. That lifts "pages make no external requests" for images only (CSP `img-src` allow-list, no scripts, styles or fonts from outside, `no-referrer`). SteamGridDB is the primary source for all games (imports, Nintendo, PSN, Xbox included) and the platforms' own images the fallback. The key is the Keystore secret `steamgriddb.apikey`.
7. Unknown play time (2026-12-15, later): unknown is not zero. A game or platform with no known minutes (many Xbox titles, esp. Xbox 360 era, have no `MinutesPlayed`) shows "Time unknown" / "Unknown" /
   "–", never "0 m"; a partly known game shows the known sum with "+ ?". Week and hero stats (play days) and streaks are unaffected.
8. Xbox 360 era "when played" (2026-12-15, later): for Xbox titles with unknown minutes and at least one earned achievement, fetch the earned achievements once via OpenXBL and keep only first unlock,
   last unlock and the number of distinct unlock days (Europe/London). Shown as "Played 2010–2012" on cards and a line on the detail page. Never observations, play days, streaks, weeks or totals.
9. Android phone (2026-12-17): the user plays Google Play games on an Android phone. Track them with a phone app reading Android's usage events (exact sessions, WP14 part A),
   and get their Google Play Games achievements (WP14 part B). **Achievements are required, not optional**, even though no official route exists and the source will be unofficial.
   - 9a (amendment, 2026-12-17): the only working route needs the user's own-account Android master token (≈ access to the whole Google account). It **stays on the Mac**
     (Keychain, `tools/gpg.ts`), never on the SHIELD: the Mac fetches the Play Games games, last played and unlocked achievements and **pushes them daily** to the receiver
     (`POST /v1/gpg`, receiver token). Updates therefore arrive when the Mac is on (decision 1: it is off most of the day), not hourly; the SHIELD only stores what it is sent.

10. Home server and language (2026-12-22): Playd should also run in Docker on any always-on machine (WP15), **for other people**, not only the user.
    It stays Kotlin for that, sharing `core/` with the SHIELD build (until WP16: both are Rust since R8, decision 13). A Rust rewrite is wanted later as a separate job (WP16), behind the HTTP API and
    schema as the contract. "No third-party libraries" applies to the SHIELD only. The server budget and the secrets key are as in WP15's decisions
    (both proposed by the coordinator; the budget to be checked against measurements). A WP15 change gets a pull request before it is installed on the SHIELD.

11. Rust rewrite started (2026-12-22): WP16 goes ahead with the recommended option of each of its decisions. D1: the SHIELD moves to the same Rust
    code (R8), as a library under a thin Kotlin shell. D2: the pinned crates in WP16 are allowed in the Rust code, on the server and on the SHIELD.
    D3: a module is frozen in Kotlin from the day its Rust port starts until R7 (R8 for the SHIELD); fixes land in both, with a corpus update.

12. R7 shortened (2026-12-23): there is no Raspberry Pi, and the week-long side-by-side run of WP16 R7 is dropped. The switch is: back up the
    database, point the home server at the `rust-<sha>` image, watch a day of hourly runs and the report, then move `latest` to the Rust image.
    Rollback is pointing compose at the Kotlin image's sha tag (the database and secrets are shared formats). R8 (the SHIELD) runs alongside
    R7, not after it. *Replaced by 13 where they conflict.*

13. WP16 finished after R8 (2026-12-23): **no feature freeze, no shadow run, fix forward.** There is no home server or Raspberry Pi: the
    SHIELD is the only always-on device, so R7's switch has nothing to watch and the real-world validation is the R8 SHIELD install. New
    feature work goes into Rust only. The Kotlin `:server` is not kept for rollback: it, `:core`, their tests, the Kotlin Dockerfile and
    `server-image.yml` are deleted, the Rust image takes `latest` and the version tags, and the tests and golden files are Rust-owned
    (blessed from Rust when behaviour changes on purpose). This ends D3's freeze (decision 11) and replaces decision 12's day of watching
    the home server and its rollback to the Kotlin image.

## 8. Findings

(Each WP adds a subsection: date, what was verified, decisions and why, evidence.)

### WP0 · SHIELD app skeleton and contracts (2026-12-15)

Verified on the SHIELD (API 30, debug APK, `ANDROID_SERIAL=<shield-ip>:5555`). Tokens and secrets never printed; curl read the
`Authorization` header from a 0600 temp file (`-H @file`), deleted afterwards.

1. **Install, receiver, job: pass.** `adb install -r` Success; after opening MainActivity `curl http://<shield-ip>:8473/v1/health` gave
   `{"ok":true}`; `dumpsys jobscheduler` showed `JOB #u0a85/1 ... CollectJob`, `PERIODIC: interval=+1h0m0s0ms flex=+15m0s0ms`, `PERSISTED`.
2. **Forced job runs: pass.** `adb shell cmd jobscheduler run -f io.github.robhannan.playtracker 1` twice. The device has no `sqlite3`, so
   the db was copied with `adb exec-out run-as ... cat databases/play.db` and queried on the Mac (copy deleted). Result: observations
   `fake:1`, `fake:2` (one per run), runs rows `fake|ok=1|count=1|cpu_ms=9` and `...|5`, `source_state {"runs":2}`.
3. **POST with token: pass.** One `mac` observation: `{"stored":1,"duplicates":0}` [200]; resend `{"stored":0,"duplicates":1}` [200];
   wrong token and no token both `{"error":"unauthorized"}` [401].
4. **Reboot: pass.** `adb reboot`; `/v1/health` answered `{"ok":true}` about 35 s after the reboot started, with the app never opened.
   `dumpsys jobscheduler` still listed the periodic persisted job, and the service was `isForeground=true`.
5. **Secret round trip: pass.** `printf 'ab-test-value' | tools/push-secret test.key`, then opening the app: the debug line (uiautomator
   dump) read `test.key: ab`; `files/inbox/` empty; `files/secrets/` held `test.key.enc` (and `receiver.token.enc`); `grep -rl` for the value
   under files, databases and shared_prefs found nothing. Afterwards `test.key.enc` was removed; app left installed and running.
6. **First baseline.** Job `cpu_ms` 5 to 9 per fake run (limit 5000). PSS (`dumpsys meminfo`, TOTAL PSS): 17 MB after boot with only the
   receiver service running (the budget case: <= 40 MB); 44 MB while MainActivity's process is alive (UI after the status screen was
   opened, also after Home), so the 40 MB figure holds only if the activity process is gone. Re-measure in WP12.

Decisions:
- **Receiver token handoff.** The token lives only Keystore-encrypted, so `run-as cat` can't read it. The debug-only
  `TokenExportActivity` (no UI) writes `files/outbox/receiver.token` (dir 0700, file 0600) when started with
  `--ez export_token true`. It is guarded by `android:permission="android.permission.DUMP"`, which the adb shell uid holds and ordinary
  apps don't, so only adb can trigger it. `tools/get-receiver-token --out FILE | --stdout` triggers it, reads the file over `run-as`,
  and deletes it on the device (the app also removes a stale one after 10 minutes). Nothing goes on a command line or in the log. Release
  builds ignore the extra. (Plan inconsistency fixed: 4.4 said the token is read "via run-as" while 4.5 encrypts it; 4.4 now points here.)
- **`tools/push-secret` is POSIX sh**, not TypeScript: it is a stdin pipe into adb with no HTTP or JSON, so Node adds nothing. The key
  check mirrors `Inbox.isValidKey`; the value goes via stdin only (shell builtin `printf` on a TTY, no echo); it writes a dot-file then
  renames so the app never ingests a partial value.
- **Foreground service type `specialUse`** (subtype property `lan-http-receiver`); API 34+ passes the type to `startForeground`, API 30
  uses the plain overload.
- **Fake source dedupe.** A run counter in `source_state` gives `dedupe_key = fake:<n>`, committed in the same transaction as the
  observation. Debug builds only.
- **Next-run time on the status screen is an estimate** (last job start plus interval minus flex to plus interval); `JobInfo` does not
  expose the next run time.
- **Derive is not called yet** by the job (no derive code exists); add the call in `CollectJob` when WP7 lands.
- `runs.count` is the number of newly stored observations. `runs.error` holds text only from `SourceException`, else the exception class.
- Android 11 `adb shell` here needed `ANDROID_SERIAL` set per command because emulators were also attached.

### WP12 · Performance check, baseline after WP0 (2026-12-15)

Measured on the SHIELD (Android 11) with the debug APK, fake source only, `tools/perf-check --cpu-secs 60` plus the steps below. This is a
baseline, not the WP12 acceptance: that needs the real sources and a week of use.

| Measure | Budget | Baseline | Result |
|---|---|---|---|
| Receiver process PSS, idle (receiver running, no UI) | <= 40 MB | 15 to 17 MB (15 threads) | pass |
| UI process PSS while the status screen is open | (not budgeted; was the cause of 44 to 111 MB totals) | about 100 MB | n/a |
| UI process after leaving the screen | freed | gone from `ps` within 10 s of Home, still gone at 60 s | pass |
| Receiver idle CPU (utime+stime over 60 s, main process) | 0 % | 0 ticks | pass |
| Job CPU per run (`runs.cpu_ms`, fake source) | <= 5000 ms | max 18 ms, avg 10 ms over 4 runs | pass |
| Job wall time per run | <= 60 s | about 0.05 s (jobscheduler START to STOP: 47 ms) | pass |
| Network per run | <= 1 MB | 0 for the fake source (uid total 1.9 KB rx / 1.7 KB tx, all from my LAN curl tests) | pass, real sources untested |
| Database | <= 50 MB after a year | 0.06 MB, 5 observations | pass, too early to say |
| Wake-ups / wake locks | only the hourly job and requests | one `*job*` wake lock (JobScheduler's own); no alarms; service Starts: 1 | pass |
| Audio deferral | job defers 15 min while audio plays | forced run during YouTube playback: `audio playing: deferred 15 min (1/8)`, one-off job #2 pending, `collect.json` deferrals=1 | pass |

- **Why the `:ui` process.** The first baseline showed 44 MB total PSS whenever the status screen had been opened, because the Activity's
  UI memory (about 100 MB) lived in the same process as the receiver and stayed there, cached, after pressing Home. `MainActivity` and
  `TokenExportActivity` now run in `android:process=":ui"`. `MainActivity` also finishes in `onStop` and kills its own process in
  `onDestroy`, because Android otherwise leaves a stopped UI process cached for minutes (checked: it was still there 70 s after Home).
  Result: the process that has to be always on stays at about 16 MB.
- **Cross-process rules (so nothing races).** The main process (receiver, job) is the only writer: it generates the token, ingests
  `files/inbox/` (on every service start, which the UI triggers by starting the service when it opens, plus at job start) and writes the
  database. The `:ui` process only reads: the db (WAL, so concurrent reads are fine), `secrets/test.key.enc` for the debug line, and the log.
  To make that work: `Journal.lines()` now reads the tail of `files/log.txt` (the in-memory list was per process), and the job's
  deferral counter and last start moved from SharedPreferences (cached per process, stale in the UI) to `files/collect.json`. The token export
  no longer generates a token, it only exports an existing one (it exists after the first service start).
- **Re-run:** `tools/perf-check [--cpu-secs 60]` (sh, needs `ANDROID_SERIAL`, adb and the Mac's sqlite3). It prints per-process PSS and thread
  counts, optional receiver CPU ticks over N seconds, our job's constraints and recent START/STOP times, our uid's wake locks and service
  starts from batterystats, rx/tx bytes from netstats, database size and a summary of `runs` (count, failed, max and average `cpu_ms`, max
  wall seconds, last run). Numbers only. The database copy is a temporary file in a `mktemp` directory, removed on exit.
  Caveats: `runs` wall time has one-second resolution; netstats are bucketed (2 h), cumulative for the uid and include any LAN traffic to the
  receiver; batterystats is "since last charge", which on a plugged-in TV means since boot.
- **Pending (can't be done now):** a week of normal use (hourly runs, wake-up counts over days, database growth, PSS after many runs); a
  re-run after WP1 to WP4 and WP9 land, when runs make real HTTPS requests (CPU, wall and network will change); the manual 4K video and
  GeForce NOW check at a job's scheduled time (needs the user). The audio deferral was verified later the same day (forced run while the user watched YouTube; see the table); the cap of 8 is covered only by reading the code.

### WP12 · Performance check, after sources and report (2026-12-15, evening)

Measured on the SHIELD (Android 11, debug APK with schema v3, all four real sources plus derive, PSN every 3 h, restyled report). The user had said the SHIELD was free. A forced run at 21:25 logged
`audio playing: deferred 15 min (1/8)`, so I stopped forcing runs (and created no `debug-ignore-audio`), ran only the passive measurements, and let the deferred one-off job run by itself at 21:40
(audio had stopped). Two more forced runs followed at 21:43 and 21:47 (3 min 30 s apart). Earlier in the day a first, interrupted pass had measured 3 runs with the pre-schedule build; those numbers are superseded by this table.

**Added earlier in this WP:** `runs.rx_bytes` / `tx_bytes` (schema v3, additive; `CollectJob` takes `TrafficStats.getUidRxBytes/TxBytes(myUid)` deltas around each source, `core/NetBytes.kt` `byteDelta` returns null for unsupported or reset counters);
`tools/perf-check` prints per-source runs, ok, avg/max cpu_ms, wall, rx KB, tx KB; `PsnSource` logs `content-encoding` and size of the first titles page. The counters are the whole uid, so LAN requests to the receiver during a run would count too (none were made during these runs).

| Budget line | Limit | Measured | Result |
|---|---|---|---|
| Job CPU, per source | <= 5 s | psn fetch 0.50 s, psn skipped 0.01 s; steam 0.02 to 0.12 s; nintendo 0.04 to 0.18 s; xbox 0.05 to 0.12 s; derive 0.16 s. History max: psn 0.71 s, derive 0.73 s (first run after install) | pass |
| Job wall | <= 60 s | whole job about 7 s with PSN (21:40:08 to :16: steam 1, psn 2, nintendo 3, xbox 2), about 4 s without it (2 to 4 s; nintendo's 3 s call dominates). History max per source: xbox 20 s while backfilling | pass |
| Network per run, average | <= 1 MB | run with PSN fetch: rx 749 KB (psn 707, xbox 18, nintendo 17, steam 6), tx 21 KB. Runs with PSN skipped: rx 27 KB / tx 6.6 KB and rx 21 KB / tx 5.1 KB. Average over the 3-run cycle: rx 266 KB, tx 11 KB, **about 0.27 MB per hourly run** (as predicted) | pass, 27% of budget; the worst single run (0.77 MB) is also under 1 MB |
| Receiver PSS, idle | <= 40 MB | 23.1 MB just after the report-bench-free start; 27.9 to 29.7 MB settled later (19 threads at the end, 16 earlier) | pass |
| PSS just after a run | transient | run 1 (PSN fetch): not sampled at +5 s (the job ran from the deferral timer); run 2 (skipped): 30.7 MB at +3 s; run 3 (skipped): 31.1 MB at +5 s. Earlier fetching runs peaked at 41.3 MB | pass; the 41 MB peak only occurs on fetch runs, now every third |
| PSS +60 s and +180 s | <= 40 MB | run 2: 31.3 MB at +78 s, 29.7 MB at +180 s; run 3: 29.9 MB at +65 s, 28.0 MB at +185 s | pass |
| PSS after 5 report loads | <= 40 MB | 28.8 MB (from 23.1 MB before; the page is 214,032 bytes, 270+ games) | pass |
| PSS after the year benchmark (37k observations) | not budgeted | 83.5 MB right after the heavy bench in the same process, 29.2 MB 4 minutes later (transient heap, as in WP7 and WP9; the bench is debug-only) | n/a |
| Report page response (5 GETs with the cookie, real data) | n/a | 200, 214,032 bytes each; 0.38, 0.16, 0.15, 0.13, 0.19 s (curl, LAN, includes connect) | ok |
| Report render, year of synthetic data (debug bench, scratch db) | < 300 ms | heavy year (201 games, 253 KB): 116 ms cold (queries 65, render 51), then 71 and 67 ms; lighter year (167 KB): 44, 37, 33 ms. Was 88 ms cold before the restyle | pass |
| Receiver idle CPU, 60 s | 0 % | 0 ticks, measured twice (21:26 and 21:50) | pass |
| Threads, idle | n/a | 16 to 19 | ok |
| Wake-ups | only the job and requests | jobscheduler: one PERIODIC 1 h job (flex 15 min, persisted, constraint network), constraints satisfied; the deferral one-off was pending at 21:26 and ran at 21:40. batterystats: one `*job*` wake lock (JobScheduler's own), service Starts: 1, job "not used" in the app's own count. `dumpsys alarm`: 0 entries for the package. No timers | pass |
| Database | <= 50 MB after a year | 0.31 MB (0.3 MB file, 529 to 530 observations, one day of data; mostly the PSN history of the first run) | pass, too early to extrapolate |
| Audio deferral | defer while audio plays | seen again at 21:25:08 (`deferred 15 min (1/8)`), and the one-off job did run at 21:40:08 once audio stopped | pass |

- **PSN 3-hour effect (`PsnSchedule`).** The first run of the new build (21:40, deferred one-off) fetched the titles list (the schedule had no previous fetch on record); the next two (21:43, 21:47) logged
  `psn: skipped, next titles fetch after 00:40` and made no Sony request (psn rx 0, tx 0, cpu 9 to 10 ms). Result: average network falls from about 0.73 MB to about 0.27 MB per hourly run, and the 41 MB transient PSS peak is limited to every third run.
- **Mac agent.** `~/Library/Logs/play-tracker-agent.log` has one line, `2026-12-15T21:15:57Z play-tracker-agent started`; no send attempts yet (no Mac game was played, or nothing was queued).
  The receiver log shows the token exported twice (my read via `tools/get-receiver-token`); nothing was changed on the agent.
- **Nothing is over a budget**, so nothing was fixed. Real data seen during the runs: nintendo stored 1 new row at 21:46 and derive then ran (340 games, 1 play day).
- **Device state left behind:** nothing new (no debug files created; the earlier `files/debug-ignore-audio` is not present; the token scratch files in the Mac scratchpad and on the device were deleted). The debug APK with schema v3 stays installed.

**Pending:** a week of normal use (hourly runs, wake-up counts over days, database growth, PSS after many runs; rerun `tools/perf-check`); the manual check of a 4K video and a GeForce NOW session started at a job's scheduled time (the user; today's audio deferral shows the logic works, not that nothing stutters); the first real Mac agent send.

### WP1 · Steam (2026-12-15)

Built `core/sources/SteamParse.kt` (parse + diff, no `android.*`), `android/sources/SteamSource.kt`, registered in `Sources.kt` (all builds; fake stays
debug-only). `SteamParseTest` has 8 tests from trimmed fixtures in `src/test/resources/steam/` (5 and 2 games, real public names and appids, altered
numbers, no account data). `./gradlew testDebugUnitTest assembleDebug`: pass.

**Fields confirmed on the real account** (spike by the coordinator, 201 owned games, `data/steam/owned.json`, not committed): `appid`, `name`,
`playtime_forever`, `playtime_windows_forever`, `playtime_mac_forever`, `playtime_linux_forever`, `playtime_deck_forever`, `playtime_disconnected`,
`rtime_last_played`, `img_icon_url`, `has_community_visible_stats`, `has_leaderboards`, `content_descriptorids`. `playtime_2weeks` only on recently
played games (none now: `GetRecentlyPlayedGames` returned `{"response":{"total_count":0}}`, so its per-game field set is still unseen on real data;
the parser tolerates missing OS fields and `rtime_last_played` there by keeping the previous values from state).

**How the OS fields relate (checked on all 201 games):** `deck <= linux` for every game (Deck play is counted inside linux), and
`windows + mac + linux <= forever` for every game, with `<` for 107 of them (old play from before Steam split by OS, and offline play, are in
`forever` only). `forever - deck - mac >= 0` for every game. 130 games have playtime, 15 have deck > 0, 9 mac > 0, 19 windows > 0, 2 `disconnected`
> 0. Decision: platforms are `deck` (`playtime_deck_forever`), `mac` (`playtime_mac_forever`) and `steam` = `forever - deck - mac`, floored at 0.
Non-Deck linux, windows, disconnected and pre-split play all stay in the `steam` remainder; linux is not a platform of its own. `rtime_last_played`
of 86400 (1970-01-02, seen on Team Fortress 2) is a placeholder: treated as unknown (null `last_played`).

**Diff rules.** Per game and platform, emit a `total` only when minutes rose above the stored value; first sight emits for each platform with
minutes > 0 (and one `steam` total of 0 for a game with a last-played but no minutes; a game with neither emits nothing and isn't stored). A
last-played change with no minute change emits nothing (no minutes to report). A fall, or a game missing from a response, is recorded in the state
(missing games keep their state) and never emitted; if the value returns, the deterministic key
`steam:<appid>:<platform>:<minutes>:<last_played epoch>` makes a repeat of an earlier value a db no-op. State: `{"owned_at", "games":{appid:{steam,deck,mac,lp}}}`
(7 KB for 140 entries).

**Schedule and network.** Hourly job: `GetRecentlyPlayedGames` (tiny; its listed games update the totals). `GetOwnedGames` on the first run and
again once 23 h have passed (a little under 24 h so job drift doesn't make it 25), and then recent is skipped that run (owned already covers
it). The API key is in the URL, so the URL is never logged and errors carry only `steam HTTP <status>` / the exception class name. Missing
`steam.apikey` gives run error `steam.apikey not set` before any request; an empty SteamID gives `steam id not set (build property playtracker.steamId)`.
SteamID64 comes from `playtracker.steamId` in `android/local.properties` (gitignored; used) or `~/.gradle/gradle.properties`, into
`BuildConfig.STEAM_ID` (digits only). An empty owned list on a full fetch is a run error ("profile game details private?"), nothing written.

**Debug-only addition:** if `files/debug-ignore-audio` exists in a debug build, `CollectJob` skips the audio check (made with
`run-as ... touch`, removed afterwards). Release behaviour is unchanged. Needed because the user was watching video (deferral 3/8 logged).

**On the SHIELD (debug APK, forced `cmd jobscheduler run -f ... 1`):**
- Run 1: log `steam: GetOwnedGames, 201 games`, `steam: ok, 140 new, cpu 354 ms`. runs row `steam|ok=1|count=140|cpu_ms=354`. Observations by
  platform: steam 116, deck 15, mac 9 = 140, equal to the count computed independently from `owned.json` (116 games with remainder > 0, 15 deck, 9
  mac). Sum of minutes per platform: steam 151788, deck 13910, mac 14198 (= 179896, the sum of `playtime_forever`).
- Run 2 (about 20 s later): `steam: GetRecentlyPlayedGames, 0 games`, `ok, 0 new, cpu 48 ms`. Second forced run adds 0, as required.
- The daily owned-again path (second `GetOwnedGames` adding 0 for unchanged totals) is covered by the unit test, not forced on the device.
- `tools/perf-check` afterwards: steam runs 2, failed 0, max cpu 354 ms, avg 201 ms, max wall 1 s (jobscheduler START to STOP for the owned run
  1.2 s); main process PSS 18.5 MB; our uid's netstats total 21.2 KB rx / 4.8 KB tx for both Steam runs plus unrelated LAN tests (so a full
  `GetOwnedGames` is about 20 KB compressed, far under 1 MB; the hourly recent request is under 1 KB); database 0.10 MB, 147 observations.
  All within budget. A whole day is one owned fetch and 23 small ones.

**Not visible here:** non-Steam games on the Deck (emulators, non-Steam shortcuts) aren't in the Steam API at all; they need another source.
Steam also doesn't say when within a day the play happened; derive (WP7) turns the total deltas into days.

**Pending (needs the user):** live acceptance part 2: after playing a Steam game on the Deck (and on the Mac), check after the next job run
that the `deck` / `mac` observation for that game rises by about the session length and matches the Deck's own playtime. Also unseen: real
`GetRecentlyPlayedGames` output with games in it (nothing played in 2 weeks at the time), so that response's exact fields are confirmed only by
documentation and the tolerant parser. Steam can lag minutes after a session, and playtime on the Deck syncs when the session ends and the Deck is online.

- **Platform label (user decision, 2026-12-15):** the 'steam' remainder platform means PC (Windows plus any play Steam did not attribute; the user never uses Steam on non-Deck Linux). It is shown as "PC", not "Steam". A game that has both 'steam' and 'pc' (Xbox/Game Pass PC, e.g. merged by name) shows "PC (Steam)" and "PC (Xbox)" everywhere that game appears; the rule is per game over all its platforms (totals and days), not per day. Display only: stored ids and CSS classes (`steam`, `pc`) are unchanged. Rule: `Fmt.platform(p, pcBoth)` / `Fmt.pcBoth` in `core/report/ReportData.kt`, applied by `Html.pcBothGames`. Chip colours are a related pair (steam #0e7490, pc #1f6f5c, white text over 4.5:1). Source names in Sources stay "Steam" and "Xbox".

### WP2 · PlayStation (2026-12-15)

Built `core/sources/PsnParse.kt` (titles parse + diff, ISO-8601 duration parser, and `PsnAuth`: auth-step plan, redirect-code and token-response parsing; no
`android.*`), `android/sources/PsnSource.kt` (ported from `tools/psn-spike.ts`), registered in `Sources.kt` (all builds). `Http`/`UrlHttp` extended minimally:
`HttpRequest.followRedirects` (default true; false sets `instanceFollowRedirects=false`) and `HttpResult.Failure.headers` (lowercased, so a 302's `location` is
readable). `PsnParseTest`: 11 tests from `src/test/resources/psn/titles.json` (6 hand-written titles: invented ids and names, no image URLs, no account data).
`./gradlew testDebugUnitTest assembleDebug`: pass.

**Fields confirmed on real data** (spike, 161 titles, `data/psn/titles.json`, not committed): per title `titleId`, `name`, `localizedName` (a string on the title;
the nested `concept.localizedName` is an object), `category`, `service`, `sortableName`, `playCount` (int on all), `firstPlayedDateTime`, `lastPlayedDateTime`,
`playDuration`, `imageUrl`, `localizedImageUrl`, `concept`, `media`. All 161 titleIds unique. Response top level: `titles`, `previousOffset` (0), `totalItemCount`
(161); **no `nextOffset` on a single page** (the spike treated it as optional; the parser uses it if present, else offset + count while under `totalItemCount`).
The response is large (672 KB of JSON for 161 titles, mostly `media`/`concept`, 85 KB gzipped), the only way to trim it was not found (no field filter is
documented), so network per run is dominated by it.

**Duration format seen:** only `PT<h>H<m>M<s>S` with zero parts dropped (`PT69H47M12S`, `PT3M20S`, `PT16S`, `PT5H18M`, `PT0S`), hours unbounded (max 2894 h), no
days, no fractions. Dates are `…T…:…:….NNNNNNZ` (microseconds); three never-played titles (`PT0S`) have no first/last-played. The parser still accepts weeks, days
and fractional parts (floor of whole seconds, then /60), and returns null for anything else (years, months, negatives, junk), which is treated as "missing".
Of 161 titles 158 have playDuration > 0 and 153 have at least one whole minute (5 have under a minute, e.g. `PT16S`).

**Diff rules.** State `{"titles":{titleId:{m, lp}}, "refresh_exp"}` (8.5 KB for 161 titles). One `total` when minutes rose, or last-played changed with minutes
unchanged, or first sight; never with 0 minutes, a missing/unparseable duration, or a fall (a fall is recorded in state, a missing value keeps the old state, absent titles
keep theirs). Key `psn:<titleId>:<minutes>:<last_played>`. Platform `ps5_native_game` -> `ps5`, `ps4_game` -> `ps4`; any other category is skipped (we only request
those two). Payload: `minutes`, `last_played`, `first_played`, `category`, `play_count`; `title` = `name`.

**Auth as built.** Plan order (`PsnAuth.plan`): cached access token if it has > 5 min left (never the case at the start of a run: the access token is a local
variable, not stored anywhere), then the refresh token (skipped if the stored `refresh_exp` is past), then NPSSO. Refresh grant: POST `…/oauth/token` with
`grant_type=refresh_token`, `token_format=jwt`, `scope`; NPSSO: GET `…/oauth/authorize` with `Cookie: npsso=…` and no redirect following, code from the 302
`Location`, then the code grant. A 4xx from authorize, token or a 401/403 on the first titles page counts as "rejected" and moves to the next step; network errors, 429 and
5xx end the run with `psn network error (…)` / `psn rate limited (429)` / `psn HTTP <n>` (no fallback, so a Sony outage doesn't burn the NPSSO). Both rejected, or
nothing stored: run error exactly `PSN needs a new NPSSO`, nothing written. Every issued refresh token is stored at once in `psn.refresh` (it rotated on every grant seen:
refresh runs and NPSSO runs both returned a new one), and `refresh_exp` (= now + `refresh_token_expires_in`, not secret) goes in `source_state` with the titles. If a run
fails after rotating, the state keeps an older `refresh_exp`; the worst case is one rejected refresh then NPSSO. Requests are spaced by >= 1.1 s by the source itself
(across Sony's two hosts, which the per-host `minSpacingMs` wouldn't cover); page size 200, cap 10 pages (then the rest waits for the next run, never an error). Logged
only: `psn: auth via <refresh token|NPSSO>[ rejected][, refresh token stored]; <n> titles`.

**Token lifetimes** (spike): access `expires_in` 3599 s, refresh `refresh_token_expires_in` 863999 s (about 10 days). Because the refresh token rotates on use and the job runs
hourly, it should never come near expiry; NPSSO is needed again only if the job is off for more than about 10 days (or Sony revokes the session).

**On the SHIELD (debug APK, forced runs, `files/debug-ignore-audio` set for the session and removed afterwards; Sony hit 4 times by 4 runs, 2 of them NPSSO):**
- Run 1 (inbox ingested the pushed NPSSO, no `psn.refresh` yet): `psn: auth via NPSSO, refresh token stored; 161 titles`, `psn: ok, 153 new, cpu 713 ms`. Observations ps4 115,
  ps5 38 = 153, equal to the 153 titles with >= 1 minute in `titles.json`. Minutes summed: ps4 422354, ps5 137366. `files/secrets/psn.refresh.enc` appeared.
- Run 2: `auth via refresh token, refresh token stored; 161 titles`, `ok, 0 new, cpu 382 ms` (NPSSO not used).
- Broken refresh: `printf 'junk' | tools/push-secret psn.refresh`, forced run: `auth via refresh token rejected`, `auth via NPSSO, refresh token stored; 161 titles`, `ok, 0 new, cpu
  335 ms`; the `psn.refresh.enc` file's checksum changed (junk replaced by a fresh token). Run 4: `auth via refresh token ... ok, 0 new, cpu 320 ms`, so the fresh token works.
- `tools/perf-check` afterwards: psn 4 runs, 0 failed, max cpu 713 ms (first run, 153 inserts), avg 437 ms (later runs 320 to 382 ms), max wall 5 s (jobscheduler START to STOP
  2.9 to 5.5 s per run, of which 2.2 to 3.3 s are the enforced 1.1 s gaps); main process PSS not re-read here; uid netstats rx 2.14 MB / tx 33 KB for 4 PSN, 6 Steam runs and
  LAN tests, so a PSN run is about 0.5 MB received (the titles list dominates; est., not isolated), under the 1 MB budget but half of it; database 0.16 MB, 304 observations. CPU and
  wall within budget (5 s CPU, 60 s wall). Hourly: one titles request plus one token request (refresh path).
- No tokens, codes, accountId or URLs were printed; the temporary db copy in the scratchpad was deleted.

**Pending (needs the user):** "after the user plays a PS5 game for a known time, the next run's delta is within a few minutes". PSN's own `playDuration` can lag the console
by minutes and may only update after the game or the console session ends. Also unverified: NPSSO expiry behaviour (what Sony returns when it has expired is assumed to be a
redirect without a `code` or a 4xx, both handled as "needs a new NPSSO", not seen live), the behaviour with more than 200 titles (pagination is covered by unit tests only), and the
network cost over time (0.5 MB per run is high-ish: if the budget gets tight, fetch the list less often than hourly or check for a cheaper endpoint).

**Schedule (2026-12-15, user decision): titles list at most every 3 h.** Pure logic in `core/sources/PsnParse.kt` `PsnSchedule.decide(state, now)`, unit-tested in `PsnParseTest`.
State gains `titles_at` (iso time of the last successful titles fetch, written by `PsnSource` after a successful parse via `PsnSchedule.stamped`). Fetch when there is no `titles_at`
(or it is unparseable, or more than 20 min in the future, i.e. the clock went back), or when `now >= titles_at + 3 h - 20 min` (`FETCH_EVERY`, `TOLERANCE`; the tolerance keeps an
hourly job that fires a few minutes early in its flex window from slipping to 4 h). A skipped run makes no Sony request at all (no token refresh), returns no observations and the
same state, counts as ok and logs `psn: skipped, next titles fetch after HH:MM` (local time). A failed run throws, so no state is written, `titles_at` doesn't advance and the next run
retries. Auth is unchanged on fetch runs: the refresh token (about 10 days, rotated on each use) is used at least every 3 h, so it can't expire between fetches; a rejected refresh
token falls back to NPSSO and "PSN needs a new NPSSO" still fails the run with nothing written. Existing state without `titles_at` fetches on the first run. Effect: about 0.69 MB
per 3 h instead of per hour for PSN.
**Override ("fetch now"):** `force_next: true` in the psn `source_state` JSON (helper `PsnSchedule.withForceNext(state)`). The next run fetches regardless of the interval (logs
`psn: fetch forced (force_next)`); a successful fetch writes a new state without the flag, a failed one leaves it set so the request isn't lost. Nothing sets it yet: a later trigger
(TV watcher in WP6 seeing the PS5 input go off, or a receiver endpoint) writes the flag into the row; it has to read-modify-write the state (the diff state is under `titles`).

### WP7 · Derive (2026-12-15)

Built `core/derive/` (no `android.*`): `Totals.kt` (totals/daily/sessions to dated minutes, plus `Clock`, the fast ISO and Europe/London date arithmetic), `Games.kt`
(normaliser, user decisions, grouping, ids), `Derive.kt` (assembles the four derived tables), `Debounce.kt` (the once-a-minute policy), `Synthetic.kt` (a made-up year, for the timing
tests and the device benchmark). Android side: `DeriveRunner.kt` (read, derive, rebuild in one transaction; entry points `runNow` and `request`), `Db.kt` (reader, writer, signature),
`CollectJob` (calls `runNow` after the sources), `Receiver.kt` (calls `request` when a POST stored at least one observation), and the debug-only `DeriveBenchReceiver`.
`./gradlew testDebugUnitTest assembleDebug`: pass, 80 tests (new: `DeriveTest` 22, `DebounceTest` 2, `ClockTest` 3, `GamesTest` 5, `DerivePerfTest` 1, and one more in `PsnParseTest`).

**Decisions**
- **Concept linking (PSN).** `PsnParse` did not keep `concept`; it now adds `concept_id` (number or null) to the psn `total` payload and `"c"` to the title's state. Real data: all 161 titles
  have a `concept` object; 9 concepts have more than one titleId (PS4 and PS5 versions, but also several PS4 regional ids of one game, e.g. Destiny 2 with 1 PS5 + 2 PS4 ids), so derive
  links by concept id across any PSN titleIds, not just ps4/ps5. The dedupe key gained `:c<concept>` when known, and a concept the state hasn't seen counts as a change, so every stored title
  re-emits **once** with the same minutes (153 extra observations on the SHIELD, in the first job after install). Derive reads the concept from the latest observation of a key that has one
  (so old observations without it still link). Steam needs no rule: deck/mac/steam are the same `(source, source_game_id)` key.
- **Alias payload** (also in 4.2): `{"action":"merge","a":{source,source_game_id},"b":{…}}` and `{"action":"split","a":{…}}`; `observed_at` order, latest word wins; split detaches `a` from every automatic
  (exact and name) link and from earlier merges; a later merge can re-join it. A confirm of a name merge is a merge of the two keys. Unknown keys or bad payloads are ignored and logged.
  Keys in a user action get `how = 'user'`. Splitting one key leaves others that were merged with it untouched (the report may need a split per key in a cluster).
- **`how` tags.** Per merged group the anchor is the earliest-seen key. A key in the same *exact* component as the anchor is `exact`, any other key (reached only by a name match) is `name`, a key in a
  user action is `user`. Consequence seen on real data: Destiny 2 on Steam is seen first, so its three PSN ids (linked to each other by concept) are all tagged `name` against it.
- **Name normaliser** (`Games.normalise`, table-driven tests in `GamesTest`, 34 pairs that merge and 20 that must not): remove ™ ® © ℠; NFKD and drop accents; lower case; `&` to `and`; apostrophes vanish;
  anything else that isn't a letter or digit is a space; then repeatedly strip trailing: `PS4`, `PS5`, `PS4 & PS5` (also `PS4/PS5`, with `edition`/`version`), `PlayStation 4/5`, `PS4/PS5 Edition|Version`,
  `Nintendo Switch 2 Edition`, `Switch 2 Edition`, `Nintendo Switch Edition`, `Deluxe|Digital Deluxe|Standard|Digital|Premium|Ultimate Edition`, and a `for` left before a platform. Never stripped to nothing.
  "Remastered" is never stripped at all, which gives "only when both sides have it" for free: `X` and `X Remastered` differ, `X Remastered` and `X Remastered PS5` are equal. Subtitles, numbers (`2` vs `II`), `The`, other
  editions (Definitive, Game of the Year, Complete) stay, so those never merge. Roman-numeral characters (Ⅱ) fold to `II`. Equal keys merge; there is no distance measure anywhere.
- **Game ids** are 1..n in the order of each group's earliest-seen member (first observation time, then source, then id); the same observations in any order give identical tables (tested with a shuffled year).
  New games append; a backfilled observation with an old `observed_at` can shift ids of later games (report links by game name or key, not by id, if that matters in WP9). Game name = the latest non-blank title of the earliest-seen member.
- **Delta dating.** First snapshot per `(source, game, platform)` goes to `lifetime_totals` (series of one game on one platform, such as two PSN ids, add up; `as_of` is the earliest). Later increase: local (Europe/London)
  date of the later `last_played` (observation time if absent). If the window spans dates they are spread evenly, remainder minutes one each to the **latest** dates, zero rows skipped, sums exact. **One refinement of the spec:**
  the window starts at the earlier `last_played` but no earlier than the previous snapshot's observation time (play before that was already counted), so a first sighting with `last_played` in 2019 can't spread a later
  delta over years. When the two agree (normal runs) it is the spec's rule. Falls are ignored and logged through the callback; the lower value becomes the baseline (as in the sources' state). Null-minutes totals give a marker day
  (0 minutes, `minutes_known = 0`) when `last_played` moves later, none for a first sighting (it is lifetime, undated), and no delta across a null.
- **Rule 2 (days):** `daily` rows map straight (latest observation for a date wins); `session` rows sum by local start date (seconds summed, rounded to minutes; an open session isn't counted until it closes; an
  open and a closed copy of one session count once). Per `(game, platform, date)` the highest basis wins, sessions over daily over delta, and entries of the same basis add up. So a Steam `mac` delta is
  dropped on days the Mac agent has sessions (via name merge or user merge of the Mac bundle id with the appid; `payload.via` isn't needed and isn't read).
- **Skipping work.** `runNow` compares `COUNT/MAX(id)` of the kinds derive reads with the signature stored in `source_state['derive']` (written in the same transaction as the tables) and does nothing when equal;
  a `runs` row `derive` (cpu_ms, count = play_days) is written only when it rebuilt.
- **Debounce.** `Debounce(60 s)` is a plain class with the caller's clock: the first request runs at once on a daemon thread; a request within a minute of the last run's *start* makes one thread sleep out the rest, run, and
  exit; requests meanwhile join it. No executor, timer, alarm or loop; nothing exists when idle. The job's own run counts as a start. Runs are serialised by a lock (the only writer is the main process). WP9's
  `/v1/resolve` should call `DeriveRunner.request(context)` after storing an alias.
- **Read path.** `Db.readDeriveInput` returns each row as one `||`-joined string with U+001F (one JNI call per row instead of seven; `dedupe_key` isn't read) and `play_days` is written as 200-row literal INSERTs
  (halved the write time). `Totals` uses epoch seconds and a hand ISO parser (java.time parsing was 17 µs a call on the SHIELD), and a segment-cached offset lookup for local dates.

**Tests vs acceptance** (all in `core/`, run on the Mac): a normal hour `normalHourPutsTheDeltaOnTheLastPlayedDate`; two days without runs `twoDaysWithoutRunsSpreadEvenlyAndTheSumMatches` (+ `windowStartsAtThePreviousObservation…`);
a total corrected downward `totalCorrectedDownwardIsIgnoredAndLogged…`; a first sighting `firstSightingIsLifetimeNotPlay`; one game on two platforms (exact id) `oneSteamGameOnThreePlatformsIsOneGameByExactId` and
`ps4AndPs5LinkedByConceptAreExactEvenWithDifferentNames`; same name on PS5 and Switch 2 merged and tagged `name` `sameNameOnPs5AndSwitch2MergesAndIsTaggedName`; a user split that survives a rebuild
`aUserSplitOverridesTheNameMergeAndSurvivesRebuildsAndNewData` (also merge, undo, order independence, split of an exact group); a Steam `mac` delta superseded by Mac sessions
`steamMacDeltaIsSupersededByMacSessionsOnTheirDaysOnly`; rebuilding twice identical `rebuildingTwiceAndInAnyOrderGivesIdenticalTables`; plus daily, sessions, unknown minutes, BST/GMT dates, DST segment cache, the fast
ISO parser, the debounce policy, and PSN `concept_id`. A year of synthetic data on the Mac: 60 ms for 37 312 observations (`DerivePerfTest`).

**On the SHIELD** (debug APK, `files/debug-ignore-audio` set for the session and removed afterwards, a forced job, a temp db copy deleted afterwards):
- Real data: 463 observations (Steam 140, PSN 153 + 153 concept re-emits, fake, and 3 test rows, below) gave `games` 271, `game_aliases` 285, `lifetime_totals` 284, `play_days` 1 (the debug fake source's own
  row; no real play yet because only first sightings exist). `how`: exact 280, name 5 keys. Linked by PSN concept: 10 groups of several ids (Destiny 2, Destiny, FINAL FANTASY VII REMAKE and REBIRTH, Rocket League,
  Horizon Zero Dawn, Monster Hunter: World, STAR WARS Battlefront, FFXIV, ...). **Merged by name (PSN with Steam, all three exact-equal names, none needed normalisation):** Destiny 2, HELLDIVERS™, Injustice: Gods
  Among Us Ultimate Edition. I checked the near misses by script over the two data files: nothing was wrongly joined; "FINAL FANTASY VII" vs "FINAL FANTASY VII (2013)", "FINAL FANTASY VII REMAKE/REBIRTH", "Destiny" vs "Destiny 2",
  "The Stanley Parable" vs "…: Ultra Deluxe", "Trine" vs "Trine 2: Complete Story" stay separate, as the rules require.
- Debounce live: three POSTs of an ignored `alias` row to the receiver at 18:41:54, :56 and :42:00: derive ran at 18:41:54 (immediately) and once more at 18:42:53 (60 s after the first start), covering the other two.
  Those three rows (`dedupe_key` `wp7-debounce-test:1..3`, source `mac`, kind `alias`, payload `{"action":"noop"}`) are now in the real db (append-only); derive ignores them and logs "alias ignored" on each rebuild; they
  can be dropped from a backup when restoring.
- Timing, synthetic year (200 game entries on 5 platforms, a quarter on two platforms by name, `DeriveBenchReceiver`, DUMP-guarded debug broadcast, scratch db in the cache dir, real db untouched;
  `adb shell am broadcast -n io.github.robhannan.playtracker/.android.DeriveBenchReceiver -a io.github.robhannan.playtracker.DERIVE_BENCH`, results in `files/log.txt`):

  | Dataset | Observations | Derive only (cold, then warm) | Full rebuild on scratch db (read + derive + write) |
  |---|---|---|---|
  | Heavy: 60 games with 4 hourly totals on 40% of days each | 37 312 | 830 ms, 345 ms | 2.1 s (read 1.3, derive 0.35, write 0.45; 19 480 play days) |
  | Lighter: 12 games | 7 723 | 84 ms | 0.42 s (read 0.22, derive 0.09, write 0.11; 4 020 play days) |

  Before optimising it was 2.1 s derive-only and 5.5 s for the whole rebuild. **Acceptance "under 2 s": met for derive and for a realistic year (0.4 s); the heavy dataset's whole read/derive/write is 2.1 s, just over.**
  The heavy case is far above real volume (PSN and Steam emit only on change, so a busy real year is a few thousand observations); no further tuning was done (the remaining read cost is JSON parsing and cursor reads).
- Job CPU with derive included (`runs.cpu_ms`, real data, 460 observations): derive 90 to 150 ms steady, 430 to 730 ms on the first run after install (cold code); a forced run with steam 35 to 200, psn 320 to 680, fake 4 and
  derive 150 to 430 ms is a total under 1.5 s (limit 5 s). `tools/perf-check`: derive runs 5, failed 0, max cpu 729 ms. Wall: job START to STOP 2 to 5 s (dominated by the 1.1 s PSN spacing).
- Receiver PSS (`tools/perf-check`): 23.5 MB idle right after the app was started, 41.8 MB immediately after a forced job (PSN's 672 KB response and the job's allocations, not derive: the bench-sized year never ran
  in that process), 29.9 MB a minute later (Java heap 10.6, native 4.5, code 7.0). **The 40 MB idle limit holds; the in-job peak briefly exceeds it.** After the 37k-observation bench the same process sat at 33.8 MB for a while
  (heap that ART hasn't returned yet), so a heavy rebuild raises PSS transiently; a real year would be a fraction of that.

**Not done / pending**
- No report yet (WP9) and no console sessions (WP8): `sessions` table is untouched; `assign` observations are ignored.
- Live acceptance of dated play needs the user to play (Steam and PSN totals change); then check that `play_days` gets the delta on the right London date.
- Mac session `via` is informational: the link between a Mac bundle id and a Steam appid is by name (or user merge), not by id.
- Incremental derive is not implemented (a full rebuild is skipped only when nothing changed).

### WP9 · Report (2026-12-15)

**Last played on overview cards (2026-12-17).** The cards and Last played sort use the later of the tracked day and the platform dates shown on the detail page. One query selects the latest total per source key and platform across all aliases. Reported dates leave tracked minutes and days unchanged. Verified with `./gradlew --console=plain -q testDebugUnitTest` and an in-memory SQLite fixture covering merged aliases, multiple platforms and superseded totals.

**Report overview (2026-12-17).** The most recent game links to its detail page. Weekly play groups each game across platforms, ordered by minutes, with the day bars and session rows under Daily breakdown. A known subtotal plus unknown time shows “+ ?”. Both weeks and the full library remain accessible without JavaScript. The year heatmap follows the weekly section. Games shows four rows initially and expands for a search or filter. More filters retains multi-platform selection and the other advanced controls. The gold trophy counts each game once if any platform is at 100%. It links to `c=done`. The separate `c=perfect` filter requires all lists. All data and artwork come from the existing report queries.

**Game details (2026-12-17).** The game page uses the cached poster, backdrop and logo with the existing platform and text fallbacks. The poster carries a white Playd mark for a finished story or a gold trophy when any platform has a complete achievement list. Playtime alone earns no badge. The platform breakdown hides percentages when any total is unknown or a lower bound. Tracking details and individual platform rows expand in place. The actions menu links to existing controls. Ratings, favourites and bookmarks are stored on the SHIELD (see "Ratings, favourites and bookmarks on the SHIELD" below). Share sends the title only.

Built `core/report/` (`Html.kt`, `ReportData.kt` with `Weeks`/`Fmt`/`Summary`/`Fixes`; `Summary` was later replaced by `TvStatus.kt` for the status screen, `Resolve.kt`, `Qr.kt`), extended `core/ReceiverHttp.kt` (page, auth, `/v1/resolve`), and on the Android side
`ReportQueries.kt` (thin SQL to data classes, plus the receiver hooks `ReportWeb`), `Receiver.kt`, `MainActivity.kt`, `Db.kt` (migration 2), `Sources.kt`, `DeriveBenchReceiver.kt`, and `tools/open-report`.
`./gradlew testDebugUnitTest assembleDebug`: pass, 119 tests (new: `HtmlTest` 18, `ResolveTest` 9, `ReceiverWebTest` 14, `QrTest` 9, `SampleReportTest` which only writes a file when `REPORT_SAMPLE_OUT` is set).

**Part A: cleanup.** The debug-only fake source is now opt-in: debug build **and** `files/debug-fake-source` exists (`Sources.enabled(context)`); its unit tests are kept. DB **migration 2** (`Db.MIGRATION_V2_SQL`) deletes
`observations` with `source = 'fake'`, the alias rows with `dedupe_key LIKE 'wp7-debounce-test:%'`, the `runs` rows of `fake`, and the `source_state` rows of `fake` and `derive` (so the derived tables are rebuilt).
**This is the one deliberate exception to "observations are append-only"**, limited to test data that was never real play; nothing else may be deleted this way. `ReceiverService` opens the db on start (so the
migration runs in the writer process) and runs `DeriveRunner.runNow`, which skips itself when nothing changed. On the SHIELD: after install `user_version` is 2, 0 fake observations, 0 debounce-test rows,
0 fake runs/state; derive ran at once (270 games, was 271) and the three "alias ignored" log lines are gone.

**Decisions**
- **Auth.** `GET /?t=<token>`: if it matches, the answer is a 303 to `/` with `Set-Cookie: pt_session=<hex>; Path=/; HttpOnly; SameSite=Lax; Max-Age=30 days`, so the token is not in the address bar or history; a valid cookie serves
  the page; anything else is a 401 page with a hint (open the link from the SHIELD or run `tools/open-report`) and no data. The cookie is **not the token**: it holds SHA-256 of a fixed prefix plus the token, so a leaked cookie
  does not open the Mac agent's bearer API, and it stops working if the token ever changes. Token and cookie are compared in constant time (hashed first). No `Secure` flag (plain HTTP on the LAN, 4.4). Pages carry a CSP
  (`default-src 'none'`, inline style/script, `connect-src 'self'`, no forms), `no-store`, no-referrer, nosniff, frame denial.
- **CSRF.** `POST /v1/resolve` takes either the bearer token (scripts: no CSRF needed) or the cookie. With the cookie it must also be same-origin (`Origin`, else `Referer`, host:port equal to `Host`; neither present = rejected)
  **and** carry `X-CSRF` equal to a per-token value embedded in the page's `<meta name="csrf">` (another SHA-256 derivation). SameSite=Lax is a third layer (Lax, not Strict: a QR scan opens the link from another app, and Strict cookies are not sent on the redirect of such a navigation, found 2026-12-15 on the first phone scan); a custom header also forces a CORS preflight that is never granted.
  Failures are 403, no credential 401, bad JSON 400 with a field-level message (never a value), body over 64 KB 413.
- **Resolve then rebuild: synchronous.** `ReportWeb.resolve` stores the decisions, then calls `DeriveRunner.runNow` on the request thread and answers when it is done, so the reload that follows shows the change. The once-a-minute
  debounce stays for the Mac and TV streams. Cost on the real data: 130 to 180 ms of CPU per rebuild; requests are serialised by a lock (and by `DeriveRunner`'s own). Decisions get `observed_at` = now, or one second after the
  latest stored decision if that is later, +1 s each within a request, so decision order is the order they were made in, whatever the clock does. The unique `dedupe_key` is `resolve:<uuid>`. Unknown keys are refused (400),
  because derive would silently ignore them and the page would look unchanged.
- **Split of a cluster.** Derive's `split` detaches one key from every automatic link, so splitting the three PSN titleIds of a concept cluster one by one would shatter it into three games. The page's **Split** therefore sends
  `{"action":"split","keys":[all name-tagged keys of the game]}`; `Resolve` expands that into one `split` per key followed by `merge`s that join the detached keys to each other (default `together: true`). Result: the
  anchor (the earliest-seen key, e.g. Steam) is alone, the cluster that was name-merged to it leaves as one game (`how = 'user'`), and both survive rebuilds and new data. "choose keys" offers per-key checkboxes
  (shown when a game has more than one name-tagged key) for a partial split; `together: false` splits to singletons (API only). Limitation: the re-joined group is a star around its first key, so splitting that first key
  out of it later leaves the others as separate games; the page's Reset puts all of them back to automatic.
- **New derive action `reset`** (4.2): forgets the user's earlier merges and splits of a key, so the automatic rules (and the "merged by name" tag) return. Without it a split could only be undone by a user merge, which
  would turn the tag into `user` and lose the tag. The page shows "edited by you" and a Reset button on any game with `how = 'user'` keys. Added to `Games.parseDecision`/`resolve` (3 lines) with tests; the WP7 tests are unchanged.
- **Hand merge.** Two selects (all games, sorted by name) and Merge: sends `merge` of one key from each game (the game's first key; ids can shift on a backfill, keys don't). Same game twice is refused on the page and by the server.
- **Assign** (ready, nothing to assign until WP8): `assign` observation `{interval:{device,start}, game:key}`, stored with kind `assign`; derive ignores it. The "items to resolve" section reads `sessions` rows with `basis = 'unknown_game'`
  and offers as candidates the games with play on that platform that day; empty state is rendered (and tested).
- **Page.** One document, system font stack, CSS custom properties with a `prefers-color-scheme: dark` set, no external request (tested: no src/href/url()/@import/link/img), ~3 KB of inline JS (split/merge/reset/assign
  buttons use `fetch` then reload; a filter box and "Show all" for the games table). Tables collapse to stacked rows under 640 px. Sections: summary tiles; this week and last week by day, newest first (game, platform, time, session
  times where known, "played, time unknown" for unknown minutes); items to resolve; games (combined total, before tracking, tracked, last played, per-platform chips, merged-by-name tag, split/reset); sources
  (last good run, current error, fix text). Weeks run Monday to Sunday in Europe/London (tested across BST: 23:30 UTC on a summer Sunday is already Monday). Minutes read "1 h 25 m", "2 h", "40 m". Every external string goes
  through `Html.esc` (tested with script injection in a name, an id, an error and a device). Games not played since tracking began show "Last played: -" (derive keeps no last-played date for lifetime-only games).
- **QR.** `Qr.kt`: byte mode, level M, versions 1 to 10 (up to 213 bytes), all 8 masks scored with the standard's four penalty rules, lowest wins. The phone link (28 + 64 = 92 chars) is version 6. Tests: the textbook
  Reed-Solomon vector (HELLO WORLD, 1-M), the standard's 8 format-information strings for M, version-information strings for 7 to 10, capacities of all 10 versions, finder/timing/dark-module/format placement in both
  copies, and a decode round trip through an independent reader in the test (unmask, zigzag, deinterleave, per-block syndromes, byte-mode parse) over 11 texts including UTF-8 and the capacity limits; flipping one
  module makes the syndrome check fail. No reference encoder was available to compare module matrices with, so the byte-for-byte match with other encoders is argued from these checks, not compared. **Needs a real phone scan** (pending).
  `MainActivity` has a **Show phone link** button: QR of `http://<lan-ip>:8473/?t=<token>` for 60 s (bitmap in an `ImageView`, window `FLAG_SECURE` while it shows, hidden on pause), and a line with the report address and
  this week's total and top game. The token is never shown as text, logged or put in a command line.
- **Tailscale (2026-12-16).** The optional **Show Tailscale link** uses the SHIELD’s full MagicDNS name configured via
  `tools/push-secret tailscale.host`. The existing inbox keeps this per-device setting out of the build. The receiver and
  authentication flow stay the same. Each hostname gets its own browser cookie. A missing or malformed name shows setup
  instructions and clears any previous QR code. Both buttons share the 60-second timeout and screen capture protection.
- **`tools/open-report`** (sh): `tools/get-receiver-token --out` into a 0600 file in a 0700 temp dir, then writes a 0600 `go.html` whose script does `location.replace("http://<shield>:8473/?t=<token>")` and runs `open` on
  **that file**, so the URL with the token is never in `open`'s argv (only the temp path is); the receiver's 303 leaves only `/` in the browser history. The files are deleted after 6 s (trap on exit); the token is on disk for
  those seconds, readable by the user only. Host from `ANDROID_SERIAL` or `PLAY_TRACKER_HOST`. Not run end to end here (it would open a browser on the user's Mac).
- **Debug aids added:** `files/debug-force-derive` (debug builds, consumed by the next job: rebuild even if nothing changed) for the "survives a rebuild" check; the benchmark now also times the page.

**Acceptance**
- Name-merged game shows its tag, splitting survives a rebuild: on the SHIELD, HELLDIVERS (Steam + one PSN id, `how = 'name'`) showed the tag; `POST /v1/resolve` split gave `{"stored":1}`, the page then had two
  HELLDIVERS rows (no tag, one "edited by you"); a forced job with `debug-force-derive` rebuilt (log `derive: 271 games`), and still two rows. Then `reset` (stored 1) restored one row with the "merged by name" tag and 270 games:
  the user's state is back as it was (two extra `alias` observations remain in the append-only table, with no effect on the result). Unit level: `ResolveTest` splits a Steam + PSN concept cluster through derive, rebuilds in
  another order and after new data, and checks reset and hand merge/undo.
- Auth on the SHIELD: `GET /` without a token 401; with a wrong `?t=` 401; with the right one 303 to `/` and the cookie (HttpOnly, SameSite=Strict, changed to Lax after the phone test); with the cookie 200, 135 KB, 270 game rows, 3 name-tagged games (counts
  only), no "Fake game". Curl read the token from 0600 files (`-K` config, cookie jar), nothing on argv; scratch files deleted. CSRF and origin rejections are unit tests (`ReceiverWebTest`).
- Phone test (2026-12-15, user): the QR link opened the page after the Lax change, and Split worked from the phone. Reset first failed with "bad request": the receiver answered a browser's idle preconnect with a 400 after its 10 s socket timeout, and the browser read that as the reply to the POST it later sent on the socket. Now a connection that sends no byte before EOF or the timeout is closed without a reply (`Response.NONE`; test `idleConnectionGetsNoReply`); verified on the SHIELD with a raw idle socket (closed after 10 s, no bytes). The user then confirmed Reset works from the phone.
- Game detail pages (2026-12-15; `GamePage.kt`, `GameKey.kt`, `ReportQueries.loadGame`): header, stats, 26-week activity (plain HTML/CSS bars), per-platform totals, play history by month, sessions, stored platform facts, keys with Split/Reset. The route key is a source key because derive ids shift; the report links with the game's smallest key. Facts come from the latest `total` observation per key and platform (a grouped query on `observations`, unindexed on `(source, source_game_id)`; fine at current volume, revisit if it grows). Last played falls back to the platforms' reported `last_played` for games without tracked days. Checked by the coordinator on synthetic samples (rich game at 1280 px dark and 390 px light; sparse game at 390 px dark). Render time on the SHIELD not yet measured.
- **Render time, a year of synthetic data on the SHIELD** (debug bench on a scratch db, queries + render): heavy year 88 ms cold, 59 to 60 ms warm (queries 45 to 57, render 14 to 31; 201 games, 205 KB); lighter 25 to 33 ms.
  Acceptance < 300 ms: met. End to end `curl` of the real page (270 games): 0.20 s first request after the process started, 0.07 s after (includes LAN and curl).
- **PSS** (`tools/perf-check`): receiver process 23.0 MB right after start, 25.8 MB after 6 page loads, 26.1 MB a minute later (budget 40). One reading of 82.9 MB was taken minutes after the 37k-observation benchmark
  in the same process (transient heap, as in WP7), not a result. The UI process is separate and gone after Home.
- Cleanup migration on the SHIELD: see Part A. Visual check: checked by the coordinator 2026-12-15 on the synthetic sample at 390 px light and 1200 px dark; column alignment and empty-field fixes applied (day tables use one fixed column layout with the time right-aligned; empty Session, Before tracking and Last played fields are hidden on phones; the games list shows tracked or last-90-days games plus the top 20 by total, with Show all N for the rest and the filter searching everything).

**Restyle (2026-12-15), after the open-source Trakt web client.** Source: github.com/trakt/trakt-web (SvelteKit), read from `projects/client/src/style/`: `palette/*.css` (shade, purple, red, green, blue, orange, yellow ramps),
`theme/modes.scss` (dark and light token sets), `theme/global.css`, `sizing/index.css` (radii 4/8/12/16, gaps 4/8/12/16/24), `typography/index.css` (titles weight 600, Roboto in `app.html`). **Licence: GPL-3.0-or-later**
(`LICENSE`, "Copyright (C) 2024 Trakt Inc."). Because this project is not GPL, **no CSS or code was copied**: only the design language was taken (near-black cards on a slightly lighter page in dark, a pale page with white cards in
light, grey-violet text tones, purple for emphasis and primary buttons, red for problems, 12/16 px radii, poster tiles, history grouped by day, tag chips) and a few tone values were converted from OKLCH to hex by hand.
The name, logo and icons are not used on the page (the credit is a comment in `Html.kt` and this note). Light mode follows Trakt's own light theme (shade-10 cards, shade-900 text, purple-700 emphasis).
Changed on the page: nav pills; a hero strip (this week with the change on last week, last week, games tracked, streak: days in a row from today or yesterday, "N+" when it reaches the start of the two-week window the page holds);
two-column layout from 900 px (history left; items to resolve and sources right; games full width below); each day is a timeline group with game rows as cards (monogram tile in the platform's colour, name, platform chip,
session times, time) and a seven-bar chart per week; games are cards with total, last played ("3 weeks ago", "2 months ago"), before tracking and tracked, a stacked per-platform bar and legend; sources are compact cards.
The report and game pages share platform colours across icons, charts and chips. Chips use dark text on pastels in dark mode and white text on deeper colours in light mode, with at least 4.5:1 contrast. Roboto is only named in the
font stack (system fallbacks follow); nothing is fetched. Markup changed (tables became lists and cards), so `HtmlTest` was updated and gained tests for platform classes (only known ids become classes), the hero and streak, and
tiles and bars; escaping, CSP-related and self-contained tests are unchanged. Behaviour and actions (Split, Reset, choose keys, merge, Assign, filter, Show all, CSRF fetch) are unchanged. Not checked on a real phone yet.

**Pending / unsure**
- Phone scan of the QR code from the TV, and the Mac `tools/open-report` end to end: not exercised.
- The Split/Reset/Merge buttons were exercised through the API, not clicked in a browser.
- Page rendering cost grows with game count (all games are in the HTML; rows past 40 are hidden by CSS); fine at 270, revisit if a library reaches thousands.
- Cookie lifetime is 30 days and does not slide; the token has no rotation yet (WP10).

### WP4 · Nintendo (2026-12-15)

**Spike result: the Switch 2 is supported.** One device (linked today), `platformGeneration` `P01`; pynintendoparental maps `P00` to Switch and `P01` to Switch 2
(`const`/`_core.py`), so `NintendoParse.platformOf` gives `switch2` for P01 (and anything newer), else `switch` (value added to 4.2's platform comment).
Firmware 23.6.0, region EUROPE. The device lives in `ownedDevices[].device` (`id`, `platformGeneration`, `region`, `externalNickname`, `iconUri`,
`extraPlayingTime`, plus the sensitive `serialNumber`, `synchronizedUnlockCode`, `links.pairingCode`, `notificationToken`); the wrapper has `deviceId`,
`label`, `primary`, `hasFirstDailySummary`, `hasNewMonthlySummary`, `createdAt`. **`synchronizedUnlockCode` is the console's parental-control PIN:** never
printed, logged or stored; `tools/auth-nintendo.ts` now scrubs it, the pairing code, the push token, serial, ids, names and image links at any depth
before writing `data/nintendo/*.json`.

**Auth and lifetimes.** Sign-in as before (PKCE, `tools/auth-nintendo.ts start/finish`); the session token (JWT, 63072000 s, about 2 years) is in the Mac
Keychain and on the SHIELD (`nintendo.session`). `POST https://accounts.nintendo.com/connect/1.0.0/api/token` (JSON: client_id, session_token, grant_type
`urn:ietf:params:oauth:grant-type:jwt-bearer-session-token`) gives an access token and an id token, both 900 s; the app does this every run and keeps
neither. **The moon API takes `Authorization: Bearer <id token>`** (pynintendoauth's `access_token` property returns the id token), not the access token.
No `users/me` call or account id is needed any more.

**Endpoints and headers (pynintendoparental `const.py`/`api.py`, release 2.7.2).** Base `https://app.lp1.znma.srv.nintendo.net`; read-only GETs:
`/v3/actions/user/fetchOwnedDevices` -> `{ownedDevices, sharedParentalControl, unconfirmedAllCopiedDevicesInfo}`;
`/v2/actions/playSummary/fetchDailySummaries?deviceId={id}` -> `{dailySummaries, friendships, lastUpdatedAt}`. Headers: `User-Agent: moon_ANDROID/2.7.0
(com.nintendo.znma; build:740; ANDROID 34)`, `X-Moon-App-Id com.nintendo.znma`, `X-Moon-Os ANDROID`, `X-Moon-Os-Version 34`, `X-Moon-Model Pixel 4 XL`,
`X-Moon-App-Display-Version 2.7.0`, `X-Moon-App-Internal-Version 740`, `X-Moon-TimeZone Europe/London`, `X-Moon-Os-Language`/`X-Moon-App-Language en-GB`.
The old `api-lp1.pctl.srv.nintendo.net/moon/v1/...` paths also still answered 200 with build 740, but the new base is the one the library uses.

**The `update_required` lesson.** With app version 1.20.0/282 and 2.7.0/282 the API answered 400 `{"errorCode":"update_required"}`; it works with 2.7.0
and build **740** (the build counts, not just the display version). When Nintendo bumps the required version the fix is the two constants
`NintendoSource.APP_VERSION` / `APP_BUILD` (and `NX_ZNMA_VERSION` / `NX_ZNMA_BUILD` for the tool); take them from pynintendoparental's `const.py`
(`MOBILE_APP_VERSION`, `MOBILE_APP_BUILD`). Without a rebuild they can be overridden with `app_version` / `app_build` in the `nintendo` row of `source_state`.
The run then fails with "Nintendo needs a newer Parental Controls app version (update the version/build constants)" and the report shows the fix.

**Daily summary shape** (live response plus the library): `dailySummaries[]`, newest first, each `{date "YYYY-MM-DD" (local, Europe/London as sent), result
("CALCULATING" for today, "ACHIEVED"/… later), playingTime, miscTime, exceededTime, disabledTime, timeZoneUtcOffsetSeconds, nonFeaturedGameCount, events {},
players []}`; per player `{profile {playerId, nickname, imageUri}, playingTime, playedGames [ {meta {applicationId, title, imageUri, …}, playingTime} ] }`.
The older API called these `devicePlayers`/`playedApps` with flat `applicationId`/`title`; the parser accepts both. Today's live entry (the user's
"Played for just a moment"): `playingTime` 4, `miscTime` 4, `players` empty, no game named, `result` CALCULATING; only one day existed.
**History is limited to link time:** `hasFirstDailySummary` was false and the list held only today, so nothing before the console was linked (today) is
available; the first-run "fetch all days the API gives" is just the normal call. The API returns however many recent days it has (not yet seen more than one).

**Unit and sub-minute rule (decision).** `playingTime` is treated as **minutes**, as pynintendoparental documents (user's decision, 2026-12-15: "go with what the code says unless proven otherwise"; the live "just a moment" entry was 4). nxapi divides by 60 (seconds); if a real session against the Parental Controls app shows seconds, set `NintendoParse.UNIT_SECONDS` from 1 to 60 (one constant). Minutes are floored; a game-day under 1 minute is **not emitted** (no 0 m rows), and time
without a named game (`miscTime`) is ignored. Players are summed per (game, date) (the console's own profiles share one game id).

**Source behaviour.** `core/sources/NintendoParse.kt`: one `daily` observation per (game, date), `source_game_id` = applicationId, title from `meta.title`,
`platform` switch2/switch, `dedupe_key` `nintendo:<applicationId>:<date>:<minutes>`; state `days["<platform>|<date>"][app] = minutes`, re-emit only on growth,
a fall keeps the higher value and emits nothing, entries older than 120 days are dropped. `android/sources/NintendoSource.kt`: token, devices, daily summaries
(3 requests per run, 1.1 s apart), registered in `Sources.kt` for all builds. Errors: token 400/401 or moon 401 -> "Nintendo needs a new sign-in: run
tools/auth-nintendo.ts start/finish"; `update_required` as above; missing secret "nintendo.session not set" (fix text points at auth-nintendo). Fix texts are in
`core/report/ReportData.kt` (`Fixes`). Nothing sensitive is logged (the log line is "1 device(s), n game-days").
Tests: `NintendoParseTest` with synthetic fixture `test/resources/nintendo/daily.json` (new day, same minutes, growth, decrease, multi-player sum, sub-minute,
platform mapping, legacy shape, error and fix mapping).

**On the SHIELD (debug APK, forced `cmd jobscheduler run -f ... 1`).** `inbox: stored nintendo.session`; `nintendo: 1 device(s), 0 game-days` then
`nintendo: ok, 0 new, cpu 164 ms`; tools/perf-check: nintendo 1 run, 0 failed, cpu 164 ms, wall 4 s. The report's Sources list shows "Nintendo ok, last good
run 19:34 (0 new)". (A first install failed the job with `NoSuchMethodError` from `LocalDate.ofInstant`, not on this Android; replaced with `atZone().toLocalDate()`.)
`tools/auth-nintendo.ts spike` now defaults to 2.7.0/740 and the new endpoints, prints platform generation and the summary shape, and does 3 requests.

**Pending.** (1) The first real daily summary with a named game after the user plays on the Switch 2: confirm the `players[].playedGames[]` field names and
the time unit (minutes, per the user's decision) against the Parental Controls app; set `UNIT_SECONDS` to 60 only if it proves to be seconds. (2) The acceptance check: that day's minutes match
the app. (3) How many past days the API returns once more than a day exists.

### WP3 · Xbox (2026-12-15)

**Tracked Xbox editions (2026-12-21).** Library cards, filters and game details distinguish the edition from the tracking service. Xbox history refreshes edition IDs in source state even for games without new stats. An explicit (PC) suffix takes precedence over Xbox 360 compatibility. A 360 release can list newer devices through backwards compatibility. For older records without a saved hint, use the Xbox alias’s cached IGDB release list only when 360 is its sole Xbox generation. Ambiguous or conflicting editions retain the generic Xbox label. Source observations, achievements and aggregate playtime keep their original keys. Verified both screenshot cases, unchanged sync and mixed devices with `:app:testDebugUnitTest :app:assembleDebug` (710 passed, 11 skipped) and checked the Library and detail SQL with synthetic SQLite rows.

**Tracked platform corrections (2026-12-21).** The pencil beside a tracked game's logos opens the shared platform picker. Each tracked entry can show multiple platforms. Automatic clears the selection for that entry. `POST /v1/prefs` stores a platform preference with `trackedPlatform` and an array of picker IDs. An empty array clears the selection. Older single IDs and zero resets still load. All selected platforms appear in filters and logos while each tracked total counts once. Backups include these decisions. Library marks, filters, detail logos and the playtime breakdown use the correction. Source records, achievement sync and aggregate charts keep their original platform. Verified with `:app:testDebugUnitTest :app:assembleDebug` (713 passed, 11 skipped), simulated multi-select picker interactions in Node and checked the preference query against a temporary SQLite database.

Verified on the SHIELD (debug APK, forced `cmd jobscheduler run -f` runs; the key `xbox.openxbl` was already in the inbox and was ingested into
`secrets/xbox.openxbl.enc` by the first job; the OpenXBL key, xuid and gamertag are never logged or in an error).

- **Endpoints (OpenXBL, `https://xbl.io/api/v2`, header `X-Authorization: <key>`, `Accept: application/json`).**
  `GET /player/titleHistory` (77 KB, 78 titles on the real account) and `GET /achievements/stats/{titleId}` (about 0.4 KB: `content.statlistscollection[].stats[]`,
  entry `name: "MinutesPlayed"`, `value` a string). No other endpoint (no achievements or social use). Title fields used: `titleId` (decimal string), `name`,
  `type`, `devices`, `titleHistory.lastTimePlayed` (ISO with 7 fractional digits; `Instant.parse` handles it; year 0001 means never).
- **Which titles.** Every title in the account has `type` "Game" (`mediaItemType` varies: Application, Xbox360Game, XboxArcadeGame), so `type != "Game"` is the filter
  for non-games. `devices` lists what the title *supports* (PC, Win32, XboxOne, XboxSeries, Xbox360), not where it was played. Titles that list devices but no Xbox
  console (12 of 78: Win32/PC-only titles such as old PC games) were first skipped; **user decision (2026-12-15): include them with platform `pc`**. Titles that list
  any of XboxOne, XboxSeries, Xbox360 stay `xbox`. All 78 are tracked. The 12 were never in state, so they simply entered the backfill queue (no migration).
- **Platform caveat.** `xbox` vs `pc` is decided from `devices` (what the title supports). PC play of a title that also runs on an Xbox console (Game Pass PC,
  Xbox app) under the same account cannot be told apart from Series S play in title history or `MinutesPlayed`; it counts as `xbox`. `pc` is in 4.2's platform list
  and the report shows it as "PC" (`Fmt.platform`); derive has no platform-specific rules, so it is treated like any other.
- **Rate limits.** Free tier: `x-ratelimit-limit: 150` per hour with `x-ratelimit-spent` / `x-ratelimit-remaining` headers on every response (no reset header seen).
  Observed remaining dropped by one per request (about 150 at the start of the hour). The source stops its stats calls when remaining < 20 or on a 429
  (`Retry-After` is recorded in the log line, the run still succeeds with what it has), and a titleHistory 429 fails the run ("xbox rate limited (429)").
- **Schedule and backfill (`XboxParse.plan`).** Each run: 1 titleHistory request, then stats for at most 5 titles: first titles whose `lastTimePlayed` moved since
  state (or are due one re-check), then titles never fetched (backfill), each group newest first. Backfill of the 78 titles takes 16 runs of 5, i.e. about 16 hours
  (when forced back to back, some runs lost calls to timeouts, see below); in steady state a run is one request (about 1 s, 0 stats calls) and about 80 KB. State is
  `{"t":{"<titleId>":{"l":lastPlayedEpochSeconds,"m":minutes?,"r":1?}}}`, about 40 bytes a title; an entry exists once stats were fetched. A title not fetched
  (rate budget, timeout, 5xx) keeps its old state so it stays in the queue; a 4xx on one title's stats counts as "no minutes" for it.
- **Emission.** `total` source `xbox`, platform `xbox` or `pc`, `source_game_id` = titleId, payload `minutes` (null when the title has no `MinutesPlayed`), `last_played`,
  `first_played` null. Emitted on first fetch; when minutes rose (or first became known); when `lastTimePlayed` moved and minutes are unknown (so derive marks the
  day, `minutes_known=0`). Never on a decrease (state keeps the higher value). If the history moved but minutes did not, the title is re-fetched once next run
  (the stats endpoint can lag), then dropped. Dedupe key `xbox:<titleId>:<minutes|na>:<last_played>`.
- **Real data shape.** Of 66 xbox titles, 45 had no `MinutesPlayed` (minutes null) and 21 had minutes; of the 12 pc titles, 9 had none (mostly Xbox One/Series-era titles); the 360-era and older titles
  mostly lack it. The newest `lastTimePlayed` in the account is 2026-06-06, so no real play lands in a day yet: derive put all first snapshots in
  `lifetime_totals` (65 xbox and 12 pc games; 0 `play_days`).
- **Performance on the SHIELD.** The OpenXBL stats calls took 1.5 to 2.5 s each at the 1.1 s spacing and sometimes hung; 8 stats calls ran 14 to 16 s and 6 sometimes hit
  the 20 s source timeout. Hence 5 per run, a 12 s budget (no new call after it), a per-request timeout of 6 s (stats) and 10 s (history; `HttpRequest.timeoutMs`
  added, default unchanged), at the cost of a longer backfill. xbox runs: cpu 65 to 229 ms; wall 5 to 16 s while backfilling (max 20 s = a timed-out run, which
  writes nothing and is retried), 1 s in steady state; network about 80 KB in steady state, about 82 KB with 5 stats calls. 4 of the 19 xbox runs in the test failed
  (timeouts while I hammered the job; each wrote nothing). Whole-app numbers from `tools/perf-check` stayed within budget (db 0.3 MB).
- **Name merges (derive).** Two Xbox games merged by name with Steam games: "Dark Souls: Prepare to Die Edition" and "Fallout: New Vegas" (steam exact + xbox name).
  The Xbox ones are the Xbox 360 releases (`devices` Xbox360 / XboxOne / XboxSeries), so this is probably play of the console copy joined to a separate Steam
  copy: if so, split them in the report. Same-name Xbox titles (e.g. the two "Fallout 3" and two "Dark Souls" entries, one per device generation) merge with each
  other, which is right (66 xbox titles, 65 games after merging).
- **PC titles on the SHIELD.** After installing the change, 3 forced runs (5, 5, 2 stats calls, all ok, 135 requests left) fetched all 12 PC-only titles: 12
  observations with platform `pc`, 12 pc `lifetime_totals`. The report page (fetched with the receiver token from a 0600 file, deleted afterwards) shows "PC" 14 times
  and never a raw `pc`. Name merges now: seven xbox/pc titles merge by name with Steam games: Crusader Kings III, Dark Souls: Prepare To Die Edition, Kerbal Space
  Program, Fallout: New Vegas, Cities: Skylines, The Elder Scrolls V: Skyrim, Halo: The Master Chief Collection (tagged "merged by name" in the report; split any
  that are separate copies).
- **Tests.** `XboxParseTest`: first sight (known and null), unchanged nothing, minutes rose, moved with null minutes (once), decrease and vanished stats ignored,
  one re-check, backfill respects N and progresses over runs, moved beats backfill, unfetched titles keep state, 7-digit timestamps, filters, source with scripted
  Http (key header, stops on low `x-ratelimit-remaining` and on 429, safe errors, "xbox.openxbl not set", 401 -> "OpenXBL key rejected: …"), Fixes texts.
- **Pending (needs the user):** a known Series S session appears with sensible minutes (play something on the Series S, wait for the next run, check its
  `lastTimePlayed`, and the minutes or the minutes-unknown mark in the report); and whether the two name-merged Steam/Xbox pairs are really the same play.

### WP5 · Mac agent (2026-12-15)

Built `mac-agent/` (Swift 6.4.4, no packages): library `PlayTrackerAgentCore` (no AppKit: `GameDetector`, `SessionMachine`, `Spool`, `ReceiverSender`, `Tracker`, `Config`) and executable `play-tracker-agent` (`main.swift`, the only code that touches `NSWorkspace`, `DistributedNotificationCenter`, Keychain). `swift build && swift test`: pass, 40 Swift Testing tests. Kotlin side: `MacAgentPayloadTest` feeds a batch in the agent's exact JSON to `Observation.parseArray(forReceiver = true)` and `Derive.run`: accepted, 6 and 30 minutes, basis `sessions`, platform `mac`; `testDebugUnitTest` passes. **Not done on purpose (not allowed in this run): `make install`, any Keychain write, any request to the SHIELD.** The only run of the binary was a 2 s smoke test with `--support-dir` in a temp dir (starts, writes nothing, exits 0 on SIGTERM).

**Decisions**
- **No timers, grace resolved lazily.** When the game stops being played (another app in front, screen lock, sleep, fast-user-switch away) the session stays open with `awaySince = t`. The next event of any kind decides: more than 120 s later, it is closed *at `awaySince`* (the moment focus was lost); the same game in front again within 120 s continues the one session; another game in front closes the first at `awaySince` and opens a second; the game quitting closes at `awaySince` (or at the quit time if it was in front). So "5 min + 1 min away + back + quit" is one session of the whole span; an away over 2 min splits and the away time is not counted. Because sleep, lock and resign use the same away rule, a 30 s lock does not split and a sleep over 2 min ends the session at the moment it began (resolved at wake, or by the first later event). Sessions under 10 s are dropped. The machine (`SessionMachine`) is pure: time only enters as `at:`, so tests are exact. Downside: if nothing happens for hours after a long away, the session stays "open" in the spool until the next event; it is closed with the right time then, and crash recovery uses the same time.
- **Events used:** `didActivateApplication` (stands in for deactivate: the next activation is when focus was lost), `didTerminate`, `didLaunch`/`didDeactivate` (only resolve a pending grace), `willSleep`/`didWake`, `sessionDidResignActive`/`BecomeActive`, `willPowerOff`, distributed `com.apple.screenIsLocked`/`screenIsUnlocked`, and SIGTERM/SIGINT (close at once and spool; sent at the next start). Only `.regular` apps are considered. A screensaver without a lock, or display sleep without system sleep, is not seen (no notification used); fine for a game that is not being played with the screen on.
- **Game detection** (`GameDetector.detect`, order): config deny; config allow; built-in non-games (Steam, CrossOver, Epic, Battle.net, GOG Galaxy, EA, Heroic, itch, Ubisoft, UTM, Parallels, Game Center, by bundle id or name); path contains `/steamapps/common/` (any Steam library, also on another volume) gives `via: "steam"`; path in `/CrossOver/Bottles/` gives a game with no `via`; `LSApplicationCategoryType` equal to `public.app-category.games` or `public.app-category.*-games` (case-insensitive). Allow/deny entries match a bundle id, an app name (case-insensitive) or, when starting with `/`, a path prefix. `source_game_id` = bundle id, else the bundle/executable path; `title` = localized app name; `platform` `mac`, `source` `mac`. Config file is re-read on each activation (tiny; edits need no restart). Windows games through CrossOver rarely show as their own regular app: put what does show up in `allow`.
- **Spool and dedupe.** `spool.jsonl` is one entry per line (id, game_id, title, via, start, end, last_seen), rewritten atomically (0600) on each change. The open session is written at start with `end: null` and its `last_seen` updated on every event; **only closed sessions are sent**, because observations are append-only and the receiver ignores a repeated `dedupe_key`, so an open row sent early could never get its end. `dedupe_key = "mac:" + <per-session UUID>`, so a resend after a lost 200 is a harmless duplicate. Wire shape = Kotlin `Observation.toJson`: `source` mac, `kind` session, `observed_at` = end, `source_game_id`, `title`, `platform` mac, `payload` `{start, end, via?}` (`via` absent, not null, unless "steam"), times as whole-second UTC `…Z`; strings clipped to 512 characters. Derive reads `start`/`end` only (`via` is informational, as recorded in WP7).
- **Crash recovery.** At agent start any spool entry still open is closed at `max(start, last_seen)`: the time it lost focus if it had, else the last event the agent saw; entries under 10 s are dropped. It undercounts the unobserved tail instead of inventing time. A game still in front when the agent restarts begins a new session at the restart time. The agent also handles SIGTERM so a normal stop does not need recovery.
- **Sending.** At session end, on wake, and at agent start: all closed entries, in chunks of 1000 (receiver limit 5000, 1 MB), `POST {receiver}/v1/observations` with `Authorization: Bearer <token>` (Keychain generic password service `play-tracker`, account `receiver.token`, read through the `TokenStore` protocol; tests use a fake and a stub server on 127.0.0.1). Request timeout 8 s, resource 16 s, no retry loop and no timer. Entries are removed by id only after HTTP 200 with a `{stored, duplicates}` body; 400/401/413/5xx, no token and an unreachable receiver keep them and stop the batch; the next event retries. Sends are serialised (a request during a send makes it go round once more). The token is never logged or put in an error. A 400 for a permanently bad entry would block the others (not expected: the agent builds them itself); it is logged each time. Receiver URL: `receiver_url` in `config.json`, default `http://<shield-ip>:8473` (plain http(s) only).
- **WP10 backup seam.** `BackupTask.runIfDue(now:)` (`Sender.swift`), called by `Tracker` right after the send that follows a wake, with a `NoBackup` default; `main.swift` marks where to pass the real one (it can reuse `TokenStore` and the endpoint). Nothing else built.
- **Install locations.** Binary `~/Library/Application Support/play-tracker/bin/play-tracker-agent` (ad-hoc signed by the Makefile so macOS keeps one identity for its local-network prompt); LaunchAgent `~/Library/LaunchAgents/io.github.robhannan.play-tracker.plist` (`RunAtLoad`, `KeepAlive`, `ProcessType Background`, from `mac-agent/io.github.robhannan.play-tracker.plist.in`); log `~/Library/Logs/play-tracker-agent.log`; spool and config in `~/Library/Application Support/play-tracker/`. `make uninstall` boots out the agent and removes plist and binary; `make purge` also removes the support dir, log and Keychain item.
- **Test mode of the binary:** `--support-dir DIR` (and `--config FILE`) point it at a temp dir and make it take the token from `PLAY_TRACKER_TEST_TOKEN` instead of the Keychain.
- **No** Screen Recording, Accessibility, screenshots or window access: only app identity, Info.plist category and path.

**Acceptance (what is verified here, what needs the real setup)**
- Verified by tests: 5 min + 1 min away + back + quit gives one session (`fiveMinutesAwayOneMinuteBackThenQuitIsOneSixMinuteSession`, `fiveMinutesAwayOneBackThenQuitIsSentOnceAsOneSession`); SHIELD unreachable / 401 / 500: the session stays in the spool and goes out with the next one at the next session end, wake or start (`failureKeepsAndNextEventRetriesTogether`, `wakeRetriesTheSpool`, `nonOKStatusesKeepTheSpool`, `unreachableReceiverKeepsTheSpool`); the batch is accepted by the Kotlin receiver parser and derive.
- **Still to do live (needs the user and the SHIELD):** install, token, play a game, see the session in the report. Steps for the coordinator: (1) `cd mac-agent && make install`; (2) with the SHIELD debug app running and the user's OK to touch it: `tools/set-mac-agent-token` (pipes `tools/get-receiver-token --stdout` into `tools/keychain.swift set receiver.token`; the token never touches argv); (3) `launchctl kickstart -k gui/$(id -u)/io.github.robhannan.play-tracker` so the agent reads the token (it reads it at each send, so a restart is not needed, only to retry now); (4) play a Mac game for a few minutes, quit it, then check the report (or `/v1/export` once WP10 exists) for a `mac` session; `~/Library/Logs/play-tracker-agent.log` shows `sent 1 session(s): stored 1`. First send from a launchd process may raise macOS's "local network" prompt: allow it.

### WP10 · Backup and restore (2026-12-16)

**Done (built and tested here; nothing installed, no request to the SHIELD or the live agent).**
- **`GET /v1/export`** (`core/Export.kt`, route in `core/ReceiverHttp.kt`, `Db` implements `ExportSource`). The page is cut first from ids and byte sizes (one narrow query, at most 5001 rows of two numbers), then the rows are streamed from a cursor and written one line at a time to the socket: no big string or list on the SHIELD, nothing held beyond one row, 0 cost when idle. The byte cap (2 MB) is an estimate of the text columns plus 160 bytes a row, so a page may be a little over. Nothing is excluded: every column of every row, all kinds (`total daily session console_on alias assign`). Bearer only; the cookie is not accepted.
- **`POST /v1/restore`** exists because `/v1/observations` cannot take a backup back: it refuses `psn/xbox/steam/nintendo/manual` sources and, for `import:*`, every kind but `total`, which would silently drop all source data and every manual decision. `/v1/restore` takes any stored source and kind, with the receiver's field validation, bearer only. Rows get new ids in file order (derive does not depend on ids beyond a stable order).
- **Mac agent** (`mac-agent/Sources/PlayTrackerAgentCore/Backup.swift`, `FileBackupTask`, wired in `main.swift`; `Tracker.start` now also calls the task, so it runs at agent start and on wake, at most once a day). Files in `~/Library/Application Support/play-tracker/backup/` (dir 0700): `observations.jsonl` (0600, lines exactly as the SHIELD sent them), `state.json` (0600: last id, SHA-256 of that row's line, file length in bytes, last complete run). Each page is appended and fsynced, then `state.json` is replaced atomically; a longer file than the state says is an interrupted append and is cut back before the next page. A run that cannot finish (SHIELD off, no token, HTTP error) records nothing, so the next wake retries; only a complete run starts the 24 h wait.
- **Reinstall detection** is by content, not only by id: every run asks for the page from `last id - 1` and requires its first row to be the remembered one (same id, same hash). A reinstalled SHIELD with fewer rows, or with other rows that have grown past the old last id, fails that check: the old file is renamed `observations-<date>.jsonl` (`-2`, `-3` if that exists), a fresh file is started and the log says so. A SHIELD restored from this very backup with no id gaps passes the check and the same file just continues. After a restore with gaps (ids were deleted by migrations) it rotates once and refetches everything; harmless.
- **`tools/restore`** (`restore` wraps `restore.ts`, Node 26 as the other tools): reads one or more JSONL files, chunks at 5000 rows / 900 KB, POSTs to `/v1/restore` with the Keychain token (read through `keychain.swift`, sent in a header from the process; never printed), idempotent through `dedupe_key`; `--dry-run` reads nothing from the Keychain and sends nothing. Derive rebuilds by itself: the receiver requests it after each chunk that stored rows, and its signature (row count and highest id) changed, so it runs within a minute of the last chunk.
- **Tests:** Kotlin `ExportRestoreTest` (paging, byte cap, bearer-only and cookies refused, restore validation, every kind/source accepted by restore and refused by the ordinary route, and the round trip: export in pages of 5 from a store of every kind including manual decisions, an import row and a row without a dedupe key, restore in chunks into an empty store, same rows and an equal `Derive.run`, a second restore stores nothing). Swift `BackupTests` (paging, once a day, resume after an interrupted run and a torn tail, a whole page appended but not recorded, unreachable, no token / HTTP 500 with no token in the log, reinstall rotation including a SHIELD that regrew past the old id, a restored SHIELD continuing the same file, file modes). `tools/restore` was exercised against a local stub: dry run, a real send, a second run storing 0.

**Art choices and SteamGridDB pins (added the same day, schema v11): they now survive a restore.** Before this, `POST /v1/art` and the pin wrote only `sgdb_game`, so a restore lost them. Now each decision is a `manual` observation of the new kind `art` (`core/art/ArtDecision.kt`): one per game key, payload `{key, use: platform|sgdb, sgdb_id?}`, dedupe key `art:<uuid>` (new every time), stamped after every earlier art decision so the latest per key wins. `Db.storeArtChoice` stores them and applies them in one transaction. `Db.replayArt` is the apply step: it reads the `art` observations, takes the latest decision per key, and applies those newer than the marker `source_state` `art_applied` (the highest observation id handled) with the same `pinSgdb` / `setArtChoice` as before (so stale SteamGridDB images are deleted and the pin refetched); a no-op, one query, when nothing is newer. It runs after every `/v1/restore` or other write that stored an `art` row, and at the start of `SgdbPhase`, so a restore is applied even when the app is not asked anything. A restored older decision never overrides a newer one already applied (compared by `observed_at`). `art` is not in `Derive.KINDS`, so derive never reads it and the derive signature does not move: games, merges and totals cannot change (tested: `Derive.run` equal with and without art observations). **Migration v11** writes one observation per existing user row of `sgdb_game` (`how = 'user'` with an id: a pin; `status = 'cleared'`: a platform choice; a row that is both counts once), with stable dedupe keys `art:v11:<source>|<id>`, and sets the marker to the highest id so nothing is replayed over the tables that already say the same. v10 is untouched. Tests (`ArtDecisionTest`): a pin and a platform choice survive export, `/v1/restore` into an empty store and replay (and a second restore and replay do nothing); latest decision per key; derive unchanged; the migration produces exactly one observation per user row (counted on a 10-row table of 7 user rows and 3 automatic ones; the SQL read itself needs a device or Robolectric, neither is here, so the migration's SQL was not run: first install of v11 is the check, `adb` not used here). Still not backed up: automatic matches, images and achievements (refetched).

**Left for WP10:** failure notices (a source failing for 24 hours on the report and in `MainActivity`, and one macOS notification a day per failing source from the Mac agent), journal rotation if not already done, and the end-to-end acceptance on the real device (reinstall, `tools/restore`, identical report; needs the SHIELD and the user's OK).

**Keychain ownership and prompts (2026-12-16).** The item was created by `tools/keychain.swift`, so the agent was not in its access list: each read prompted, and with an ad-hoc signature the prompt has no "Always Allow". Fix: `play-tracker-agent --store-token` reads the token from stdin (echo off on a tty; non-empty printable ASCII, trailing newlines dropped; never argv, never printed), deletes any item with the same service and account (may prompt once if another program created it) and adds it from the agent process, so the agent is in the access list. `tools/set-mac-agent-token` now pipes into that (from `tools/get-receiver-token --stdout`, or with `--from-keychain` from `keychain.swift get`, no SHIELD). The agent wraps its `TokenStore` in `CachedTokenStore` (`Token.swift`): one Keychain read per process, dropped by `invalidate()` which `ReceiverSender` and `FileBackupTask` call on a 401 (a missing token is not cached). Tests: `TokenTests` (cache, re-read after invalidate, no caching of nil, sender re-reads after a 401 against the stub, stdin parsing); 53 Swift tests pass. **Signing across rebuilds (checked):** `codesign -s - -i io.github.robhannan.play-tracker-agent` sets the identifier, but the designated requirement of an ad-hoc signature is still `cdhash H"..."`; two builds of the same source with the identifier set got different cdhashes, so the Keychain's access entry does not carry over. Only a real certificate (Apple Development or a self-made code-signing identity, DR by certificate leaf plus identifier) would be stable; not done (no paid account, a local cert would need Keychain trust setup). So `make install` signs with the fixed identifier and then runs `tools/set-mac-agent-token --from-keychain` (interactive, before bootstrapping the agent so it never prompts itself; failure on a first install only prints a note). `tools/restore` still reads the token through `keychain.swift`, which is not in the list: one prompt per run.

### WP11 · Backfill: Switch Play Activity import (2026-12-15)

- Nintendo's Parental Controls only report play from the day the console was linked, so the console's "Play Activity" screen (per game: "Played for N hour(s) or more" or "a little while") was transcribed by the coordinator from a user screenshot into `data/nintendo/play-activity-2026-12-15.csv` (gitignored; columns title, hours_at_least, platform). Platform per game set with the user: 8 Switch 2, 12 original Switch.
- `tools/import-play-activity.ts` POSTs it as `import:switch-play-activity` totals (receiver now accepts `import:<name>`, kind `total` only). Payload `{minutes: N*60 | null, last_played: null, first_played: null, at_least: true}`; `source_game_id` `title:<slug>`; dedupe key `import:<name>:<slug>:<platform>:<minutes|na>:<date>`, so a rerun is a no-op and a corrected import should use a later `--date`. Token from the Mac Keychain via a 0600 curl config, never on argv.
- Derive: an `import:*` series yields a lifetime row (latest snapshot) and never a delta or `play_days`; schema v4 adds `lifetime_totals.at_least`. The report shows lower bounds with "+" ("40 h+") and null minutes as "played a little while". Names merge with Parental Controls and Steam titles ("–"/"-" and "é"/"e" normalise equal).
- When Nintendo's GDPR export arrives: import it as exact history under a new `import:` name and decide then whether to drop these figures (they would double count).
- **Follow-up (2026-12-23): the Switch 1's Play Activity.** The Switch 1 has its own copy of this screen (a user video): 20 rows, the same account list as the Switch 2's (it even lists Mario Kart World) but an older snapshot (Mario Golf 25 h vs 27, Ultimate Chicken Horse 10 vs 14, Mario Kart World 20 vs 21, N64 6 vs 7, Jackbox 7 "a little while" vs 2; the rest equal). The list looks capped at 20 games: four that newer play pushed off the Switch 2's copy are still here. Only those four were imported (same `switch-play-activity` name, `--date 2026-12-23`, platform `switch` confirmed by the user): Tears of the Kingdom 150 h+, It Takes Two 2 h+, Trombone Champ and F-ZERO 99 "a little while". The 15 Dec figures were kept for the 15 shared games (always equal or higher). One row read "Loading failed." with no title (probably a deleted game) and was skipped.
- **How the screen works (seen, not documented by Nintendo).** Switch 1 and Switch 2 share one account's play data: each console's screen shows the same games with each console's own figures, and the lower ones look like an older copy. The 20 games shown seem to be the most recently played. So to get hours for an older game that has dropped off, launch it briefly on either console; it comes back to the list with its hours, and can then be read off the screen and imported with a later `--date`.

### WP11 · Backfill: Sony GDPR data report, "Gameplay Online" (2026-12-16)

- **What the report holds.** Sony's "DataReport" is one .xlsx with 13 sheets: Account Device, Account Detail, Account Wallet, Gameplay Online, No of Friends, PS Now, Ps Stars (Campaigns, Collectibles, Enrollments, Points History), PS VR, Subscription and Transaction Detail. Only **Gameplay Online** is play history, and only for **online** play (sessions Sony saw while connected; offline play and anything not online is absent). Row 1 is a note, row 3 a title, row 4 the header `Name | Date Of Play | Session Duration | Total Session`, then one row per game per day (`Session Duration` in seconds, `Total Session` the sessions that day). Names are PSN titles with case variants (PS4 era upper case, later mixed case), `™` and double spaces; there is no title id and no platform. The cells are inline strings (dates `YYYY-MM-DD`), so the parser also reads shared strings and numeric (Excel serial) dates.
- **Import.** `tools/import-psn-gdpr FILE.xlsx [--dry-run] [--date YYYY-MM-DD]` (`tools/import-psn-gdpr.ts`; tests `node --test tools/import-psn-gdpr.test.ts`, made-up rows, the workbook built in the test). No packages: a small zip reader (node:zlib) and regexes over workbook, rels, sharedStrings and sheet XML. One `daily` observation per (title slug, date), source `import:psn-gdpr`, `source_game_id` `title:<slug>`, platform `ps`, payload `{date, minutes, sessions}`, dedupe key `import:psn-gdpr:<slug>:<date>` (a rerun stores nothing; case variants and `™` share a slug and add up on one day; days under a minute are dropped). Posted in chunks of 500 to `/v1/observations`, token from the Keychain as the other tools. `--dry-run` prints totals only (games, days, hours, range), never titles or the token.
- **Receiver.** `/v1/observations` now accepts `import:<name>` `daily` as well as `total` (`Observation.validateForReceiver`); every other import kind is still refused. This needs a **new APK**, as do the derive and report changes below.
- **Derive (`core/derive/ImportDays.kt`, `Totals.kt`, `Derive.kt`).** An import `daily` becomes a day of basis `import`, lowest of all (sessions > daily > delta > import). Report maths is `total = lifetime + tracked`, so import days are *not* tracked: they are an approximate, dated slice of the time before tracking, and the report's tracked sums, week view, hero and last-played ignore basis `import` (the heatmap shows them lighter, see the follow-up below). Rules per game, in this order: (1) a day counts at most 24 h; (2) days on or after the London date of PSN's own first snapshot are dropped (PSN's deltas cover that time); (3) if the rest sums above the game's PSN lifetime (per platform, see the follow-up below), every day is scaled down by one factor, largest-remainder rounding so the sum is exactly the lifetime; (4) with no PSN lifetime minutes at all, the days are kept (capped) and their sum becomes the lifetime row (so the total is the Sony figure and not a lower bound). Because import days never add to tracked, a game's total can never exceed its PSN lifetime (tested). The real file's 139 h Destiny 2 against PSN's 70 h will therefore show as 70 h before tracking, with the days scaled by about 0.5.
- **Platform.** The report doesn't say, and the app's platform set is closed (`ps5`, `ps4`, ...), so the observation carries `ps` and derive replaces it: the game's PSN platform with the larger lifetime (PS5 on a tie), else, for a game PSN doesn't list, `ps4` when every day is before the PS5 launch (2020-11-12), else `ps5`. Chosen so no new platform label, colour or icon is needed; the cost is that a game played on both consoles gets all its imported days on one of them (the per-platform totals are untouched, as imports don't add to them).
- **Names.** Derive merges `import:psn-gdpr` keys with the PSN game by normalised name (`DESTINY 2`, `Destiny 2`, `Fall Guys: Ultimate  Knockout`, `Crash™ ...`, `HOT WHEELS UNLEASHED™` all normalise equal to the PSN titles; unit-tested with made-up names of these shapes). The original title is kept on each observation.
- **Report.** The game page's history lists import days in the month groups with a muted "Sony data report, approx."; the "Before tracking" stat says "N h dated, approx."; the history heading says so. Elsewhere (week, hero, "Tracked") they don't appear; the heatmap shows them as a lighter hatched shade (follow-up below). Source label "Sony data report".
- **Follow-up (2026-12-16): PS4/PS5 split by date, per-platform cap.** Supersedes the single-platform rule in "Platform" for a game PSN lists on both. `PsnLifetime` now carries `firstPlayed` (PSN's `firstPlayedDateTime`, the totals' `first_played`, as a London date; earliest over a platform's titles) and `ImportDays.reconcile` returns one `ImportReconciled` per platform. Rules: (a) PSN lists the game on one platform: that platform, all days; (b) on both ps4 and ps5: days on or after the PS5 title's first-played date are ps5, earlier ones ps4, falling back to the PS5 launch (2020-11-12) when PSN gave no PS5 first-played date; (c) PSN doesn't list it: the old rule (ps4 if every day is before the PS5 launch, else ps5). Cap: each platform's days are scaled (same largest-remainder method) against that platform's own lifetime. A platform PSN listed without minutes is capped by the combined lifetime less what the other platform's days kept (judgement: PSN's total is still the real ceiling, the other side's share is spent first, and it never lets the two together beat PSN's figure; an unconstrained side or the old "sum of both" for each side would double count). With no PSN minutes at all the days are kept and their sum becomes that platform's lifetime row. The baseline cutoff (drop days on or after PSN's first snapshot) is unchanged and global. A PS5 first-played date earlier than the launch would put days before 2020-11-12 on ps5; PSN doesn't do that in practice and the dates are trusted. Tests: `DeriveTest` (split at the first-played date, launch fallback, per-platform scaling, side without minutes, single platform).
- **Follow-up (2026-12-16): imported days on the heatmap.** `ReportData.importedDaily` (minutes per local day, `basis = 'import'`, same 371-day window, `ReportQueries.loadImportedDaily`) feeds `Heatmap`. A day with tracked play is tracked (levels as before, imports ignored); otherwise a day with imported play is one single hatched "approx." shade (`i.a`: diagonal stripes of the level 2 colour on the level 0 colour, 75% opacity; one shade because the minutes are scaled estimates and levels would claim precision they don't have); otherwise before tracking is still the hollow "no data" and after it "no play". Title: "Sat 11 Jul: 2 h 10 m (Sony data report, approx.)". Caption: "N days played in the last 12 months (M from Sony data, approx.)", N counting tracked and imported days, the parenthesis only when M > 0; the legend gets a hatched "Sony data, approx." swatch only when such days exist in the window. Week views and hero still ignore imports. Tests: `HeatmapTest`; sample has made-up imported days before 10 Mar 2026.
- **Caveats.** Online play only, so the totals are lower than the console's own except where the report is inflated, possibly idle or suspended time (one real day showed 16.6 h and one game's export total was about twice PSN's lifetime, hence the cap and scaling). Days after PSN's first snapshot come from PSN, not from this import. The slug is `import:psn-gdpr:<slug>:<date>`: a re-export that changes a day's seconds is ignored (same key); to replace the data, import under another source name. The same-day sum of two case variants assumes they are different sessions.
- **Run.** `tools/import-psn-gdpr FILE.xlsx --dry-run`, then `tools/import-psn-gdpr FILE.xlsx` (after installing the new APK; an older receiver answers 400 to `daily`). Dry run on the real file: 8 games, 717 days, 1175.8 h, 2019-06-28 to 2026-12-08, longest day 16.6 h.

### WP11 · Backfill: 3DS play history (2026-12-23, in progress)

- **Source.** The 3DS's PTM system save (`sysdata/00010022`, `PlayHistory.dat`) logs every app launch, close, suspend,
  resume, sleep, wake, power off and clock change to the minute since system setup; the Activity Log app's `pld.dat`
  is hourly totals derived from it, updated only when that app is opened. Formats, event types and the plan for later
  uploads straight from the console are in `docs/LEGACY-CONSOLES.md` ("3DS").
- **Import.** `tools/import-3ds FILE --console F000000B_DIR [--skip-unnamed] [--date YYYY-MM-DD] [--dry-run]` (`tools/import-3ds.ts`; tests
  `node --test tools/import-3ds.test.ts`, made-up events, the save image built in the test). FILE is the save container
  as GodMode9 copies it (read with no packages: DISA → DPFS → IVFC → SAVE filesystem) or `PlayHistory.dat` itself. One
  `daily` observation per (title, day): source `import:3ds`, `source_game_id` `3ds:<title id>`, platform `nintendo3ds`, payload
  `{date, minutes, sessions}`, dedupe key `import:3ds:<title id>:<date>`. Games only (applications, demos, DS
  cartridges, DSiWare); days on a wrong clock and the history's last, incomplete day are reported and not sent. Every
  title sent needs a name: `--console` reads the console's own name cache (NAND extdata `f000000b`, `idb.dat` and
  `idbt.dat` in DIFF containers with a VSXE directory, read with no packages), and `--skip-unnamed` leaves the unnamed
  ones out.
- **Check against the console.** On the real save (19,842 events, 2011-07-02 to 2026-12-23) the per-title-day time agrees
  with `pld.dat`'s hourly slots for 96 % of title-days within 2 minutes; 1,550 h against the Activity Log's 1,566 h.
  Dry run: 93 games, 1,100 days, 1,497.1 h, 2011-07-02 to 2022-03-09; left out 53.3 h of system apps and applets and
  0.1 h on a wrong clock.
- **Server (Rust).** A tracked platform `nintendo3ds` (not `3ds`: platform ids are CSS classes, which can't start with
  a digit): label "3DS", gold (`#f0cf5a` with dark text in the dark theme, `#7f6400` with white in the light one; 12.4:1
  and 5.6:1), the library's 3DS wordmark as its icon, in the Library filter, Replay and IGDB matching (IGDB 37 and
  137). A manual "played on 3DS" (IGDB 37) is now that tracked platform; New 3DS (137) takes its colour. Derive: an
  import day whose platform isn't `ps` keeps it, each day capped at 24 h, and the days' sum is that platform's lifetime
  (`import_days::keep`); `ps` days are reconciled with PSN as before. Tests: `derive_rules`
  (`a_3ds_import_keeps_its_platform_and_is_never_reconciled_with_psn`, which fails with the old rule), the platform
  icon and colour tests; the golden pages differ only by the 3DS colour rules and icon symbol (blessed).
- **Names (2026-12-23).** First a list built from the SD card's titles and public title lists: 82 of 93 named, and
  newly played games would have needed the list rebuilt. Then the console's own cache (`f000000b`) turned out to name
  all 93 except two homebrew tools, so `--console` replaced the list (user decision, 2026-12-23: the console's own data
  from the start, as the later upload app will read it). A `--names` overrides file followed briefly and was dropped
  (user decision, 2026-12-23): its spelling fixes (colons, case) change nothing, since derive's name normalising merges
  them anyway, and the rest is done in Playd like any source: merges there, homebrew (FBI, the Homebrew Launcher loader,
  a DSP dumper; 0.5 h) hidden there. Dry run: 93 games, 1,094 days, 2 unnamed (Checkpoint and PKSM, 0.9 h; left out
  with `--skip-unnamed`). Tests: 12
  (the cache and the extdata folder built in the test; breaking the file numbering, the DS publisher rule or the
  partition-table choice each fails one).
- **Next.** The real import once the server with this change runs on the SHIELD (asking first).
- **Moved (WP17 S2, 2026-12-23).** The reading and rules are now the Rust crate `rust/crates/playd-3ds`; `tools/import-3ds` runs its
  binary and keeps its CLI and output (section 8, "WP17 · S2").

### Game artwork (2026-12-15; reworked the same day: links, not downloads, SteamGridDB first)

**History.** The first version downloaded, re-encoded and cached the images on the SHIELD (`ArtFetcher`, `ArtImage`, `files/art/`, eviction, a `GET /art/...` route). The user then decided (section 7, decision 6): no downloading; the report page links out to the image hosts; SteamGridDB is the primary source for every game and the platforms' own images the fallback. All of the download pipeline is removed (`ArtFetcher`, `ArtImage`, `ArtStore`, the planner/eviction/file-name/image-maths code, the `/art` route and `?v=` cache busting, the CSP's `img-src 'self'`). Built, unit-tested and compiled on the Mac; **nothing has run on the SHIELD** (no adb, no request to the device, none to Sony, Steam, OpenXBL or Nintendo). SteamGridDB itself was called from the Mac about 25 times (plus 5 CDN image requests) to learn the real answers.

**Decisions.**
- Links, not downloads: the app stores URLs (`art`, schema v7) and nothing else; the browser loads them with `loading="lazy" decoding="async" referrerpolicy="no-referrer"`. The SHIELD's per-run network and disk cost of artwork is now only the SteamGridDB JSON (below).
- Image-only external requests: CSP `img-src` lists exactly the hosts in `ArtUrls.IMG_HOSTS` (`cdn2.steamgriddb.com`, `cdn.cloudflare.steamstatic.com`, `cdn.akamai.steamstatic.com`, `image.api.playstation.com`, `store-images.s-microsoft.com`, `images-eds.xboxlive.com`, `images-eds-ssl.xboxlive.com`) and `*.nintendo.net` / `*.nintendo.com` (Nintendo's real host is still unseen). The same list is the allow-list `ArtUrls.normalize` applies before a URL is stored, so a stored URL is always one the CSP lets through. Everything else stays `default-src 'none'`: scripts and styles are inline only, `connect-src 'self'`.
- Referrer: every response carries `Referrer-Policy: no-referrer` (the 303 that sets the cookie too), both pages have `<meta name="referrer" content="no-referrer">`, and each `<img>` has `referrerpolicy="no-referrer"`; the first-visit `?t=<token>` is redirected to `/` before any page (and any image) loads, and the cookie is host-only, so neither the token nor the receiver's address is ever sent to an image host. Tested (`ArtTest`).
- Broken images: an `onerror` attribute (allowed by the pages' `script-src 'unsafe-inline'`): a tile drops its image and shows the monogram that sits under it (`.tile.art.na`), a logo heading turns back into the game's name, a backdrop is removed. No HEAD checks. Steam's deterministic URLs 404 for old apps; this covers them.
- The key is the Keystore secret `steamgriddb.apikey` (`tools/push-secret steamgriddb.apikey`), read like `steam.apikey`; sent only as `Authorization: Bearer`, never in a URL, the journal, `runs.error` or a fixture. Without it the phase returns before any database read, request or run row, and the pages use the platforms' images.
- A game's own name is what is matched, per merged game (`games`), not per alias. Rows are stored under the game's best key (match row's key, else Steam, PSN, Xbox, Nintendo, the rest), so a re-merge keeps working: the page uses the best `ok` match among a game's keys, and a `cleared` match on any key hides SteamGridDB.

**SteamGridDB, as observed (2026-12-15).** Base `https://www.steamgriddb.com/api/v2`, `Authorization: Bearer <key>`; answers gzip (the Android `UrlHttp` asks for it).
| Request | Answer |
|---|---|
| `GET /games/steam/{appid}` | `{"success":true,"data":{"id":17830,"name":"Portal 2","release_date":1303084800,"types":["steam"],"verified":true}}` (`release_date` sometimes missing); unknown appid: HTTP 404 `{"success":false,"errors":["Game not found"]}` |
| `GET /search/autocomplete/{term}` | `data: [{id,name,types,verified,release_date?}]`, about 10, most relevant first; nothing found: `data: []` (HTTP 200). `types` are storefronts only (`steam`, `egs`, `eshop` or `[]`), so no platform or edition information to match on. Space as `%20` (not `+`) |
| `GET /grids/game/{id}?dimensions=600x900,342x482,660x930&types=static&nsfw=false&humor=false&limit=8` | `{success, page, total, limit, data:[{id, score, style, width, height, nsfw, humor, notes, mime, language, url, thumb, lock, epilepsy, upvotes, downvotes, author:{name, steam64, avatar}}]}`; `limit` is honoured (default 50, which is 29 KB of JSON per answer; with `limit=8` it is about 4.5 KB, about 0.8 KB gzip); a comma list in `dimensions` works. Styles seen: `alternate`, `material`, `no_logo`, `white_logo`, `blurred` |
| `GET /heroes/game/{id}?types=static&nsfw=false&humor=false&limit=8` | the same shape; sizes seen 1920x620, 3840x1240 |
| `GET /logos/game/{id}?types=static&nsfw=false&humor=false&limit=8` | the same shape; styles `official`, `custom`, `white`, `black`; always PNG with alpha; sizes from 242x74 to 5710x1713 (a few are near square) |
| bad key | HTTP 401 `{"success":false,...}` with `WWW-Authenticate: Bearer`. (429 not provoked.) |
The `score` field was 0 on every item seen (so the API's order, which is its default sort, is what is kept), and `author`, `notes`, votes and ids are ignored and not stored. Image hosts: **every** `url` and `thumb` was on `https://cdn2.steamgriddb.com/` (`/grid/`, `/thumb/`, `/hero/`, `/hero_thumb/`, `/logo/`, `/logo_thumb/`), `Cache-Control: max-age=31536000`, behind Cloudflare, no tokens.
**Thumbs, measured:** grid `thumb` 267x400 JPEG, 60 KB (the full 600x900 PNG is 668 KB); hero `hero_thumb` 849x274 JPEG, 115 KB; logo `logo_thumb` 500x150 PNG with alpha, 14 KB (the full logo was 1.7 MB at 5710x1713). The stored address is always the `thumb` (the full `url` only when a thumb is missing); the stored `w`/`h` are the original image's, only their ratio is used. A poster is shown at 42x62 and 120x180, a logo at 280x90 at most, a backdrop blurred behind the header: thumbs are large enough for all (poster 267 px for a 120 px slot).

**Lookups of the real game ids** (the samples use these): Portal 2 = Steam appid 620 -> id 17830, 363 grids matching the sizes, 102 heroes, 103 logos. Astro Bot (PS5, no Steam id) -> search, first result exact, id 5454475, 21 grids, 8 heroes, 4 logos. The Legend of Zelda: Tears of the Kingdom (Switch) -> search, exact, id 5303117, 290 grids, 56 heroes, 45 logos (the Switch 2 Edition is a separate entry, id 5483965, and is the exact match for a game named that way). Hades and Forza Horizon 5 also gave a unique exact result as the first hit; "Zzzqx Nonexistent Game" gave `[]`. So for well-known games, coverage was full for all three roles.

**Matching** (`SgdbMatch`, never guesses). Per merged game: (1) a Steam key -> `GET /games/steam/{appid}` (404 -> go on to the name search); (2) else `autocomplete` on the game's name (trademark signs and path characters removed, 100 characters at most), then, among the results, distinct ids only: EXACT = names equal after normalising (NFKD without accents, lower case, `&` as "and", apostrophes dropped, other punctuation as a space); if several different entries are exact, a known release year picks the one with it (the app has no year today), otherwise AMBIGUOUS; no exact -> NEAR = equal after also dropping edition words (standard, deluxe, ultimate, complete, definitive, GOTY, ... "edition"), platform words (PS4/PS5, Switch, Xbox, PC, "for ...", "... version") and a leading "The", accepted only if exactly one result is; else AMBIGUOUS or NONE. Only EXACT and NEAR are stored as `ok` (with the matched name and id); everything else is `none` (how `ambiguous`/`none`) and checked again after 30 days. Transient failures: `failed`, backoff 2 h, 4 h, ... up to 7 days.

**Images.** One request each per game and role, `limit=8`, then `SgdbPick`: posters: not epilepsy/nsfw/humor, about 2:3 (1.3 to 1.7), style `alternate` first, other styles next, textless `no_logo` last, API order inside a rank; backdrops: at least 2:1, the first; logos: PNG, about 1.5:1 to 8:1 preferred (the heading shows 280x90 at most), `official` first, then others, `white`, `black` last (the detail band is dark). Nothing found -> `none` for that role, rechecked after 30 days. A found image is kept (no recheck).

**Budget and order** (`SgdbPhase`, `SgdbPlanner`, `SgdbRun`). In the hourly job after sources, achievements and derive; shares the run's network total: bytes = what is left under 0.95 MB of the job's received bytes, at most 200 KB (response bodies decompressed, so an upper bound of the wire cost), at most 40 requests, 20 s (and 6 s kept free of the 60 s cap; the phase needs 8 s left), at least 300 ms between requests (`HttpRequest.minSpacingMs`), 8 s timeout each.

**Library artwork backfill (2026-12-21).** Pins, normal matches and grids retain their priority. The 365-day window sets priority only. Older and undated tracked games use the remaining hourly budget for missing logos first, then backdrops and icons. Within each role the newest dated plays go first. Full-size upgrades for existing posters remain last. Manually logged games share the Start Playing cache by IGDB ID and queue only logos and backdrops, keeping their catalogue cover. Opening a manually logged game reads cached artwork without starting a SteamGridDB request. The next run skips successful images and respects retry deadlines, so interrupted batches resume without a new table.

**Error handling.** 401/403 -> "steamgriddb key rejected" (shown on the report with the fix, 12 h break); 429 -> 15 min or `Retry-After`; two 5xx in a row -> stop; a network error -> stop, nothing recorded. The phase writes a `sgdb` row in `runs` (count = matches + images stored, rx/tx, cpu), shown as "SteamGridDB artwork", and a Journal line `steamgriddb: N request(s), M matched, K image(s), B bytes[, stopped: ...]`. The block (`block_until`) is kept in `source_state` row `sgdb`. Memory and CPU: a few small JSON parses, no bitmaps.

**Storage and migration (schema v7).** `art` is rebuilt without the file columns: key (source, source_game_id, role, `origin`), url, shape, w, h, status, tries, next_try, checked_at (4.2); the URLs of versions 5 and 6 are kept as `origin = 'platform'` rows, `files/art/` is deleted once (`Db.onUpgrade`, from any version below 7), the old `art` run rows are dropped, and `sgdb_game` is created (the match per key). Platform hints still come from the sources' own data with no extra request (`artOf` / `artHints`, after the source's commit, an unchanged URL is not rewritten); only the stored form and the allow-list changed.

**Platform URLs (fallback), unchanged from the first version** (real captures in `data/`; sizes are what came back when checked):
| Source | poster | backdrop | logo | Notes |
|---|---|---|---|---|
| Steam | `https://cdn.cloudflare.steamstatic.com/steam/apps/<appid>/library_600x900.jpg` (300x450, 43 KB) | `.../header.jpg` (460x215, 40 KB) | `.../logo.png` (transparent PNG, 24 KB) | Deterministic by appid. `library_hero.jpg` is the real backdrop but 370 KB. Older apps lack library art and logo (the page's `onerror` hides them). Hints only for games with play or a last-played time |
| PSN | `PORTRAIT_BANNER` (2:3, 69 of 161), else `MASTER` / `imageUrl` (square; PS4 `icon0.png`), else `GAMEHUB_COVER_ART` | `BACKGROUND_LAYER_ART` (56), else `SIXTEEN_BY_NINE_BANNER` (16), else `GAMEHUB_COVER_ART` (16:9), else `FOUR_BY_THREE_BANNER` | `LOGO` (126 of 161; PNG with alpha) | From `titles[].media.images[]` (else `concept.media.images[]`), `{url, type}`. `image.api.playstation.com` resizes on request, so the page adds `?w=300` (poster), `?w=640` (backdrop), `?w=400` (logo) (`ArtUrls.displayUrl`; a 514 KB cover came back at 8 KB). Content-addressed, no tokens |
| Xbox (OpenXBL titleHistory) | `images[]` `Poster`, else `BoxArt`, else `BrandedKeyArt`, else `displayImage` (square tile, 77 of 78 titles), else `Tile` | `SuperHeroArt` / `TitledHeroArt` when `images` is filled | none | `images` is null on every title in our capture, so Xbox gets one square tile. `displayImage` is `http://store-images.s-microsoft.com/image/apps...` (56) or `images-eds[-ssl].xboxlive.com` (21); upgraded to https; `store-images` resizes (`?w=`) |
| Nintendo | `playedGames[].meta.imageUri`, shape assumed square | none | none | The field name is from the response shape in this plan; **no real game has been seen with it**, so host and shape are unverified. Hosts outside `*.nintendo.net`/`*.nintendo.com` are ignored |
A platform URL is stored only if it passes `ArtUrls.normalize`: https (http upgraded), exact allowed host, no credentials, no non-default port, no query that looks signed or expiring, no fragment, at most 512 characters. The hosts are now exact names rather than suffixes (so, for instance, a PSN image on another playstation.com/.net host would now be dropped; none was seen).

**Pages** (same layout as before, external URLs). Report: the game cards and day rows show the poster (else the wide image) as a 42x62 tile (`<span class="tile art"><img ...><b>monogram</b></span>`; the monogram appears only if the image fails). Detail page: dimmed blurred backdrop band, a large poster (120x180 for portraits, own shape for others), the logo as the `<h1>` (an `<img>` with the game's name as alt, at most 280x90, text title again if it fails), and an "Artwork" section: "Art: SteamGridDB · <matched name>" linking to `steamgriddb.com/game/<id>` (so a wrong match is easy to see) with a "Use platform art" button (`POST /v1/art`, 4.4); after that the section says "Art: the platforms' images (you chose these)" with "Use SteamGridDB art" to go back; with no match it says "(no SteamGridDB match)". Per role SteamGridDB comes first (the poster, backdrop and logo of the match, taken from the game's best matched key), then the platforms' by the old rules (poster by shape, then Steam, PSN, Xbox, Nintendo; backdrop landscape first; logo by source order). The footers now say "Game artwork loads from SteamGridDB and the platforms' image servers; nothing else leaves your network."

**Tests** (`ArtTest`, `SgdbTest`; the download-related ones are removed): extraction per platform source; URL allow-list (SteamGridDB CDN in, look-alike and signed hosts out), `?w=` for PSN/Microsoft, CSP built from the same host list; sink; ArtPick (platform rules, SteamGridDB first per role with platform gap-fill, cleared match, merged keys); CSP and Referrer-Policy on `/`, the 303 and `/game/...`; `/art/...` is a 404; `POST /v1/art` (auth, same origin, CSRF, bad bodies); page markup (referrerpolicy, lazy/async, `onerror` fallbacks, footer, link to the match, the buttons, nothing but allow-listed `src`); migration v7 (SQL and source: URLs kept, no file columns, files deleted, download classes gone). SteamGridDB: parsing the trimmed real answers (`src/test/resources/sgdb/`, author and notes removed), match confidence (exact, near, ambiguous, none, year tie-break), request addresses and parameters, image picks, planner order/tiers/skips, caps and byte sharing, the run (Steam id route, search route, none for a month, 401/403, 429 with and without Retry-After, 5xx twice, network error, bad body, request cap, key never in URLs or errors), no-key behaviour and job order. `ArtSampleTest` writes `report-sgdb.html`, `game-sgdb.html` and `game-sgdb-broken.html` when `REPORT_ART_SAMPLE_DIR` is set (real SteamGridDB thumb URLs of Portal 2, Astro Bot and Tears of the Kingdom, synthetic play data). Build: `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes.

**To verify on the SHIELD (not done; ask the user first):**
1. Push the key (`tools/push-secret steamgriddb.apikey`), install, check the v7 migration at app start (`art` rebuilt, `sgdb_game` exists, `files/art/` gone), then after a forced job run: `sgdb_game` and `art` (origin sgdb) rows on a pulled copy, a `sgdb` row in `runs` with its rx/tx and cpu, the Journal line `steamgriddb: ...`. Expect about 40 requests on the first runs and fewer later.
2. Network per run with `tools/perf-check`, including a PSN-fetch run (the phase should shrink to what is left under 0.95 MB) and a seeding run; that no run goes over 1 MB.
3. Match quality on the real library: how many games are `ok`, `none` and `ambiguous` (`how` column), a few wrong matches (the page shows the matched name and link, "Use platform art" fixes one), names with editions or subtitles, imports with no Steam id, Switch and Xbox names. Whether Steam-keyed games resolve through `/games/steam/{appid}` for all appids.
4. The report in a real browser against the receiver: posters, logos and backdrops load from `cdn2.steamgriddb.com` with the cookie session, the CSP console shows no violation (inline `onerror`, no blocked hosts; check `*.nintendo.net` against a real Nintendo `imageUri`), the Network tab shows no Referer on image requests, broken images fall back (Steam old apps), light and dark, phone width, memory of the browser with 50 images.
5. Real Nintendo `imageUri` host and shape, real Xbox `displayImage` hosts over https (`images-eds.xboxlive.com` not tested), and the share of Steam games whose deterministic poster/logo 404 (now only a fallback).
6. 429 and 5xx behaviour in practice (not provoked here); `Retry-After` format; the block lasting through app restarts.

**Manual SteamGridDB match (2026-12-16).** Name matching refuses ties (Zelda: Ocarina of Time has two exact entries, 21202 and 5532594), so the game page's Artwork section (under "Advanced") now has an "SteamGridDB game" field (an id or a `steamgriddb.com/game/ID` address, parsed on the page and again on the server by `SgdbId`), a "Use this" button, the current id with how it was matched (exact, near, steam, ambiguous, none, "set by you") and a "Search on SteamGridDB" link; links are plain `target=_blank rel="noopener noreferrer"`. `POST /v1/art` takes `{"use":"sgdb","sgdbId":N,"keys":[...]}` (N a positive integer of at most 10 digits, else 400): for each key `sgdb_game` becomes `ok`, how `user`, tries 0, due now (this also replaces a "use platform art" choice), and the key's `art` rows with origin `sgdb` are deleted; the journal gets `art: SteamGridDB game N set by the user for K key(s)`. No schema change. `SgdbPlanner`: a `how = 'user'` row is never resolved again, `commitSgdb` never lets an automatic match overwrite one, and games that already have a match but missing images are planned before any matching work, the user's pins first (all three roles, whatever the last-played date), so a pin is fetched on the next run within the usual caps. If SteamGridDB answers 404 for a pinned id the row becomes `failed` (how stays `user`, id kept), the page says "SteamGridDB has no game with this id", and the planner leaves it alone until the user pins another. Games whose match is ambiguous or whose pin failed get a small warning badge (`GameArt.attention`, derived from the matches `artRows` already loads, so no extra query) on their tile (report cards, week rows, game header); it clears once a match is in use, and a plain "none" or "use platform art" never shows it. Not run on the SHIELD.

**Icons (2026-12-16).** A small square icon per game for the heatmap's day card, from SteamGridDB's `GET /icons/game/{id}?types=static&nsfw=false&humor=false&limit=8` (`SgdbApi.icons`), stored like the other roles: an `art` row, role `icon`, origin `sgdb`, the URL of the `thumb` (else the image) on an allow-listed host (`cdn2.steamgriddb.com`), shape square, the original's size; never downloaded. No schema change: `art.role` is free text (no CHECK), so schema stays at 13. `ArtRole.ICON`, `SgdbPick.icon`, `ArtPick` (`GameArt.icon`, SteamGridDB only: a "use platform art" choice or no match leaves the card on the game's tile art or monogram). The SteamGridDB game id is the one the other roles use (the match row in use, a user's pin included), so a pin or "use platform art" decides the icon too.
- *Pick*: not epilepsy/nsfw/humor, square within 10 % (0.9 to 1.1), at least 24 px, on an allowed host, and stored as a PNG (the thumb, else the image); the `official` style first, then PNG over ICO, the API's order breaking ties (revised after the live check below).
- *Back-fill*: no marker is needed: a matched game with no `art` row for the role has no icon state, so `SgdbPlanner` plans just the icon request for it (an `ok` or still-waiting role is skipped as for the others; `none` is rechecked after 30 days, failures back off). Active games get icons before landscape grids. Older and undated tracked games get icons after the library logo and backdrop backfill.
- *Cost*: one extra request per game (2 to 4 became 3 to 5 for a new game), about 4.5 KB of JSON with `limit=8` (about 0.8 KB gzipped), within the same caps (40 requests, 200 KB decompressed, 20 s, 300 ms apart). Back-filling icons for the games played in the last year is a few dozen requests over the hourly runs, then nothing. In the unit test with the fixture's 4 icons, 40 icon requests stay under the byte cap.
- *Checked against the live API (16 Dec 2026, one request for Portal 2, `/icons/steam/620` with the same query):* 200, 5 KB, 8 icons. The parameters are accepted. ICO icons report `width`/`height` 0 and carry a PNG thumb (`…/icon/<hash>/32/256x256.png`); PNG icons are 512 to 1024 px with an `icon_thumb/<hash>.png`. The game's own `official` icon was an ICO. So the pick (`SgdbPick.icon`) counts an ICO with a PNG thumb as a 256 px square, ranks `official` first, then PNG over ICO, and always stores a PNG (the thumb, else the image itself); the fixtures `icons-portal2.json` and `icons-astro.json` now follow that shape.

**Sharper game-page posters (2026-12-19).** The game page's poster had outgrown its art: the header gives it 31 % of the band (about 300 to 370 CSS px, so
600 to 750 device px on a 2x screen; up to 300 CSS px on a phone), but it loaded the tile art, SteamGridDB's 267x400 thumb, PSN/Xbox at `?w=300` and IGDB's 264x374
`t_cover_big`, so it was upscaled 2 to 3 times. The 120x180 size above, which made the thumb "large enough", no longer holds. Now `ArtRef.large` is a sharper
copy used only by the big poster (`Html.tile(big = true)`); cards, day rows and shelves keep the small files.
- *Platforms* (`ArtUrls.largeUrl`): PSN and Microsoft `?w=720`; IGDB `t_cover_big_2x` (528x748); Steam's `library_600x900` is left as it is.
- *SteamGridDB*: the full grid's address can't be derived from the thumb (same hash, but `/thumb/<hash>.jpg` against `/grid/<hash>.png` or `.jpg` by the original's mime),
  so schema 19 adds `art.full_url`, written for posters by `SgdbPick` (the API's `url`; "" when not on an allowed host). Full grids are 600x900, often a PNG of about
  650 KB (thumb 60 KB); it is loaded by the viewer's browser for one image per game page, never by the SHIELD.
- *Backfill*: an `ok` poster with a NULL `full_url` is planned last of all (`SgdbTask.Fetch(backfill = true)`, after landscape grids), one grids request (~4.5 KB) each,
  within the usual caps. It keeps the same picture (`SgdbPick.samePoster`, by its stored thumb) and writes only `full_url` (`SgdbWrite.Full`); if that picture is gone
  from the list, today's pick replaces it; a 404 or an empty list settles `full_url` as "" and the poster stays; a server error writes nothing, so the next run asks again.
- *Fallback*: the big `<img>` loads `large` with the tile address in `data-src`; `onerror` (`Html.ON_ERROR_LARGE`) swaps to it once, then shows the monogram as before.
- *Tests*: `ArtTest` (`largeUrl`, `ArtPick` large per origin and allow-list, the big tile markup and fallback, small tiles unchanged), `SgdbTest` (poster `full`, backfill
  order, same picture kept, re-pick, 404, empty, 5xx). `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes (672 tests). Not yet checked on the SHIELD.

### Achievements (2026-12-15)

**User decisions (2026-12-15):** get achievements wherever available: Xbox, PlayStation, Steam (Nintendo and Mac have none). The WP2 "don't call trophy endpoints" rule is lifted for the trophy summary, list and mapping endpoints (still no friends, no presence). After the initial seeding, PlayStation and Steam only query games that were played in the last scan period. Built, unit-tested and compiled on the Mac (`AchTest`, 24 tests; `AchSampleTest` writes samples); **nothing has run on the SHIELD**, and no request was made to Sony, Steam or OpenXBL.

**Storage.** Table `achievements` (4.2, schema v6): one row per source key, `status` ok/none. Not observations, not exported (a restore refetches it), not touched by derive. Unlock times are **not** turned into play days; that could be a later idea (a dated unlock proves play on that day). Phase state lives in `source_state` rows `ach:steam` and `ach:psn`.

**Collections (2026-12-17).** Named campaign rules are manual story observations. Each campaign counts once, using the earliest earned ending across the selected primary and alternate references. Only keys belonging to the merged game may be selected. A proof-only trophy (for example a platinum) establishes completion without setting a campaign date. The collection date is the last campaign date when every date is known. A missing achievement remains in the checklist as awaiting data. The optional campaign and missing fields in the stored members JSON preserve the order and names on the report. Existing unnamed all-of rules retain their original behaviour.

**DLC campaigns (2026-12-17).** Tracked beside the story, never part of it or of 100%. Detection is deliberately narrow: an achievement whose description says to complete or finish a named campaign, expansion or DLC pack (or exactly "Complete <IGDB add-on name>"); mode, difficulty, challenge, mission and "all"/"every" wording is excluded. IGDB's add-on list (the cached `dlc` field) only supplies the canonical spelling and the editor's name suggestions: a listing alone never adds a row, since IGDB lists add-ons the player may never have bought. For the same reason a detected ending appears only once earned (PlayStation lists carry DLC groups whether bought or not); "event" and "goal" wording is excluded (Hot Wheels event goals matched on the first live run). An unearned DLC is shown only when tracked by hand. Known gap, found on Mass Effect 2: many DLC endings are worded as story beats, not "complete the X" ("Confront the Shadow Broker", "Gain the loyalty of the thief", "shut down the rogue VI in Project Overlord"), so detection found only Arrival of its five. They were tracked by hand from those achievements; widening the rules to such wording would bring in base-game loyalty missions, so it stays a manual step. Each campaign's date is its earliest earned ending; a tracked rule with need=all takes the last date. Manual finished/not finished/remove/reset decisions are `story` observations with action `dlc`, so a backup keeps them. Rows are stored in `story_result.members` under `"dlc"`; the signature includes every DLC decision and VERSION went to 4 so existing results gain DLC rows once. The Games list shows `n/m DLC` (the DLC mark once all are finished), the game page a DLC checklist with dates and a DLC campaigns editor under the story controls.

**IGDB is the DLC list (2026-12-18).** Alan Wake 2 showed only The Lake House: Night Springs' three endings read "Complete Episode 1: Number One Fan" (2, 3), which name neither a campaign nor an IGDB add-on (IGDB lists only "Night Springs"). The user chose IGDB as the canonical list, add-ons they don't own included. Now (`Dlc.canon`/`Dlc.resolve`): every IGDB add-on is a row, unfinished until a detected ending ticks it off, except names that look like store items (pack, bundle, soundtrack, skin, costume, outfit, season/expansion pass, upgrade, edition, art book, avatar, theme, weapon, vehicle and similar; a real campaign with such a word must be added by hand). "Complete Episode N: <name>" in a PSN DLC trophy group (never base-game episodes: Life is Strange words its chapters the same way) is an episode ending; PSN group names are not stored, so a group of episode endings goes to an IGDB add-on by elimination, only when exactly one such group and exactly one add-on with no ending of its own are left, and that add-on is finished once every episode is ("n/m episodes", dated by the last). Otherwise each earned episode is its own row. Endings IGDB doesn't list still appear once earned; manual decisions still apply last (Remove hides an unwanted IGDB row). The stored add-on list now puts expansions before DLC and keeps 20 instead of 10, which applies as each game's IGDB data is refetched. Add-on names drop the game's own name and its separator ("Fallout: New Vegas - Honest Hearts" is "Honest Hearts"; otherwise everything up to the first ": "), which also lets "Completed Old World Blues." match. A plain "Complete/Clear X" whose X ends with an IGDB add-on name of 6+ characters counts too ("Clear KINGDOM HEARTS Ⅲ Re Mind."; "Earth" is too short to match "Middle Earth"). Checked on a copy of the SHIELD database from 2026-12-17: 130 games got an unfinished row, about half of them strategy, multiplayer, sandbox or live-service add-ons with nothing to finish. So IGDB's list applies only to games with a story (state finished or not finished; `Dlc.resolve(listAll)`); a no-story or unknown game shows only detected endings and manual decisions, as before. On the same copy: 65 games keep the list (53 with something unfinished), 65 lose it. Story games the classifier leaves unknown (Arkham City, Borderlands, Dragon Age: Origins, Red Dead Redemption, Oblivion, KOTOR, Gears of War 3) lose it too until their story is decided by hand; a little noise stays on story games (Tomb Raider's weapons, Hitman's locations, House Flipper, Prison Architect, FF XIV). StoryResults VERSION 5 recomputes every stored result once.

**Ending achievements on the Story and DLC cards (2026-12-18).** The Story card draws its ending like the Achievements card's latest unlock (icon, "Ending achievement" line, name). A single ending is stored as its name with no member rows, so its icon is found by name (`StoryDetail.byName`, an earned copy first). Each DLC row stores the names of its ending achievements (`DlcProgress.endings`, JSON `en`, earned first by unlock time); one ending shows its icon beside the row, several (episodes) a strip of small icons under it, each named in a tooltip and to screen readers. Every row has an icon: a row with no single achievement (set by hand, an anthology, or an IGDB add-on with no ending yet) shows the Playd DLC mark, grey until finished, and "-" on its second line; an unfinished row's ○ takes the Playd tick's width so the names line up. A finished DLC row is marked with the Playd completed mark (`#finished`, as on the story chip), not a plain ✓. A row set by hand has no achievement: it shows the Playd DLC mark in the icon's place (green once finished) and "-" where the achievement's name would be, not "set by hand". An anthology (several episode endings, Night Springs) shows the DLC mark there too, its episodes in the strip below. A story marked finished by hand is drawn the same way: the Playd completed mark in the ending's icon place and "-" as its name. A game whose goal list has a story goal (Ocarina of Time) shows no Story card at all: its goals, with their own icons, say whether the story is finished.

**DLC in release order (2026-12-18).** IGDB gives every add-on a `first_release_date`; the details query now asks for `dlcs.first_release_date` and `expansions.first_release_date`, and `igdb_meta` keeps it as the third item of each `dlc` entry (`[id, name, date]`). `IgdbMeta.VERSION` went to 2: the planner treats details whose JSON does not start with `{"v":2,` as never fetched (a `{}` keeps its time), so every matched game is asked for again once (368 on the 2026-12-17 copy: about 15 batches of 25, two requests each, spread over runs within the usual IGDB limits) instead of waiting for the 180-day refresh. While matched games' details are still due, `IgdbPhase.run` returns their number and the job books the 10-minute catch-up run (the one the achievement-item fill uses), so the refetch takes about eight runs, roughly 80 minutes, not eight hours; it stops once nothing is due, and never for searches of unmatched games, a blocked key or missing keys. The DLC card lists IGDB's add-ons oldest first (undated ones after, in IGDB's order), then endings IGDB does not list, then campaigns added by hand; finished or not no longer changes the order. StoryResults VERSION 7. VERSION 6 recomputes results to fill `en`. Also fixed: the Achievements card hid the latest unlock whenever the summary's last-unlock time was later than the newest stored unlock, but PSN's summary time is when the list last changed (a second to weeks after the newest trophy), which hid it on 99 of 205 lists. It now shows when the stored items hold as many unlocks as the summary counts.

**DLC box art (2026-12-18).** IGDB has a cover for nearly every add-on (all 11 Destiny 2 DLC, all of Mass Effect 2's and Alan Wake 2's); 8 of the 11 Destiny 2 DLC also have wide key art and all have screenshots. Shown at row size, a square crop of the cover, key art and screenshots were all unreadable; the user chose the whole cover at 3:4, 30×40 (`t_cover_small`, 90×128, sharp on a 3x screen). The details query adds `dlcs.cover.image_id` and `expansions.cover.image_id`, kept as the fourth item of each `dlc` entry (`[id, name, date|0, cover]`, the image id checked like the game's own cover). `IgdbMeta.VERSION` went to 3, so every matched game's details are fetched again through the 10-minute catch-up runs. On the DLC card the cover takes the place of the Playd DLC mark (rows set by hand, anthologies, add-ons with no ending yet), greyed like a locked achievement until the DLC is finished; a DLC with no cover keeps the DLC mark. Later the same day the user asked for the cover on every row: a row with its own ending achievement now shows the cover too, and the achievement's icon moves to 16 px beside its name in the note; with no cover, the achievement's icon keeps the slot and the note stays plain. An anthology's episodes match: each is a line under the episode count with its 16 px icon beside its name, in place of the strip of bare icons. `images.igdb.com` was already allowed in `img-src`.

**Completion across platforms (2026-12-17).** Each report derives list completion and progress from earned and total counts, including add-ons. The stored completed column is refreshed on source sync. Older cached flags cannot turn an incomplete list gold. One full list or a manual 100% mark earns the game trophy. PlayStation base completion requires all ungrouped trophies and a full item snapshot matching both summary counts. Xbox supplies a separate base flag. Steam and Android do not supply a reliable split. The story picker excludes extra groups and expansion wording by default and lets the user include them for collections. Existing deliberate picks are preserved.

**Xbox (no extra request).** From the title history fetched every hour: `achievement` = `{currentAchievements, totalAchievements, currentGamerscore, totalGamerscore, progressPercentage, sourceVersion, baseGameCount, baseGameCompleted (0/1), isMythic}` (checked on the 78 real titles). Quirks: `totalAchievements` is 0 while `currentAchievements` > 0 on 20 of 78 titles (count total stored as NULL, progress from gamerscore); `progressPercentage` = floor(gamerscore / total gamerscore); 12 titles have nothing at all (no row); 2 have `baseGameCompleted` 1. The base flag only earns the base game badge. A full list requires all counted achievements, with full Gamerscore as the fallback for a missing count total. Rows ride on `ctx.ach` and are stored after the Xbox commit (an unchanged row is not rewritten).

**Steam.** `ISteamUserStats/GetPlayerAchievements/v1?key&steamid&appid&format=json` -> `playerstats.achievements[{apiname, achieved, unlocktime}]`; total = list size, last unlock = latest `unlocktime` of an achieved one. "Requested app has no stats" (HTTP 400) or no list -> status none, cached, never asked again unless the game's play changes; "Profile is not public" stops the Steam part with a run error. Planner `SteamAch.plan` works from the Steam source's own play state (`games`: minutes, last played) against what each entry saw (`m`, `lp`), so nothing is remembered between runs and a run that ran out of budget catches up: (1) one re-check of a game played last time (`r`, an offline Deck session can sync late), (2) games whose minutes or last-played differ from their entry ("only played since"), (3) failed games under 3 tries, (4) the seed: games with play that were never asked, most recently played first. At most 10 requests and 150 KB per run, 250 ms apart, so about 13 hourly runs seed 130 games; afterwards usually 0 to 2 requests a run.

**PlayStation** (endpoints from the `psn-api` source, `src/trophy/user/`, `TROPHY_BASE_URL = https://m.np.playstation.com/api/trophy`; Bearer token of the existing sign-in, so no new auth). (a) `GET /v1/users/me/trophyTitles?limit=100&offset=N` -> `trophyTitles[]` with `npServiceName` (trophy / trophy2), `npCommunicationId`, `trophyTitleName`, `trophyTitlePlatform` ("PS5", "PS4,PSVITA"), `definedTrophies` and `earnedTrophies` `{bronze,silver,gold,platinum}`, `progress` 0-100, `lastUpdatedDateTime`; **ordered by lastUpdatedDateTime descending** (documented in psn-api). `lastUpdatedDateTime` is the time of the latest trophy earned, so it is the last unlock and the per-trophy endpoint (`getUserTrophiesEarnedForTitle`) is not used at all. (b) `GET /v1/users/me/titles/trophyTitles?npTitleIds=A,B,C,D,E` (max 5) -> `titles[{npTitleId, trophyTitles[]}]`: maps a play-list titleId (PPSA/CUSA) to its trophy set and returns the progress in the same answer.
Runs only on a PSN run that fetched the titles list (3-hourly or forced), reusing that run's access token (kept in memory in `ctx.ach.psn`, never stored or logged). List: page 0, more pages only while the page still holds sets newer than the stored `seen`; the whole list for the seeding and once a week (belt and braces against the ordering assumption). Mapping new titles: unique same-platform name match among the sets read (normalised like derive, a trailing "trophies" dropped), then the npTitleIds call in batches of 5 (singly after a 404 on a batch; a title with no set is remembered until played again). Before `seeded` every unmapped title is a candidate, newest played first, over several runs; afterwards only titles played in the last 24 h (a few scan periods, so a failed run gets another go). Rows only for mapped titles whose set moved (signature = last update, earned and defined counts). 12 requests, 250 KB, 22 s per run, at least 1.1 s apart. A 401/403 backs the trophy part off for 12 h; 429 and network errors end the part for the run. Estimated cost: the seed is 2 list pages (about 100 KB) plus up to a few dozen mapping calls (about 3 KB each) over a few 3-hourly runs; steady state one list page (about 70 KB, 100 titles) every 3 h.

**Budget and order in the job.** Sources -> **achievements phase (`AchPhase`)** -> derive -> SteamGridDB (`SgdbPhase`). The phase may take what is left under 0.95 MB of the run's total received bytes (job `TrafficStats` delta so far), within its own caps (Steam 150 KB, PSN 250 KB); the SteamGridDB phase then reads the larger total and gets what is left under the same 0.95 MB (and at most its own 200 KB), so a PSN-fetch run (sources 0.5 to 0.75 MB) leaves it little or nothing but stays under 1 MB. The phase records an `achievements` run (count = rows written, rx/tx, cpu, error), shown on the report as "Achievements"; it makes no run and no request when nothing is due. It is isolated from the sources: a failure only affects itself, and the play observations are already committed. Needs 12 s of the 60 s left.

**Achievement details (2026-12-18).** The game card shows each list’s latest dated unlock when its cached details are current. The whole Achievements section links to `/game/<key>/achievements` under the same session cookie. This page groups cached items by list, newest unlocks first, followed by undated unlocks and locked items. Google Play Games supplies only unlocked items, so the page gives the remaining count when the total is known. The story picker shares the same item query. Search matches names and descriptions. The page filters by status and platform and sorts within each list by unlock date, name or rarity. Unknown dates and rarity sort last in either direction. All controls run locally and the full list stays readable without JavaScript.

**Shared PSN editions (2026-12-16).** Within a game, “From the platforms” adds minutes and play counts per PlayStation platform and uses the earliest first play and latest last play. The achievement cards and report tooltip use the newest snapshot for each shared PSN trophy list (`detail.np`). Different or missing list IDs stay separate. Stored source keys are unchanged. Verified with `./gradlew testDebugUnitTest assembleDebug` (passed), including the Horizon example in `GamePageTest` with 79 h 34 m, 51 plays and one 63/79 trophy card.

**PSN titles with several trophy sets (2026-12-16).** One title id can own several trophy lists (Spyro Reignited Trilogy, Crash N. Sane Trilogy); only one was stored. Now: the npTitleIds answer keeps every set of the title's platform (all of them when none match; Sony's order; name matching stays single-set). State `tm[titleId] = {"c": first, "cs": [every set]}` (`cs` only for 2 or more; no `cs` = one set), `sm[np]` = compact counts of the sets of such titles (so the summed row can be rebuilt when one set moved). One `achievements` row per title with counts summed over its sets, `completed` only when every set is, `last_unlock` the latest, `detail.np` = first set, `detail.nps` = all (the report's de-duplication keys on `nps`). Items: `PsnItems.run` fetches every set (2 requests each; a title is only started when all its sets fit the run) and stores them under the title key; the first set keeps plain trophy ids, the others `"<npCommunicationId>:<trophyId>"`; `grp` stays as Sony gives it per set (`default` = base game, so not DLC). `ItemCand.extra` is now `np1,np2,np3|plat`; the items state gets `ns` (sets covered, absent = 1) and `AchItemsPlan.plan/unfilled` treat a title whose set count exceeds `ns` as unfilled, so the hourly catch-up chain fetches the new sets. **One-time re-check:** the first PSN run on state without `rcv` sets `rcv: 1` and queues every mapped title in `rq`; each run then asks the npTitleIds call for them (5 a request, most recently played first, after new-title mapping, inside the usual 12-request / 250 KB limits and the 1.1 s pacing) and a title leaves `rq` once Sony answered (404 on a batch: one by one). A title is upgraded only when its stored first set is among the answer's sets and there is more than one; the stored first set stays first, so existing item ids and story pins remain valid. Cost: ceil(N/5) requests for N mapped titles (about 3 KB each), spread over runs. Titles mapped by name after this change are not re-checked (name matching is single-set by design). **Unit-tested on the Mac only; not run against Sony or on the SHIELD.** To verify: the re-check's journal lines, a trilogy's summed trophies against the PlayStation app, and that its items appear under both plain and prefixed ids.

**Pages.** Game detail: an "Achievements" section (first in the left column), one card per distinct achievement list: progress bar, earned of total, per cent, completed badge, last unlock (relative), PSN platinum/gold/silver/bronze earned/defined, Xbox gamerscore (and "N unlocked" when the count total is unknown). Report: game cards show a small progress mark ("34%" with a mini bar) or "Completed" when any key has progress; nothing for 0 earned. Self-contained, existing tokens, light/dark, phone/desktop.

**Samples:** `REPORT_ACH_SAMPLE_DIR=<dir> ./gradlew :core:test --rerun --tests '*AchSampleTest*'` writes `game-ach-1.html` (PSN trophies + Steam, merged), `game-ach-2.html` (Xbox gamerscore), `report-ach.html`, with inline SVG art.

**To verify on the SHIELD (ask the user first; nothing done):**
1. Schema v6 migration at app start; then a forced run: `achievements` rows, a `runs` row `achievements`, Journal lines `steam achievements: N request(s)...` and `psn trophies: ...`.
2. PSN: do the trophy endpoints answer with the app's token scope (`psn:mobile.v2.core psn:clientapp`)? A 403 shows as `psn trophies rejected` and backs off 12 h. Real list ordering (newest first), real `trophyTitlePlatform` values, the npTitleIds answer for a title with no trophies (empty `trophyTitles`, absent entry, or a 404 for the batch: all handled), page size 100 accepted, how many titles name-match, and the 3-hourly byte cost.
3. Steam: a real `GetPlayerAchievements` for a game with and without stats (the exact error text/status for "no stats", handled by text), the profile's game-stats privacy ("Profile is not public" if Game details hide stats), and the seed taking about 13 runs.
4. Xbox: the report shows gamerscore for the title history's block on the real account (checked offline on the capture only), including the 20 titles with unknown count totals.
5. Network per run with `tools/perf-check` (a PSN-fetch run with seeding, and a Steam-seeding run), CPU and the report in a browser.

### Report: sort and filter (2026-12-15)

The Library tab opens with the full cover grid. The list uses the same cards and filters and is stored in the URL as `view=list`. Library and Discover share heading sizes, disclosure rows and cover dimensions. The summary counts all visible library games, including historical games, and uses the same completed stories as Home. A plus marks a lower bound on hours. The daily library spotlight rotates among the highest recorded total, favourites and ratings of at least four stars, matching calendar dates in earlier years, and games with a known achievement count at 90–99% and no completed list or manual 100% mark. The heatmap query also returns older matching dates, kept separate from heatmap totals. The local date selects among eligible categories and stable game links. The opening slide skips Home’s last-played game when another pick exists. Swipe horizontally, tap a dot or use the arrow keys to browse one game per eligible category. A tap on the artwork opens the game. A single pick has no carousel controls, and no match means no banner. Without landscape art the banner uses a blurred poster or text. Search stays visible above a horizontally scrollable row of sort, platform and story controls. More filters holds the less frequently used controls.

Quick filters reuse the story and achievement selectors. Completed means a finished story. In progress and 100% are mutually exclusive achievement filters, with manual marks counting as 100%. Favourites (`fav=1`) combines with either selector and uses explicit favourites, including historical games. Grid cards place achievement progress at the top of the artwork and story and DLC badges at the bottom. Changing layouts animates visible covers between positions, limited to the first 24 results. Reduced motion disables the transition and hover zoom.

The Games list has client-side sorting and filtering (`core/report/GameFilter.kt`; the script is part of the page's one inline script, so the CSP is unchanged and nothing is fetched).
- **Controls** (hidden until the script runs, so with JS off the list is simply in the default order): the existing text filter; Sort (Last played [default], Total playtime, Tracked playtime, Name A-Z, Achievement progress, First played, Days played) with a direction button (Name defaults to ascending, the rest descending; games with no value for the key go last either way; ties by name); platform toggles (`<button aria-pressed>`, only platforms present, any-of; PC labelled as on the cards); Completion (All / Completed / In progress / Has achievements / No achievement data); Playtime (Any / <1 h / 1-10 h / 10-50 h / 50-100 h / 100 h+, on total = before tracking + tracked); Played (Any time / This year / Last 30 days / Never tracked, where never tracked = no tracked minutes; the date limits are rendered by the server from the report's own "today"); "N of M games", Reset, and an empty state.
- **Completion definition:** a game is *completed* when any source that has achievement data for it (Steam, PlayStation, Xbox) is completed, the same rule as the card's badge; *in progress* = has data, none completed. (Changed 2026-12-15: the first rule, every source complete, hid Destiny 2, whose PS5 trophies are complete but PS4 and Steam lists are not.)
- **More filters** opens on load when its filters are active. The count and Reset stay outside it.
- **Hash state** (`history.replaceState`, no history entries, restored on load and on `hashchange`, so Back from a detail page works; no localStorage; the token is a cookie and is not in the URL): `#games?q=zelda&sort=total&dir=asc&p=ps5,switch2&c=done|prog|has|none&t=0-1|1-10|10-50|50-100|100-&s=year|30d|never`. `dir` is only written when it differs from the sort's default; unknown values fall back to the default.
- **Server side:** each card gets short attributes (`data-p` platform ids, `t` total minutes, `k` tracked, `l` last, `f` first, `d` play days, `a` best achievement percent, `c` 1/0 completion), omitted when empty. Days played comes from a `COUNT(*)` added to the existing per-game/platform `play_days` GROUP BY (no extra query), summed over platforms (a day played on two platforms counts twice). Sorting moves the existing nodes through one DocumentFragment; filtering toggles `hidden`.
- **Size** (made-up sample, 74 games): about 81 bytes of attributes per card, so roughly 30 KB for 360 games, plus about 7 KB once for controls, CSS and script (the sample went 74.5 KB to 85.9 KB, of which part is the achievement marks the old sample lacked). No render-time change measured; the work is string appends per card.
- **Metadata error filter** (2026-12-17, user request; first called "Links"): a "Metadata error" select under More filters, rendered only when some game in the list lacks a SteamGridDB or IGDB match, offering only the options that match something: Missing any, No SteamGridDB, No IGDB, Needs a pick (the tile's warning badge: an ambiguous name or a failed pin). Choosing the platform art counts as linked to SteamGridDB. Card attribute `data-o` = missing tokens `s`/`i`/`a` (none = omitted); hash `o=any|s|i|a`. No extra query: SteamGridDB comes from `GameArt.sgdb`, IGDB from the new `GameArt.igdb` flag set by `ArtPick.choose` from the matches `loadArt` already reads.
- **Cards lost the merge machinery** (user request): "merged by name"/"edited by you" chips, Split, choose keys, keys list are gone from the report's cards and week rows; they live in one collapsed `<details>` "Advanced: keys and merging" at the bottom of the game's detail page together with the artwork choice. A Split from the detail page returns to the report (the game id changes); Reset and the art choice reload the page. "Merge two games by hand" stays on the report, collapsed.

### Report: streaks (2026-12-15)

**Superseded (2026-12-16, see "Report: heatmap, hero caption and icons"): the streak strip, month calendar, stat tiles and the streak maths were removed; only the year heatmap stays (now `core/report/Heatmap.kt`, server-rendered, window 371 days). The notes below are history; the intensity levels, "data reality" and query still apply.**

A streak strip under the hero tiles (it replaced the old "Streak" tile, whose two-week window made "N+" necessary) and, in the same `<details id="streak">`, a "Daily streak activity" panel. Code: `core/report/Streaks.kt` (maths, markup, CSS, script), `ReportQueries.loadDaily`/`loadTrackedSince`, `ReportData.daily`/`trackedSince`. One definition feeds the strip, the tiles and the calendar.
- **Definitions.** *Active day* = a local day (Europe/London, the derive day boundary, so DST days are 23/25 h but still one calendar date) with a `play_days` row on any platform. Imports never create play days (WP7), so they never count. A row with unknown minutes (some Xbox titles) counts as active (played, length unknown), which deliberately differs from "at least 1 minute" so the old behaviour is kept. *Current streak* = consecutive active days ending today, or ending yesterday while today has no play yet (still alive; the strip says "Play today to keep it going"; two idle days end it). *Previous streak* = the most recent run that is not the current one (with no current streak, the latest run). *Longest streak* (all time) replaces the reference's ambiguous "Monthly streak"; it is the longest run in the 400-day window (identical to all time while tracking is younger than that). *Dropped this month* = runs of 2+ days, not the current one, whose first idle day (the day after the run) is in the current month and not after today (a run ending on the last day of last month drops on the 1st; a run ending yesterday is not dropped yet). *Active days this month* = count and per cent of the days elapsed so far; *this year* = count in the calendar year.
- **Intensity**: minutes that day (all platforms summed), fixed levels so colours stay comparable over time: 0 none, 1 under 30 m (or unknown), 2 30 to 89 m, 3 90 to 179 m, 4 180 m and more. The legend shows them. Colours are the accent tone in five steps (light and dark tokens `--l0`..`--l4`).
- **Data reality.** Day-level history only exists since tracking began. "Tracking since" is the earlier of the first run of any source (`MIN(runs.started_at)` in London time) and the first play day. Days before it are drawn as a dashed neutral "no data" cell, distinct from a solid empty "no play" cell, and the panel says "Tracking since 9 Dec 2026 ..." (the date from data). Future days are empty outlines.
- **UI.** Strip: flame glyph (inline SVG, accent when a streak runs), "N-day streak" / "No streak", the last 7 days as round pills (weekday letter, level colour, today ringed), chevron. Tap opens the panel in place (`<details>`, works without script; `#streak` in the address opens it on load). Panel: current-month calendar (Mon to Sun, today outlined, cells `<button>`s with `title` and `aria-label` like "Mon 14 Dec: 2 h 5 m"; tapping or clicking shows that text under the grid), legend, six stat tiles (Current, Previous, Longest, Dropped this month, Active days this month, Active days this year), and a "Last 12 months" GitHub-style heatmap (53 week columns x 7 rows, horizontal scroll, starts scrolled to today). Month prev/next and the year view are script-only (hidden without script; the server renders the current month and tiles). The page's data for them is two attributes on one hidden div: a 400-character level string and a comma list of minutes (about 1 KB). Games per day are not listed (the page only holds two weeks of games).
- **Query.** One grouped query: `SELECT date, SUM(minutes) FROM play_days WHERE date >= ? GROUP BY date` over the last 400 days, plus `SELECT MIN(started_at) FROM runs`.
- **Numbers (JVM, made-up data).** Streak stats and markup for 400 days: about 1.3 ms cold, 0.6 ms warm, 7.8 KB of markup. Page growth: about 14 KB in all (7.3 KB markup including the 1 KB data, 4.2 KB CSS, 2.7 KB script), on the roughly 100 KB sample. The SHIELD render budget (< 300 ms for a year) has headroom; not measured on the device (the debug bench's log already prints render ms and KB; it now includes the extra query). CSP unchanged (inline style and script only).
- **Tests.** `StreaksTest` (alive-through-today, yesterday rule, two idle days, gaps/previous/longest, no data, dropped this month, month boundary, year boundary, London DST days, level thresholds, markup labels/legend/details/hidden nav, before-tracking neutral cells, embedded data, speed); `HtmlTest` hero test updated.

### Report: hero banner (2026-12-15)

The report's `<header>` (title, "Updated", section nav) sits on a full-width rounded banner of the most recently played game (`core/report/Hero.kt`, `PlatformIcons.kt`; CSS in `Hero.CSS`; header assembled in `Html.render`). Nothing new is requested: the image is one of the art hosts already in the CSP, the icons are inline SVG, no new script element (the "Updated" refresh is added to the page's one inline script), CSP unchanged.
- **Which game.** Latest tracked play day (a `play_days` date, or a platform total's `lastPlayed`, which is the same date: `lifetime_totals` carries no dates, so imports never count); ties by the latest moment of play known that day (see "Report: hero last played, day-only sources" below), then most minutes that day, then the lower game id. So "no tracked play, use totals' lastPlayed" is the same rule here. No games or no played game: plain header.
- **Which image.** `ArtPick`'s backdrop (SteamGridDB hero first, then the platforms' wide image), else the poster blurred and scaled as a backdrop (`.hbimg.pz`), else no art: plain header, no caption. `<img alt="" aria-hidden loading="eager" fetchpriority="high" decoding="async" referrerpolicy="no-referrer">` with `onerror="this.remove()"`: the dark banner with white text stays readable. Banner text is forced white (`--text` etc. overridden inside `.hb`) over a top-and-bottom dark gradient, so light theme is the same as dark. Size: min-height 200 px (260 px from 900 px wide), radius `--r`, `object-position:50% 25%`.
- **Caption** (bottom right, pill): "Last played", the platform icon (`role=img`, `aria-label` and `<title>` = `Fmt.platform`, so "PC (Xbox)"/"PC (Steam)" when a game has both), the game's logo (28 px high, name as alt, the existing logo `onerror` puts the name back) or the name, and "today"/"yesterday"/"N days ago" (`Html.relative`); the whole pill links to `/game/<key>`.
- **Icons.** (Superseded for xbox/switch/switch2/pc, see "Report: heatmap, hero caption and icons".) Simple Icons 16.41.0 (npm `simple-icons`, data CC0-1.0, paths unchanged): `playstation` for ps5 and ps4 (the PS4/PS5 wordmark icons are unreadable small), `steam` for steam, `steamdeck` for deck, `apple` for mac. Simple Icons 16.41.0 has no `xbox`, `microsoft` or `nintendoswitch` (removed at the owners' request), so three small original glyphs were drawn (nothing traced): gamepad for xbox, a handheld console with two side grips for switch and switch2, a monitor for pc (Xbox/Game Pass PC). Brand trademarks stay with their owners. Used only in the banner (chips unchanged).
- **"Updated".** The header line is now relative: "just now" (under 1 min), "N minute(s) ago", "N hour(s) ago", "yesterday" (24 to 47 h), "N days ago", as `<time id="upd" datetime="ISO" title="Wed 16 Dec 11:55 (Europe/London)">`. The time is the data's age, not the render time (`ReportData.now` is the request time, so it would always read "just now"): the latest `lastOk` among the sources (the newest successful run of any source, derive/artwork/achievement rows included). No successful run yet: "No data collected yet". The inline script re-computes the text from `datetime` every 60 s (same rules) so an open page does not go stale.
- **Tests** (`HeroTest`): selection (tracked beats older, ties, totals only, none), banner art order, markup (alt, eager/fetchpriority/referrerpolicy/onerror, link, aria-label, escaping, logo fallback, plain header without art), icons for every platform id, hosts unchanged, one script, `Fmt.ago` boundaries, Updated from last successful run. `HeroSampleTest` writes samples when `REPORT_HERO_SAMPLE_DIR` is set.

### Xbox: unknown time and 360 dates (2026-12-15)

**Unknown is not zero (how it flows).** Derive already kept the difference: a `total` with `minutes: null` gives a `lifetime_totals` row with `minutes` NULL (never 0), a later move of `last_played` with null minutes
gives a marker `play_days` row (0 minutes, `minutes_known = 0`), and nothing sums a null into a known zero. The report now makes it explicit: `ReportTotal.unknown` = no lifetime figure (null, not even an
`at_least` lower bound) and no tracked minutes and no play day with known minutes (`loadTotals` reads `MAX(minutes_known)`); a lifetime of 0 is a known zero. Game level: *all unknown* / *some unknown* (`Fmt.allUnknown`, `someUnknown`).
- Card: all unknown: "Time unknown" in place of the total, no "Before tracking"/"Tracked 0 m", no platform bar, the platform legend says "Xbox unknown"; partly unknown: known sum + "+ ?" (tooltip names the platform), the bar gets a small hatched grey
  segment per unknown platform (flex = a eighth of the known time) and its legend says "unknown". Detail page: Total tile "Unknown" with "Xbox doesn't report play time for this game", Before tracking "Unknown", Tracked "Unknown" when
  only marker days exist, the By platform card "Unknown" plus the same explanation (and "N days marked as played"); partly known: "5 h + ?" with "at least; Xbox time is unknown".
- Sort/filter: card attribute `data-u="1"` (all unknown). Sort by Total puts them last in both directions (the existing missing-value rule); every playtime range excludes them; the Playtime filter has a new option "Unknown" (`t=unk` in the hash) that matches only them.
  Tracked sort and Days played are unchanged (tracked 0 is a real fact).

**360 / achievement dates.** Endpoints, verified from OpenXBL's public OpenAPI (`https://api.xbl.io/docs/json`, `servers: https://api.xbl.io`, paths `/v2/...`; the app keeps using the `https://xbl.io/api/v2` base it already uses): 
`GET /v2/achievements/x360/{xuid}/title/{titleId}` ("Get Xbox 360 player achievements for a title"; the spec also lists `/v2/achievements/player/{xuid}/title/{titleId}`, "Get Xbox 360 title achievements", described as the title's list, so not used) and
`GET /v2/achievements/player/{xuid}/{titleId}` ("Get player achievements for a specific game", the One/Series/PC one). The spec gives **no response schema** for these (only a `timeUnlocked` example on `/v2/achievements`), and there is no
documented paging parameter on them (`continuationToken` is documented for `/v2/achievements/title/{titleId}` and v3). So `XboxDates.parsePage` is lenient and based on the underlying Xbox Live shapes: One `achievements[]` with `progressState: "Achieved"` and
`progression.timeUnlocked`; 360 `achievements[]` with `unlocked`/`unlockedOnline` and `timeUnlocked` (possibly without a `Z`, read as UTC); array under `content`, `content.achievements` or the top; token from `pagingInfo.continuationToken` or `continuationToken`,
requested as `?continuationToken=` (a guess, capped at 3 pages). Year 0001 and anything before 2001 means "not unlocked". The xuid is `content.xuid` of the title history already fetched. The mixed `devices` titles (31 of 78 list Xbox360, XboxOne and XboxSeries) use the One endpoint
first and the 360 one when that gives nothing; 360-only titles (14 of 78) use the 360 endpoint. No request was made to OpenXBL or Microsoft from the Mac.
- **Storage:** new table `ach_dates` (4.2, schema v8; migration is one additive `CREATE TABLE`), not extra columns of `achievements`, because the hourly Xbox rows upsert `achievements` and would overwrite or fight with fetched dates. `loadAch` left-joins it (status ok) onto the Xbox
  `AchRow` (`firstUnlock`, `lastUnlock`, `unlockDays`). Not observations, not exported, never derived: totals, play days, weeks, hero and streaks cannot see it (the card's last-played comes from `ReportTotal`, which has no dates from this).
- **Budget:** a step of `AchPhase` (after Steam/PSN, same run row `achievements`, count includes date rows). The Xbox source hands over titles, xuid and the last `x-ratelimit-remaining` (`XboxHandoff`, in memory only). Planner `XboxDates.plan`: titles whose stats were fetched and had no `MinutesPlayed`,
  with `currentAchievements` > 0, never asked or earned count above the stored one (or `failed` and 3 days old), most recently played first; at most 5 requests per run (pages and the 360 fallback count), none when fewer than 20 requests remain (or the count is unknown), 1.1 s apart,
  100 KB, 15 s. A 429 ends the part without a row for that title. Nothing changes the Xbox source's own 1 + 5 requests, so a run is at most 11 of the 150 an hour. Titles never stats-fetched (still in the backfill queue) wait. The log line: `xbox achievement dates: N request(s), M title(s), ... requests left this hour`.
- **UI:** card: when nothing was tracked, "Played 2010–2012" (or "Played 2011") replaces "Last played –" (with "(approx.)"); detail: header "Played 2010–2012 (approx.)" and, in the Xbox achievements card, "First achievement 3 Mar 2010 · last 14 Aug 2012 · unlocks on 23 days". Sorting by Last played / First played falls back to these dates when a game has no tracked ones (`data-l`/`data-f` with `data-x="1"`;
  the server's default order does the same; the footnote says they are a rough guide). The "Played" filter (This year, Last 30 days) also uses them; "Never tracked" does not (it is about tracked minutes). The hero banner does not (it uses tracked play only). Games with no dates keep "Last played –".
- **Tests** (`XboxUnknownTest`): derive null vs 0, unknown/zero/partial cards, bar, attributes, filter/sort script, detail page, both parse shapes, London day counting around both DST changes, planner (unknown-minutes only, earned > 0, cap 5, >= 20 remaining, recent first, refetch on increase, once otherwise, failed retry), fetch (endpoints, key header, fallback, paging, failures, 429, low budget),
  xuid and device flags, migration v8, no touching of observations/play days. Samples: `REPORT_XBOXUNK_SAMPLE_DIR=<dir> ./gradlew :app:testDebugUnitTest --rerun --tests '*XboxUnknownTest*'`.
- **To check on the SHIELD (ask the user first; nothing done):** (1) schema v8 at app start; (2) a forced run: do the two endpoints answer for this account and key (a 404 or `response not understood` shows as a `failed` row and a note in the log), is the real body the shape assumed above (field names `timeUnlocked`, `progressState`, `unlocked`, wrapper `content`), does OpenXBL really serve 360 achievements for 360-only titles
  (and do 360-only titles' unlock times carry a `Z`), is a `continuationToken` ever returned and does `?continuationToken=` work; (3) remaining requests after a run (should drop by at most 11); (4) the cards for the 360-era games ("Played ...", "Time unknown") and that "Halo: Reach" no longer shows "0 m"; (5) a one-off `sqlite` look at `ach_dates` (status counts).


- **First live run (2026-12-16):** Halo: Reach got its dates (2010–2012, 20 days), but Halo 4 was stored as "none". Both games are 360 titles also listed for One/Series, and for those the One list (`/achievements/player`) comes back empty. The 360 list holds the dates: for Halo 4 that's 27 items, 21 with times from 2012–13 and 6 offline unlocks dated 1753, which are dropped. The per-run cap ran out between Halo 4's two requests, and the code recorded "none", which is never asked again. Fixes: any title with a 360 version now asks the 360 list first and the One list only as a fallback; a title cut off by the budget mid-way gets no row, so the next run asks again; schema v9 deletes the existing "none" rows so they are asked once more. Checked from the Mac with one-off requests that recorded only the response shape. Also: `/v2/account` answered with an in-body 429 (a separate limit) while the hourly count was fine.

### Report: platform charts (2026-12-16)

Two pure-CSS/HTML charts (`core/report/PlatformCharts.kt`; no new script, CSP unchanged; `GameFilter.ORDER` is now `internal` and gives the platform order everywhere).
- **Games tracked tile**: an 8 px stacked bar of games per platform (a game with a total or play day on two platforms counts once for each, so segments can sum to more than the tile's number; the bar's `title`/`aria-label` says so) in the existing platform colour classes, with a legend of dots and names only (no counts, `aria-hidden`; counts are in each segment's `title`/`aria-label`, e.g. "PS4: 120 games"). Labels from `Fmt.platform` (PC (Steam)/PC (Xbox) when both exist). On phones the tile stays half width beside Last week; the legend wraps to a few lines, which looked better than three full-width tiles.
- **Daily bars** (This week / Last week): each bar is stacked by platform, first platform in chip order at the bottom, height scaled to the week's busiest day as before. Unknown-minute marker rows add no height; a day with only those gets a 12 % hatched stub, title "Tue 15 Dec: time unknown". Title and aria-label like "Tue 15 Dec: 2 h 50 m — Switch 2 1 h 10 m, PC 1 h 40 m" (plus "; time unknown on X" when a marker row exists); empty past day "no play"; future days carry no text. Today is ringed (outline) instead of accent-filled. There was no tap-to-show-day on these bars, so a bar is focusable (`tabindex`) and `:focus::after` shows the same text as a caption (works on tap, no script). Parent is `role=group`, each bar `role=img`.
- **Size**: about 1.5 KB markup per week with 4 platforms a day, about 1.3 KB CSS.
- **Platform order (2026-12-23):** `ORDER` (`rust/crates/playd-core/src/report/game_filter.rs`) now also lists the played-only `igdb-N` platforms, so the Library's Platform dropdown and chips go by family (PlayStation, Nintendo, Xbox, Sega, computers, mobile), newest first, with the tracked platforms among them. Before, they were sorted by name after Android (DS, GameCube, PS2 … after the tracked ones). Keys not in the list still follow, by name.
- **Tests**: `PlatformChartsTest` (per-platform counting, PC labelling, legend without counts, segment titles, stacked order and proportions, unknown-only stub, empty/future days, today ring, escaping, size, single script). Sample: `REPORT_CHARTS_SAMPLE_OUT=<file> ./gradlew testDebugUnitTest --rerun --tests '*PlatformChartsTest*'`.

### Report: heatmap, hero caption and icons (2026-12-16)

- **Streaks dropped, heatmap kept.** Removed: the streak strip and its `<details>`, the month calendar, the six tiles, run/streak/dropped maths, the flame/chevron, the calendar script and `#streak` handling. `Streaks.kt` became `Heatmap.kt` (levels 0..4 unchanged, "no data" before tracking began, per-day titles unchanged: "Mon 14 Dec: 2 h 5 m"/"no play"/"played, time unknown"/"no data (before tracking began)"). The cells are now server-rendered (about 53 x 7 `<i title>`, under 30 KB; no data attributes, no year script), so it shows without JS; the only script is a 2-line tap handler that shows a tapped day's text in the caption line (a phone has no hover). Month names (Jan..Dec) sit above the columns where a month starts, skipped when they would crowd the previous one or run off the right edge. A caption "N days played in the last 12 months", a Less/More legend and a hollow "no data" swatch (only when tracking began inside the year). SQL window 400 -> 371 days (53 columns at most). Tests: `HeatmapTest` (replaced `StreaksTest`), `HtmlTest`, `XboxUnknownTest` updated; `SampleReportTest` now has made-up days back to 10 Mar 2026.
- **Layout choice.** The heatmap is its own full-width tile directly under the three tiles (it is the last cell of the `.hero` grid, `grid-column:1/-1`), on phones and desktop. Fitting it into the Last week column was rejected: that column is about 155 px of inner width on a 390 px phone, which gives 53 columns of under 3 px (the target was at least 4 px) and on desktop about 5 px cells, with This week/Games tracked tiles left with empty bottoms. Full width gives about 4.7 px cells at 390 px and about 16 px at 1200 px, and the Last week/Games tracked pair keeps its look. The empty space under the Last week tile on a phone (it stretches to the Games tracked tile's height) stays.
- **Hero caption.** The "Last played" pill is now the last row of the header block: left-aligned at the same inset as the title and nav pills (`.hbcap{align-self:flex-start;margin-top:auto}` in a column flex with `.hbtop` above it, 16 px below the nav, banner padding below it). Checked at 390 and 1200 px, with a logo and with the text fallback (see `HeroTest`).
- **Icons (all real logo marks, monochrome `currentColor`, per-icon `viewBox` for optical balance, nothing hand-drawn).** All Simple Icons data is CC0-1.0; trademarks stay with their owners.
  - ps5, ps4: `playstation`, steam: `steam`, deck: `steamdeck`, mac: `apple`: Simple Icons 16.41.0, unchanged.
  - xbox: `xbox`, pc: `windows` (Windows logo, for PC (Xbox); Steam's logo already serves PC (Steam)): Simple Icons **12.4.0**, the last release with them (13.0.0 dropped both): https://cdn.jsdelivr.net/npm/simple-icons@12.4.0/icons/xbox.svg and `.../windows.svg`.
  - switch: `nintendoswitch`: Simple Icons **13.21.0**, the last release with it (14.0.0 dropped it; 12.4.0 has the same path): https://cdn.jsdelivr.net/npm/simple-icons@13.21.0/icons/nintendoswitch.svg.
  - switch2: Wikimedia Commons "File:Nintendo Switch 2 logo.svg" (the user's source), https://commons.wikimedia.org/wiki/File:Nintendo_Switch_2_logo.svg, original https://upload.wikimedia.org/wikipedia/commons/c/c9/Nintendo_Switch_2_logo.svg. Licence on the page: Public domain (simple geometry), tagged trademarked. The file is the wordmark on a red square; the red square and the NINTENDO SWITCH text were dropped, the last three paths (two Joy-Con and the 2) kept as one monochrome path, `viewBox` cropped to the mark. It is wide (about 1.45:1), so it gets class `pw` (26 px wide at the banner's 18 px height). It cannot be mistaken for Switch (a single rounded pair).
  - Font Awesome Free 6.7.2 brands (CC BY 4.0) were checked: `xbox`, `windows`, `playstation`, `steam`, `apple` exist, no Nintendo Switch logo, so none is used (no attribution needed this way).
  - Icon sheet: `HeroSampleTest` writes `icons.html` (light and dark, 48 px and 18 px, Switch next to Switch 2) when `REPORT_HERO_SAMPLE_DIR` is set.

- **First live install of the agent-owned token (2026-12-16):** the rebuilt agent could not delete the item keychain.swift had created (errSecInvalidOwnerEdit, -25244). `tools/set-mac-agent-token` now removes it with Apple's `security delete-generic-password`, which works without a prompt, then has the agent store it. If that store fails, the script puts the old item back. Checked: the agent then read the token with no prompt (backup "0 new observation(s)"). Every rebuild also counts as a new app for **Local Network** privacy: the first request fails with -1009 until the user allows it (prompt, or System Settings → Privacy & Security → Local Network). So after `make install`, expect that one prompt; the Keychain no longer asks.

- **Heatmap, changed by the user (2026-12-16):** no hatching. Days with only imported Sony play are coloured by their minutes like tracked days; the user treats the export as authoritative there. There is no "approx." in their titles, the caption or the legend. Game pages name the source ("Sony data report") without "approx." (also the user's choice: the data is treated as correct).

- **Heatmap: per-game captions, time-unknown days, pointer cursor (2026-12-16).** (1) Cells with a title (all but the invisible spacers) get `cursor:pointer`; hover also shows a day under the grid (restored to the pinned text on leaving the grid), a tap pins it. (2) A day's title and caption now break the day down by game, busiest first, unknown minutes last: "Wed 14 Oct: 2 h 41 m — Destiny 2 (2 h 10 m), Balatro (31 m)", at most 6 games then "+N more". The text is server-rendered into the `title` (no JSON blob, no script logic to keep in step; the tooltip and screen readers get it too). `ReportData.dayGames` (per day, per game, tracked and imported kept apart; tracked wins on a day with both, as in the colour) comes from one grouped `play_days` query over the 371-day window in `ReportQueries.loadHeat`, which now also yields `daily` and `importedDaily` (two queries became one), so import-only days are covered. (3) Time-unknown days: a day with no tracked or imported play but evidence a game was played is hatched (`i.a`, 1 px stripes of level 3 on level 0; legend "played, time unknown"; overrides "no data" and "no play"; summary "N days played in the last 12 months, M more with time unknown"). Evidence: earned `ach_items` (steam, psn, xbox; `ach_dates` only holds first/last/count, no per-day dates, so is not used) and every distinct `last_played` of the stored `total` snapshots of steam, psn and xbox (`observations` keeps each distinct (minutes, last_played), so older last-played days survive). Both come from two aggregate queries grouped by game and UTC hour (`ReportQueries.loadUnknownDays`; the last-played hour is cut out of the payload text with `instr`/`substr`, no JSON1), converted to Europe/London days per hour in `Heatmap.unknownDays` (right across DST). Keys map to games through `game_aliases`. A game that already has play on that day is not listed as unknown; on a day with other games' play the colour stays and the unknown games are appended as "Game (time unknown, 2 achievements)" (also done for achievements, a small extension). Caption for a hatched day: "Thu 3 Dec: played, time unknown — Halo 4 (3 achievements), Celeste (last played)". Imports are still not hatched. Tests: `HeatmapTest`; the sample has made-up per-game days and time-unknown days. Page weight on the sample report: 125.3 KB -> 135.9 KB (+10.6 KB; gzip 23.7 -> 25.4 KB, +1.7 KB); a heatmap alone with 40 made-up games is 16.5 -> 28.9 KB. If that matters, move to a name table plus per-day index pairs read by the script.

- **Heatmap: day card instead of the one-line breakdown, favicon (2026-12-16, after 0bb6c06).** The line under the grid read poorly, so a hover/tap now shows a floating card and the line is gone.
  - **Card.** Header: the day ("Sat 12 Sep") and its total (or "time unknown"). One row per game and platform: a 24 px icon, the name (a link to the game page, `GameKey.href`), the platform chip (`Html.chip` look: the sprite icon plus label, "PC (Steam)"/"PC (Xbox)" for games on both), and the time on the right, or "time unknown" with the evidence in small muted text ("7 achievements", "last played"). Order: minutes descending, plays of unknown length, then games with only evidence (most achievements first), ties by name; at most 8 rows (`Heatmap.MAX_LISTED`) then "+N more". A game on two platforms the same day gets a row for each (`play_days` is per platform; `loadHeat` now groups by date, game, platform and imported-or-not).
  - **Behaviour** (`Heatmap.JS`, one nested IIFE in the page's single script). Hover shows the card and it ignores the pointer (so it never sits between you and the next cell); a tap or click pins it (links work; tapping the same day, anywhere else, or Escape closes it); keyboard focus shows it too (cells with a card are `role=button`, roving `tabindex`: Tab lands on the latest played day, arrow keys step between played days, Enter pins, Escape closes and returns focus). Placement: absolute inside the heatmap tile, centred under the cell and clamped to the tile (so it "flips" at left and right edges), above the cell when it would run off the bottom of the viewport; at 640 px and below it is the tile's full width under the cell. Light and dark use the existing variables (`--raised`, `--border`, `--r`). Names and evidence go in with `textContent`; no markup from data (a test checks the script has no `innerHTML`).
  - **Caption** under the grid stays the plain summary and no longer changes on hover (no `aria-live`; changing text under a pointer was the noisy part). Cell `title`s are short ("Sat 12 Sep: 2 h 41 m, 2 games", "Thu 3 Dec: played, time unknown, 2 games"); the script moves them to `aria-label` on cells that have a card (so the browser's own tooltip does not double up). Days with no play, or before tracking began, carry no `title` in the HTML at all (about 5 KB on a year) and the script writes "Fri 11 Dec: no play" / "...: no data (before tracking began)" from the date and class. Without script the grid, colours, month names, legend and summary still render; only the card (and the empty days' hover text) needs script.
  - **Data**: one `<template id="hmj">` (inert, so the page keeps exactly one `<script>`) holds one JSON blob: `g` the games once `[name, game key after /game/, image, 1 when the image is tile art rather than an icon, monogram]`, `p` the platform chips `[id, label, wide]`, `d` the days that have rows by cell index (days since the grid's first Monday), each a string `game,chip,minutes;...` (minutes -1: time unknown; evidence rows `game,0,-1,achievements,lastPlayed`). Image addresses on the SteamGridDB CDN are stored as paths, the script adds the host. Escaped for HTML: `<`, `>`, `&`, U+2028/2029 as `\u` escapes, so a name cannot close the template or script (tested with `</script><!--` in a name). `Heatmap.tipJson`, `tipRows`, `dayTitle`.
  - **Icon in a row**: the game's SteamGridDB icon (below), else its tile art (poster, else backdrop) cropped square from the top, else the monogram on the accent tint; a failing image drops to the monogram (`onerror`). Images are `referrerpolicy=no-referrer` and only from allow-listed hosts (the same `ArtUrls.normalize` addresses; `cdn2.steamgriddb.com` is in `IMG_HOSTS`).
  - **Page weight, sample report** (same made-up data, no artwork, bytes): 135,915 before (0bb6c06) -> 134,671 after (-1.2 KB); game pages -0.3 KB (the old heatmap script left the shared script; the new one is only in the report). Heatmap markup alone for 40 games over a year (`HeatmapTest`): 28.9 KB -> 22.3 KB. With the sample's made-up icons the report is 139,047 bytes, but that includes the poster/icon `<img>` tiles in the week and game lists, not the card. How it got there: the per-cell long titles went (-8 KB), the JSON is about 6 KB, the script and CSS +5.7 KB, the empty days' titles -5 KB. A real library will have longer image paths (about 40 characters of hash each) than the sample; the JSON grows by roughly 100 bytes per distinct game.
  - **Favicon** on every page (report, game pages, 401, 404): `<link rel="icon" type="image/svg+xml" href="/favicon.svg">`, served by the receiver without a login (4.4). The SVG is `brand/playd-icon.svg` (purple disc and controller; a test compares the paths) with the `prefers-color-scheme` dark variant of `playd-icon-on-dark.svg` inside it, so it reads on a light and on a dark tab bar. The pages' CSP gained `'self'` in `img-src` (browsers apply it to the favicon fetch; nothing else is allowed from our own origin) and the favicon response has its own `default-src 'none'` CSP. Several "no `<link`" assertions in the page tests now strip this one link first.
  - Tests: `HeatmapTest` (short titles, JSON content and order, two platforms and PC labels, imported vs tracked, time-unknown rows, escaping, icon/tile/monogram table, script and CSS contract, weight), `ReceiverWebTest` (favicon route: no auth, headers, exact path only, links on every page, brand paths). Screenshots of the open card were taken from `SampleReportTest` output with a tiny appended script (desktop 1100 px and a 390 px iframe, light and dark). Not run on the SHIELD.

### Game details (IGDB) (2026-12-16)

**What.** Summary, release dates, genres, themes, modes, perspective, developer, publisher, series, critic and user scores, time to beat, links (IGDB, official site, Steam, Wikipedia, YouTube trailers), DLC and similar games, shown in an "About" section under the game page's header, plus a Genre filter and a Release date sort in the Games list. Code: `core/igdb/` (`Igdb.kt` requests, parsing, platforms, name matching; `IgdbMeta.kt` trimming; `IgdbRun.kt` token, planner, caps, run; `IgdbPin.kt`), `core/report/IgdbView.kt`, `android/IgdbPhase.kt`, Db v12. Not run on the SHIELD (no adb; the user asked not to touch it). IGDB itself was called from the Mac about 30 times to learn the shapes.

**Sources and terms.** api.igdb.com/v4 with a Twitch application (client credentials): `POST https://id.twitch.tv/oauth2/token` (form body, secret only in the body) returns `{access_token, expires_in 5432435 (63 days), token_type bearer}`; queries are `POST /v4/<endpoint>` with `Client-ID` and `Authorization: Bearer`, Apicalypse text as the body. Limits: 4 requests a second, 8 open; we keep 300 ms apart, one at a time. IGDB's terms: free for non-commercial use with the Twitch developer agreement and attribution to IGDB; this is a personal tracker, so it qualifies, and the game page says so ("Game details come from IGDB.com", linked) and each About section is headed "details from IGDB". The data is public game metadata; fixtures in `src/test/resources/igdb/` are trimmed real answers (no account data) and a made-up token.

**Shapes, as observed.**
- `external_game_sources`: 1 Steam, 11 Microsoft, 31 Xbox Marketplace (360), 36 PlayStation Store US, 26 Epic, 5 GOG, 54 Game Pass cloud. The old `external_games.category` returns nothing; use `external_game_source`.
- Steam: `where external_game_source = 1 & uid = ("620","72850")` with `fields uid,game.name` (up to 500 rows). 39 of 40 random owned appids matched (the miss was a launcher). Portal 2 -> 72, Skyrim -> 472.
- PlayStation: the store uid is the **concept id** (`concept.id` of the PSN title list, which the app already stores as `concept_id` in `total` payloads), not a CUSA/PPSA title id: 39 of 40 random concepts matched, with the right game each time (a remaster concept maps to the original game's entry). So PS4 and PS5 versions of a game resolve to the same IGDB id.
- Xbox: Microsoft uids are store product ids (`9N...`) that a title id cannot be mapped to, so Xbox One / Series / PC titles are resolved by name. 360 titles are different: the marketplace uid is `66acd000-77fe-1000-9115-d802` + the title id as 8 hex digits, so those match through the title id (21 of 30 real 360 titles). The query tries every numeric Xbox title id this way; those that are not 360 simply are not found.
- Search: `search "name"; fields name,first_release_date,platforms,game_type,parent_game,version_parent; where game_type = (0,4,8,9,10,11); limit 10;`. `game_type` is a plain number (`/v4/game_types`: 0 main game, 1 DLC, 2 expansion, 3 bundle, 4 standalone expansion, 5 mod, 6 episode, 7 season, 8 remake, 9 remaster, 10 expanded game, 11 port, 12 fork, 13 pack, 14 update). Mods carry a `parent_game`. Fan projects are sometimes type 0 ("Unreal Engine The Legend of Zelda: Ocarina of Time"), with no release date; the tie rules below handle them. Real traps seen: "Hades" has two exact main entries (a 1995 PC game and the 2020 one), "The Legend of Zelda: Ocarina of Time" has the 1998 game and a Switch 2 remake entry.
- Platforms (`/v4/platforms`, looked up once, kept in `IgdbPlatforms`): ps5 167, ps4 48, switch2 508, switch 130, xbox 49 / 169 / 12 (One, Series, 360), pc / steam / deck 6, mac 14. A name table of about 35 platform ids is used for the per-platform release dates; an unknown platform id is not shown.
- Websites: types 1 official, 13 Steam, 3 Wikipedia are kept (`/v4/website_types`). `videos.video_id` is a YouTube id: trailers are plain `youtube.com/watch?v=` links, never embeds.
- Time to beat: `/v4/game_time_to_beats` with `fields game_id,hastily,normally,completely,count` (seconds; any may be missing; not every game has a row).
- Sizes: a `games` row with the fields below is about 6 KB pretty-printed (the API pretty-prints; 1.5 KB gzip); trimmed it is 1 to 2 KB.

**Matching** (`IgdbPlanner`, `IgdbRun`, `IgdbMatch`; never guesses). Per merged game: (1) external ids in batches of 40: Steam appid, PSN concept id, 360 title id; one IGDB game per uid is accepted, several different ones are not; (2) otherwise a name search with the SteamGridDB rules (`SgdbMatch.normalise` equal = EXACT, else `SgdbMatch.loose` equal = NEAR), counting only game types 0, 4, 8, 9, 10 and 11, so mods, DLC, bundles and the rest are never a match whatever their name; several at the best level are narrowed one step at a time, a step only when it leaves at least one: our release year (not known today), overlap with our platforms (`IgdbPlatforms`), main games over remakes and ports, games with a release date over undated ones; one left = match, more = `ambiguous` (stored as `none`, how `ambiguous`, rechecked after 30 days, and the game gets the warning badge). Transient failures: `failed`, backoff 2 h, 4 h ... up to 7 days.

**Pins.** The game page's Advanced section has a "Game details" box ("IGDB game": an id or an `igdb.com/games/<slug>` address, "Use this"), a link "Search on IGDB" and the current match with how it was found. `POST /v1/art` takes `{"use":"igdb","igdbId":"72" | 72 | "https://www.igdb.com/games/portal-2","keys":[...]}` (400 for anything else). Each pin is a `manual` `art` observation (above), so it is in the backup and replays after a restore; the tables are updated in the same transaction. A slug is looked up once by the phase (`games` `where slug = ...`); an id or slug IGDB does not know turns the row `failed` (how stays `user`) and shows "IGDB has no game with this id/address". A user row is never overwritten by automatic matching and is never matched again. The pins come first in the plan. The one warning badge (tile corner on the cards, week rows and the game header) now also covers an ambiguous IGDB match or a failed IGDB pin; its title says which source needs a pick ("SteamGridDB has more than one match...", "IGDB has more than one match...", "IGDB doesn't know that ID", or both sources). The Advanced section opens by itself when the badge is on.

**Phase and caps** (`IgdbPhase`, after SgdbPhase in the hourly job; `IgdbLimits`): at most 30 requests (the token request counts), 300 KB of response bodies (decompressed, so an upper bound of the wire cost, which is about a quarter of it) and never past 0.95 MB for the whole job, 20 s (6 s of the 60 s kept free, 8 s needed), 300 ms between requests, 8 s timeout each. Order: pinned details, slug lookups, the Steam, PlayStation and 360 batches, then rounds of one details batch (25 ids: one `games` query and one time-to-beat query for the ids that came back, so a batch needs room for 2 requests) and up to 10 name searches, until a cap is reached; ids matched in this run are fetched before older ones; recently played games come first (never played last). Details are refreshed after 180 days; a missing game is stored as `{}`. Stops: token request refused (400/401/403) or a second 401 -> "igdb keys rejected" (12 h break); 429 -> 15 min or `Retry-After`; two 5xx in a row -> stop; a network error -> stop, nothing recorded. A 401 on a query renews the token once and retries. A `igdb` row in `runs` ("IGDB game details"; count = matches + details stored), a Journal line `igdb: N request(s), M matched, K detail(s), B bytes[, stopped: ...]`, the block in `source_state` row `igdb`. Without `igdb.clientid` and `igdb.secret` the phase does nothing at all. Secrets never appear in a URL, a header other than `Authorization`, the journal, `runs.error` or a fixture.

**Estimates for the library (about 357 games, not measured on the SHIELD).** The first run: the token (1 request), the batches (Steam about 5, PlayStation about 4, 360 1 or 2: about 10 requests, 3 to 8 KB each), then rounds. Details are bounded by the 300 KB cap, about 45 games a run (about 6.5 KB each raw, about 1.5 KB on the wire, so about 70 KB of network per run for them, plus about 40 KB for the batches on the first run), so the whole library has details after about 8 hourly runs, in order of how recently each was played; name searches (Switch, Xbox One/Series, Mac, imports without a concept id; roughly 60 to 100 games, 1.3 KB each) fit in the same runs: by about the tenth run everything is matched and fetched. After that a run costs nothing unless a game is new, a 30 day recheck is due or 180 days passed (about 2 games a day, one details batch). Network stays far under the 1 MB average (one run with the SteamGridDB phase on top is below 0.3 MB). Memory and CPU: a few small JSON parses, no bitmaps; the Games list reads genres and dates from two columns in one query and parses no JSON.

**Page.** "About" (only when details exist; no empty heading): summary clamped to 4 lines with a CSS-only More/Less toggle when over 330 characters (no script), a facts grid (Released with per-platform dates in a details element, Developer, Publisher, Genres, Themes, Modes, Perspective, Series, Rating "Critics N/100 (n reviews), Users N/100 (n ratings)", Time to beat "4.5 h · 10 h · 27 h" for main, main + extras, completionist, with the player count), link pills (all `target=_blank rel="noopener noreferrer" referrerpolicy="no-referrer"`, http(s) only), and small text lists of DLC/expansions and similar games, linked to their game pages only when that IGDB id is a game in the library (one query). Nothing external is loaded (no embed, image or script). Games list: a Genre select (hash `g=`, from stored genres, one option per genre) and a "Release date" sort (`data-g`, `data-r` on the cards; games without data match no genre and sort last); both appear only when IGDB data exists.

**Tests.** `IgdbTest` (queries; parsing the trimmed real answers; token flow with a stub: request, storage, reuse, renewal margin, 401 retry, refusal, 429, 5xx, network; Steam / PlayStation / 360 batches; mods and fan games rejected; tie rules; search outcomes; trimming and its caps; planner priorities; slug and missing-id pins; request, byte and time caps) and `IgdbPageTest` (About markup and escaping, no external src, library links, clamp, empty cases, the box, id/address rules, `POST /v1/art`, the badge, filter and sort attributes, pins as observations through export, restore and replay, derive unchanged, schema v12 and job wiring). `IgdbSampleTest` writes `igdb-report.html` and `igdb-game-*.html` next to `REPORT_SAMPLE_OUT`. Build: `./gradlew --console=plain -q testDebugUnitTest assembleDebug`.

**To verify on the SHIELD (not done; ask the user first):** push `igdb.clientid` and `igdb.secret` (`tools/push-secret`), check the v12 migration, a forced job run (the `igdb` line in the Journal, rows in `igdb_game` and `igdb_meta`, the token secret files), rx per run with `tools/perf-check`, how many games are matched by id versus name and the wrong matches, and the pages in a real browser.

### Story completion (stage 1) (2026-12-16)

**What.** Data and a classifier for "did I finish the story", with no screen yet: per-achievement items are fetched into `ach_items` (schema v13), `core/ach/Story.kt` picks the "finished the story" achievement per game, manual decisions are stored as `story` observations, and `tools/story-coverage <play.db>` measures the result on a pulled database. Stage 2 (UI) comes after that measurement. Nothing here has run on the SHIELD or called a platform API from the Mac: the shapes below come from documentation and the existing code, fixtures are made up (public-style names, invented unlock states and times).

**Data.** `ach_items` (4.2): about 220 bytes a row with the key, name, a description of at most 300 characters (usually about 80), two dates, rarity. Estimate 300 games x 40 items = 12,000 rows = about 2.6 MB (3 to 4 MB with page overhead), well inside the 50 MB budget; no extra index (`WITHOUT ROWID`). A refetch upserts and keeps a stored rarity when the new answer has none; items of an achievement that Sony or Steam later removes stay (never seen so far). Fetch bookkeeping is `source_state` row `ach:items`: per key `{s: ok|none|err, e: earned count at the fetch, lp: last played date, t: fetch time, f: failures, r: one re-check wanted, c: story candidate exists, p: Steam rarity fetched}`. A `story` observation is a manual decision (4.2).

**Fetch** (`AchPhase`, after the summaries; each source on its own, a failure ends only itself):
- *Planner* (`AchItemsPlan`, pure): candidates are the `achievements` summary rows with achievements, their last played day taken from `play_days` through `game_aliases`. Order: (1) dirty: played since the last fetch, or the summary's earned count differs from the one stored; (2) the one re-check three hours after a fetch of a game played within a day; (3) failures under three, an hour apart; (4) the fill, never fetched, most recently played first (never played last). Dirty goes ahead of the fill so a played game is fresh at once; the fill still gets the rest. Nintendo and Mac have no achievements and are skipped.
- *Steam:* the summary request now has `l=english`, so the same `GetPlayerAchievements` answer carries `name` and `description` and the summary fetch stores items too (no extra request). Games already summarised before this change get their items from `SteamItems.run` (same request, own picks). Hidden = empty description (Steam hides it until earned; an inference). Rarity: `GetGlobalAchievementPercentagesForApp/v2?gameid=` (no key), only for games whose items hold a story candidate (`c`), once (`p`), at most 3 a run, after the item fill. All Steam requests of a run (summary, items, rarity) share one cap of 10, 250 ms apart, 220 KB.
- *PSN:* two requests a set, 1.1 s apart, on any hourly run (see "PSN on every run" below; first built for the 3-hourly play list runs only, which left 4 requests for 2 games on the device): definitions `GET /api/trophy/v1/npCommunicationIds/{np}/trophyGroups/all/trophies?npServiceName=…` (name, detail, hidden, group) and earned state `GET /api/trophy/v1/users/me/npCommunicationIds/{np}/trophyGroups/all/trophies?npServiceName=…` (earned, earnedDateTime, trophyEarnedRate), merged on `trophyId`. `npCommunicationId` and the platform come from the summary row's `detail_json` (`np`, `plat`; written by the trophy mapping); `trophy2` for PS5, `trophy` for everything else. A paged answer is followed by `nextOffset` (up to 3 pages). 12 requests (6 sets), 250 KB, 18 s per run. A 401/403 ends PSN items for the run (the trophy phase already backs off 12 h), a 404 for one set counts a failed try.
- *Xbox:* one fetch per title serves both the unlock dates and the items. `XboxDates.run` keeps its single fetch (360 list first for titles with a 360 version, the One list as a fallback, never twice) and now also returns each title's achievements (`id`, `name`, `description` or `lockedDescription`, `isSecret`, earned flag, time, `rarity.currentPercentage`); titles fetched only for items (`noDates`) get no `ach_dates` row. Year 1753/0001 times are "earned, time unknown" (item earned, `earned_at` NULL; no date row counts them). Planner: unknown-time titles first (the old `XboxDates.plan`), then the items plan; at most 8 requests, 300 KB, 20 s, only with 20 or more of OpenXBL's 150 an hour left (the same guard, updated from every response header; it also stops the run midway). The Xbox source's 6 requests and these 8 stay near 14 an hour.

**Budget.** Per run, upper bounds (bytes are decompressed bodies; the wire is about a quarter of that): Steam 10 requests and 220 KB, PSN items 12 requests and 250 KB (any run; the trophy summaries still only on PSN list runs), Xbox 8 requests and 300 KB, all within what is left of the job's 0.95 MB (`AchBudget.left`) and the phase deadline (36 s of the 60 s, 8 s kept free). A quiet run (no PSN fetch) asks at most 18 requests and about 100 to 150 KB on the wire; a PSN run adds about 60 to 100 KB. Steady state asks nothing unless a game was played or its earned count moved (a few requests a day). **Filling the library** (about 357 games; Steam about 130 games, Xbox about 66 titles with achievements, PSN about 70 sets; counts are estimates): Steam about 13 hourly runs, Xbox about 9, PSN about 12 hourly runs (see below), so Steam and Xbox in about half a day and PSN in about half a day, longer when audio defers runs or a PSN run has no bytes left.
**PSN on every run (2026-12-16, after the first device run).** The title list is about 655 KB, so on a list run (every 3 h) the job's 0.95 MB was nearly spent and trophy items got 4 requests for 2 games; waiting for list runs would have taken days, and forcing more list fetches would add traffic to Sony's unofficial API. Now PSN trophy items run on any hourly run without the list (`AchPhase`, `PsnItemsAuth` in `core/ach/AchItemsPsn.kt`):
- *Planning needs no list:* the trophy set id and platform per game were already stored by the trophy-summary pass (`achievements.detail_json` `{np, plat}`; `plat` ps5 gives `trophy2`, anything else `trophy`), and `Db.achItemCands` reads them. No new table or state. A key without a stored set id is not planned (it could never be fetched and would be picked every run).
- *Token:* when there is no handoff and work is pending (`AchItemsPlan.plan` returns a game), one refresh-token request (`PsnTokenCall`, the call `PsnSource` makes; `PsnSource` now uses the same code) at most per run, then 1.1 s before the first trophy request. A rotated refresh token is stored under `psn.refresh` like the source does, and its expiry updates `refresh_exp` in the `psn` state row. No request when nothing is pending, so a quiet run stays at zero Sony requests.
- *Not when auth is known broken* (`PsnItemsAuth.blockedReason`, a Journal line says why): the PSN source's last run failed with "PSN needs a new NPSSO" (the source records that as a failed `psn` run; its next success lifts it); no refresh token; refresh token expired by `refresh_exp`; or Sony rejected the refresh token here (`source_state` row `ach:psnauth` `{rej}`; held until the psn row has a newer `titles_at`, so a rejected token costs one request, not one an hour). The NPSSO path is left to the source: this phase never uses the NPSSO.
- *Caps unchanged:* 12 requests, 250 KB, 18 s, 6 games a run (2 requests each, 1.1 s apart, the auth request counted in the same gap rule), and the run's 0.95 MB. On a list run the handoff token is used as before (no auth request). Journal: `psn trophy items: N request(s), M item(s) of K game(s), B bytes (token via refresh)` or `(token via titles run)`.
- *Fill time:* about 70 sets at 6 games an hour (about 14 s of the phase) is about 12 hourly runs, half a day, assuming the sets are one page each and Steam/Xbox time leaves room (the phase deadline is 36 s shared); a long set, a 429 or a skipped run only slows it. Steady state asks nothing until a game is played or its earned count moves. Extra Sony traffic: one small token request plus at most 12 trophy requests an hour only while filling, none at rest.

**Catch-up runs and the stalled schedule (2026-12-16).** The forced runs used to speed up the fill (`cmd jobscheduler run -f … 1`) stalled the hourly job: on Android 11 a periodic job that runs inside or before its current window gets its next window a whole period after that window, so each forced run pushed the schedule an hour further. After a dozen of them the next hourly run was 38 h away (`dumpsys jobscheduler`: `earliest=+1d14h`), and nothing ran from 13:55 to 16:35. Fixes in `CollectJob`:
- *Repair:* `ensureScheduled` (receiver start, boot, app update) cancels and re-books the periodic job when `collect.json`'s `last_start` is over 2 h old.
- *Catch-up:* `AchPhase.run` returns how many games still wait for their first item fetch (`AchItemsPlan.unfilled`: no state entry yet; PSN only when its auth isn't known broken, Xbox only when its quota allowed items this run; 0 after a run that stored nothing and erred). While that's above 0 the job books a one-off run 10 min later (job ids 3 and 4 taking turns, any network, persisted, not if the other one is pending: a running job still counts as pending until it finishes, so with a single id a catch-up run never booked the next one, which the first device day showed: the chain stopped after the first catch-up run). One-off jobs don't move the periodic window, and the chain ends when the fill does. Each catch-up run is a full run with the same caps (60 s, 0.95 MB, PSN 1.1 s apart); sources skip what isn't due, so the extra traffic is mostly the item requests. Journal: `achievement items: N game(s) still to fetch, catch-up run in 10 min`.
- *Forcing from now on:* force the pending catch-up job (3 or 4: `cmd jobscheduler run -f io.github.robhannan.playtracker 3`), never job 1.


**Classifier** (`Story.classify`, pure; no guessing). Per source key, then merged per game:
- *Strong phrases* in the name or description, tier 3 (names the story): complete, finish, beat, clear... "the (main) story", "campaign", "storyline", "story mode"; tier 2: finish/beat the game, "see/roll the credits", complete the final chapter or mission, defeat the final boss, "finish the game on any difficulty". Highest tier wins; several equally strong candidates are ambiguous (`unknown`).
- *Excluded:* tutorial, prologue, training, intro, first chapter/act/mission, "chapter/act 1", side stories, bonus content, epilogue; DLC and expansion wording and any PSN trophy group other than the base game; completionist wording (all, every, each, 100%). *Difficulty-specific* ones (hard, veteran, legendary, insane, nightmare... "on Hard", "Hard mode", "difficulty" not preceded by "any", without dying/damage, speedrun, "in under", NG+) are used only when no any-difficulty candidate exists, and then at LOW confidence (earning one proves a finish, not earning it proves nothing).
- *Variants* ("with / as / using X", co-op, solo) are a variant of one goal: variants of the same goal count once (earliest earned of them), at most MEDIUM, and an unqualified candidate is preferred. This is how a roguelike's "Defeat the final boss as the Knight / the Mage" counts once.
- *Numbered chapters:* "chapter / act / episode / mission N" (digits, roman or words), only when no phrase candidate exists and the sequence is clear (at least 3 distinct numbers, starting at 1 or 2, covering at least 60% of 1..max, max 40); the highest wins at MEDIUM (LOW when the numbering has gaps).
- *Rarity sanity:* a story end commoner than the first-chapter achievements, or rarer than the hardest-difficulty one, lowers the confidence a step; it also breaks a tie only when exactly one tied candidate fits (then at most MEDIUM). It never raises confidence and never decides alone.
- *Confidence:* HIGH (tier 3, unique, rarity not contradicting), MEDIUM (tier 2, a variant, a numbered sequence, a tie broken by rarity), LOW (difficulty-specific only, gaps, a contradicting rarity on a medium). Only HIGH and MEDIUM are meant to count in the UI.
- *No story:* IGDB modes with only Multiplayer / MMO / Battle Royale and none of Single player, Co-operative, Split screen (when an achievement still reads as a story end the result is `unknown`, not a guess); a genre of Sport, Card & Board Game, Music or Quiz/Trivia, or IGDB details without a "normally" time to beat and without a single-player mode, but only when no source key has any candidate. Single player with no time to beat stays `unknown`.
- *Several platforms:* each key is analysed alone; the earliest earned story achievement across keys counts (an unknown time ranks last among earned ones); with none earned, the most confident key shows. A key with no result never overrides one that has.
- *Overrides* (`StoryOverrides`): the latest decision (`observed_at`, then id) naming any key of the game wins over the rules: `story_ach` (that achievement is the story one: earned state from its item, HIGH), `no_story`, `finished` (by hand, optional date), `not_finished`, `reset`. `finished` and `not_finished` keep the rules' achievement when there is one. They are `story` observations (source `manual`), so a backup holds them and a restore returns them; nothing is derived from them, so there is no table to replay: the classifier reads the observations. A `story_ach` naming an item not fetched yet gives `unknown`.

**v2 (2026-12-16): classifier fixes and ending groups.** The first coverage run on the real library (179 games with items) gave story-high 8, story-medium 29, story-low 7, no-story 18, unknown 117; of the 44 story picks about 25 were right. The wrong ones were challenge variants chosen as the end (BioShock Infinite "without purchasing", Half-Life 2 one bullet, LIMBO one sitting, FTL last crewmember, Civ VI "while in a Dark Age", VVVVVV deaths, one RESOGUN ship), "any level/mission" and co-op (Halo 2 "Demon", Halo Wars), unrecognised difficulty names (Mass Effect "Insanity", the Steam "Achieved all other achievements."), counts and multiplayer (Red Faction, TF2 and Halo 3 "World Traveler"), a numbered-mission misfire (AC IV "present day mission 4") and a too-loose "names the story" tier. Changes in `core/ach/Story.kt`:
- *Rejected outright* (not candidates): "any <level|mission|chapter|stage|act|episode|quest|map>" (after removing "any difficulty", which is fine), wording about achievements/trophies/platinum, quantities ("complete 25 ...", "at least", "different", plural missions/levels/maps/matches/rounds, "play a complete game") and multiplayer words (match, online, ranked, versus, pvp...).
- *Tier 3/2 phrases tightened:* the verb and the noun may have at most four plain words between them, none an action verb (kill, destroy, collect, find, capture, steal, earn, defeat), so "kill 50 enemies in the campaign" no longer reads as "finish the campaign"; "final enemy" dropped from the final-boss phrase.
- *Candidate kinds*, strongest first: PLAIN, VARIANT (with/as/using, co-op, solo: ships, characters, karma paths), DIFF (a difficulty or mode; table-driven `LEVELS` plus bare words: insanity, heroic, hardcore, tactician, honour mode, ironman, permadeath, 1999 mode, survivor mode, new game+, crushing, grounded, realistic, deity, immortal ... matched in quotes, after on/in/at, or next to difficulty/mode/setting/level), CHALLENGE (finish plus a constraint: without dying/buying/using..., deaths, one bullet, one sitting, "while using ...", speedrun, in under N). Challenge wins over difficulty over variant when several fit.
- *Numbered chapters:* a clear sequence only: at least 3 consecutive numbers, highest >= 3, at most 20% of 1..max missing (LOW when more than 10% are), and units with a side-track word (present day, side, optional, bonus, extra, co-op, multiplayer, online, survival, challenge, special, training, contract) don't count.
- *Strategy games:* IGDB genre containing "strategy" or "4x" and every story result a tier-2 victory/win phrase gives `unknown` ("victory types, not a story"), not a pick. A campaign phrase still counts.
- *Group model.* `StoryOutcome.Story.members` (new field, default empty; nothing is persisted, so no format change; overrides still pick one achievement and leave `members` empty). The game is finished when ANY member is earned, the date is the earliest earned date among members, `ref` is the earliest earned core member (else earliest earned member, else the first core one). A group forms when (a) several plain top-tier candidates tie ("several endings": rarity may still prune those that look wrong, 2 to 3 endings MEDIUM, 4 to 6 LOW), (b) there are no plain candidates but at least 2 variants (MEDIUM at most), (c) only difficulty-specific completions exist: the ladder is the group, MEDIUM when it has 2 or more members and one is a low rung (easy/normal/casual/medium/any), else LOW. Implied members: whenever a group exists, every variant, difficulty and challenge completion of the key is added (earning "finish on Insanity" or "finish with one bullet" implies finishing, so it only adds true positives); a challenge is never the basis: challenge-only (or one lone variant) stays unknown. Over `Story.MAX_GROUP` (6) members the implied ones are dropped; still over (a roguelike's ten) the key is unknown. Several keys: the earliest earned result across keys, as before.
- *Coverage printout:* groups show as "any of: A, B, C", with a line counting the ending groups.
- *Tests:* one `StoryTest` case per pattern above with the public texts and invented earned flags and dates, plus the 14 known-correct picks as regressions. Not re-measured on real data: run `tools/story-coverage` and read the unknown and low lists.

**v2, second and third real runs (2026-12-16, 188 games with items).** Run 2: story-high 8, medium 36, low 8, no-story 19, unknown 117, 25 ending groups; the first run's failures were gone (Halo 3/ODST/Reach now finished via their difficulty ladders, Big Walk, The Basement Collection, inFAMOUS Second Son, Evil Genius 2, RESOGUN and VVVVVV as groups). New misfires and fixes: Just Cause 2's "Complete story mission N" read as "complete the story" and became a group of 6 (story/campaign no longer count when a noun like mission, chapter, battle or act follows; "story mission N" sequences of 4 or more numbers may have gaps, the highest wins, numbered units never group); SteamWorld Dig "without getting killed" (any "without" is a challenge except without changing/lowering/reducing the difficulty); Total War "Win a campaign battle… outnumbered 10-to-1"; Dragon Age: Origins "origin story" (the start); The Wolf Among Us "Chapter 5 of Episode 1" (chapters inside an episode don't form sequences; it now finds "Completed Episode 5"); Isaac: Rebirth "final secret"; Halo MCC "Complete the LASO campaign playlist" (playlists and skulls are challenge modes); Dragon Age: Inquisition "on at least Hard without lowering the difficulty" (now a difficulty ladder, not a quantity). Run 3, after all of these: story-high 6, medium 33, low 8, no-story 19, unknown 122, 23 ending groups. Spot checks of every story result found no remaining false picks except judgement calls kept on purpose (Mass Effect 2/3 found only through the Insanity completion, low; Halo 2 PC "every level on Normal").

**v3 (2026-12-16): full library and hand pins.** After the item fill finished (356 games, 277 with items): story-high 12, medium 56, low 12, no-story 25, unknown 172, no data 79 (Steam games without achievements 27, Switch 17, PlayStation apps and GDPR-only games 18, older Xbox with totals only 7). Wrong picks and misses, and the fixes in `core/ach/Story.kt`: STEEP "Complete a MOUNTAIN STORY" (an article before story/campaign is one of many, now in `NOT_END`); Miles Morales "Scroll through the feed at the end of the story" (a place, not finishing it: "at the end of" no longer counts); Clair Obscur "Reach the end." (new tier-2 phrase, but not "the end of ALPS game world" or "the end-boss"); A Plague Tale's last chapter only as "Complete all chapters" (exempt from the all/count rules when that is the whole description); "Complete Alan Wake 2" / "Complete FINAL FANTASY VII" / "Completed The Outer Worlds on any difficulty" (the game's own name after a finish verb, bracketed years and trademark signs ignored; "The <name>" only when the game's name has it, so Maquette's chapter "The Maquette" is not the game); Kingdom Hearts III's nine "complete the story" worlds now fall back to the one "Finish the game and view the ending" (a tier with more than `MAX_GROUP` candidates yields to the next); "Complete the Game Records section" is not the game; "memory sequence N" is a numbered unit (AC IV); the hardest-difficulty rarity check only uses completions (Alan Wake 2's "Nightmare Territory: pick up a map" had made its ending look too common). Bastion's NG+ member was a judgement call kept on purpose (finishing in NG+ implies finishing). After: story-high 10, medium 65, low 13, no-story 26, unknown 163.
Endings that no wording reveals (Bloodborne's three, Fallout: New Vegas's four faction quests, Horizon's "Ended the war machine threat", Red Dead 2's chapter 6 mission) need the person: `StoryOverride` gains `also` (an "any of" pick: earning any finishes the game, earliest date wins), and `tools/story-pin FILE.json` posts decisions as `manual` `story` observations through `/v1/restore` (one request, Keychain token, `--dry-run`; the decisions file names games, so it stays out of the repo). Until stage 2 nothing in the report reads them; the coverage tool does.

**Measure.** `tools/story-coverage <play.db>`: reads a pulled database with `node:sqlite` (read-only), writes a JSON input into a private temp dir, runs `StoryCoverageRunTest` through Gradle (needs the sandbox off), prints counts per outcome (story high/medium/low, no-story, unknown, and unknown for lack of data), overall and per source (each source classified alone), one line per game (name, outcome, achievement, earned, date) and the top 3 candidates with reasons for unknown and low games, then deletes the temp files. Terminal only, nothing in the repo. It needs schema v13 (it says so otherwise).

**Tests.** `StoryTest` (a campaign game, chapter-numbered, difficulty trap, tutorial trap, DLC trap, multiplayer-only, roguelike counted once, ties and the rarity tie-break, several platforms, unknown earned time, overrides over the rules, latest-wins replay, export and restore, the coverage report), `AchItemsTest` (Steam, PSN and Xbox parsers on fixtures in `src/test/resources/ach/`, one Xbox fetch per title for dates and items, the shared OpenXBL guard, planner order and re-check, rarity once, request, byte and gap caps, size estimate, schema v13 and the job wiring).

**Stage 2 (UI), built 2026-12-16.** The report now shows and filters the story answer, and a person can set it by hand. Nothing here has run on the SHIELD.
- *Table `story_result`* (schema v14, 4.2): one row per derived game id, precomputed by `StoryResults.recompute` (`core/ach/StoryResults.kt`, pure; the SQLite side is `android/StoryRunner.kt`). State `finished` | `not_finished` | `no_story` | `unknown`, confidence, manual flag, representative achievement name, finish date (ISO UTC, a manual `YYYY-MM-DD`, or null), members JSON (`{"all":bool,"m":[{n,s,e,d}]}`, only for any-of / all-of groups and for a low suggestion) and `why`. Only HIGH and MEDIUM automatic results (and every manual one) are `finished` / `not_finished`; a LOW automatic pick is stored as `unknown`, confidence `low`, its achievement in `ach_name` and `members` (the game page shows it as "a low-confidence guess, not counted"). Not observations, not exported, not touched by derive.
- *Recompute and skip.* Each row carries `sig`, a hash of everything that game's answer depends on: classifier version, name, its keys, per key the `ach_items` row count, earned count and latest `fetched_at` (one `GROUP BY` over `ach_items`, no row data across JNI), the IGDB match in use (id and fetch time) and the latest `story` observation naming one of its keys (a reset included). A call reads games, aliases, the aggregate, IGDB marks, decisions and stored sigs, classifies only games whose sig differs (or have no row), writes once in one transaction, and deletes rows of games that no longer exist. Nothing changed = no classification and no write. Triggers: (a) and (b) `DeriveRunner.runNow` calls `StoryRunner.run` after derive, whether derive rebuilt or skipped, and the hourly job runs it right after the achievement phase, so new items, new play, new IGDB details and decisions that arrive through `/v1/restore` (`tools/story-pin`; derive is requested after any stored write) are all covered by the same call; (c) `POST /v1/story` recomputes that one game right after storing the decision (no time limit, one game). A job-time call stops classifying after `StoryRunner.JOB_BUDGET_MS` (2.5 s wall) and leaves the rest stale for the next call, so the first fill after the upgrade can spread over a few runs without breaking the 5 s CPU budget. Logged as `story: N of M stale game(s) classified ..., ms, cpu ms` (only when something was stale).
- *Measured (JVM on the Mac, `StoryStage2Test.theLibrarySizedRecomputeIsFastEnoughForAJob`, synthetic 350 games / about 20,000 items):* full recompute about 0.9 s, a call with nothing changed about 7 ms (in memory, SQL not included). The SHIELD's cores are several times slower, so expect a few seconds of CPU for the one-time first fill (hence the budget and deferral) and milliseconds to a few hundred ms afterwards (only the games that changed). Not measured on the device.
- *Cards.* A finished game gets a small `Story ✓` chip (`.sty`, role img, aria-label and title "Finished the story on <date>", plus "(set by hand)") on the existing `.gbadge` line beside the achievement badge, so bars stay at the card foot. Nothing for not finished, no story or unknown. Cards carry `data-w` (`f`, `n`, `x`; none = not known) and `data-e` (finish day, London).
- *Game page.* A "Story" section above the achievements: "Finished the story on <date>" / "Not finished yet" / "No story" / "Not known", the ending achievement or the any-of / all-of list with earned marks and dates, and "set by hand" or "from the achievements". Under Advanced (summary now "Advanced: keys, merging and story") a Story block: a multi-select of the game's achievements grouped by source key, an any / all choice when several are picked, and buttons Use as the ending, No story, Not finished, Finished by hand (optional date field) and, only when something is set by hand, Reset to automatic.
- *Route `POST /v1/story`.* Modelled on `POST /v1/art`: bearer token, or the `pt_session` cookie plus same-origin plus `X-CSRF`; Content-Length required, 64 KB limit; JSON body is the payload of a `story` observation (4.2), validated by `StoryOverrides.parseBody` (action, keys of at most 256 characters, `ach` for `story_ach`, at most 8 `also`, `need: "all"`, a real `YYYY-MM-DD` date) else 400 `{"error":…}`. `Db.storeStoryOverride` also requires the game key to exist and every named achievement to belong to one of that game's keys (400 otherwise), stamps the observation after every earlier `story` row (`observed_at` at least one second after the latest), then the game is recomputed. 200 `{"stored":1}`; 401, 403, 411, 413 as for art; 404 where the hook is not wired.
- *Filter and sort.* Games list: filter "Story" (All, Finished, Not finished, No story, Not known) and sort "Story finished" (finish date, newest first by default, games without a date last in both directions); URL hash parameter `w`. Both only appear when some game has a stored result. The Games tracked tile adds "N stories finished" when N is above zero.
- *Tests:* `StoryStage2Test` (states, LOW to unknown, manual wins, any-of earliest and all-of latest dates, skip signature, per-game redo, time budget, library-sized timing, migration shape, the route's auth, CSRF, limits and bad payloads, chip, section, controls, filter and sort attributes, escaping); existing tests updated for schema 14 and the new Advanced summary.
- *Not verified:* anything on the SHIELD (v14 migration at app start, the Journal `story:` lines and real CPU of the first fill, the browser POST on a phone, the multi-select on a touch screen); the real library's results (run `tools/story-coverage` or look at the report after the first fill). Headless Chrome screenshots were checked at 1280 px; a 390 px capture overflowed the window width in headless mode for the whole page, not just the new parts.

**To verify on the SHIELD (not done; ask the user first):** (1) schema v13 at app start; (2) a forced run: Journal lines `steam items`, `steam rarity`, `psn trophy items`, `xbox achievement dates and items`, row counts in `ach_items`; (3) PSN: do the two trophy endpoints accept `npServiceName` as assumed, does the earned answer carry names (then the definitions request could be skipped on refetches), is `trophyEarnedRate` in the definitions, the earned answer or both, are the lists paged (`nextOffset`) at all and is `me` accepted in the user path; does the group id `default` mark the base game; (4) Xbox: `rarity.currentPercentage`, `lockedDescription`, `isSecret` and `progressState` on the One list, `unlocked`/`timeUnlocked` and 1753 dates on the 360 list, whether the 360 list has descriptions; (5) Steam: `name`/`description` with `l=english`, the rarity list's `percent` type; (6) bytes per run with `tools/perf-check` and the real fill time; (7) `tools/story-coverage` on a pulled `play.db`.

### Achievement icons (2026-12-17)

Each achievement's icon address is stored (`ach_items.icon`, and `icon_locked` for Steam's grey variant; schema v15, two nullable columns added by `ALTER TABLE`). Nothing is downloaded: the report's browser loads the image from the platform's CDN, and `ArtUrls.icon` (core/art/Art.kt) validates every address (https, allow-listed host, no credentials or signed query). A re-fetch keeps a stored icon when the new answer has none (`COALESCE`).

**Hosts.** Added to `ArtUrls.IMG_HOSTS` (so the CSP): `psnobj.prod.dl.playstation.net` (PSN trophy icons of PS3/PS4 sets; PS5 sets use `image.api.playstation.com`, already allowed; both are the hosts the community `psn-api` documents for `trophyIconUrl`, not re-measured because that API needs a token) and `image-ssl.xboxlive.com` (Xbox 360, below). Steam: `cdn.akamai.steamstatic.com` was already allowed; the schema's other hosts (`cdn.fastly.steamstatic.com`, `cdn.cloudflare.steamstatic.com`, `steamcdn-a.akamaihd.net`, `media.steampowered.com`) all served the same community-images file on 2026-12-17, so `ArtUrls.icon` maps them to akamai and expands a bare hash to `https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/<appid>/<hash>.jpg`. `image.xboxlive.com` is rewritten to `image-ssl.xboxlive.com`.

**Sources.** PSN: `trophyIconUrl` from the definitions answer already fetched (no extra request). Xbox One and later: the `Icon` entry of `mediaAssets` from the achievements list already fetched. Steam: `GetSchemaForGame/v2` (`name`, `icon`, `icongray`), one request per game, only for games with stored items whose key has no `ic` mark in the `ach:items` state; the mark is set when the schema was read (even if it held none), so each game is asked once. These requests share the Steam per-run cap (10 requests, 220 kB) and come after the item fetch and the rarity lists; at most `ICON_SCHEMA_MAX` = 3 games a run.

**Xbox 360 finding.** The 360 list gives an `imageId`, not a URL. For Fallout: New Vegas (title id 1112737760 = 0x425307E0) `http://image.xboxlive.com/global/t.425307e0/ach/0/<imageId hex>` still answers 200 `image/png` for imageIds 1 to 5 and 0xa (404 for 0, 0x64, 0xc8, 0x3e8: not every id exists). `https://image.xboxlive.com` has no matching TLS certificate (curl error 60), and `images-eds-ssl.xboxlive.com` / `images-eds.xboxlive.com` do not serve that path (404 / no connection), but `https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/<imageId hex>` answers 200 `image/png` with a valid certificate. So 360 achievements get icons: `XboxDates.icon` builds that address from the title id (hex, 8 digits) and the `imageId` (hex); an item with no `imageId` has none. The response field name `imageId` is from OpenXBL's 360 output as described by the task and is not in a real capture here (fixtures are synthetic): check one real 360 answer on the next forced run.

**Backfill.** Existing rows have no icons. Steam: the schema request above (`ICON_SCHEMA_MAX` = 5 games a run; the item states already hold every game, so no re-fetch). PSN and Xbox: no endpoint returns icons alone cheaper than the items fetch (PSN would need only the definitions, 1 request a set instead of 2, but that needs a second code path through the token and paging logic), so `AchItemsPlan.plan` appends, after the real work and the first fill, up to `ICON_REFETCH_MAX` = 4 keys per run whose state is `ok` without `ic`; the normal fetch stores the icons and sets `ic`, so the backfill ends by itself. Its backlog (`AchItemsPlan.iconUnfilled`, counted from the run's reachable candidates) books the 10-minute catch-up runs until it is done (changed 2026-12-17 at the user's request: hourly alone would have taken days); it still only uses slots left after the real work, and a run that stored nothing and erred books none. Cost: PSN 2 requests (plus the token request) per game, Xbox 1 request per title, at most 4 games a run per source, inside the existing caps (PSN item 12, Xbox item 8). Steady state afterwards: zero extra requests, except one schema request for each newly fetched Steam game.

**Display.** `core/report/AchIcon.kt`: a 28 px rounded `<img loading="lazy" decoding="async" alt="" referrerpolicy="no-referrer">`; locked uses Steam's grey file or the icon with `filter:grayscale(1);opacity:.5`; no icon draws an empty dashed box of the same size so rows stay aligned. Shown in the Story section's ending list and on the single "Ending achievement" line (the only per-achievement lists on the game page; the picker is a `<select>` and cannot hold images). Icons are looked up from `ach_items` by source and name when the page is built, so `story_result` and its signature are unchanged.

**Story list by platform.** An ending list with members from more than one platform is grouped: a small heading per platform (the platform chip: Steam, Xbox, PlayStation; the stored member has the source only, so PlayStation is not split into PS4 and PS5 as the achievement cards do), groups with an earned member first (earliest earned first, earned with unknown time after dated ones), the others in the source order Steam, PlayStation, Xbox; alphabetical inside a group, and the platform name after each row is dropped. A single-platform list stays flat with its platform name as before. `StoryView.groups`, tested in `AchIconsTest`.

**Tests.** `AchIconsTest`: URL mapping and rejection, PSN, Steam schema, Xbox One and 360 parsing, the schema request count and limits, the backfill plan for both paths, the migration, rendering (icon, locked, missing) and the grouping.

### WP14 · Part B: SHIELD consumer (2026-12-17)

Per decision 9a the Google credential never reaches the SHIELD: `tools/gpg.ts push` on the Mac fetches and posts the normalised payload, and the SHIELD only stores it. **Not done on purpose: no adb, no install, no push to the SHIELD, no Google request.** Verified by unit tests and the build, then live (below).

**What was built**
- `core/ach/AchGpg.kt` (no `android.*`): `parse(body, now)` → `Parsed(rows, items, totals, games, achievements, skipped)`. Lenient on fields (any may be null; `xp`, `unlocked`, `total` and `rarity` as numbers or numeric strings; times normalised to whole-second UTC), strict on shape (the body must be an object, `games`/`achievements` arrays or absent) and size (> 2000 games or > 20000 achievements: `InvalidObservation`, a 400 with a safe message naming no value).
  - **Key** `('android', <package>)`, the phone sessions' key. The package must look like an Android application id (`[A-Za-z][A-Za-z0-9_]*` segments joined by dots, at least two, ≤ 200 characters so `gpg:<package>:<time>` stays inside `Observation.MAX_KEY` and a backup restores). An achievement without a package takes its game's package through `app_id` **from the same payload** (exactly what `tools/gpg.ts` does itself; not a guess). Anything still without a package is **skipped and counted** (`skipped`, logged and returned), as are achievements with no id or name and duplicates (first wins). On the live data that is 8 of 45 games (the payload has no package for them) and their achievements.
  - **`achievements` row** per game with a package and achievements: earned = the game's `unlocked` (else the number listed), total = `total` when > 0 and ≥ earned (else NULL), completed = total known and earned ≥ total, `last_unlock` = the latest `unlocked_at` of its listed items, `detail_json` `{"xp": sum}` when any XP is given, status ok. A game with total 0/null and nothing unlocked gets no row.
  - **`ach_items`** per unlocked achievement: earned, `earned_at` = `unlocked_at` (NULL when absent), name and description through `AchItems.name`/`desc` (no name: skipped), rarity through `AchItems.percent`, not hidden, no group, icon through `ArtUrls.icon` (allow-listed hosts only; others stored as NULL). Locked achievements are not in the payload, so the game page's per-achievement lists hold only unlocked ones.
  - **Icon hosts** added to `ArtUrls.IMG_HOSTS` (so the CSP): `lh3.googleusercontent.com` (most achievement icons and the games' icons) and `lh3`–`lh6.ggpht.com` (older games' achievement icons). Taken from the user's own raw answer of 2026-12-17 (`data/gpg-raw/`, hosts only were read: 142 icons on lh3.googleusercontent.com, 53/25/46/40 on lh3/lh4/lh5/lh6.ggpht.com, none with a query).
- **Last played → `total` observations.** One per game with a package and a `last_played`: source `android`, platform `android`, kind `total`, title the game's name, `observed_at` the payload's `fetched_at` (else now), payload `{"minutes": null, "last_played": …, "first_played": null}` — **the exact shape Xbox writes for titles without `MinutesPlayed` (decision 7)** — dedupe key `gpg:<package>:<last_played>`, so a daily push with nothing new stores nothing. Derive already handles it: the first one of a series is a lifetime of **unknown** minutes (NULL, never 0); a later one with a newer `last_played` is a marker day (0 minutes, `minutes_known` 0, basis `delta`). It shares the series `android/<package>/android` with the phone's sessions, and `sessions` outranks `delta` on a date, so a day with phone sessions keeps exactly the session minutes; a day the phone sent nothing for (another device, Play Games on PC, before part A) shows "played, time unknown". No minutes and no known play day are ever made from it. A game only Play Games knows is created by it (named from the payload); a game with sessions and a NULL gpg lifetime is not "unknown" (its tracked minutes are known), so it shows its session time without "+ ?".
- **Receiver** `POST /v1/gpg` (`core/ReceiverHttp.kt`, 4.4): full receiver token as a bearer only (the phone token and the report's cookie get 401, checked before the body is read), `Content-Length` required (411, also for `Transfer-Encoding`), ≤ 1 MB (413), parsed in core (400 on a bad payload), stored by the hook (500 `storage failed` on an exception). Answer `{"games":n,"achievements":n,"skipped":n,"stored":n}` (`stored` = new `total` observations). The live payload is about 45 games and 305 achievements, roughly 150 KB.
- **Android** (`Receiver.kt`, `Db.commitGpg`): one transaction (Android nests transactions, so the existing `insertRows`, `commitAch` and `commitAchItems` all join it and roll back together), then a `runs` row (source `gpg`, ok, count = achievements new to the db; a failure records a failed run with the exception's class name only), a Journal line (`gpg: N game(s), M achievement(s) (K new), S skipped, last played T new`; no names or ids), and `DeriveRunner.request` (derive when the totals changed, and always the story results, which pick up new items).
- **Report.** `ReportQueries.loadUnknownDays` takes `android` too, for earned `ach_items` and for `total` last-played times, so Play Games unlocks and last-played days show as "time unknown" evidence in the heatmap (a day with phone sessions already has play and is not listed). Achievements card: "Google Play Games" (`Fmt.achSource`), "N of M", and "· N XP"; sorted after Steam, PlayStation and Xbox. Story: `android` items are candidates like any other (ranked after Xbox; the ending list's heading is the Android chip with "Google Play Games"); since only unlocked achievements are listed, story can recognise an earned ending but never offer an unearned one. "From the platforms" shows the Android card's time as "not reported by Google Play Games" plus its last played. Sources card: "Google Play Games · Last send" (like the phone). The other hard-coded source lists (`Db.sgdbGames`/`igdbGames` rank, `ArtView`/`IgdbView` rank) only order keys for display or matching and are left alone; `AchPhase` plans only steam/psn/xbox, so the `android` rows in `achItemCands` are never fetched.

**Tests (2026-12-17)** `cd android && ./gradlew --console=plain -q testDebugUnitTest assembleDebug` (Bash sandbox off): no output, exit 0, both APKs built. JUnit: `app` 565 tests, 8 skipped (as before), 0 failures (557 before; 8 new in `GpgTest`); `phone` 36, 0 failures. `GpgTest`: the real-shaped fixture (made-up ids, names and addresses) — rows, completed, percent, last unlock, XP, items (whitespace, rarity as a string, http upgraded, a foreign host dropped), package through `app_id`, the totals' exact payload and dedupe key and that they restore; skipping of package-less and malformed packages; shape and size errors; the route (full token 200 with the exact answer, phone token / no token / wrong token / the report's cookie with CSRF all 401 and never reach the store, 411 without a length or with chunked, 413, 400 with the message, 404 when not wired or a GET, 500 when storing fails); derive with phone sessions and gpg totals on one key (30 session minutes kept on the shared day, a marker day where only Play Games knows, nothing double counted, lifetime NULL) and games created from totals alone; the achievements card. `HtmlTest.thePhonesCardShowsItsLastSend` also checks the Google Play Games card.

**Not covered by Mac tests:** `Db.commitGpg` (SQLite on Android; the nested transaction is Android's documented behaviour) and the two `loadUnknownDays` queries (only `'android'` added to their `IN` lists).

**Still to check live (ask the user before touching the SHIELD)**
1. Install the SHIELD build (check `playtracker.steamId` first). 2. On the Mac: `node tools/gpg.ts push --dry-run`, then `node tools/gpg.ts push`; expected answer about `{"games":37,"achievements":…,"skipped":…,"stored":37}` the first time and `"stored":0` on an immediate second push. 3. The SHIELD log line `gpg: …`, Sources "Google Play Games · Last send". 4. Acceptance B: for three games, the game page's "N of M" matches the Play Games app; a game played on the phone shows its sessions and the Google Play Games achievements on one page. 5. Install `tools/gpg.plist` for the daily push.

**Live check (2026-12-17, with the user's OK).** Installed on the SHIELD, then `node tools/gpg.ts push` from the Mac: `{"games":37,"achievements":245,"skipped":68,"stored":37}` (68 = the 8 package-less games and their 60 achievements); an immediate second push `"stored":0`. SHIELD log `gpg: 37 game(s), 245 achievement(s) (245 new), 68 skipped, last played 37 new`; two `gpg` runs rows (245, then 0 new). Every `android` achievements row has a game (no orphan keys). Pokémon TCG Pocket: 21 of 24, 21 items, on the same game as its phone sessions; its six play days all stay `sessions` with their session minutes (no marker day, no double count). Others: Plague Inc. 28/231, Balatro 15/31, Bloons TD 6 12/151, Kingdoms of Pixeland/Paradox 1/33.
- **Gotcha found:** the first install was this branch at schema 16 while the SHIELD already ran `main` at schema 18 (#25, #26), so Android refused to open the db (`Can't downgrade database from version 18 to 16`) and the push answered 500 (the data was untouched). Fixed by merging `main` into the branch before installing. The failure log line now carries the SQLite message (text only, no bound values). **Before installing a branch build, merge `main` first.**

### WP14 · Part B spike: Route B works, Route A dead — decision pending (2026-12-17)

Tested with real tokens.

**Route A (throwaway reads the user's public profile): DEAD.** With the user's player_id `g08463356391705319536` (obtained via Route B below; it is g-prefixed, not the numeric ids seen earlier), the throwaway account's `GET players/<id>`, `.../applications/played` and `.../achievements` all return **404 "player not found"**, although the profile is public. The first-party `v1whitelisted` API only serves the **authenticated** account's own data (`me`); cross-account public reads went through the gateway that Google broke in 2025. No low-risk route exists.

**Route B (user's own-account master token): WORKS, returns everything part B needs.** One-time: an `oauth_token` from `accounts.google.com/EmbeddedSetup` → `android_master_auth` → master token → `PlayGames` first-party API (needs only the master token, no cookies). Results for the user's account (raw saved under `data/gpg-spike/own/`, gitignored):
- **Profile:** gamerTag "Galanex", title, avatar/banner URLs, `lastPlayedApp`, `playerId g08463356391705319536`.
- **45 played games**, each with `applicationId` (Google's game id, e.g. 1043467476867 — NOT the Android package; a mapping to part A's package keys must be worked out when building the source), `lastPlayedTimeMillis` (e.g. 2026-12-17 11:58 = the Pokémon TCGP session from part A), and `unlockedAchievementCount`.
- **305 achievements**, each with `id`, `UNLOCKED` state, `lastUpdatedTimestamp` (the unlock time), `app_id`, `xp`, and a `definition` (name/description/icon).
- **No per-game total playtime** — expected; playtime comes from part A's sessions. Part B supplies achievements, last-played and the game list.

**Implication:** an ongoing feed REQUIRES the user's own-account master token on the SHIELD (Keystore-encrypted). That token ≈ full Google-account access if the SHIELD is compromised; it is revocable from the Google account's device list. No narrower ongoing route was found. The alternative is a one-time import from the snapshot already fetched (no stored token) plus manual refreshes. **Awaiting the user's decision.** The own-account token minted during the spike was not persisted (creds.m holds only the throwaway account); the user should still revoke it from their Google account devices.

### WP14 · Part B spike: Route A tested and blocked (2026-12-17)

Goal: an *ongoing* Play Games achievements feed (Takeout is one-time only). Only a master-token route works ongoing (cookies rotate). Two variants: **A** a throwaway account reading the user's public profile (low blast radius), **B** the user's own-account master token (full Google-account access on the SHIELD).

**Route A spiked with a throwaway Google account (GHunt creds):**
- The first-party read API is **alive**: `GET games/v1whitelisted/players/<id>` and `.../applications/played`, `.../achievements` return proper HTTP (a real `404 player not found` for the empty throwaway account), not the dead gateway.
- But Route A needs the user's **player_id**, and it is **unobtainable**: the Play Games app and web profile never show it (both checked); modern Android hides other apps' logcat and the GMS `GamesContentProviderProxy` needs Google's signature; GHunt's resolver (email/name → player_id via the `playgateway` `GetPage` gRPC) is **dead** — every query returns `grpc-status 14, 502 Bad Gateway` (Google's 2025 profile overhaul). A HAR of the signed-in profile page carried no usable id (SPA; the data RPC's body was empty; the only long numbers were analytics ids that 404'd against the read endpoint). The user's profile is public and "find by email" is on, but the lookup that would use that is the broken gateway.
- Conclusion: **Route A cannot start** without the player_id, and the id only comes from an authenticated call on the user's own account. Cross-account read (throwaway reading the user's public achievements) remains unverified because we never got an id to try.

**Remaining options:** (B) the user generates an own-account master token once on the Mac; `players/me` then returns the id and the full data in one call. Best sequence to minimise risk: use the own-token **once** to fetch the id + a data snapshot (confirming games / last played / achievements / unlock times / icons, and whether per-game playtime is present), then test whether the throwaway token can read `players/<that id>`; if yes, the ongoing SHIELD feed uses the throwaway token (low risk) and the own-token is discarded; if no, the ongoing feed needs the own-account token on the SHIELD (full-account-access risk — the user's call). Everything unofficial here is fragile (the gateway already broke once). Awaiting the user's decision on generating an own-account token.

### WP14 · Part B spike: recon (2026-12-17)

Credential-free stage, done on the Mac. No sign-in, no credential, no device, no write. Public unauthenticated GETs only, ≥ 1.1 s apart. Raw downloads in `data/gpg-spike/` (gitignored, not committed). Tool and capture guide written but **not run against any credential** (we have none yet).

**What was fetched (unauthenticated).**
- `GET https://play.google.com/games/profile` and `/store/myplayactivity` → **302 to `accounts.google.com/ServiceLogin`**. The profile is sign-in only; there is no logged-out public HTML for it, so the achievements markup cannot be read without the user's session.
- `GET https://play.google.com/store/games` → 200, a WIZ/`boq-play` app shell (`PlayStoreUi`, build `boq_playuiserver_20261214.14_p1`). This confirms the web data mechanism, below.
- Its JS bundles from `gstatic.com/_/boq-play/...` (`m=_b,_tp`, `m=appshomeview`): minified, no useful endpoint strings.
- `GET games.googleapis.com/games/v1/players/me` and `www.googleapis.com/games/v1whitelisted/players/me/{applications/played,achievements}` → **401 "Login Required." / UNAUTHENTICATED** (the `v1whitelisted` paths exist and resolve; they just need auth). `$discovery/rest?version=v1whitelisted` → 404 (the internal surface isn't in the public discovery doc).
- Prior-work source read from GitHub raw: GHunt (`mxrch/GHunt`) `ghunt/apis/playgames.py`, `parsers/playgames.py`, `helpers/auth.py`, `knowledge/sig.py` — saved under `data/gpg-spike/prior/`.

**The web data mechanism (route A).** The Play web client fetches data by POSTing to `/_/PlayStoreUi/data/batchexecute?rpcids=<id>&...` with a form field `f.req=[[[ "<rpcid>", "<json payload>", null, "generic" ]]]` plus `at=<SNlM0e>` (an XSRF token present in the page only when signed in). The signed-out `/store/games` page carries its own request set in `AF_dataServiceRequests` (ids `eIpeLd`, `w3QCWb`, … — store listings, not profile data) and inline results in `AF_initDataCallback({key:'ds:N', ..., data:..., sideChannel...})`. **Replaying one of its store rpc ids unauthenticated returned 200 with real data**, so the transport works without login; the **profile/achievements** rpc ids are only emitted on the signed-in `/games/profile` page, which we can't see. Auth for these calls = the signed-in `play.google.com` cookies (`SAPISID`/`__Secure-*PAPISID`) + the page's `at` token + same-origin headers; no API key. **So the exact profile rpc ids and payload shapes must be captured from the user's signed-in browser** (HAR) — that's the one thing the credential-free stage can't produce.

**The first-party API (route B).** GHunt reads any (public) profile through an **undocumented first-party surface**: `GET www.googleapis.com/games/v1whitelisted/players/{id}` (profile), `.../players/{id}/applications/played` (games list, paged, with `lastPlayedTimeMillis`, `formattedLastPlayedTime`, `unlockedAchievementCount`, package name via `marketData.instances[].androidInstance.packageName`), and `POST .../players/{id}/achievements?state=UNLOCKED&returnDefinitions=true&sortOrder=RECENT_FIRST` (unlocked items with `lastUpdatedTimestamp`, plus `definitions[]` giving `name`, `description`, `experiencePoints`, `revealedIconUrl`, `unlockedIconUrl`, `rarityParcent`). `players/me` works in place of an id for the signed-in account. The `achievements` call is a **POST but a list read** (it returns, changes nothing) — it is not one of the forbidden writes. Auth = an OAuth token minted for Google's **own Play Games app** (`com.google.android.play.games`, signing SHA-1 `38918a453d07199354f8b19af05ec6562ced5788`, scopes `games.firstparty` + `googleplay`), obtained from an Android **master token** (`aas_et/…`) via `android.googleapis.com/auth` (the gpsoauth flow). GHunt's Play Games API code is dated Jan 2025; the endpoint shapes may have drifted but the `v1whitelisted` paths still resolve (401, not 404). The per-game **play time** the new profile shows was not found in these three calls (GHunt reads game *stats* — streaks, counts — from a separate `playgateway-pa.googleapis.com` gRPC `GetPage`); whether a minutes-played figure is exposed is unverified and must be checked on real responses.

**Credential options and risks (stated plainly).**
- **(a) Browser cookies** (route A). Lowest blast radius: a Play web session, read-only, revocable by sign-out. But it **rotates/expires** (days–weeks) and Google may challenge it when replayed from the SHIELD's IP → needs periodic re-capture, and it only reaches whatever the web profile itself loads.
- **(b) Android master token** (route B). **Highest risk: it is equivalent to broad access to the entire Google account** (it mints tokens for arbitrary first-party scopes), long-lived until explicitly revoked. In exchange it is stable, documented by community work (GHunt/gpsoauth), and returns the richest, cleanest JSON (names, descriptions, unlock times, icons, counts). If chosen it must live only in the Keystore/Keychain, never logged, and be revocable (Google account → security → third-party/app access).
- **(c) Narrower.** None found so far below a full web session or master token. The official Games API (OAuth consent to *our* own GCP client) returns only the calling game's achievements and can't list the player's games — useless here (already recorded earlier in section 5).

**Prior work.**
- GHunt — `github.com/mxrch/GHunt`, `ghunt/apis/playgames.py` + `helpers/auth.py` (route B, the `v1whitelisted` endpoints and the master-token→app-token exchange). Active project; Play Games module last touched ~Jan 2025.
- gpsoauth — `github.com/simon-weber/gpsoauth` (the master-token exchange GHunt mirrors).
- For route A transport (not profile-specific): `Nelexa/google-play-scraper` and the `logiover` write-up document the `PlayStoreUi/data/batchexecute` pattern and warn rpc ids drift.
- No open project was found that reads a player's **own cross-game** achievements via the web profile; GHunt via route B is the only working precedent.

**Takeout.** Tick **Google Play Games Services** (player data: games, achievements, maybe timestamps), **Google Play Store** (installs, library, orders, Play activity). **My Activity** is no use on this account: its content options list only Drive, Gemini Apps, Gmail and Travel, so no Play activity is recorded there (checked by the user, 2026-12-17). Not yet verified against a real export whether achievement unlock times or any per-game play time/last-played are included — the import is worth it only for the pre-phone **history**, and its exact contents go in Findings once the user runs one.

**Tooling prepared (not run with any credential).**
- `tools/gpg-spike.ts` (Node 26, no deps). Commands: `store cookies|master` (Keychain only, hidden prompt/stdin, never argv/env, never printed); `har <file.har>` (offline — summarises a signed-in HAR into rpc ids/payload shapes, strips headers/cookies/`at`/keys, writes `data/gpg-spike/requests.json`); `web [--rpc …] [--page …]` (route A — loads the signed-in page, lists its `AF_dataServiceRequests`, replays only the named rpc ids, saves raw); `master` (route B — exchanges a one-time `oauth2_4/…` for a master token straight into the Keychain); `api [--achievements]` (route B — master token → Play Games app OAuth token → `players/me`, `applications/played` all pages, and optionally the achievements list; reads only). ≤ 1 req/s, request cap 40, 401/403/429 stop with no retry. Page-parsing regexes verified offline against the saved public store page.
- `tools/gpg-capture.md` — step-by-step for the user: route A (HAR + cookie capture), route B (oauth_token), and the Takeout tick-list; with the HAR-holds-secrets warning and "keep HARs in `data/`".

**Recommendation.** Capture **route A first** (cookies + a HAR of `/games/profile` with one game's achievements opened). If the web profile yields the full games list *and* per-game achievements with names/descriptions/unlock times/icons, build the live `gpg` source on cookies (option a) and accept periodic re-capture. If the web route lacks achievements or proves too fragile from the SHIELD, fall back to **route B** (master token, option b) — only after the user has read the whole-account-access risk and agreed. Either way, Takeout in parallel for the history.

**What the user must provide next (choose A, B done in order):**
1. **Route A:** sign in to `play.google.com/games/profile` in Chrome on the Mac, open one game's achievements, save a **HAR with content** to `data/gpg-profile.har`, then `node tools/gpg-spike.ts har data/gpg-profile.har` and hand back the printed summary (or tell me which rows are games / achievements). Then `node tools/gpg-spike.ts store cookies` with the signed-in `cookie:` header. (`tools/gpg-capture.md` has the clicks.)
2. **Decision:** after seeing route A's output, pick the credential — (a) cookies or (b) master token — recorded in section 7. Only then, if (b), capture the one-time `oauth_token` for `node tools/gpg-spike.ts master`.
3. **Takeout:** request an export with the three products above; point me at the unzipped folder.
No credential is ever pasted into chat; everything goes through the Keychain via the tool.

**Route A result (user, 2026-12-17).** Signed in, `play.google.com/games/profile` shows only settings: gamer name and image, privacy toggles,
game streaks, delete account, help. There are no games, no play time and no achievements on the web, so route A cannot reach the data and the
HAR capture is dropped. What is left is route B (the Play Games app's first-party API with an Android master token), or anything narrower that
static analysis of the Play Store / Play Games APKs finds. The credential decision is the user's (WP14 B2).

### WP14 · Part A: phone app (2026-12-17)

Built `android/phone` (second application module, `io.github.robhannan.playtracker.phone`, minSdk 29, compileSdk/targetSdk 36, Java 17, AGP and Kotlin as `:app`, no libraries; JUnit and `org.json` for tests only) and the SHIELD-side changes for the `android` source and platform. **Not done on purpose (not allowed in this run): no adb, no install, nothing run on the phone or the SHIELD, no request to the SHIELD or any Google service.** Everything below is verified by unit tests and the build only.

**Phone app**
- `core/` (no `android.*` imports; `CoreIsPlainKotlinTest` checks it): `SessionMachine` (the usage events and the session rules), `GameRules`, `PhoneState` (cursor, machine, known games, spool, gaps) and `PhoneRun` (one job run), `Wire` (the POST body), `Send` (the send loop), `PairLink` (the pairing link and the stored pairing).
- `android/`: `PhoneJob` (the JobService; `Runner` does read, spool, save, send; `Http` is `HttpURLConnection`), `Usage` (`UsageStatsManager.queryEvents`, `queryUsageStats`, `PackageManager`), `Storage` (`SecretStore`: AES-256-GCM key `playd-phone` in the Android Keystore encrypting `files/secrets/pairing.enc`, as the SHIELD's `Secrets.kt`; `Store`: state, lists, status; `Log`: `files/log.txt`, last 200 lines), `MainActivity` (the one screen, no layout XML).
- **Job:** id 1, periodic 60 min with 15 min flex, persisted (needs `RECEIVE_BOOT_COMPLETED`). Scheduled whenever the screen opens if it is not already. Id 2 is a one-off run from the screen's "Read and send now". No service, wake lock, alarm or network constraint: events are read offline and the send just fails quietly when the receiver doesn't answer.
- **Screen (A7):** Usage access on or off with a button to the system setting; the receiver (host:port, never the token) and whether `GET /v1/health` answers; sessions waiting (and the oldest); the open session; last send and last run with their notes; whether the hourly job is scheduled; the oldest event the phone holds; gaps; allow and deny lists (package names, invalid entries reported and left out); pairing (paste field, Pair, Forget); the last 30 log lines.

**Decisions**
- **Phone-only token (A6).** The receiver accepts `phone.token` for batches consisting entirely of Android sessions and for Android icon uploads. It grants no access to the report, backup, or user decisions. It can be revoked (`tools/push-secret phone.token` with a new 64-hex value, then pair again) without touching the Mac agent's token or the report links. The receiver token still accepts `android` too (like `mac`).
- **Pairing (A6).** The TV screen has a third button, "Pair Android phone": a QR code (60 s, window marked secure, like the report links) of `playd-pair://pair?h=<private IPv4>&p=8473[&ts=<MagicDNS name>]&t=<phone token>` (`core/report/PhonePair.kt`). Hosts are checked on both sides (RFC 1918 or 100.64/10 IPv4, and a four-label `.ts.net` name as `ReportLink.tailscaleHost`), so no free-form text enters the link and no percent-encoding is needed; a Tailscale name too long for the QR code is dropped rather than failing. The phone's activity handles the `playd-pair` scheme (VIEW, BROWSABLE) and **always asks before saving** ("Pair with this SHIELD? Sessions will be sent to …"), so another app cannot quietly re-point it. If the camera app does not offer to open a custom scheme, the link can be copied from the scanner and pasted into the screen's field (no suggestions or autofill on it; it is cleared at once). The pairing (URLs and token) is one Keystore-encrypted value; the token is only ever put in the `Authorization` header.
- **Events (A2).** As listed in WP14 plus three: `SCREEN_INTERACTIVE` and `KEYGUARD_HIDDEN` end the screen-off and lock-screen "away" (without them a game kept resumed under the lock would never count again), and `DEVICE_STARTUP` closes a session left open by a shutdown that was not recorded (a flat battery) at the last moment it was known to be played. A RESUMED activity also clears both blockers, so a missed SCREEN_ON or KEYGUARD_HIDDEN cannot block every later session.
- **Session rules = WP5's, ported (A3).** Pending away resolved lazily, > 2 min closes at the moment it went away, same game back within 2 min continues, another game closes the first at its away time, < 10 s dropped, shutdown closes now. Android-specific: what is in front is tracked by package **and** activity class, because a game's splash activity stops *after* its main activity resumed; that STOPPED must not end the session. Android has no "app quit" event: closing a game is its activity pausing, which ends the session at the pause once the grace has passed. Nothing is running between job runs, so that is decided by the next event or by the job's run (`SessionMachine.tick(now)`), which also records that a game still in front was played until now (`lastSeen`). Consequence: a session reaches the spool at the first run more than 2 minutes after it ended, and is sent in that same run (normally within the hour).
- **One state file, saved before sending.** `files/phone-state.json` holds the cursor, the machine (with the open session, which can span runs), known games, the spool and gaps, written atomically (temp file + rename). Saving the spool together with the cursor that produced it means a crash can never re-read events whose sessions are already spooled (they would be sent again under new ids and double-counted). Only closed sessions are spooled and sent; entries leave the spool only after a 200 with a `{stored, duplicates}` body (any other answer keeps them and ends the send for that run; no retry loop). `dedupe_key` `android:<random UUID>` per session makes a resend after a lost 200 a harmless duplicate. Spool cap 10,000 sessions (oldest dropped past it; years of play).
- **Sending (A5).** Chunks of 1000 to the first receiver that answers: the LAN address, then the Tailscale name when the pairing had one. 5 s connect, 15 s read timeout. Exact wire text, fixed key order, written by hand (`Wire.batch`): `{"source":"android","kind":"session","observed_at":<end>,"source_game_id":<package>,"title":<label>,"platform":"android","payload":{"start","end"},"dedupe_key":"android:<uuid>"}`, whole-second UTC, strings clipped to 512 without splitting a surrogate pair. The same text is a constant in both modules' tests (`PhoneCoreTest.PHONE_BATCH`, `PhoneAppTest.PHONE_BATCH`). The phone sends only when it has sessions waiting, so the SHIELD's "Last send" moves only with real sends; the phone's screen shows reachability itself.
- **Game detection (A4).** Order: deny list, allow list, built-in non-games (Play Games `com.google.android.play.games`, Play Store `com.android.vending`, the phone app, System UI, Settings) and the phone's home apps (`CATEGORY_HOME` query), Play Games' packages from part B (`GameRules.gpgGames`, empty until part B exists), then the app's own claim (`ApplicationInfo.category == CATEGORY_GAME` or the older `FLAG_IS_GAME`). Labels come from `PackageManager`; every game seen is remembered (`known`) so a game uninstalled before the job ran keeps its session. Package visibility uses `<queries>` for launcher and home intents instead of `QUERY_ALL_PACKAGES`.
- **Gaps.** The oldest event the phone holds is taken from `queryUsageStats(INTERVAL_DAILY, 0, now)` (the smallest `firstTimeStamp` of the daily buckets; events live in the same daily files), looked up only on the first run, when the cursor is more than 2 days old, and on the screen. A cursor older than that is a gap: the open session is closed at its last known time (never at the gap's end or now), the gap is kept (last 20, shown on the screen), logged at once as "events lost: A to B", and `android gap A–B` is appended to the log line of the next send that gets through. No time is ever invented. The proxy itself needs checking on the phone (live step 4).
- **First run** reads back as far as the phone holds events, at most 14 days (1 day if it can't say), so a week or so of play from before the install arrives with the first send. Events are read a day at a time.
- **Cleartext HTTP** is allowed app-wide (`usesCleartextTraffic`): the receiver is plain HTTP on a private address or Tailscale (4.4), and the app talks to nothing else.

**SHIELD changes**
- `Observation.RECEIVER_SOURCES` + `android`; `RESTORE_SOURCES` + `android`, `gpg`. 4.2 and 4.4 updated.
- `phone.token` (generated with the receiver token at service start), `ReceiverLogic.handle(…, phoneToken)`, the pairing QR (`PhonePair`, `MainActivity` "Pair Android phone").
- `Receiver.kt` writes a `runs` row (source `android`, ok, count = stored) for each accepted batch holding `android` observations; the Sources card for it reads "Last send" instead of "Last good run" (`Fmt.source`: "Android phone"; `gpg` is "Google Play Games" for part B). The TV screen's source list shows it the same way.
- Platform `android`: label "Android", colour class `.android` in the shared palette (mint green to distinguish it from both Xbox greens, `#40e6ba` with dark text in dark mode (11.9:1) and `#00765b` with white text in light mode (5.6:1)), in `GameFilter.ORDER` (last), and an icon: Simple Icons 16.41.0 `android` (CC0), path copied unchanged from `https://cdn.jsdelivr.net/npm/simple-icons@16.41.0/icons/android.svg`.
- Android artwork uses SteamGridDB first, then any platform poster on a merged game, then the selected Android IGDB match. When no poster or backdrop is available, Playd uses the cached phone icon. The game page lists the phone's key under "From the platforms" with "Sessions recorded by the phone".

**Tests (2026-12-17)** `cd android && ./gradlew --console=plain -q testDebugUnitTest assembleDebug` (Bash sandbox off): passes, no output; both APKs built. JUnit results: `phone` 36 tests, 0 failures; `app` 551 tests, 0 failures (8 skipped, as before). Phone: `SessionMachineTest` (every case of the Mac agent's `MachineTests` in Android events: 5 min + 1 min away + back + quit is one session, away over 2 min splits at the away time, exactly 2 min continues, quit long after, sleep/screen-off over 2 min ends at screen-off, short lock does not split, game-to-game, through a non-game, shutdown, < 10 s dropped and exactly 10 s kept, no game no session, ids; plus screen off and keyguard as away without a pause, splash-to-main within one game, startup after an unrecorded shutdown, tick, state saved between runs); `PhoneCoreTest` (WP14 acceptance across two job runs with a save between them: one session 0–370 s; first-run window; gap closes at the last known time and is named; day windows and cursor; state round trip; game rules order; list parsing; exact wire text, escaping, clipping, response parsing; send: 200 removes, LAN then Tailscale, failures keep, chunks; pairing link and stored pairing). SHIELD: `PhoneAppTest` (the phone's exact batch through `Observation.parseArray(forReceiver = true)` and `Derive.run`: 6 and 30 minutes, basis `sessions`, platform `android`; the phone token's limits; restore keeps `android` and `gpg`; pairing link and QR), `HtmlTest.thePhonesCardShowsItsLastSend`, and the palette, icon and IGDB tests extended to `android`.

**Still to check live (needs the user's phone and the SHIELD; ask the user before touching either)**
1. Build: `cd android && ./gradlew assembleDebug` (check `playtracker.steamId` is set before installing the SHIELD build). Install the SHIELD app as usual (`adb -s <shield-ip>:5555 install -r app/build/outputs/apk/debug/app-debug.apk`; the Doze allowlist survives `install -r`). Its log on the TV screen shows `phone token generated` once.
2. Phone: install `phone/build/outputs/apk/debug/phone-debug.apk` (with USB or wireless debugging, `adb -s <phone> install -r …`, or by opening the file on the phone). Open Playd phone, tap "Open Usage access settings", turn it on for Playd phone, go back. "Usage access: on".
3. Check that the job is scheduled: the screen says "Hourly job: scheduled" (optional: `adb -s <phone> shell dumpsys jobscheduler | grep -A3 playtracker.phone` shows a persisted periodic job).
4. Note "Oldest event the phone holds" (expected roughly a week to 10 days back on Android 17) and write the real retention here; it is the gap rule's basis. If it shows a date far older than a week, the daily-bucket proxy is wrong and gap detection must use another method.
5. Pair: on the TV open Playd, choose "Pair Android phone", scan the code with the phone's camera. Record whether the camera offers to open the `playd-pair` link in Playd phone; if not, copy the link from the scanner, paste it into "Or paste the pairing link here" and tap Pair. Confirm the dialog shows the SHIELD's address; the screen then says "reachable at <ip>:8473".
6. Acceptance A: on the home Wi-Fi, play a phone game 5 minutes, go to the home screen for 1 minute, go back, then leave the game (home screen or close it from recents). Wait at least 2 minutes, then tap "Read and send now". Expected: the phone's "Last send" reads `sent 1 session(s) to <ip>:8473: stored 1, duplicates 0`; the SHIELD log `receiver: stored 1`; the report shows the game on Android with about 6 minutes and Sources shows "Android phone · Last send". If the game is not picked up, its developer did not declare it a game: add its package name to the allow list (the package is in the Play Store URL `id=`), save, and repeat.
7. Off the home network: turn Wi-Fi off (mobile data on, Tailscale off), play a game for a minute or two, leave it, wait 2 minutes, "Read and send now": the screen shows `send failed: receiver not reachable; 1 session(s) waiting`. Turn Wi-Fi back on and tap "Read and send now" (or wait for the hourly run): the session arrives. If the phone has Tailscale: repeat off Wi-Fi with Tailscale on; the send should go to the `.ts.net` name.
8. Real event shapes: after a session, check the phone's log line (`read N event(s), 1 new session(s)`) and that the session length is right for a game with a splash screen and when the phone is locked mid-game (lock 30 s: one session; lock 5 min: two).
9. After a day: the phone's battery page shows negligible use for Playd phone; on the Mac `tools/perf-check` shows the SHIELD still inside the budget (the receiver now also writes one `runs` row per phone send).

**Open for later**
- Part B (Google Play Games achievements) and the `gpg` source; `GameRules.gpgGames` is the hook for its package list, to be filled from the SHIELD (for example a list the receiver returns to the phone) once part B exists.
- The SHIELD's "Last send" shows only sends that carried sessions; a phone that stopped running is not flagged (WP10's failure notices are still open).

### WP7/WP14 · Exact sessions in the sessions table (2026-12-17)

**The gap.** `sessions` (4.2) was declared in v1 but nothing ever wrote to it (`git log -S "INSERT INTO sessions" --all` found nothing), so the game page's
Sessions list and the report's session data were always empty: the Mac agent's (WP5) and the phone app's (WP14 A) exact start and stop times reached
`play_days` (basis `sessions`) as minutes, and no further.

**What changed**
- `core/derive/Totals.kt`: `TotalsResult.sessions`, one `SessionEntry` per closed session, from the same per-(series, start) map that already gives the
  `sessions` play days, so the two always agree: an open-then-closed pair is one session (the copy with an end wins), a session whose end is before its
  start is dropped and logged (as before), times are written back as whole-second UTC (`Instant.toString`; the fast parser already ignored fractions).
- `core/derive/Derive.kt`: `DeriveResult.sessions: List<SessionRow>` (game id, platform, start, end, basis `exact`), the game id resolved through the
  aliases exactly as `play_days` (merges, splits and name joins apply). Identical rows from two keys of one game are kept once. Sorted by game, platform,
  start, end, so derive stays deterministic.
- `core/derive/SessionSql.kt` (new, no `android.*`): the delete (`DELETE FROM sessions WHERE basis = 'exact'`), the multi-row literal inserts (200 a
  statement, like `play_days`) and the report's select, so the Mac tests run the very statements the app runs.
- `android/Db.kt` `replaceDerived`: in the same transaction as games / aliases / play days / lifetime, deletes the `exact` rows only and inserts the new
  list. **WP8's `inferred` and `unknown_game` rows are not touched.** No other code writes `exact` rows (searched: the only writer of `sessions` is now
  `replaceDerived`; `ReportQueries` only reads). Schema v16: no schema change, `MIGRATION_V16_SQL` forgets the derive signature so the first run after the
  update rebuilds once and the sessions already stored as observations appear without waiting for a new observation.
- `android/ReportQueries.kt`: `loadSessions` uses `SessionSql.REPORT_SELECT` (same text as before). The game page's `sessionCount` and list were already
  right. `DeriveRunner` and the debug bench log the session count.

**Decision: open sessions are skipped, never stored with a NULL end.** This is what `Totals` already does for minutes ("still open: not counted yet"):
an open session becomes a row only when its closed copy arrives (same source key and start), and then it is one row. Storing open rows would leave a
permanent "open" row whenever a sender never sends the close (an agent killed mid-session), with no minutes behind it. The report still tolerates NULL
ends (WP8 may write them).

**For WP8.** WP8's rows must not use basis `exact`, or a rebuild deletes them. Note that derive renumbers game ids on every rebuild; any WP8 row with a
`game_id` (`inferred`) needs re-resolving through `game_aliases` after a rebuild, or should be derived from observations the same way.

**Tests** (`SessionRowsTest`, on the Mac): `deriveEmitsOneExactRowPerClosedSession` (Mac plus phone sessions: an open-then-closed pair gives one row, an
away-split pair two, end before start dropped and logged, a never-closed one absent; rows match the play-day minutes; order of arrival doesn't matter);
`aSessionGetsTheGameItsKeyResolvesTo` (a user merge moves the Mac session to the Steam game); `timesAreNormalisedToWholeSecondUtc`; `quotesAreEscaped`;
`version16OnlyForgetsTheDeriveSignature`; `aRebuildReplacesDerivedRowsAndKeepsWp8Rows`: the app's own `CREATE TABLE sessions` (`Db.SCHEMA_V1`) in a real
SQLite file through the Mac's `sqlite3`, seeded with an `unknown_game` row, an `inferred` row and a stale `exact` row; the phone batch of `PhoneAppTest`
plus the mixed sessions are derived and written twice with `SessionSql`; the stale row is gone, the WP8 rows survive, the exact rows are derive's (no
doubles), and the report's select returns the phone's sessions with their game ids and not the unknown-game row. The version pins in six older tests
moved from 15 to 16.

```
$ cd android && ./gradlew --console=plain -q testDebugUnitTest assembleDebug     # Bash sandbox off
(no output, exit 0)
test results: tests 557, skipped 8 (unchanged, none in SessionRowsTest), failures 0, errors 0; app-debug.apk built
```

**Not verified live (no device used in this run).** On the SHIELD after installing this build: the first derive run (Journal: `derive: … N sessions`)
should list a non-zero session count; `sqlite3 … "SELECT basis, COUNT(*) FROM sessions GROUP BY basis"` should show `exact` rows only for `mac` and
`android`; a Mac game's and a phone game's page should show the Sessions list; the derive write time (`write … ms` in the same line) should stay small
(WP12 budget).

### Android cover fallback (WP14)

IGDB matches Android package names in batches against external game source 15. When that fails, name matching requires an Android release (platform 34). The Pokémon TCGP package uses its full game title for search. A desktop or console namesake alone no longer qualifies. Manual IGDB pins still take priority.

The existing details request includes `cover.image_id`. An optional validated image id is stored separately from the trimmed JSON so the overview can read it without parsing metadata. The browser requests `t_cover_big` from `images.igdb.com`, now in the image allow-list. Version 17 clears only automatic Android IGDB matches and misses and marks existing Android details due for refresh. The next IGDB run can backfill covers under the normal job limits.

Verified the migration on an in-memory database copy. All 356 non-Android matches and a test user pin survived, and SQLite's integrity check passed. The library had three Android games. Desert Golfing had SteamGridDB art, Pokémon TCGP had an abbreviated label, and Mothership Companion shared its launcher label with a different game.

SHIELD verification on 2026-12-17. Ran `:app:testDebugUnitTest :app:assembleDebug` (553 passed, 8 skipped) and installed with `adb install -r`. The receiver returned a healthy response and SQLite reported version 17 with a successful quick check. The IGDB run used seven requests and 9,429 response bytes. Desert Golfing matched by package and kept its SteamGridDB poster. Pokémon Trading Card Game Pocket matched by its full name (IGDB 288324), and both the overview and game page referenced cover `cobiw3`. Mothership Companion remained uncovered and the incorrect shooter match was gone. The first build lacked the local Steam ID. The rebuilt APK included it, and the next sync confirmed Steam succeeded.

### Android app icons (WP14)

The paired phone uses the games already seen by its session tracker and applies the current game rules. After sending sessions it renders up to four pending icons per run. The receiver checks the Android game key, decodes and re-encodes the bounded PNG, then stores it separately from play history. A newly sent session may still be waiting for derive. In that case the phone retries the icon on a later run. Acknowledged icons stay cached until the app changes or the phone pairs again. Updating an already scheduled phone installation renews the hourly job and requests a one-off sync.

The report reads only the package names when selecting images. It requests the actual PNG through the signed-in report session. The existing monogram still appears when no image is available. The Pokémon TCGP package now uses its full catalogue title for both SteamGridDB and IGDB searches.

Verified on the paired phone and SHIELD on 2026-12-17. The phone sent three icons without new sessions. A second run skipped unchanged icons and the update restored the hourly schedule. The signed-in report returned the 144×144 Mothership icon (12,792 bytes) and an anonymous request returned 401. Desert Golfing kept its SteamGridDB cover. After pinning the supplied SteamGridDB game 5445435, Pokémon used that cover ahead of IGDB. Both debug builds installed successfully. `testDebugUnitTest assembleDebug` passed with 592 tests passing and eight skipped.

### Hidden games

The report stores the current source keys of a game when it is hidden. Derive skips their play observations before
grouping games and calculating time, including when later syncs supply more play. The report lists hidden games from
the decisions themselves so they remain restorable even with an empty library. Restoring replays the original history.

### WP9 · Game page: achievements order, trophy pill and one Story header (2026-12-17)

- **Achievements order.** The game page's cards are sorted furthest along first (`AchView.ordered`): the shown per cent, then the exact share earned (the shown figure rounds down, so 199/200 beats 99/100), then more earned, then the old order (Steam, PlayStation, Xbox, Android, list id) so ties stay stable. Steam 22/23, PS4 22/24 and PS5 24/24 now show as PS5, Steam, PS4. The game cards' mark and the header's figures are unchanged.
- **Trophy pill.** A complete list's `100%` pill uses the app's own trophy (`Overview.PERFECT`, `<use href="#perfect">`) instead of the 🏆 emoji. The game page now includes `Overview.marks` (the `#perfect` and `#finished` symbols, defined once) after the platform sprite, as the main report already did.
- **Story section.** One header: "Story" with a subtitle of "finished on 5 Sep 2018", "finished" (no date), "not finished yet", "no story" or "not known" (`StoryView.status`). The separate "Finished the story on ..." line is gone, and with it the "set by hand" and "from the achievements" pills. "Marked finished by hand." and the ending achievement or list stay in the card. The card is left out when it would be empty, for example "not finished" with no ending. The game cards' `Completed` chip still says "(set by hand)" in its tooltip.
- **Tests and sample.** `AchTest.detailPageSortsListsByCompletionHighestFirst`, with updated `AchTest` and `StoryStage2Test` assertions. `AchSampleTest` also writes `game-ach-3.html` (made up: Steam, PS4 and PS5, complete only on PS5, story finished by hand). `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes. Checked in headless Chrome at 390 px, dark, 2x. Headless Chrome on macOS will not make a window narrower than about 500 px, so the page was loaded in a 390 px iframe.

### Custom goals (2026-12-17)

**Why.** Nintendo has no achievements API, and the user wants to track a 100% run of Ocarina of Time (the story, then Pieces of Heart, Gold Skulltulas, Magic Beans, item upgrades, Great Fairy boons, hidden grottos, scarecrow spots, business scrubs, treasure chests and selling every Big Poe soul), in a way that works for later games too.

**Model.** A per-game goal list and progress, stored as user decisions: kind `goal`, source `manual`, dedupe key `goal:<uuid>` (4.2), so a backup holds them and a restore brings them back; derive never reads them and no table or schema change is needed. `Goals.sheet` replays a game's decisions (by `observed_at`, then id): the latest list, with the latest progress per goal id; a cleared list drops its progress. A goal is done when marked done or when its count reaches its total; its time is the one given (`at`), else the decision's, unless it is marked `time_unknown` (shown as "done, date not known"; a story goal done that way finishes the story with no date). Goal ids are slugs of the names, so editing the list keeps a goal's progress as long as its name stays.

**Lists are typed, templates are text.** One goal per line; `Story:` puts a goal in the story group, `/ 100` sets a total, `[icon]` picks an icon (otherwise the words choose one: heart, skull, bean, upgrade, fairy, hole, scarecrow, scrub, chest, poe, event, story, star). `GoalTemplates` holds ready-made lists as that same text; the Ocarina of Time one is offered on a game whose name contains "Ocarina of Time". It has no totals: those depend on the version and are the user's to fill in from Zelda Notes. A new game needs only a typed list (or a template added to `GoalTemplates`), no new code.

**Story and 100%.** A list with a story goal drives the story answer: a new list, or progress on a story goal, also stores a `story` decision (`finished` on the London day of the last story goal, else `not_finished`) when it differs from the decision in force, so the Completed chip, Story filter and finish-date sort work as before. Progress on other goals never touches the story, so a story set by hand stays. The sheet also joins the game's achievement lists as one more row (source `goals`, earned = goals done, total = goals), so the cards' progress mark, the 100% trophy, the Achievements filter and the hero's "N at 100%" count a finished goal list like a finished achievement list. Side effect: a game with goals counts as "has achievements" in the filter.

**Page.** The game page's Goals section (beside achievements) shows the Story and 100% lists with icons, `57/100`-style counts and ✓ with the completion date and time; tapping a goal opens its editor (found, of, done, done at; ticking done fills in now, reaching the total ticks done). When the list has a story goal, the separate Story section is left out (it would repeat it). The header gets a Goals metric, its 100% and Completed seals link to the goals when they come from them, and the More menu has Track/Edit goals. Advanced has the list editor (prefilled with the current list, else the matching template; a template picker; Save, Remove). The 26 px inline SVGs use the shapes and colours of the Zelda Notes area completion and Great Fairy's Fountain references. Story shares the Completed Events diamond. The redrawn markers keep their existing icon names, so saved goals in every game pick up the new artwork.

**Tests.** `GoalsTest`: the template and text format, icons, replay and list edits, clear, the story decision (London day across midnight), the 100% row, body validation, the route's auth and errors, the page with and without goals; `REPORT_GOALS_SAMPLE_DIR` writes a sample page (checked in headless Chrome at 390 px, dark). `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes (598 tests, 9 skipped, after merging main). **Verified on the SHIELD (2026-12-17, 17:08).** The branch (merged with main, schema 18 like the device, Steam id in the build) installed with `adb install -r`; `/v1/health` answered. Through `POST /v1/goals` (bearer token): the Ocarina of Time list (11 goals) on key `nintendo|0400486024DEC000`, then seven progress decisions (five timed, two `time_unknown`), each `{"stored":1}`; the Journal logged `goals: setlist …` and seven `goals: progress …` lines. The game's story was already `not_finished` by hand, so no story decision was added. The live game page shows "7 of 11 done" with the times and "done, date not known", the Goals metric, and no separate Story section. Not checked: the editor's POST from a phone browser (same route and CSRF as `/v1/story`).

### Report: hero last played, day-only sources (2026-12-17)

**Bug.** With Ocarina of Time played on the Switch 2 and Pokémon TCG Pocket on the phone the same day, the banner always showed Pokémon. Ties on the day went by the latest session start, and Nintendo (minutes per game per day) never has sessions, so its candidate had `Instant.MIN` and lost to any phone or Mac session whatever the order of play.

**Decision.** The tie-break is now the latest *moment of play* known that day: for a day with sessions, the latest session end (its start while open); for a day without, `ReportData.seenAt[(game, platform)]`, the latest `observed_at` of a `daily` or `total` observation (not imports) of any of the game's aliases on that platform in the last two weeks (`ReportQueries.loadSeenAt`, one grouped query like `loadReportedLast`). Sources store those rows only when something changed, so it is when new play arrived: at or up to about an hour after it ended (hourly runs, plus Nintendo's own lag). It counts only if seen on that day or the next (play late at night is seen after midnight); otherwise, or never seen, it is `Instant.MIN` as before. A day with sessions ignores `seenAt` (a GPG push of the phone game would otherwise stand in for its real sessions). Tests: `HeroTest.aDayWithoutSessionsTiesByWhenItsPlayWasSeen`, `aSessionsLatestMomentIsItsEnd`; `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes (601 tests, 9 skipped). Not yet checked on the SHIELD.

### WP6 step 5 · Early fetch when a console stops (2026-12-17)

**What.** `tv/play-tracker-tv.js`, a separate service on the TV (not added to input-home; input-home is untouched), and `POST /v1/refresh` on the SHIELD. The watcher follows
`getForegroundAppInfo`, `videooutput/getStatus` and `tvpower/getPowerState` by subscription, the same way as input-home. A console session is its input on screen with a
picture (input-home's picture test). It ends on 8 s without a picture, another input or app, or the TV going to standby or screen off (power state names seen: `Active`, `Screen Saver`). After 2 minutes or more of picture it POSTs the console name.
The SHIELD books job 5 (or 6, while 5 is running) three minutes later, at most one early run every 10 minutes. It is a whole ordinary collect run (all sources, then the enrichment phases, the same caps and
audio deferral), so Xbox and Nintendo, which have no interval of their own, are fetched as a matter of course. For the PS5 the run carries `force_psn` into `PsnSchedule.withForceNext`
in memory, never written to `source_state`, so a run in progress can't overwrite it. It is skipped when the titles were fetched in the last 10 minutes.

**Decisions.** (1) No token. The nudge carries nothing, returns nothing private and changes nothing on any account, so the TV holds no secret. A sender on the LAN can at worst cause one
extra run every 10 minutes, with a PSN titles fetch (about 692 KB) at most every 10 minutes. (2) The consoles come from the TV's own input names, read once at start with `eim/getAllInputStatus` (which doesn't leak, per input-home). On this TV: HDMI 1 `SHIELD`,
HDMI 2 `XBOX` (brand detected), HDMI 3 `PS5` (CEC name `PlayStation 5`), HDMI 4 `Switch2`. `CONSOLES=…` at install overrides them with a fixed map. (3) Not a spool. A nudge is not data, so it is retried in memory for about 15 minutes and then dropped; the hourly job still catches up. The `console_on`
intervals (steps 2 and 3, WP8) are still not built. (4) The 3-minute delay is a guess at how long the consoles take to upload play time after a session. It is not measured yet.

**Tests.** `RefreshTest` (body, delay and cooldown, PSN gap, the route's status codes, no token needed); `node tv/test.js` (console off, a short mode change, input change,
TV off, a short look, no picture yet, the session starting at the first picture, the sender against a local server). `./gradlew --console=plain -q testDebugUnitTest` and `:app:assembleDebug` pass.
**Installed (2026-12-17, 17:28).** SHIELD: the branch build (schema 18 like the device, Steam id set) installed with `adb install -r`, `/v1/health` ok. `POST /v1/refresh`
`{"console":"wii"}` gave 400. `{"console":"ps5"}` gave `run_at` 17:31:14 and the Journal line `refresh: ps5 stopped, early run at 17:31 (PSN forced)`. Job 5 ran at 17:31:15 with
`psn: fetch forced (force_next)` (161 titles, 617 ms CPU), then Nintendo, Xbox, trophies, derive, SteamGridDB and IGDB as in an hourly run. TV: `tv/install.sh` (no `CONSOLES`),
and the log says `started: HDMI 2 xbox, HDMI 3 ps5, HDMI 4 switch`. One node process (about 17 MB RSS) with three `luna-send -i` subscriptions. The TV's power state while idle was
`Screen Saver`, which the first version would have taken as off; fixed before this install. **First real session (17:44).** The Switch was on for 9 minutes and then turned off. The TV log has `switch: no picture after 9 min, asking for a refresh` and `refresh booked for
17:47:00Z`. The SHIELD log has `refresh: switch stopped, early run at 17:47`. The run started at 17:49:15, about 2 minutes late because Android batches the delay alarm. Nintendo answered
`ok, 0 new`: Parental Controls had no new play 5 minutes after the console went off. It is not yet known whether that is upload lag or because the time was spent outside a game.

### Replay: the year in games (2026-12-18)

**What.** `GET /replay` (link "2026 Replay" in the report's nav) shows a year as a story of full-screen slides: intro, time played, games picked up (a poster wall), game of the year (its backdrop and logo), top 5, platforms, month by month (busiest month, favourite weekday, longest streak), biggest day, time of day (only with at least 5 timed sessions), new games, achievements (count, rarest with its icon and rarity, best day), stories finished and lists at 100%, a player type, and a summary card with links to every other year that has data. `core/report/Replay.kt` computes everything from a `ReplayInput` (pure, unit-tested); `ReplayPage.kt` renders it; `ReportQueries.loadReplay` is the SQL (year-bounded `play_days`, exact `sessions`, `ach_items` unlocks, last-played hours from `total` observations, first known play per game, `story_result`, `achievements`).

**Decisions.**
- **All the evidence, honestly labelled.** Live tracking only began on 15 Dec 2026, so a year built from tracked days alone would be nearly empty. A Replay counts play days of every basis, including Sony's data report (`import`, approximate), and days known only from achievements or a reported last-played time (as the heatmap does), which count as days played with no time. The headline hours get a "+" when any play has unknown time or is approximate, a game's time uses the report's "+ ?" (decision 7), and the summary's footnote says how many days came from each kind and when live tracking began. Past years (back to 2019 from Sony's report and unlock dates) have their own Replay.
- **Ranking.** Known minutes, then days played, then unlocks: a game with no known time still ranks by how often it was played.
- **New games.** A game is new when its earliest known play ever (first play day, a platform's first-played date, first unlock) is in the year. A game with play before tracking and no first-played date (Steam lifetimes, Xbox "played") counts as old, so the list errs towards fewer.
- **Player type.** The first rule that fits: Night Owl / Early Bird (≥ 40% of timed session minutes 22:00–04:00 / ≥ 35% 05:00–11:00), Devotee (one game ≥ 45% of the time), Finisher (≥ 3 stories finished or lists completed), Explorer (≥ 8 new games), Weekender (≥ 55% on Saturdays and Sundays), Regular (a 14-day streak), Sampler (no game above a quarter), else the platform Loyalist.
- **Page.** Dark, fixed colours per slide (it does not follow the light scheme: each slide is its own poster). Scroll-snap does the paging without JS; the script adds the progress segments, tap (left third back, the rest forward), arrow/space/Home/End/Escape keys, staggered reveals and count-up numbers, all off under `prefers-reduced-motion`. Images only from the art allow-list (and the phone icon route), `referrerpolicy="no-referrer"`, everything from outside through `Html.esc`.

**Replay artwork.** `brand/playd-replay.svg` uses option 19 (Soft turn), with a rounded replay arrow extending from the controller. Gradle embeds it for the report link, intro, empty year and summary. The platform slide uses the leading platform’s mark, with the same inline sprite for chips and the legend. The rings respect reduced motion. Fixed a duplicate style attribute that hid the platform heading colour. Checked a phone-width mockup of the intro and single-platform PS5 slide, ran `:app:assembleDebug testDebugUnitTest` with sample output (611 passed, 9 skipped), installed on the SHIELD and checked `/v1/health` (OK).

**Other Replay slides.** Inline SVGs in `ReplayArt` show the share of days played, the biggest date, the peak hour's sun or moon and a mark for each player type. Small collections get larger overlapping covers. The remaining slides use Playd marks, highlighted ranks and chart peaks, and a cover strip on the summary. The reveal observer now watches the centre of the deck so even a slide taller than two screens can appear. Motion respects reduced motion. Ran `:app:assembleDebug testDebugUnitTest` with sample output (612 passed, 9 skipped). Scrolled through all 14 sample slides in headless Chrome with reduced motion at 375×650, 320×480, 844×350 and 1280×800. All activated and the measured text and poster boxes stayed within the screen width. Installed on the SHIELD and checked `/v1/health` (OK).

**Reverse scrolling and backgrounds.** On a 390×645 Chrome touch emulation, the sample intro and platforms exceeded the deck by 16 and 42 px. Swiping back entered them at the bottom. Reduced padding, clipped decorations without nested scrolling, disabled scroll anchoring, and guarded tap navigation against drags. Long slides can still scroll. Replaced the corner circles with patterns, including flexible SVG waves above and below the month chart. Checked 14 sample slides in both directions with touch swipes, tap navigation, and chart layout at four viewport sizes. No physical iPhone test. Debug build and tests passed (612 passed, 9 skipped), installed on SHIELD, health OK.

**Mobile toolbar changes.** A Chrome touch test resizing the viewport from 390×645 to 390×780 during an upward swipe reproduced a reversal from slide 10 to 9. Replay now holds slide and artwork heights through the gesture and momentum, then fits the visual viewport after 150 ms of quiet, retaining the slide and any available scroll offset within it. Both forward/back pairs reached 11 and returned to 10. Four changes at rest preserved a 105 px offset within the summary. The monthly chart now uses the fine arcs, teal gradient and gold peak styling in place of the waves. Debug build and tests passed (612 passed, 9 skipped). Installed on SHIELD, health OK. Tested with simulated toolbar changes, not on an iPhone.

**Card download.** The summary header button exports a transparent-corner PNG of the card alone. `ReplayDownload` lays out a copy without the button, then paints the text, SVG marks and artwork on a browser canvas. External covers may lack CORS headers. Only on export, the session-cookie route `GET /replay/cover/<gameId>` streams the stored poster or fallback backdrop from an approved HTTPS host, with redirects disabled and a 5 MiB cap per image. No URLs supplied by the client, no images stored. This is an exception to the browser-only art downloads for an explicit user action. Missing covers use the same monograms as the page. Ran the debug build and unit tests, installed and checked health. Verified the actual PNG download in mobile-sized Chrome against the SHIELD, including all five covers and no controls or other slide content.

**Tests.** `ReplayTest` (ranking and totals, last year ignored, streak, achievement-only days, new games, hour split across boundaries in BST, persona, finished and completed, default year, year parameter, escaping and no outside loads, empty year, the route's auth). `ReplaySampleTest` writes a made-up sample when `REPLAY_SAMPLE_OUT` is set; checked at 390 px. `./gradlew --console=plain -q testDebugUnitTest` passes. **Installed (2026-12-18).** Branch build (schema 18 like the device, Steam id set) installed with `adb install -r`; `/v1/health` ok, `/replay` without the cookie 401. Checked the queries against a temporary read-only database copy covering tracked, imported and achievement-only years. The first install answered `/replay` with an empty response (`receiver request failed: SQLiteException`): the last-played query had a literal `${tag.length}` in its SQL (the hand check above had run a hand-written copy). Fixed and reinstalled the same night. Render time not measured.

### Ratings, favourites and bookmarks on the SHIELD (2026-12-18)

**Why.** They lived in the browser's localStorage, so each phone, Mac browser and Tailscale hostname had its own set, and none of them were in the backup.

**Model.** One user decision per change: kind `pref`, source `manual`, dedupe key `pref:<uuid>` (4.2), stamped after every earlier `pref` decision, so a backup holds them and a restore brings them back; derive never reads them, and there is no table or schema change. `Prefs.current` replays the decisions that name any of a game's current keys (by `observed_at`, then id), and the latest value of each pref wins. After a merge the most recent choice from either game stands; after a split each part keeps the decisions made on its own keys (the page sends its link key, the alphabetically first).

**Route and page.** `POST /v1/prefs` (4.4) has the same auth, CSRF and size limits as `/v1/goals`. The header script is TypeScript, `src/main/ts/game-header.ts` (see 3, Code). The game header renders the stored state (`aria-pressed`), so it shows without JavaScript and is the same in every browser. A click updates the buttons at once, then posts. The filled stars, heart or bookmark are the only confirmation of a save. On failure the buttons go back to their previous state and a short note at the bottom of the screen (a toast) says why; there is no reload. Rating stars turn gold once set. Stars spin in from left to right and spin back out from right to left. Only the last star to fill and the newly selected favourite heart sparkle. Reduced motion disables these effects. The rating has no hover preview. Report pages and Replay suppress the browser tap highlight and limit hover styles to devices that support hover. Keyboard focus stays visible. The "(this browser)" tooltip is gone. **Moving old choices:** when the page loads, a valid localStorage value from the old page (`playd:<pref>:<key>`) is posted once if the SHIELD has never had a decision for that pref of this game (`data-saved` lists the ones it has). It is removed from the browser once the post succeeds, or straight away when the SHIELD already has a decision. So the first browser to open a game page carries its choices over.

**Tests.** `PrefsTest`: body validation and ranges, the observation round trip (not in `Derive.KINDS`), replay order across keys, the route's auth, CSRF and errors, and the header's pressed state and `data-saved`. `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes. In headless Chrome, on every sample game page (no receiver behind `file://`), a star click shows at once, the failed post puts the stars back, and the note says why. **Not yet done:** installing on the SHIELD and saving through a real receiver, and the one-time move of old browser choices.

### Report page scripts in TypeScript (2026-12-18)

**What.** All 12 page scripts (counting the game header) moved from JavaScript in Kotlin strings to `android/app/src/main/ts/`, compiled by `tsc` (section 3, Code). Behaviour is unchanged except as noted. Restructured on the way:
`key`/`post` are shared by the report and the game header (`api.ts`). The games filter no longer borrows the report closure's variables: it finds its own elements and updates the whole list directly. The heatmap's three Kotlin constants
(`cdn`, `pre`, `max`) moved into its JSON. The heatmap keeps the day index of each cell in a `Map` instead of an expando property. The scripts now run in strict mode (every compiled file starts with `"use strict"`).

**Behaviour change (a bug fix).** The games list's "Metadata error: Missing any" filter compared a card's padded list with one space, but an empty list pads to two, so it never filtered anything. It now shows only games with at least one missing link.

**Type errors found.** One. Replay guarded `matchMedia` with `window.matchMedia &&`, which is always true, so the guard was removed.

**Checked.** `./gradlew --console=plain -q testDebugUnitTest assembleDebug` passes. Every sample page the tests can write (report, game pages with goals, art, IGDB and achievements, the Xbox-unknown pages, charts, Replay, and an achievements list) was loaded in headless Chrome
with no script errors. The checks drove the games search, sort, hash and Show all; the week toggle; the heatmap card (links and CDN images); the platform tooltip; the rating, favourite and bookmark saving to and clearing from browser storage; the More menu; the goal editor's fields;
the SteamGridDB id check; the merge selects; the achievements filter; and the Replay slides. Not exercised: Replay's PNG download, and any POST that reaches a receiver.

### WP9 · Installable report (2026-12-18)

**Why.** Vivaldi on the phone offered only "Create shortcut" for the Tailscale address ("This app cannot be installed").

**Two reasons.** (1) No web app manifest: the pages linked only `/favicon.svg`. (2) Not a secure origin: the receiver is plain HTTP (4.4), and Chrome-based browsers install only from HTTPS or localhost. A Tailscale name over HTTP does not count, even though the tunnel is encrypted.

**Done.** (1) only. `GET /manifest.webmanifest` plus 192 and 512 px PNG icons, served with no login like the favicon (4.4). Every page links the manifest through `Favicon.LINK`. The pages' CSP gains `manifest-src 'self'` (`default-src 'none'` would otherwise block the fetch). The icons are `brand/playd-icon.png` scaled with `sips -z` and kept as class-path resources in `src/main/resources/.../core/report/`, so core reads them without `android.*`. The APK carries them (checked with `unzip -l`).

**Not done: HTTPS.** Options considered: a per-phone browser flag ("Insecure origins treated as secure" with the Tailscale origin; README); `tailscale serve` on another always-on tailnet machine, proxying to the SHIELD; or TLS in the receiver with a certificate the phone trusts. `tailscale cert` only issues for the machine it runs on, which leaves something like a Let's Encrypt DNS-challenge certificate renewed every 90 days. The receiver would also have to keep plain HTTP for the Mac agent and the phone. No decision yet.

**Maskable icons (same day).** Installed from Vivaldi, the launcher put the round mark on a white plate. The manifest now also lists `maskable` icons: the mark at 80 % on a full-bleed #5135a4 square (the disc's own colour, so its edge disappears), inside the 40 % safe-zone circle, made with Java ImageIO from `brand/playd-icon.png`. The small Vivaldi badge on the home-screen icon is not ours to remove: Vivaldi installs a pinned shortcut, which Android badges with the browser that made it. Only Chrome builds a real app (WebAPK, no badge), and only if Google's WebAPK service accepts a flagged insecure origin, which is untested.

**On the phone (Pixel, read over adb).** With the flag set to the exact origin (port included), both browsers install. *Vivaldi* makes a pinned shortcut (`ShortcutInfo` of `com.vivaldi.browser`, display mode standalone): it opens in its own window, but records `webapp_icon_adaptive=false` and stores a 117 px copy of the `any` icon, so the launcher puts the round mark on a white plate with a Vivaldi badge. Clearing site data and reinstalling did not change that, so Vivaldi does not use maskable icons for shortcuts. *Chrome* makes a real WebAPK (`org.chromium.webapk.a94b19fa3bfc8d018_v2`, maskable icon, no badge), but its manifest says `startUrl` `http://shield…:8473/` and `scope` `https://shield…:8473/`: Google's minting server upgraded the scope to https. The start URL is then outside the scope, so Chrome opens it in an ordinary tab. Only real HTTPS fixes that; the flag cannot.

**Decision (2026-12-18).** Keep the manifest and the Vivaldi install for now (later the same day: the phone app's report screen, WP14 below, replaces both on the user's phone). There is no other always-on tailnet machine, so `tailscale serve` is out: a proper Chrome app needs HTTPS in the receiver itself, not started.

**Checked.** `ReceiverWebTest`: the manifest's fields and headers, no cookie, the icons are PNGs of the stated sizes, exact paths only, and the pages' CSP allows it. `./gradlew testDebugUnitTest assembleDebug` passes. Not yet tried on the phone: that needs an install on the SHIELD and the flag.

### WP14 · Report screen in the phone app (2026-12-18)

**Why.** The browser routes to an installed report fall short without HTTPS (WP9, "Installable report"): Vivaldi's shortcut keeps a white plate and a badge, and Chrome's WebAPK opens in a tab. There is no always-on machine for `tailscale serve`.

**What.** `ReportActivity` is the phone app's one launcher activity (`singleTask`); the app is labelled **Playd** with the icon below. The status, game lists and pairing screen (`MainActivity`, now "Phone tracking") has no launcher entry since 2026-12-19 (the first version had two icons, which the user found confusing as one app): it opens from the icon's long-press shortcut (`res/xml/shortcuts.xml`), the report screen's pair button, and the `playd-pair` link. Its icon is an adaptive icon: brand purple #5135a4 background, the controller paths of `controller.xml` without the disc at 0.6 scale on the 108 dp canvas (inside the 66 dp safe zone), and the same layer as the themed (monochrome) icon. The screen is a full-screen WebView of the SHIELD's report: JavaScript and DOM storage on (the report's scripts), file and content access off, no JavaScript interface, no multiple windows. Only the report's origin stays in the WebView (`ReportSession.sameOrigin`: scheme, host and port); other http(s) links open in the browser. Back goes back in the page history, then leaves. Coming back after 10 minutes reloads the page. Insets padding keeps it clear of the bars and keyboard (edge to edge is enforced at targetSdk 36). The bar colour follows dark mode with the report's `report_bg` colours.

**Sign-in (2026-12-19, replacing the pasted link).** The first version had the user paste the report link from the TV's QR code, but the Pixel camera only opens a QR link and cannot copy it, and opening it signs in the browser instead. The screen now signs in through the phone's pairing: `POST /v1/report-session` on the SHIELD (`ReceiverLogic.reportSession`) takes the phone token as a bearer and answers the report cookie's value (`sessionValue(receiverToken)`, the same value the report link's 303 sets; the receiver token itself never leaves the SHIELD, so export, restore and the Mac agent's API stay closed to the phone). `core/ReportSession.open` asks the pairing's receivers in order (LAN, then the Tailscale name; 2.5 s connect timeout so the LAN address fails fast away from home); the first that answers decides. The value must be exactly 64 hex characters (so it cannot smuggle cookie attributes) and is set with `CookieManager.setCookie` for that origin with the link's attributes (`Path=/; HttpOnly; SameSite=Lax; Max-Age`), then `/` is loaded. This runs on every opening and on coming back after 10 minutes (reloading the same page when the receiver is the same), so the screen follows the phone between home and away. Nothing is stored but the WebView's cookie; the pasted-link path, `ReportLink` and `files/report-origin.txt` are gone. Not paired: a panel says to pair, with a button to Playd phone. A 401 to the sign-in (pairing refused): "Pair this phone again", logged with the host only. No answer: "Could not reach the SHIELD" with **Try again**. Another status (an older SHIELD app answers 404): the status, with **Try again**. A 401 for the page itself gets one fresh sign-in, then a panel.

**Decision.** A paired phone may open the report. The phone token already sits in the phone app's Keystore-encrypted store on the same device the report would be opened on, so whoever holds it could equally scan the TV's report code; the user chose this over an `http` intent filter for the QR link (which needs fixed hosts and the "open supported links" setting).

**Checked.** `PhoneAppTest.phoneTokenGetsTheReportCookieAndNothingMore` (200 with the derived value and `no-store`, neither token in the body, the value opens `/`; the receiver token, a wrong or missing token, no phone token yet and no receiver token are 401; no route without the report wired in or for GET). `ReportSessionTest` (LAN first, Tailscale when the LAN gets no answer, a refusal or other answer is not passed over, unreachable; bodies with another cookie name, upper-case, short or attribute-carrying values, bad max-age refused; same-origin checks). `:phone:testDebugUnitTest`, `:app:testDebugUnitTest` and `:phone:assembleDebug` pass; phone lint reports only the existing `ProtectedPermissions`. On an emulator (API 33) paired with a stand-in receiver (`10.0.2.2:8473`, fake tokens): one `POST /v1/report-session`, then `GET /` with the cookie and the page shown; with the stand-in stopped, the "Could not reach the SHIELD" panel. The first version's checks (links, Back, dark mode, icons) still hold for the WebView.

**Not done.** The Replay card's PNG download (a blob link) does nothing in the WebView.

### WP9 · Start Playing (2026-12-18)

The report accepts a title before any platform supplies a game key. Decisions travel with the observation backup and stay outside derive. The list shows recent additions first. Manual titles ignore case and repeated whitespace. Picking an IGDB result replaces a matching manual entry and keeps distinct editions separate. Library links use a unique IGDB match first, then a unique title if no known ID conflicts. Playing a game leaves it on the list until manually removed.

Explicit searches share the hourly job’s IGDB token handling and cooldown. The search form requires an IGDB selection. Existing title-only records and additions from game pages remain supported. Only the selected cover identifier is backed up. The browser loads the image from the existing IGDB image host, with initials as fallback.

`./gradlew --console=plain -q :app:testDebugUnitTest :app:assembleDebug` passed (626 passed, 10 skipped). Chrome at 390 and 1100 px sent the expected search, selection, removal and manual title requests with simulated responses. No live IGDB request or SHIELD install.

### WP9 · Manual Start Playing order (2026-12-19)

The shelf is locked by default: a Reorder switch beside + Add (shown for two or more games, off on every load) reveals the handles and enables dragging. Drag a poster with a mouse or drag its handle on a touchscreen. The handle also accepts left and right arrows. Moves use saved page IDs so different editions can move independently. The SHIELD checks membership in the write transaction. Replaying the existing `want` history preserves the order through restore. New games still appear first.

`npm run check` passed. `./gradlew --console=plain -q :app:testDebugUnitTest` ran 681 tests with 11 skipped and no failures. Checked the generated report with simulated responses in Chrome at 390 and 1100 px, including touch and mouse drags, keyboard moves, edge scrolling, Escape and rollback after a failed save.

### WP9 · Unreleased Start Playing games (2026-12-20)

An IGDB pick that isn't out yet gets a purple pill on its poster and a slightly desaturated image. The pill reads "Coming 2027" for a later year, "Coming Mar" for later this year, or "Date TBA" when IGDB has details but no date. It uses the stored `first_release_date`, never an exact day, because IGDB stores a year- or quarter-only date as that period's last day. Before details arrive, the search pick's year decides, and a pick with no year counts as "Date TBA". Plain titles get no pill. The IGDB job refreshes details for unreleased picks weekly instead of every 180 days, so delays show up. No schema change and no new IGDB fields.

### WP9 · Continue Playing and Start Playing

Start Playing retains the existing `want` records. Drop removes a Start Playing selection independently of Continue Playing. Continue Playing includes every played game, finished stories and manual or earned 100% games too (the completion filter was removed 2026-12-23). Known dates sort newest first with session times and observed play as tie-breakers. Undated games follow alphabetically. Dropped games are excluded from the shelf until they are played again: a later play day, or a session or observed play later on the drop's own day (a same-day play known only from daily figures leaves the game dropped). No change to derive or the schema.

The report reuses the titles, links and artwork from Games, capturing the original order before client-side filtering. The summary shows Continue Playing as wide cards with playtime and Start Playing as portrait covers. Continue Playing shows only the ten most recent games, with no count in its heading (2026-12-25); a drop reloads the page, so the next game moves up. The three-dot menus offer Drop. The days-played bar opens the daily breakdown for the selected Monday–Sunday week. Each date with a weekly play row counts once, including play of unknown duration. Import-only dates remain in Activity. Checked in Chrome with simulated responses at 390 and 1030 px, including independent drops and opening search.

Continue Playing reads favourites and ratings from the same SHIELD decisions as the game page. The summary groups decisions by key once and combines keys for each merged game. The shelf script runs before the Games filter so it can look up the original cards by position.

Continue Playing uses SteamGridDB landscape grids (920×430 or 460×215) in a separate artwork role. The hourly job fills missing grids after existing artwork tasks within the same request, byte and time limits. The browser tries the grid, hero and platform header in order before fitting the full cover over blurred side panels. Detail pages retain their hero.

Advanced → Artwork lets you choose a poster, backdrop, logo, calendar icon and Continue Playing thumbnail independently. Games saved to Start Playing before any tracked play offer the first three choices on their detail pages. A selected poster takes precedence over the saved IGDB cover and retains its full-size version for game details.

Authenticated `POST /v1/art-options` accepts `sgdbId` and `role`. Each request fetches up to eight candidates using the hourly job’s filters and rate limits. Selecting one posts `use: "image"`, the role, game ID, keys, image URL, dimensions and optional full poster URL to `/v1/art`. The image field also accepts `auto` to reset that role or `backdrop` for a thumbnail that follows the current backdrop. Manual art observations preserve choices across restores. The latest decision for each key, match and role wins. Older thumbnail observations and the numeric `/v1/thumbnails` request still work.

Continue Playing shows the library’s platform icons beside the total playtime, including multiple platforms for merged games. Both Weekly play tabs now go straight from the dates and total to the expandable days-played bar. Start Playing keeps its poster carousel.

Start Playing posters open the tracked game page when the library match is unique. Otherwise the authenticated game route resolves a Start Playing entry by IGDB id or a stable title identifier for older saves. The page shares the game header, summary, About and Drop controls, with no tracking actions or synthetic play history. The IGDB job includes saved ids in its existing metadata queue without writing platform matches. Dropping the entry makes its saved-only URL return 404.

Saved game pages use the Steam link from IGDB for SteamGridDB matching, falling back to title and release year. The page and hourly sync share the artwork cache and retry limits. The IGDB cover remains available while artwork is missing.

### WP9 · Report: animations (2026-12-19)

The overview, game and achievement pages now have subtle motion. Its styles are in `core/report/Motion.kt` and its script is `src/main/ts/motion.ts`. All of it sits inside `prefers-reduced-motion: no-preference`, so reduced motion keeps the page as it was. Only opacity, transform and clip-path animate. It costs the SHIELD nothing, since the receiver serves the same static page. The Replay page keeps its own animations.

- **Hover and press:** buttons, nav links, the back link and the filter controls fade their colours over 150 ms and scale to 0.97 while pressed. The banner's "Game details ›" arrow nudges right on hover. On a pointer device, a shelf cover zooms 4.5% inside its frame. A lift was rejected because the strip scrolls sideways, so it clips anything taller than its row.
- **Load-in:** the Games tracked bar reveals left to right. The weekly day bars grow up from the baseline (`scaleY`, 0.9 s, 70 ms stagger) each time the breakdown opens, starting 0.25 s in so the section has opened first. A `clip-path` reveal looked like the bars popping in on the phone. Switching weeks regrows the bars at once (`.switched` from overview.ts) and doesn't fade the week section, which flickered.
- **Images:** banners, covers, tile and tooltip icons, backdrops and logos fade in once loaded. The banner also settles from 104% to 100%. `motion.ts` adds `imgfade` to the root, and only then does the CSS hide images without `in`, so the page shows images as before without the script. Load and error events are caught while capturing, which covers images added later (shelves, heatmap tooltips).
- **Disclosures and tooltips:** opened `<details>` content fades down 4 px over 220 ms. Where Chrome can animate `::details-content` to `height: auto` (`interpolate-size`), sections also grow open and shrink closed over 300 ms. The content fades out as it closes, and the summary's open-state margin eases with it, so the content doesn't slide up into the summary. The shelf ⋯ menu scales in from its corner. The heatmap, platform-bar and day-bar tooltips fade in over 140 ms.
- **Week toggle:** the highlight slides between This week and Last week. The two buttons become equal grid columns so the slide needs no measuring, which only works where `:has()` is supported; elsewhere the pressed button keeps its own background.
- **Games filter:** cards that a search or filter brings back fade in (`game-filter.ts`, Web Animations), at most 40 at a time. The first apply on load doesn't animate.
- **Ratings and favourites** already had their own pop and sparkle (`game-header.ts`), so nothing changed there.
- **Not added:** pulsing or looping indicators, a stagger across the heatmap's cells, and any fade on the reload dialog, which keeps its 200 ms delay so fast requests never show a loading state.

Checked in headless Chrome against the `SampleReportTest` pages. The script runs without console errors, and the week toggle's highlight ends on the pressed week with equal widths.

### WP9 · Game page: one play history timeline (2026-12-19)

The game page's Play history and Sessions sections were two long columns of bordered cards that mostly said the same thing twice (a day with one session appeared in both). They are now one timeline in `GamePage.history`.

- **One list:** months, then days, newest first. Only the newest two months start open (`OPEN_MONTHS`, was 6). Each day is a plain divided row: its name, a midnight-to-midnight track and its minutes. The sessions that start that day are listed under it with their times. The separate Sessions section and its "no session times" empty state are gone.
- **The track shows when, not how long:** each session is a block at its clock time, in its platform's colour, with 00/06/12/18/24 labels at the top of each month. An earlier draft drew a bar against the longest day, which nothing explained. A session that runs past midnight is drawn on both days' tracks but listed under the day it started. A day without session times says "no times reported", or "times not listed" when its minutes come from sessions older than the newest `MAX_SESSIONS` (200) loaded.
- **Only the unusual is labelled:** "inferred" (or any basis other than exact), "time unknown", "from total change" and "Sony data report". The common cases ("exact", "from sessions", "daily report") go unsaid. Platform chips under a day appear only when the game has more than one platform. The month summaries keep their old markup, with no bar.
- **Right column:** Activity moved there, followed by a new "When you play" card (`whenYouPlay`). It shows the loaded sessions as bands on a 24-hour strip, a minutes-by-hour chart, and a line giving the busiest hours (contiguous hours of at least 35% of the peak) and the most common start hour. It's left out when there are no sessions.
- `GamePageTest.writeHistorySample` writes a sample page when `REPORT_HISTORY_SAMPLE_OUT` is set. It was checked at desktop and phone widths, in light and dark. Screenshots taken right after load can catch `details[open]>*`'s 220 ms fade from `Motion.kt` and make the open months look dim.

### WP9 · Report toolbar (2026-12-19)

The floating toolbar opens Home, Discover, Library and Settings. Search expands into its own IGDB form even with an empty library (2026-12-21). The authenticated `POST /v1/search` returns collection links and Discover previews in one lookup. Tracked, Played and Start Playing entries match by IGDB id. A tracked game without an IGDB match can also match by title if both sides are unambiguous. The receiver keeps the latest 60 search hits in memory for Played and Not interested actions outside the Discover feeds. The Library tab keeps its local title filter. The selection slides between tabs with the week switch’s timing and changes instantly with reduced motion. Activity stays on Home. Settings opens with source status expanded. Existing source links open it directly. The existing Games fragment also selects the view, so clearing the filters keeps `#games` and filtered links still open the library. Without JavaScript the report stays readable as one page.

Verified with `./gradlew --console=plain -q :app:testDebugUnitTest` in `android` (673 tests) and `git diff --check`. Device layout and keyboard behaviour remain unverified.

### WP9 · Rating prompts above the toolbar (2026-12-20)

The report shows one centred prompt per load. A story completed today or yesterday takes priority and shows the current rating. For an undated manual finish, the time of the decision qualifies the prompt without changing the story date. Next comes the most recently played unrated game with at least 100 hours that is not already a favourite, then the most recently played unrated game over 10 hours. Both use combined platform totals and Continue Playing’s date and session ordering, including games outside that shelf. Games with no known play date cannot establish recency.

The browser remembers each dismissed or answered milestone by stable game link. Ratings and favourites use the existing SHIELD preference endpoint. Failed saves leave the prompt open for retry. Successful saves update Continue Playing and invalidate Discover recommendations.

Verified with `./gradlew --console=plain :app:testDebugUnitTest :app:assembleDebug` in `android` (695 passed, 11 skipped) and `git diff --check`. A temporary jsdom check on a rendered fixture exercised dismissal, priority, retry, both preference writes and shelf badges with a simulated receiver. Device layout remains unverified.

The toolbar prompt and game detail page share the star and heart animations in `preference-controls.ts`. Selection changes immediately, respects reduced motion and rolls back on failure. The heart’s sparkles centre on the icon beside the label. Verified with `:app:testDebugUnitTest :app:assembleDebug` and eight temporary jsdom checks with mocked animation calls, covering rating changes in both directions, unchanged ratings, favourites, reduced motion and save failures.

### WP9 · Discover

The Discover hero is a carousel like the library spotlight (2026-12-22). It shows the leading game of each category in a fixed order: Top pick for you, Trending now, New release, Coming soon, Hidden gem and From developers you love. Each game appears once, and a category whose candidates are all taken is skipped. Without any category the best-ranked game is a single Featured game slide with no controls. The opening slide stays off the shelves as before. The other slides keep their shelf places. Swipe, dots and arrow keys use the same TypeScript carousel as the library. All slides share one grid cell, so the banner keeps a steady height. A Discover reload keeps the visible slide index. Verified with `:app:testDebugUnitTest :app:assembleDebug`.

Games uses compact coloured platform marks in both layouts. The 27 generation-specific library marks are traced from the local picker artwork. The report includes only the extra symbols needed for saved games. The four Xbox generations have distinct marks, with 4 px between the icon and any generation label. Undated cards omit the date and retain the tracked breakdown. Manual and tracked detail headers share the local monochrome logos. The manual button opens the picker and the tracked link opens the platform breakdown. Verified with `:app:testDebugUnitTest :app:assembleDebug` on Java 17 (707 passed, 11 skipped).

The picker groups consoles by brand in first-release order, with separate Computers and Mobile groups. Suggested releases and saved choices share one grid without headings. Show all platforms sits below the pills and reveals the brand headings with the full list. Saved badges follow the same order. Verified grouping and selection at 320, 390 and 412 px and checked both pickers on the SHIELD (689 tests passed, 9 skipped).

The platform picker uses multi-select pills with a highlighted pressed state and [locally served logos](PLATFORM-LOGOS.md). Touch and keyboard checks covered both themes at 320, 390 and 412 px. The sample-enabled Java 17 build passed 688 tests with 9 skipped. Verified all 29 new SVGs byte for byte on the SHIELD and checked all 34 buttons in Discover and on a saved Played game.

Played platform selection includes all 34 named IGDB platforms and three local choices. The manual observation reserves negative IDs for Steam (-1), Steam Deck (-2) and Xbox PC (-3). Generic Xbox (-4) remains readable for saved entries and backups. Only specific Xbox generations can be selected and all match the Xbox filter. These map to existing Games filters and stay out of IGDB requests. PC releases suggest related tracking choices without implying storefront availability or Deck compatibility. The picker, saved labels and Discover use monochrome logos in both themes. 35 of the 37 choices show wordmarks. Only Linux and Xbox PC use separate text labels. The original PlayStation pill pairs the shared PS symbol with the supplied PlayStation wordmark. The N64 pill uses the horizontal Nintendo 64 wordmark beside the N. Xbox Series X|S uses the supplied horizontal PNG with the full accessible name. Verified backup round trips, touch submissions at 320, 390 and 412 px and all 37 choices in both SHIELD pickers. The picker prioritises known releases and saved choices, including consoles outside the tracked library. The detail page edits the active Played entry even after the catalogue changes. Games shows icons and filters for the selected platforms. Xbox generations also match the Xbox family filter. Manual PC stays distinct from Steam and Xbox PC. These labels never create tracked totals, dates or platform activity.

Verified with `:app:testDebugUnitTest :app:assembleDebug` and sample generation on Java 17 (687 passed, 9 skipped). Simulated touch tests covered selection, cancellation, editing, clearing and filtering on sample reports at 320, 390, 412 and 820 px. Verified the installed APK, health, release suggestions on a saved game, Discover controls and rejection of an invalid platform on the SHIELD.

Search and Discover previews give Add to Start Playing and Played equal space. Played saves immediately and opens the game page after a successful write. Set platform remains available on that page.

Manually played games can be marked completed with an optional finish date, edited or undone. The completion card opens the date field on Add date and shows the saved date with editing and undo behind Edit. Checked the card at 320, 412, 720 and 1100 px and simulated four touch submissions against a mock receiver. The sample-enabled test run passed (685 passed, 9 skipped). The updated card was verified on the SHIELD. The latest story decision on the Played key supplies the detail page, Games badge, filter, sort and Home count. An exact IGDB match carries the finish into the platform story calculation with its original timestamp. No playtime or 100% trophy is inferred. Verified with `:app:testDebugUnitTest :app:assembleDebug` on Java 17 (683 passed, 11 skipped). The installed SHIELD build passed its health check and a signed-in historical game page showed the completion action and optional date alongside the rating and favourite controls.

Played in game details records a manual observation by IGDB id and title, included in backups. Discover excludes these ids before ranking and lists them separately from Not interested. Unmark works after the game leaves the catalogue. The decision time is never used as a play date. It creates no tracked time, platform or Start Playing entry. Games includes these titles as searchable cards with unknown time, after tracked entries. A matching tracked IGDB id takes precedence, with a title fallback for unmatched platform games. The next visit to Games reloads the report after marking or unmarking a title. Historical titles link to `/game/played%7C<igdbId>`. Ratings and favourites use the active Played key and the existing pref observations. Discover uses cached IGDB details for these choices. An exact IGDB match also includes these decisions when reading platform preferences. Verified the stars and heart on the SHIELD, and set and clear actions against a mock receiver (681 app tests passed, 11 skipped). The receiver checks active marks before fetching IGDB details. Verified on the SHIELD after installation with a signed-in request following a historical card link (HTTP 200, correct title, Played status and About content). Verified with `./gradlew --console=plain -q :app:testDebugUnitTest -Pkotlin.incremental=false` on Java 17 (680 passed, 11 skipped).

The compass between Home and Games loads Discover on demand. The hourly IGDB phase uses its existing lock, token, backoff and remaining request, time and byte budgets after library work. It refreshes once per UTC day, resuming unfinished batches on later runs. The SQLite source_state rows discover and discover_date hold the catalogue and completion date. No image bytes are stored. IGDB visit ranks are kept for up to 32 days. Changes compare the current top 100 with the snapshot exactly 7 or 30 days earlier. New means outside the earlier top 100.

The catalogue uses first-release windows and the library's platforms, then displays the earliest known release on a matching platform when available. Recommendations use local ratings and favourites across merged keys. IGDB receives platform ids, related game ids and studio names. Saved, played, hidden and dismissed titles are excluded. Not interested is reversible in Discover and stored separately in discover_hidden on the SHIELD. This local preference is outside observation backups. Start Playing uses the existing want observation.

Discover no longer lists games marked played: they stay excluded from the shelves, and a played game is unmarked from its own page (the ••• menu's Remove from played). Not interested is a "Not interested N" row at the foot of Discover. It opens the pick dialog on a `#pick-hidden` template listing the titles with Restore. After a restore the dialog redraws from the refreshed template and moves focus to the next title. It closes with "All games restored." once the list is empty. The old collapsible lists used the Library's 56px section-heading style and read as shelves (2026-12-23). The outlined pill didn't match the rest of the app, so the foot is now the same full-width 56px row as the Library's Hidden games, with a right-pointing chevron because it opens a dialog rather than expanding (2026-12-23). In the dialog the heading and note stay pinned and only the list of titles scrolls.


### WP9 · Add played games in bulk (2026-12-22)

Games no source can trace (pre-360 consoles, discs, handhelds, other people's machines) were addable only one at a time through search. The Library
now has two ways in. A **+** button sits after the list/grid toggle, styled like it. When a Library search finds nothing, "No games match"
offers **+ Add "<search>" as played**, which opens Paste a list with the search as its one line and matches it on any platform straight away.
(The entry first sat under Discover's heading, then as a pill beside the Library heading. Four placements were mocked up and compared on
2026-12-22: the heading pill, the toolbar, a panel after the last game, and the empty search. The toolbar and the empty search were chosen together.)
It opens a dialog with two ways in that share one selection and one Save:

- **Browse a platform.** Pick an IGDB platform (the picker's brand groups without the local Steam/EA/Deck ids; it opens on the first, NES) and page through its games,
  40 at a time, most rated first (`sort total_rating_count desc`, main games, remakes, remasters and ports only, editions and coverless entries left
  out). A name filter (run as typing pauses) searches within the platform instead (IGDB orders a search by relevance). Recognising covers finds far more than remembering
  titles. Ticked games are saved with that platform.
- **Paste a list.** One game a line, with an optional platform and year after a tab, `;` or `|`, in trailing brackets, or after ` - `: `Ico; PS2`,
  `Halo: Combat Evolved (Xbox, 2001)`, `Pikmin - GameCube`. A bracket or dash part counts only when every token in it is a platform alias or a year,
  so `Shenmue (US)` and `Metal Gear Solid 2 - Sons of Liberty` stay whole. Bullets and numbering are dropped, repeats skipped, 200 lines at most; a
  default platform fills lines without one. Lines are matched 5 at a time in one IGDB multiquery (a search within the line's platform plus an open
  search, so two subqueries a line). The library's never-guess rules pick (`IgdbMatch.choose`: exact or near name, narrowed by year, platform, main
  game, dated); an accepted match is pre-ticked, otherwise up to four candidates are shown to tap (one per line). Lines with nothing say No match.

Games already marked Played or matched to a tracked library game show dimmed with a Played / In library badge on the cover and cannot be ticked.

Design pass (same day): the dialog reuses the report's own patterns rather than its first ad-hoc look. The played-platform picker's header, sizes
and Cancel / Save footer; a pill toggle for the two tabs (like the week toggle); the Library's search box and chevron dropdowns (`.fl`). Cards
match the Library's cover grid: no box, a ring and a tick on the cover when chosen, status as a dark badge. Line states are the usual `.pill`s
(Matched, Pick the right game, No match). The count moved into the Save label ("Save 3 games"). The filter runs as you type, after a pause,
instead of a Show button. Save shows the report's loading animation (`#reload`) while it saves and reloads, as every other save does. Save writes one ordinary `played`
observation per new game (`Db.storePlayedMany`, one transaction), with the platform when known, so backups, Games cards, ratings, completion and
artwork treat them like a single Played choice; the page then reloads. Like the other report searches, the receiver asks IGDB only when the person
asks (the IGDB lock, token and backoff of `IgdbPhase.ask`; one request per browse page or per 5 pasted lines); nothing runs in the hourly job.

Completed: a ticked card shows a **Completed** toggle on the foot of its cover, where the Library puts its badges, so it lines up on every card (with the Library's Completed icon; tighter on narrow covers). Save stores the same undated `finished`
story decision as the game page's Completed control, so those games count as completed and show the Completed chip. Only the newest one gets the
"Just completed · How was it?" rating prompt, because the prompt shows one game at a time. The browser's Back button or gesture closes the dialog. Opening it adds a history entry; Back pops it.
After a save, that entry is popped before the reload, so Back afterwards doesn't land on the same page again.

Played-game artwork (same day, after Pokémon Blue showed in the Library carousel with no backdrop). Played games already had SteamGridDB matching
in the hourly job: the shared `start` key by IGDB id, `HISTORICAL` scope, logo and backdrop, at the lowest priority. But three places ignored it.
The carousel built a played game's art from its IGDB cover alone. The game page had no Artwork controls. The Library cards' link-gap check looked
for the SteamGridDB link under the `played` key, so every played game showed as unlinked. Now:
- The report loads played games' SteamGridDB art for all of them in two queries (`Db.savedArtAll`), with the user's image choices applied, as `ReportData.playedArt`.
- The carousel and the game page use it through `PlayedChoice.art`: the IGDB cover stays the poster unless the user picked one; the backdrop and logo come from SteamGridDB.
- A played game's page, like a Start Playing page, has **Advanced: artwork**. It offers the poster, backdrop and logo choosers when the game is matched, and always the "SteamGridDB game" field to set or fix the match by hand. These are the tracked page's controls, for the saved `start` key.
- Opening a played game's page fetches its missing SteamGridDB art (`SgdbPhase.savedArt`, a few requests at most), as Start Playing pages already did.
- The Library card shows a picked poster (`savedPosters`). The link-gap check uses the `start` key.

Merging a game added by hand (same day; Final Fantasy VII added for PS1 should join the tracked 2013 Steam release). "Merge two games by hand"
listed only tracked games: a played entry has no source keys to alias. It now lists games added by hand too, by name like the rest. Merging one
into a tracked game (`POST /v1/resolve` `merge` with a `played` key on one side, handled by `Db.attachPlayed` instead of an alias) folds it in.
It is one transaction of decisions the game page can already make:
- The entry's platforms join the "played on" set of the tracked game's most-played platform, or what that platform shows as by default (Steam as PC). Its time stays combined: "PC + PS1".
- Its rating and favourite carry over when the tracked game has none.
- Its Completed carries over when the tracked game isn't completed. That game's story is then recomputed.
- The entry is marked not played, so the Library shows one game.

There is no Reset for it. The platforms can be changed on the game's page, and the game can be added by hand again. Two hand-added games cannot be
merged with each other.

Details on save (same day; bulk-added games had no release date or genres, so the Library's Release date sort and Genre filter skipped them, until
each page was opened once). Only opening a played game's page fetched its IGDB details at once (`IgdbPhase.savedDetail`); the hourly job also asks
for every played game's details, but about 45 a run and only on its next run, so a fresh bulk add sat without them. Save now fetches the new games'
details before it answers (`IgdbPhase.savedDetails`: ids with no `igdb_meta` row, batches of 50, at most 12 requests, 1.5 MB of decompressed bodies
and 15 s; the IGDB lock, token and backoff as before). 200 games take 8 requests, about 1.3 MB raw (about 300 KB on the wire), behind the save's
loading animation. If IGDB is busy (the job holds the lock), blocked or unconfigured, or the caps cut it short, the hourly job fills the rest as before.
Built and unit-tested (`:core:test testDebugUnitTest :app:assembleDebug`); not yet run on the SHIELD.

Not done: Played entries still carry no date, so bulk-added games never reach Replay or year stats. An optional rough year ("played around 2003")
would be a small payload addition if wanted.

**Later (noted 2026-12-22): fill in a series.** On a played game's page, list the other games in its IGDB franchise or collection (`franchises`,
`collections`, already in the details query) with a one-tap Played each, e.g. GTA III → Vice City, San Andreas. Useful both after a bulk add and
in normal use.

**Verified.** `:app:testDebugUnitTest :app:assembleDebug` on Java 17 (770 passed, 11 skipped; `npm run check` clean). `BulkPlayedTest` covers every
pasted shape, aliases, the line cap, browse and multiquery text, matching (exact pick, platform narrowing, DLC never offered, ambiguous keeps
candidates without a pick), save validation and the card markup (escaping, owned, pre-ticked, per-line groups). `ReceiverWebTest` checks the route's
cookie, CSRF and origin rules. The dialog was checked in headless Chrome on the sample report with stubbed answers at 390 and 1000 px (browse grid,
paste results, selection count). Not yet installed on the SHIELD or run against IGDB.

### WP9 · Primary key of a merged game (2026-12-22)

A merged game took its name from its earliest-seen key, with no way to change it after a hand merge. New `alias` action `primary` (key a): the
game a belongs to takes a's name (platform tag stripped as usual). It changes no grouping and no `how`; the latest primary decision among a game's
keys wins; Reset on a forgets it (Reset also undoes that key's merges); a key with no title is ignored. Game ids are unchanged (still numbered by the
earliest-seen key), and artwork and IGDB keep their own pickers, so "primary" means the name only. The game page's Keys section shows each key's own
title and a "Make primary" button when the keys carry more than one name (`POST /v1/resolve {"action":"primary","a":KEY}`). Tests: `GamesTest`,
`ResolveTest`, `GamePageTest`.

Found while checking a merged Skyrim: story/DLC classification (`StoryRunner.igdbMarks`) and Discover's taste profile picked a merged game's IGDB record
by plain `source, source_game_id` (so `psn` before `steam`), while the game page (`IgdbPick.select`) and the Games list rank Steam, PSN, Xbox, Nintendo.
A PSN + Steam game could show one IGDB record and classify its story and DLC rows from another. All three now share `Db.IGDB_SOURCE_RANK`; the story
signature includes the IGDB id, so affected games recompute on the next run with no version bump.

The merged Skyrim itself (Steam 72850 + Steam 489830 Special Edition + Xbox, merged 2026-12-22) was wrong for another reason: both editions had
Dragonslayer picked as the ending by hand before the merge (72850 at 21:47, earned; 489830 at 22:19, not earned), and a merged game takes only the
latest story decision, so the page said "not finished". Now `StoryOverrides.otherKeyPicks` hands the classifier each other key's own latest plain
pick, and a plain pick also counts an achievement of the same name on another key of the game ("chosen by hand (the same ending on 2 merged keys)").
By name only (PSN trophy ids repeat across games), never for collections, and a later different pick or a Not finished still wins.
`StoryResults.VERSION` 7 → 8 so stored results recompute. Test: `StoryMergeTest`.
### WP9 · Game page edits in dialogs (2026-12-23)

The ••• menu's items jumped to sections inside the closed "Advanced: keys, merging, story and goals" disclosure at the bottom of the page, and in
Chrome they mostly failed. The shared details style animates `::details-content` from zero height, so the fragment jump ran while the target had no
height: "Edit story completion" didn't scroll at all, and "Change artwork" stopped about 2,500 px short. "View source data", the menu's last item,
couldn't be tapped at phone width: `.gamehead` has `isolation:isolate`, so the menu's `z-index` counted only inside the header, and the next
section covered the part of the menu that hangs below it.

Now each edit is its own modal `<dialog class="sheet">` (`game_page.rs` `sheet`): Story completion (the ending picker, story buttons and DLC
campaigns, which pick endings in the same picker), 100% completion, Goals, Game details, Artwork and Linked platforms (keys, merge pills, Split
and Make primary). The Advanced disclosure is gone. The section ids are unchanged, and `game-header.ts` opens the dialog for any link to a
`#id` inside one (menu items, the manual 100% seal, "Change the list" under Goals, "Set it as the ending" on the Story card) and for an address that
ends in one. As in the bulk dialog, opening a dialog adds a history entry, so Back closes it. `report.ts` `send()` pops that entry before it
reloads or navigates after a save, so Back afterwards leaves the page. A tap on the backdrop, Escape or the close button also closes it. Artwork or
IGDB that needs a pick used to open Advanced; it now gets a line in its place with links to the right dialog. Start Playing and played-only pages,
which have no menu, get a "Change artwork" link. `.gamehead` has `z-index:1` so the menu sits above the page. "View source data" stays a jump to
the on-page "From the platforms" section.

Each dialog has a sticky title bar (its name and the close button) that hides the first section's own heading, so content doesn't scroll under
the button. Wording follows the rest of the app ("Completed"): the Story buttons are one row, Completed, Not completed, No story and Automatic
(was "Finished by hand", "Not finished", "No story", "Reset to automatic"), under an optional "Completed on" date. DLC uses the same words and has
its own date field (`#dlcdate`), because it no longer shares a section with the Story date. A date input needs a row (`.stbtns`): in the column
`.stctl` the shared `flex:1 1 200px` turned into a 200 px tall input (seen on a phone, 2026-12-23). Checked in Chrome at 400 and 1200 px on `golden/pages/game-story.html`: every menu item opens its dialog with the
section in view, Back and Escape close it without moving the page, and no script errors. Tests: `game_page.rs` (dialogs, attention line), golden
pages re-blessed.

**Goal rows (same day).** The Goals dialog lost its one-goal-per-line text box (`Story:`, `/ 100`, `[icon]`), which was out of place among the
other controls. Each goal is a row: name, optional total, icon (Automatic or one of `icons::names`), a Story tick and remove; "Add goal" appends one
(at most 40). A template fills the rows (`data-goals` JSON), and "The current list" puts back the rows the page came with. Save sends the `goals`
array that `POST /v1/goals` already took instead of `text`. A row from the saved list sends its id, so renaming a goal now keeps its progress (the
text form made ids from names, so a rename started over). A new row sends no id, and the server makes one from the name as the text form did
(`goals::new_ids`: slug, then `-2`, `-3`… past the ids in use). `text` still parses, for API callers and old pages. The column containers
`.glctl`/`.stctl` now hold their direct inputs and selects at their own height: the shared `flex:1 1 200px` made "Start from" 200 px tall, as it
had the DLC date. The `/ea-signin` page shares the report CSS, so the recorded API suite (`golden/api`) is re-blessed with it (page sizes and hashes
only; no stored data changed). Checked in Chrome at 412 and 1100 px: add, remove, template and "current list" rows, and the body Save sends.

### WP9 · Merge from the game page (2026-12-23)

"Merge two games by hand" moved from the bottom of the report (a collapsed section with two pickers listing the whole library) to the game page's
••• menu: "Merge with another game" opens a dialog (`game_page.rs` `merge_section`) with a live search, since one side is the game whose page it
is. The list loads once when the dialog first opens (`report.ts`, `POST /v1/merge-options`, `report_queries::merge_candidates`), so a game page
doesn't carry the whole library on every visit, and typing filters it in the browser with no further requests: every typed word must appear in
the name, ignoring case and accents, and at most 30 rows show. It holds the same games the report's pickers did (every other tracked game by its
first key, and the games added by hand, marked "Added by hand"). Each row has the game's report tile: a tracked game's tile art, a hand-added game's
picked poster or IGDB cover, else the monogram. The tiles' images are lazy, so only rows that show load one; building the list reads every game's
art once (`load_art`, as the report does) per dialog opening. Tapping a row picks it (Enter picks the first), the button becomes "Merge with
<name>", and Merge sends the same `/v1/resolve` `merge` with this game's first key as `a`; the page reloads on success. The menu item is only on tracked games' pages: a played-only page has no menu, and its game can still be folded in from the tracked
game's page. Linked platforms' hint now points to the menu. The report keeps `details.merge` styling for Hidden games, which shares the class.
Tests: `merge_options` (order, row markup with tile, played marker) and `merge_candidates` (excludes the current game, first key per game); golden pages re-blessed.
Checked in Chrome against a local `playd serve`: merging two tracked games, and a tracked game with one added by hand, reloads the page with the
keys joined.

**Saving from a dialog hung in the phone app (same day).** Merging Fallout 3 into its GOTY edition from the Playd phone app stored the merge, but the
saving overlay never went away. Inspected over wireless debugging (the app's WebView, Chrome 159): the dialog had closed and its history entry was
gone, the `popstate` listener had fired, yet the page had not reloaded. A probe on the same page confirmed it: in this WebView a
`location.reload()` called inside a `popstate` handler is ignored, and the same call from a `setTimeout` right after the event reloads. Desktop
Chrome reloads either way, which is why the dialogs work in browsers. This hit every game page dialog's save in the app (story, goals, artwork,
linked platforms), not just merging. `report.ts` `send()` now leaves from a `setTimeout(…, 0)` after `popstate`, with a 1 s timer in case
`popstate` never comes.

### WP9 · Remove a played game from its page (2026-12-23)

A game marked played by hand could only be unmarked from Discover's collapsed "Played" list, at the bottom of that page. A played-only page
now has **Remove from played** beside "Change artwork" at the bottom (`game_page.rs`, a `button.link` styled as the link next to it). A tap
turns it into "Remove from played? Remove · Cancel" on the page; on Remove, `game-header.ts` sends the request Discover's Unmark sends (`POST /v1/discover {unplay: <igdb id>}`, which stores a
`played:false` row) and goes to `/`. Nothing is deleted: the page's rating, favourite and completion stay stored but stop counting while the
game isn't marked played, and come back if it is marked again. Start Playing pages, which share that row, don't get the link.
The first version asked with `confirm()`, and in the phone app the link did nothing: `ReportActivity`'s WebView has no `WebChromeClient`, and
without one a WebView answers `confirm()` with false and shows nothing. The goals editor's "Remove the goals and their progress?" and Share's
`window.prompt` fallback had the same problem in the app, so `ReportActivity` now has a `WebChromeClient` (`Chrome`) that shows `alert`,
`confirm` and `prompt` as platform `AlertDialog`s (back or a tap outside counts as Cancel). The played link keeps its on-page question,
which needs no phone app update.

### WP9 · Played game page: the tracked toolbar (2026-12-23)

A played-only page now has the same pill toolbar as a tracked game, under its platform button (`game_header.rs`): **Story completion**
(a link to the story card, in the place of Play history), **Bookmark**, **Watch trailer** (when IGDB has one) and **•••**. The menu holds
**Change artwork** and **Remove from played**, both moved from the links at the bottom of the page, which played pages no longer have
(Start Playing pages keep their "Change artwork" link). Remove keeps the on-page question from the entry above, now inside the menu
("Remove? Remove · Cancel"). The bookmark is stored under the page's `played|<igdb id>` key like its rating and favourite, so it also
counts for library games matched to the same IGDB id, and `attach_played` (merging a played entry into a tracked game) now carries it over
along with the rating and favourite.

### EA app source (2026-12-21)

**What it reads.** The EA app's own GraphQL API at `service-aggregation-layer.juno.ea.com` (unofficial, read-only queries; shapes taken from
[Trophy Locker's EA provider](https://github.com/Adam-Dickinson/Trophy-Locker/blob/main/docs/PROVIDERS.md), which has run them against real accounts).
`core/sources/EaSource.kt` (no `android.*`, tested on the Mac): each run trades the stored cookies for an access token at
`accounts.ea.com/connect/auth?client_id=ORIGIN_JS_SDK&...&prompt=none` (held in memory for that run only), fetches the owned PC library
(`ownedGameProducts`, EA storefront, base games only) once a day and on the first run, and every run asks `recentGames(gameSlugs:[...])` for
`totalPlayTimeSeconds` and `lastSessionEndDate`, 40 slugs a request, one request a second. Each game whose lifetime minutes grew becomes one
`total` observation on platform `ea` (source game id: the EA game slug; dedupe `ea:<slug>:<minutes>`), so derive turns the increases into play days as it does for Steam. The first
run brings in lifetime totals with their last-played dates. Placeholder last-played dates (before 2000) are treated as unknown; a game with no time and no
real last session emits nothing.

**Double counting with Steam.** EA's playtime is per game slug and counts every launch through the EA app, including copies bought on Steam
(which also start the EA app). The library query also asks for games owned through Steam (`STEAM`, `STEAM_VAULT`, `STEAM_SUBSCRIPTION`) and
leaves those slugs out, so Steam alone reports them. Xbox Game Pass PC (`XGP_VAULT`) and Epic copies are not asked for either.

**Sign-in from the report (2026-12-21, the user's choice).** Settings has an Accounts card for EA: "not signed in" (no `ea` run yet), "needs a
new sign-in" (the last run failed with `EA needs a new sign-in` or `ea.session not set`) or "signed in", with a button to `GET /ea-signin`. A web page
cannot read EA's sign-in cookies (another site's, and HttpOnly), so the sign-in itself happens in the phone app: its report screen catches that
link and opens `EaSignInActivity`, which runs in its own process (`:ea`) with its own WebView data directory, starts from an empty cookie store,
shows EA's sign-in page (https only), and when EA redirects to www.ea.com reads the three cookies through `CookieManager` (HttpOnly included),
wipes the store and posts them with the phone token to `POST /v1/ea-session`. The SHIELD checks them with EA before storing (`EaSignIn.accept`),
records a good `ea` run so Settings shows "signed in" on reload, and books the 10-minute catch-up run for the first import. Nothing stays on the phone;
its log line holds only the outcome. On the LAN the cookies cross the home network in plain HTTP, as the report session cookie and the phone token
already do; over Tailscale they are encrypted. A collect run that read the old jar only saves its rotation when the stored jar is still the one it read,
so it cannot overwrite a sign-in that arrived meanwhile. The Mac tool stays as a fallback.

**Sign-in from the Mac.** `swift tools/auth-ea.swift` opens a WebKit window with a private, in-memory cookie store, reads the `sid`, `remid` and `_nx_mpcid`
cookies after sign-in, checks them once with the same token call, and stores them in the Keychain (`ea.session`) and pushes them through
`tools/push-secret` (stdin). EA can rotate `remid` on use, so the source applies any `Set-Cookie` for these three from the token reply
(ignoring deletions) and saves the new jar to the Keystore store before its first GraphQL call. The Mac copy goes stale after that; it is only a
starting point. A refused or redirected token call, a 401 or an `UNAUTHENTICATED` GraphQL error gives the run error
`EA needs a new sign-in`, with the fix (sign in again from Settings in the phone app, or the Mac tool) shown in the report. Errors carry only a status or exception class, never a URL, header or body.

**Report.** Platform `ea` is labelled "PC (EA)", maps to IGDB platform 6 and has its own filter. Its colour (added 2026-12-21, missed at first) is magenta, `#ff86d6` on dark and `#a3237f` on light (8.7:1 and 6.8:1 with the chip text), also on the Replay slides; EA's own red would have sat between the two Nintendo reds. `HeroTest` now checks every platform id has a colour in both themes and in Replay. The manual Played picker
gained an "EA app" choice (local id -5, like Xbox PC -3) so every tracked platform stays choosable. Source name "EA app" on the status page. The picker and the game page's Played line show EA's own badge and lettering (`platforms/ea.svg`, public domain on Wikimedia Commons, listed in `docs/PLATFORM-LOGOS.md`) instead of the Windows mark with a text label. The small coloured chips and icons (`PlatformIcons`) use the badge alone, the circle with the EA letters cut out, so it takes the platform colour like the other marks.

**Enabled only when signed in.** `Sources.enabled` adds the EA source only when `ea.session` is in the Keystore store, so nothing changes for a
SHIELD without it.

**Budget.** Per hourly run: 2 requests plus one per 40 games (about 2 to 4 KB each), plus the library once a day; well inside the network and time budget.
Not yet measured on the SHIELD.

**Verified.** `:app:testDebugUnitTest :app:assembleDebug` on Java 17 (725 tests, 11 skipped; `EaSourceTest` covers library filtering, Steam
exclusion, placeholder dates, cookie header checks, rotation, the daily library cache, 40-slug batching and every error path with secrets kept out
of messages). `swiftc -typecheck tools/auth-ea.swift` passes. Not yet run against a real EA account or installed on the SHIELD.
With the phone sign-in: `:app:testDebugUnitTest :app:assembleDebug :phone:testDebugUnitTest :phone:assembleDebug` (app 730 tests, 11 skipped; phone 43).
`EaSignInTest` (app) covers the body checks, the check with EA and its rotation, the route's phone-token-only auth, size limits and status codes with
the cookies never in an answer, the browser help page and the Accounts card states; `EaSignInTest` (phone) covers which links open the screen, when
the sign-in counts as finished, cookie picking and the receiver outcomes. The sign-in screen itself is not yet tried on a phone.

**Not done.** EA achievements (`achievements.gameservices.ea.com`, needs the persona id) are left for later.

**Year tags (2026-12-21).** The EA app names its original releases with their year ("Mass Effect 2 (2010)", "Mass Effect (2007)") to set them
apart from remasters, which kept them from merging by name with the same games from Xbox and elsewhere. `Games.matchName` drops a trailing
`(19xx)`/`(20xx)` from EA names before `normalise`, for EA keys only: on Steam a year tag is what separates a remake from the original
("DOOM (1993)" against "DOOM"). The display name stays the earlier member's; an EA-only game keeps its tag. Derive re-resolves every run, so the
merge happens on the first run after install. `GamesTest.eaYearTagsMergeWithTheSameGameElsewhere` covers it, including Legendary Edition staying apart.

**Attention badge (2026-12-21).** The ⚠️ emoji in a tile's corner (SteamGridDB or IGDB needs a pick) is now an inline SVG question mark ("this needs your answer"; two stacked cover frames were tried first and read as "copy", so the user
picked the question mark from three mock-ups on 2026-12-21) on a dark disc in the same `#161321eb` as the poster pills, ringed and drawn in the sync dot's warning orange. Insets grew
from 1px to 3px on small tiles, 8px on Library covers (level with the achievement pill) and 10px on the game page poster.

### Settings: Accounts and keys (2026-12-21)

**What.** Settings' "Accounts" became "Accounts and keys": besides the EA card, one card per integration (Steam, PlayStation, Xbox, Nintendo, IGDB,
SteamGridDB, Tailscale) with a status pill (not set, saved, working, or needs attention with the last run's error, from that source's `runs`) and a
form. Saving goes to `POST /v1/setup` with the page's cookie and CSRF value, as every report write does; only the fields that changed are sent.
The keys are the ones `tools/push-secret` uses, so both ways keep working.

**Prefill (the user's choice).** Plain values are filled in whole: the SteamID64, the IGDB (Twitch) client ID and the Tailscale name. Secrets are never
put in the page: the field is empty with the placeholder "Saved ••••" plus the **last four characters** (only dots for a value under 16 characters),
so the user can tell which key is stored; an empty field keeps it. The save answer carries the same mask. This relaxes "never print a secret" for the
last four characters only, on the user's decision (2026-12-21); the whole value still never leaves the SHIELD. Who may save: any signed-in report
(the user's choice), the same rule as ratings and goals.

**Checks.** Each field has its own shape (`Setup.INTEGRATIONS`): SteamID64 `7656119` plus 10 digits, Steam key 32 hex, NPSSO 64 letters and
digits, Twitch id and secret 20 to 64 letters and digits, SteamGridDB key 16 to 128 letters and digits, the Tailscale name by
`ReportLink.tailscaleHost`, the OpenXBL key 8 to 512 printable characters without spaces. Errors name the shape, never the value. Only these keys
can be written: the receiver, phone, PSN refresh, IGDB and EA tokens cannot.

**Side effects.** A new NPSSO removes `psn.refresh` (otherwise the old account's refresh token would keep being used); a new IGDB id or secret
removes the IGDB token so the next phase fetches one with the new application. Every save except the Tailscale name books the 10-minute catch-up run,
so the pill updates soon. The journal gets `settings: <key> saved`, never a value.

**Sources collapsed when fine.** Settings' Sources list (`<details id="sources">`) starts closed while every source is ok and opens by itself
when one needs attention or none has run yet; the header's sync link to `#sources` still opens it.

**Steam ID at run time.** `Sources.steamId` reads `steam.id` from the store and falls back to the build property, so a build without
`playtracker.steamId` no longer turns Steam off for good; the Steam source and the Steam achievement phase both use it. The card shows the
effective ID.

**Nintendo from Settings.** The `tools/auth-nintendo.ts` start/finish flow on the SHIELD (`core/setup/NintendoSignIn.kt`): Start answers the
PKCE authorize address (shown as a link the user opens, so no pop-up blocker); Nintendo's page ends with a Select this account button whose
`npf54789befb391a838://auth#…` link the user copies (long-press or right-click) and pastes; the receiver checks the state, exchanges the code (one
request, 1.1 s spacing) and stores `nintendo.session`. Verifier and state stay in memory for 15 minutes and are dropped after use.

**Verified.** `:app:testDebugUnitTest :app:assembleDebug :phone:testDebugUnitTest` on Java 17 (app 747 tests, 11 skipped; phone 43). `SetupTest`
covers masks and plain values, every field's shape with errors that never quote the value, the keys that cannot be written, stale-token removal,
the routes' cookie, CSRF and origin checks, the Nintendo PKCE start (no request), state, age and one-use checks and the code exchange, and the
cards' prefill and pills. Not yet installed or tried in a browser.

### WP15 · Step 1: Gradle split, `:core` module (2026-12-22)

**What.** `core/` moved out of `:app` into its own module, `android/core` (`:core`): Kotlin JVM with `java-test-fixtures`, Java 17, `org.json` `compileOnly`.
`:app` has `implementation(project(":core"))`. Moved with it: the `core/` sources, the class-path resources (platform icons, app icons), the TypeScript build
(`src/main/ts`, `package.json`, `package-lock.json`, `tsconfig.json`, and the `npmCi`, `compileTs` and `generateWebScripts` tasks), and 57 of the 65 test files.
The app's `PLAYD_*` and `LIGHT_*`/`DARK_*` `BuildConfig` fields became the generated `core.report.Brand` (`generateBrand`, same sources: `brand/*.svg` and the
`report_*` colours in the app's `colors.xml`, which the TV's `controller.xml` also uses). `BuildConfig` keeps `STEAM_ID` and `DEBUG`.

**Why the edits outside the move.**
- Across a module boundary Kotlin no longer smart-casts another module's public properties, so 13 places in `android/` (`AchPhase`, `Db`, `MainActivity`,
  `ReportQueries`) now read the value into a local or use `?.let`. Same behaviour. `IgdbPageTest` matched one of those lines as text and was updated.
- `DiscoverView`, `PlayedPlatforms`, `BulkPlayedView` and `IgdbMeta.imageId` were `internal` and are used by `android/DiscoverStore.kt`, so they are public now.
- Tests that need `android/` classes stay in `:app`: `AchIconsTest`, `AchItemsTest`, `SessionRowsTest`, `SteamParseTest`, `StoryStage2Test`, `XboxParseTest`,
  `XboxUnknownTest`, and the new `ArtMigrationTest` (the one `Db`-dependent test split out of `ArtTest`, which uses core internals and moved). Shared helpers are
  test fixtures: `scriptHas`, `sourceText`/`sourceFile` (finds a source by its package path in either module, replacing each test's own list of directories) and
  `PhoneFixtures.PHONE_BATCH` (was in `PhoneAppTest`). The API fixtures moved to `core/src/testFixtures/resources`, so both modules' tests see them.
- `tools/story-coverage.ts` runs `:core:test` (a bare `testDebugUnitTest` no longer reaches the core tests); section 3, 4.1 and the README name the new commands.

**Not done here, on purpose.** The Gradle root stays `android/` (it now holds a JVM module too; renaming it would touch every path in this file). Nothing
checks yet that core keeps to JDK APIs Android 9 has, because core no longer compiles against `android.jar` (noted in section 3).

**Verified.** Before, on `main`'s code in this worktree: `:app:testDebugUnitTest` 773 tests, 11 skipped, 0 failures. After, on Java 17:
`./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:assembleDebug :phone:testDebugUnitTest` passes. `:core` 647 tests (10 skipped), `:app`
126 (1 skipped), so the same 773 and 11, and `:phone` 43. `apkanalyzer dex packages --defined-only` on the debug APK: `core`, `core.report` (with `Brand` and
`WebScripts`) and `android` are there and `org.json` is not (it comes from Android). The report resources are in the APK.

**Installed on the SHIELD (2026-12-22, 11:06, after PR #78 was opened).** `main` had not moved. The device's `play.db` was at version 19, the same as
`Db.VERSION`, and the build's `STEAM_ID` was set (the install command checked it). `adb install -r` succeeded. The receiver restarted on
`MY_PACKAGE_REPLACED` (the three `BOOT_COMPLETED` lines after it also appear after the earlier installs that day, so they are not new), and
`/v1/health` answered `{"ok":true}`. The manifest and app icon, now class-path resources of `:core`, are served (200). Signed in with the receiver
token from a 0600 curl config file (never on a command line): `/` 200 (1.06 MB, 2.8 s) with the generated logo in the header, the Replay link's icon
and both colour schemes (`--bg:#f1eff4`, `#151418`). The page script is there. A game page (200, with the header crumbs) and `/replay` (200) also load.
The collect job (id 1) is still scheduled. No exceptions from the app in logcat.

### WP15 · Step 2: the database in core, behind `SqlDb` (2026-12-22)

**What.** The database code moved from `android/` to `core/db/` and now runs on an interface instead of Android's SQLite:
- `SqlDb`, `SqlCursor`, `SqlStatement` (Java) and `SqlOpener` (Kotlin), with exactly the methods the code used: `rawQuery`, `execSQL` with and without
  arguments, `compileStatement`, the three transaction calls; on a cursor `getCount`, `moveToFirst`, `moveToNext`, `isNull`, `getString`, `getInt`,
  `getLong`, `getDouble`, `getBlob`; on a statement the binds, `clearBindings`, `executeInsert`, `executeUpdateDelete`. Names and meanings are Android's
  (nested transactions join, `executeInsert` is -1 when nothing was inserted), so the 1,500 lines of queries moved without edits to their bodies. The
  interfaces are Java so Kotlin reads `getString` with a platform type, as it read Android's; Kotlin interfaces would have forced a nullability decision
  on 300 reads.
- `Db` (was `android/Db.kt`) is now `core.db.Db(opener: SqlOpener)`, with `readableDatabase`/`writableDatabase` from the opener, `Db.create` and
  `Db.upgrade` for the schema, and the same companion (`VERSION`, the migrations, `SCHEMA_V1`, the static queries). `ReportQueries` and `DbStoryStore`
  (from `StoryRunner.kt`) moved with it, and the SQL of `PhoneIcons` became `PhoneIconRows`. What stays in `android/`: `AndroidSql.kt` (the wrappers,
  which only forward to Android; the `SQLiteOpenHelper`, which calls `Db.create`/`Db.upgrade` and keeps version 7's delete of the old `files/art` cache,
  because that is Android's files directory; and `fun Db.Companion.get(context)`, so every `Db.get(c)` call site is unchanged), `ReportWeb.kt` (the
  receiver's hooks, split from `ReportQueries.kt`), the runners, `DiscoverStore` (types only), and `PhoneIcons` (the bitmap check).

**The only changed SQL.**
- `insertRows` (observations, INSERT OR IGNORE on `dedupe_key`): Android's `insertWithOnConflict(…, CONFLICT_IGNORE)` with `ContentValues`, once per row,
  became one compiled `INSERT OR IGNORE INTO observations(…) VALUES(?, …)` reused for the batch, counting a row as stored when `executeInsert` is not -1,
  which is how Android counted it. One difference: `insertWithOnConflict` also caught any other SQL error and returned -1, so such a row was counted as
  a duplicate. Now the error propagates and the transaction rolls back. A constraint that IGNORE covers (the unique key, a NOT NULL) still just skips
  the row.
- `recordRun`: `insert("runs", …)` with `ContentValues` became an `INSERT … VALUES(?, …)`; Android's `insert` dropped errors, so it is wrapped in
  `runCatching` to keep that (a run that could not be recorded is not a failed run).
- `DatabaseUtils.sqlEscapeString` in `replaceDerived` became `Sql.quote`, which does the same (single quotes around, each single quote doubled).

**Tests.** The six tests that stayed in `:app` only for `Db` (`AchIconsTest`, `AchItemsTest`, `ArtMigrationTest`, `SessionRowsTest`, `StoryStage2Test`,
`XboxUnknownTest`) moved to `:core`; source-text checks now read `core/db/Db.kt`, and the version 7 cache delete is checked in `android/AndroidSql.kt`.
`:app` keeps `SteamParseTest` and `XboxParseTest` (they need the sources in `android/sources`).

**Verified.** Java 17, `./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:assembleDebug :phone:testDebugUnitTest` passes: `:core` 748
tests (11 skipped), `:app` 25, so the same 773 and 11; `:phone` 43. Nothing here ran against a real SQLite on the Mac (that needs the JDBC `SqlDb` of
step 3).

**Installed on the SHIELD (2026-12-22, 11:19, after PR #81 was opened).** `main` had not moved, the device's `play.db` and `Db.VERSION` were both 19, and
the build's `STEAM_ID` was set (checked in the install command). Checked, without changing any data by hand:
- **Reads.** Before installing, the report, three game pages (Steam, Xbox, Android) and `/replay` were fetched signed in; after installing the same five
  pages were fetched again. All five are byte-for-byte identical (report 1,055,890 bytes), so `ReportQueries`, `Db`'s static reads, `DbStoryStore` and
  `PhoneIconRows` answer exactly as before on the real database.
- **The insert path.** One row from `GET /v1/export?since=0&limit=1` posted back to `POST /v1/restore` answered `{"stored":0,"duplicates":1}`.
- **A full collect run**, booked with the TV's nudge (`POST /v1/refresh {"console":"xbox"}`, an early run 3 minutes on; not a forced periodic run):
  every source ran (Xbox stored 1 new observation through the compiled INSERT OR IGNORE), derive rebuilt all tables (392 games, 730 play days, 425
  lifetime, 20 sessions; write 131 ms, so `replaceDerived` with `Sql.quote` worked), story classified the 1 stale game and wrote it, and SteamGridDB and
  IGDB committed. The report's Sources section then showed each source's 11:22/11:23 run, so `recordRun` wrote. No crash in logcat.

### WP15 · Step 3a: the glue into core, behind `Host` (2026-12-22)

**What.** Everything the collect run and the receiver do, apart from Android's own services, moved from `android/` to `:core`, so the home server
can run the same code:
- `core/host/`: `AchPhase`, `SgdbPhase`, `IgdbPhase`, `DeriveRunner`, `StoryRunner`, `DiscoverStore`, `ReportWeb`, `ReplayCover`, `Sources`, `Http`
  (`UrlHttp`) and `PhoneIcons`, moved with `git mv`. Two new files hold what used to be inside Android classes: `Collect.kt` (the body of
  `CollectJob.runOnce`: the source loop with its 20 s limit and 60 s wall cap, then achievements, derive, SteamGridDB, IGDB, in the same order and
  with the same time checks) and `ReceiverServer.kt` (the accept thread, at most 8 request threads, and the routes' storage, from `ReceiverService`).
- `core/sources/`: `SteamSource`, `PsnSource`, `XboxSource`, `NintendoSource`.
- They reach the platform through three things in `core/host/Host.kt`:
  - `Host`: `db`, `secrets` (a `SecretStore`, which is `Secrets` plus `has` and `remove`), `filesDir`, `debug`, `buildSteamId`, `bookSoon`,
    `bookRefresh` (the JobScheduler bookings), `reencodeIcon` (the 144×144 PNG check and re-encode, which needs a decoder).
  - `Platform`: the clock, CPU time and network-byte counters, as functions the platform sets. On the SHIELD `FileJournal.init` plugs in
    `SystemClock.elapsedRealtime`, `Process.getElapsedCpuTime` and `TrafficStats` for the app's uid, exactly what the moved code called before.
    The defaults (for the server until 3b sets its own) are `System.nanoTime`, CPU 0 and bytes -1 ("unknown", which the byte caps already handle).
  - `Journal`: a facade whose sink the platform sets. The SHIELD's log is now `android/Journal.kt`'s `FileJournal` (same file, logcat tag and
    status-screen lines).
- What stays in `android/`: `ReceiverService` (the foreground notification, the tokens, `ensureScheduled`, the start-up inbox ingest and derive,
  and `ReceiverServer.start`/`stop`), `BootReceiver`, `CollectJob` (scheduling, the audio deferral, the catch-up bookings, then `Collect.run`),
  `KeystoreSecrets` (now a `SecretStore`), `AndroidSql`, `AndroidHost` (the `Host`, one per process), `MainActivity`, the debug receivers.
- The moved code's bodies are unchanged apart from mechanical replacements: `Context` → `Host`, `Db.get(c)` → `c.db`, `KeystoreSecrets.get(c)` →
  `c.secrets`, `BuildConfig.DEBUG`/`STEAM_ID` → `c.debug`/`c.buildSteamId`, `SystemClock`/`Process`/`TrafficStats` → `Platform`, and
  `CollectJob.bookSoon(app, …)` → `app.bookSoon(…)`.

**Tests.** `SteamParseTest` and `XboxParseTest` moved to `:core` with the sources, so `:app` has no unit tests left. Source-text checks now read
`core/host/Collect.kt`, `core/host/AchPhase.kt`, `SgdbPhase.kt`, `IgdbPhase.kt`, `Http.kt` and `ReceiverServer.kt`; the "without keys, no database
read" checks look for `c.db` instead of `Db.get(c)`.

**Verified.** Java 17, `./gradlew --console=plain -q :core:test :app:testDebugUnitTest :app:assembleDebug :phone:testDebugUnitTest` passes: `:core`
773 tests (11 skipped), the same 773 and 11 as before; `:phone` 43.

**Installed on the SHIELD (2026-12-22, after PR #82 was opened and rebased on `main` c5191eb).** The device had a build of unknown origin from 12:01,
so a build of `main` went on first (12:17) as the baseline, then this branch (12:18). Schema 19 on both, `STEAM_ID` set (checked in the install
command). Checked, without changing any data by hand:
- **Reads.** The report (1,098,202 bytes), three game pages (Steam, Xbox, Android) and `/replay`, fetched signed in on each build, are byte-for-byte
  identical, so `ReportWeb` and the receiver serve exactly as before from core.
- **Writes through the receiver.** One exported row posted back to `/v1/restore` answered `{"stored":0,"duplicates":1}`. Ratings and favourites set
  in the report while it ran were stored (`prefs:` lines in the log).
- **Start-up.** `MY_PACKAGE_REPLACED` started the service, `ReceiverServer` logged "receiver listening on 8473", and the job was scheduled.
- **Scheduling.** The TV's nudge (`POST /v1/refresh`) booked an early run, which the audio rule deferred (audio was playing; 5 of 8), as before.
- **A full collect run** at 12:33 through `Collect.run`: every source ran and committed (0 new), with per-source CPU times (93–571 ms), so
  `Platform.cpu` is Android's; the PSN trophy phase, SteamGridDB (40 requests, 100,964 bytes, its byte budget reached, so `Platform.rxBytes` counts)
  and IGDB (24 details) all ran in order. Derive did nothing because nothing was new. No crash in logcat.

### WP15 · Step 3b: the `:server` module (2026-12-22)

**What.** A plain Kotlin JVM module, `android/server`, with `core` and two pinned libraries (`org.xerial:sqlite-jdbc:3.55.0.0`, checked on Maven
Central the same day, with no runtime dependencies of its own; `org.json:json:20240303`, the version the tests already used). The SHIELD build does
not change and its APK has neither.
- **`JdbcSqlDb`**: core's `SqlDb` with Android's meanings. All writes, and everything a thread does inside a transaction, go through one connection
  behind a lock that the transaction holds from its outermost begin to its outermost end (as Android pins a transaction to its thread). Queries
  outside a transaction use up to two reader connections. In WAL mode they see the last commit and never wait for the writer, so a report is not
  held up by a collect run. Nested transactions join and commit only if every level succeeded. `rawQuery` binds as text, as Android does, so
  column affinity converts the same way. `execSQL` binds by type, as Android does. `executeInsert` is the row id, or -1 when nothing was inserted.
  Cursors are read whole when the query runs: a cursor never holds a connection, and `getCount` is just the size. The getters convert between
  types as SQLite does. `BEGIN IMMEDIATE`, `busy_timeout` 5 s, `synchronous=NORMAL`.
- **`JdbcOpener`**: keyed on `user_version` exactly as Android's `SQLiteOpenHelper` is, so `Db.create` or `Db.upgrade` runs in one transaction and a
  database copied from the SHIELD opens unchanged. A newer database is refused.
- **`FileSecrets`**: the decided design. AES-256-GCM files `secrets/<key>.enc` (IV + ciphertext, the key name as associated data, the SHIELD's
  format; directory 0700, files 0600). The key is `PLAYD_KEY_FILE`, else `/run/secrets/playd_key` when present, else `/keys/playd.key`, which is made
  on first start (32 random bytes, 0600; only that default is ever made). A key file inside the data directory is refused. A key file of exactly 32
  bytes is used as it is; other content of at least 32 characters (a passphrase, or `openssl rand -base64 32` output) is hashed with SHA-256.
- **`Scheduler`**: one thread runs every collect run, so runs never overlap and one that comes due during another waits. It books the hourly run an
  hour after the last start (kept in `collect.json`, as on the SHIELD; one minute after start if overdue), at most one catch-up run 10 minutes on,
  and the TV's early run with `Refresh.runAt` (replacing a booked one; PS5 forces PSN). There is no audio deferral.
- **`ServerHost`**: the `Host`. Phone icons are checked with ImageIO (a 144×144 PNG, re-encoded). The log goes to standard output with a
  timestamp (what `docker logs` shows). CPU comes from the JVM's process CPU time. Network bytes come from `/proc/self/net/dev`, excluding
  loopback: inside a container that is the container's traffic, receiver included, like the SHIELD's per-app counter. Elsewhere it is -1
  (unknown), which the byte caps already handle.
- **`main`**: `serve` makes the two tokens if missing, opens the database (migrations), runs the start-up derive in the background, starts
  `ReceiverServer` and the schedule. `token` prints the receiver token to the terminal, from step 4's table, pulled forward because nothing can
  talk to the server without it. Settings are `PLAYD_DATA` (default `/data`), `PLAYD_KEY_FILE`, `PLAYD_PORT` (8473) and `PLAYD_DEBUG`; none is a
  secret. The JVM runs with `-Xmx64m -XX:+UseSerialGC -Xss512k`, headless. Still for step 4: `secret set` and the Settings page for secrets.

**Tests** (`:server:test`, 18).
- The JDBC layer:
  - nested commit and rollback;
  - `executeInsert` -1 on `INSERT OR IGNORE`;
  - text binding against an INTEGER column;
  - type conversions;
  - a reader on another thread seeing only committed rows without waiting;
  - a failed transaction releasing the writer.
- The database:
  - a new database gets every schema version in WAL mode;
  - a version 1 database is upgraded through every migration;
  - a newer database is refused.
- A synthetic year stored through `Db.insertObservations` (duplicates ignored), rebuilt by `DeriveRunner`, then loaded and rendered by
  `ReportQueries` and `Html`. This is the first time `Db` and its migrations ran on a real SQLite off the SHIELD.
- Secrets:
  - round trip;
  - no plaintext in the file;
  - a renamed file fails;
  - the made key is 0600 and reused;
  - another key cannot read;
  - passphrase hashing;
  - the key file order and the refusal inside the data directory;
  - tokens.
- The scheduler's first delay and early-run booking.
- The icon check.

**Run on the Mac against the SHIELD's data (2026-12-22).** `installDist`, then `bin/server serve` with a scratch data directory, a key file
outside it and port 18473, and no source secrets. The SHIELD was not touched through adb: its observations came over HTTP (`GET /v1/export`,
using the Keychain token through `tools/keychain.swift`) and went into the server with `POST /v1/restore`.
- **Start.** Both tokens were made, the database was created (schema 19), and the receiver was listening and answering 401 without the token.
  The first collect run came a minute later: every source failed at once with "not set" (cpu 1–4 ms, no request), and nothing was sent anywhere.
- **Restore.** 1,976 rows exported, 1,976 stored, 0 duplicates. The receiver's derive then gave **392 games, 730 play days, 425 lifetime totals,
  20 sessions**, the same as the SHIELD's own derive. It took 41 ms (read 7, derive 25, write 9; cpu 167 ms), and story classified all 392
  games.
- **The report against the SHIELD's**, fetched signed in from both the same minute:
  - The 473 Library tiles both reports show have identical text (names, hours, platforms, last played).
  - The weeks' days and sessions are the same.
  - Every difference comes from what a restore does not bring back. These are caches the hourly job fills from the sources (none configured
    here): artwork (the hero, thumbnails in the Activity chart), phone icons (a text badge instead), achievements and the story results that use
    them (Continue Playing lists 376 games instead of 304; the Library spotlight's "Nearly there"), and IGDB details (2 games added with "Add
    played games" do not show without them).
  - A byte-for-byte report comparison needs a copy of the SHIELD's `play.db`, which means reading through adb. Not done here.
- **Receiver routes.**
  - `POST /v1/refresh {"console":"ps5"}` booked the early run 3 minutes on with PSN forced. It ran on time (PSN "fetch forced", then every source
    "not set" again), and SIGTERM stopped the server cleanly.
  - An exported row posted back to restore answered `{"stored":0,"duplicates":1}`.
- **Resources (macOS, not the container).** Idle: 0.0 % CPU (0.02 s in 20 s), resident memory 133 MB with `-Xmx64m`. That is a little over the
  128 MB idle target, and the target is for the Linux container. Step 5 measures it there, with `docker stats`, before changing anything.

### WP15 · Step 4: secrets, token and CLI; first-run sign-in (2026-12-22)

**The commands** (`server/Cli.kt`; the launcher is now `playd`, run in the container with `docker exec`). What they print goes to that terminal only,
never to the log:
- `playd secret set <key>`: the value comes from stdin (`docker exec -i playd playd secret set steam.apikey < file`) or, in a terminal, a prompt that
  does not echo; never from the command line, where `ps` and the shell history would see it. The value rules are `tools/push-secret`'s (UTF-8, one
  trailing newline dropped, at most 16 KiB).
  - A key Settings knows gets Settings' own check and clears what Settings clears (a new NPSSO removes the PSN refresh token).
  - `receiver.token` and `phone.token` must be 64 hex characters, so either can be replaced, as on the SHIELD.
  - Any other valid key name is stored with a note to check the name.
  - Playd's own keys (`signin.*`) are refused.
  - Errors name the field and its shape, never the value.
- `playd secret list` (names only) and `playd secret delete <key>`. The two tokens cannot be deleted, since that would lock the Mac agent or the
  phone out.
- `playd token`, from step 3b.
- `playd setup-code`, below.
- `secret set` does not book an early run, as Settings does (the command runs in another process). The next hourly run uses the value, and the
  message says so.

**First-run sign-in without a Mac or adb** (the "for other people" design, built now rather than only designed):
- `playd setup-code` prints a one-time code: 8 characters from an alphabet without I, L, O, 0 or 1, shown as `ABCD-EFGH` (about 2^39 codes).
  `core/setup/SignInCode.kt` keeps only a SHA-256 hash in the secrets store, so it is encrypted too, with its expiry (15 minutes) and the
  wrong tries so far. After 5 wrong tries the code is gone. A new code replaces the old one, and a used code is removed.
- On the home server, a browser without the cookie gets a sign-in page instead of the SHIELD's access-link page. This applies to `/`, game pages
  and `/replay`, and the page holds no data. Its form (`sign-in.ts`) posts the code to `POST /v1/sign-in` (4.4): same-origin only, at most 1 KB,
  and case, spaces and dashes are ignored. A right code sets the same cookie as the token link.
- The first code ever used also returns the receiver token, which the page shows once for the Mac agent, with a link to Settings. After that
  (marked by `signin.owner`) a code only signs a new browser in.
- Every refusal (wrong, expired, used, never made) is the same 403. The log says "code accepted" or "code refused" and the address, never the code.
- `Host.signInByCode` turns this on (true on `ServerHost`), and `ReceiverServer` passes the hook. The SHIELD passes nothing, so it is unchanged:
  its access-link page stays, and `/v1/sign-in` is a 404 there.

**Tests.**
- `:core` (+9, `SignInCodeTest`):
  - the code's format and hash-only storage;
  - one use, forgiving input;
  - the first sign-in flag;
  - five wrong tries;
  - expiry and replacement;
  - the SHIELD unchanged without the hook;
  - the sign-in page on `/`, a game page and `/replay`, with no data in it;
  - the cookie and the token first time only;
  - a cross-site or origin-less request, a bad body, a missing or oversized length, all refused;
  - 503 before a token exists.
- `:server` (+7, `CliTest`):
  - Settings' checks, without echoing the value;
  - the NPSSO clearing the PSN refresh token;
  - token shape and off-limits keys;
  - empty or too big values;
  - other keys with the note;
  - delete and list;
  - a `setup-code` code the receiver accepts;
  - stdin read just past the limit.

**On the Mac** (`installDist`, a fresh data directory, port 18474):
- **Sign-in.**
  - `GET /` without the cookie: 401 and the sign-in page.
  - A wrong code: 403.
  - The right code, typed in lower case without the dash: 200 with the cookie and the token, the same one `playd token` prints.
  - With the cookie the report loads (Settings included).
  - The used code again: 403.
  - A second code: `{"first":false}`.
  - The log has four "sign-in:" lines and no code.
- **The secret commands.**
  - `secret set tailscale.host` from stdin: stored.
  - A bad host: refused with the field's shape.
  - A short `receiver.token`: refused.
  - `secret list` showed names only.
  - `secret delete` removed the value and refused the token.
  - A key file inside the data directory: refused.
  - Nothing reached the server's log.

**Still to do in step 6.** Settings still says "SHIELD's MagicDNS name" and similar; its wording, the status page and `PLAYD_URL` for links belong
there.

### WP15 · Step 5: image, compose file and docs (2026-12-22)

**The image** (`Dockerfile`, `.dockerignore`):
- Built in stages so the result holds only a Java runtime and the app:
  - `build`: Temurin 17 JDK (Ubuntu) plus Node 22 copied from `node:22-bookworm-slim`, both on the build machine's own architecture
    (`--platform=$BUILDPLATFORM`); the output is plain JVM bytecode, so one build serves amd64 and arm64. It runs
    `./gradlew -Pplayd.serverOnly=true :server:installDist`.
  - `jre`: Alpine's `openjdk17-jdk` and `jmods` with `jlink` down to `java.base, java.desktop` (ImageIO for the icon check), `java.sql`,
    `jdk.management` (process CPU) and `jdk.crypto.ec`, without debug symbols, man pages or headers. `jlink --strip-debug` needs `objcopy`, so
    this stage adds `binutils`.
  - final: `alpine:3.25` with that runtime in `/opt/java` and the launcher in `/opt/playd`. It runs as `playd` (uid and gid 10001, no shell or
    home) with volumes `/data` and `/keys` (mode 700), port 8473, `ENTRYPOINT ["playd"]` and `CMD ["serve"]`, so `docker exec playd playd …`
    runs the other commands. sqlite-jdbc carries its own native library for musl on both architectures.
- `-Pplayd.serverOnly=true` (new in `settings.gradle.kts`) leaves `:app` and `:phone` out of the build, so the image needs no Android SDK. Without it
  every module is built as before.
- `.dockerignore` lets in only `android/` and `brand/` (the report's logo), without build outputs, `node_modules` or `local.properties`, which can
  hold a Steam ID. Nothing personal and no secret is in the image.
- Two things learned building it:
  - On a 2 GB machine the first build was killed for memory, because `gradle.properties` asks for a 2 GB Gradle heap and the Kotlin daemon is a
    second JVM. The Dockerfile sets `-Xmx1g` and compiles Kotlin inside Gradle (`kotlin.compiler.execution.strategy=in-process`), which fits.
  - On a Debian slim base the image was 181 MB, over the 150 MB budget. Temurin's Alpine images are amd64 only, so the runtime comes from
    Alpine's own OpenJDK 17, which has both. The image is now **78 MB** (Alpine 9 MB, runtime 52 MB, app 17 MB).
- The JVM honours `TZ` with no `tzdata` package, because the time zone rules are inside `java.base`. Without `TZ` the server runs in UTC.

**`compose.yaml`**:
- The service `playd` uses image `ghcr.io/robhannan/playd:latest` (or `build: .`) with `restart: unless-stopped`, port 8473, named volumes `data`
  and `keys`, and `mem_limit: 256m`. A commented `TZ` and a commented `secrets: [playd_key]` (with its top-level `secrets:` file block) are there
  for people who want them. No secret is in the file.
- `caddy` (profile `https`, so only when asked for) proxies port 443 to `playd:8473` with `docker/Caddyfile`: `{$PLAYD_HOST}` with
  `tls internal`, so a home name gets a certificate from Caddy's own authority. With a real domain, the `tls` line is deleted and Caddy gets a
  public certificate. No TLS in the app.

**CI** (`.github/workflows/server-image.yml`): on a pull request or a push to main that touches `android/`, `brand/` or the image files, on a
`v*` tag or by hand:
- `test` runs `:core:test :server:test` in server-only mode.
- `image` builds `linux/amd64,linux/arm64` with Buildx and QEMU. A pull request only builds. A push to main publishes
  `ghcr.io/<owner>/playd:latest` and `sha-<short>`, and a tag publishes its version. It logs in with the workflow's own `GITHUB_TOKEN`
  (`packages: write`), so no stored secret is needed.

**The README** has a new "Run it on a home server (Docker)" section: start, the sign-in code, keys (Settings or `secret set` from stdin), a
supplied key, the Mac agent's token over a pipe, HTTPS by Tailscale Serve or Caddy, Docker Desktop on Windows (WSL 2, start at sign-in, the
firewall prompt, no sleep), NAS bind mounts (`chown 10001`), updating and backup. It names no device or account of the user's.

**Checked on the Mac** (Docker 24 in colima's Linux VM, arm64, 2 CPUs and 2 GB; Docker Desktop is not installed, so the VM's own Docker was
driven through `limactl shell`):
- **Start.** `docker compose up -d --build` made both volumes. The log said the secrets key was made at `/keys/playd.key`, both tokens were made
  and the first run was booked. `/v1/health` answered 200 about **1 s** after start. The process runs as uid 10001.
- **Same report.** The SHIELD's 1976 observations went in through `/v1/restore` (1976 stored, none duplicate). The first run had no keys, so
  every source said "not set". The derive gave the SHIELD's numbers: 392 games, 730 play days, 425 lifetime rows, 20 sessions (read 41 ms,
  derive 37 ms, write 10 ms, CPU 180 ms), and the story step classified 392. The Library had 473 tiles against the SHIELD's 475 (the 2 are on
  the SHIELD only), and all 473 have the same text. Against step 3b's JVM-on-Mac report, only 18 lines differ, all of them times.
- **HTTPS profile.** With `PLAYD_HOST` set, Caddy served `/v1/health` over HTTPS with a certificate from "Caddy Local Authority". `/` without
  the cookie gave 401 and the sign-in page. A same-origin `POST /v1/sign-in` reached Playd and was refused as a wrong code (the log shows "code
  refused" and Caddy's address, no code). A cross-site one gave 403.
- **Budget** (`docker stats` and `/proc` in the container):

  | Measure | Limit | Measured |
  |---|---|---|
  | Receiver idle, CPU | 0 % | 0.05 % (the 10 s sample includes Docker's own probe) |
  | Memory idle after a run | ≤ 128 MB | 63 MiB container; JVM RSS 97 MB |
  | Memory peak | ≤ 192 MB | 76 MiB container during 5 rounds of report, game page and replay; JVM high-water RSS 103 MB |
  | Start-up | ≤ 10 s on a Pi 4 | about 1 s on the Mac's VM; not measured on a Pi |
  | Image | ≤ 150 MB | 78 MB |

  The container numbers (`docker stats`, which counts memory the kernel can reclaim differently from RSS) are well inside the limits and so is
  the JVM's own RSS, so no limit changes and GraalVM is not needed. The run's CPU and wall time are the SHIELD's or less, since it is the same
  code on a faster CPU.
- **Not checked.** An amd64 build (CI builds both), a Raspberry Pi, Docker Desktop on Windows, and a collect run with keys, which needs the
  user's keys in the container. The SHIELD is untouched: `:app` still builds and passes its tests without the server-only flag.

### WP15 · Step 6: Settings for the home server, `PLAYD_URL`, sign-in and pairing codes (2026-12-22)

**What the TV screen shows, in the report.** On the home server Settings has a "This server" part (`report/ServerPanel.kt`, from
`ServerActions.status`), after "Accounts and keys". The source cards and the week were already in the report, so it adds what only the TV had:
- **Address:** `PLAYD_URL`, or a note that it is not set.
- **Collect runs:** when the last run started (collect.json) and the soonest booked run (hourly, catch-up or early; `Scheduler.nextRun`).
- **Storage:** observations stored, and the database's size with its WAL.
- **Devices:** two buttons (below).
- **Log:** the last 40 lines, newest first, in a closed `details` (`StdoutJournal` keeps them; the log never holds a secret).
`Host.server` is null on the SHIELD, so its report is unchanged: it has the TV screen.

**`PLAYD_URL`** (`Main.kt`, `ServerPanel.baseUrls`): one or more addresses, separated by spaces or commas. Each must be exactly
`http(s)://host[:port]` (host name or IPv4; no user, path, query or fragment), or the server refuses to start and names the bad one. Inside a container
the app sees the container's own address (a private 172.x one, which would pass the phone's checks and be wrong), so it never guesses. Without
`PLAYD_URL` the codes use the address the browser opened Settings at, which `settings.ts` sends (`location.origin`, checked the same way).

**The two buttons** (`POST /v1/server`, 4.4; the cookie, same-origin and CSRF checks of every report action). Each shows a QR code for two minutes:
- **Sign in another device** replaces "Show phone link" and "Show Tailscale link", which put the receiver token in a QR code. It makes a one-time
  code ([SignInCode], step 4) and shows it, with a QR code of `<address>/?code=<code>`. That opens the sign-in page, which takes the code out of the
  address and the history and signs in. So after the first sign-in, nobody needs `docker exec`, and the token never appears in a link.
- **Pair a phone** shows the phone app's pairing code (`PhonePair`, with the phone-only token and the Tailscale name when set). The phone app talks plain
  HTTP to a private IPv4 address (`phone/core/PairLink.kt`), so the code uses the first such address among `PLAYD_URL`'s and the browser's. When
  there is none (only HTTPS or a host name), it says to open Settings at the home network address or add it to `PLAYD_URL`. The phone app is unchanged.

**Wording.** User-facing text that named the SHIELD is neutral now, on both:
- "IGDB isn't set up: add its client ID and secret in Settings."
- "Playd could not reach Nintendo".
- "Connect IGDB in Settings…".
- "Playd didn't answer."
- The Settings field "SHIELD's MagicDNS name" is now "Tailscale name", with the example `playd.tail1234.ts.net`.
- The source fixes no longer add "(or run tools/push-secret …)" or the Nintendo tool. Settings is the way on both, and the Mac tools stay in the README.
- The SHIELD's own pages (the access-link page, the TV screen) keep their wording.

**Tests.**
- `:core` (+7, `ServerPanelTest`):
  - the address rules and `PLAYD_URL` errors;
  - pairing only to a private address over plain HTTP, identical to `PhonePair`'s;
  - the SVG has exactly the QR code's dark modules;
  - a sign-in code that redeems, `PLAYD_URL` before the browser's address, and log lines with no code;
  - pairing with the first usable address, and never the receiver token;
  - the route needs the cookie, CSRF and same origin, and is a 404 on the SHIELD;
  - the panel only on the server, with the log escaped and no token in the page.
- `:server` (+2): `Scheduler.lastRun` and `nextRun`; the log keeps its last 40 lines.
- Changed: the fix texts' tests in `HtmlTest`, `TvStatusTest`, `XboxParseTest` and `NintendoParseTest`.

**On the Mac** (`installDist`, a fresh data directory, port 18475, `PLAYD_URL=http://192.168.1.20:18475`):
- A bad `PLAYD_URL` stopped start-up with `PLAYD_URL: "nope" is not an address like …`.
- Signed in with a `setup-code` code. Settings showed the address, "not yet" and the next run a minute on, 0 observations, 0.2 MB, and the log.
- `pair` answered the pairing code for `192.168.1.20:18475`.
- `sign-in` answered a code with the link `http://192.168.1.20:18475/?code=…`. That address without the cookie served the sign-in page, and the
  code signed a second client in (`{"first":false}`).
- The log said "phone pairing code shown" and "sign-in code made", with no code or token.

**Not checked:**
- A phone pairing with a server, and the Mac agent sending to one (both only need the address; they need the user's devices).
- Docker on Windows.

**Still open in WP15:** the time zone setting ("For other people" above). Dates are London's in derive, the heatmap and the sources. A server
should take its `TZ`, and changing it later needs a derive rebuild.

### WP15 · Time zone (2026-12-22)

**`core/LocalZone.kt`** is the zone "a date" means (4.2), process-wide. It is `Europe/London` on the SHIELD, which never changes it, so the SHIELD
behaves exactly as before. Every `zone` parameter in core that defaulted to `Totals.LONDON` now defaults to `LocalZone.current`. A Kotlin default
is read at each call, so all of these follow it with no call site changed:
- derive and `Totals.date`, weeks and "today";
- the report, game pages, Replay, the heatmap's hour-to-day conversion;
- goals, Xbox unlock days, and the report queries' local dates.
Nintendo is asked to count its days in the same zone (`X-Moon-TimeZone`). `Totals.LONDON` remains as an alias. The fixed clock-text uses
(`ZoneId.systemDefault()` in log lines) and the UTC uses (IGDB release dates, SteamGridDB, cut-offs) are unchanged.

**Rebuilds.** Derive's signature (`source_state` "derive") gets `|tz=<id>` when the zone is not London (`LocalZone.signature`). So:
- the derived tables are rebuilt whenever the zone differs from the one they were built in: a Settings change, or a restart with a new `TZ`;
- the SHIELD's stored signature is unchanged, so the SHIELD does no extra rebuild.

`daily` observations (Nintendo, imports) keep the dates their source gave. Only the days derive dates itself move.

**On the home server:**
- The zone is Settings' value (`time.zone` in the settings store), else the machine's `TZ` (the JVM default; UTC in a container without `TZ`).
  It is set before the start-up derive and logged ("time zone: …").
- Settings, "This server", has a **Time zone** card: the zone in use and where it comes from, and a field with the tz database's region names offered
  (about 430). An empty field goes back to `TZ`.
- Saving is `POST /v1/server` `{"action":"time-zone","zone":…}`. It checks the name (`LocalZone.parse`: a region id or `UTC`; fixed offsets
  like `+02:00` are refused, because they miss clock changes), stores it, sets the zone, and rebuilds at once when it changed. The page then reloads.
- The 4.2 contract text now says this.
- One approximation: the heatmap's time-unknown evidence is grouped by UTC hour, so in a zone with a half-hour offset (India, parts of Australia)
  an unlock in the half hour around midnight can land on the neighbouring day. This affects only the hatching, never play days.

**Tests.**
- `:core` (+2):
  - zone names, and the signature (London's unchanged);
  - a default parameter following the current zone (20:00 UTC is the next day in Tokyo, for both `Totals.date` and `Weeks.today`);
  - the action stores, refuses an offset, and goes back to the machine's zone;
  - the card and the footer.
- `:server` (+1): on the JDBC database, a late London session moves to the next day after "Asia/Tokyo" and back after a different start zone;
  then nothing to do.
- Full suite: core 791 (11 skipped), server 28, phone 43, plus the SHIELD app.

**On the Mac** (`installDist`, one session 20:00–21:00 UTC):
- `TZ=UTC`: Tue 22 Dec. Settings set to Asia/Tokyo: rebuilt, Wed 23 Dec, footer "Days are local (Asia/Tokyo)".
- A restart with `TZ=America/Los_Angeles` kept Tokyo (from Settings) with no rebuild.
- A bad name was refused.
- Clearing the field went back to Los Angeles and rebuilt: Tue 22 Dec.
- Earlier, a start with a new `TZ` and no Settings value rebuilt at start-up on its own.

### WP16 · R0: golden corpus (2026-12-22)

**Built.** `playd golden <out-dir> [--fixtures <dir>]` in `:server` (`server/golden/`: `Golden.kt` runs it, `GoldenParsers.kt`, `GoldenData.kt` the
hand-made set, `GoldenJson.kt` the canonical JSON), and `./gradlew :server:golden`, which writes `rust/golden/` from the repo's fixtures. The first
corpus is 76 files, 2.5 MB: `parsers/` (45 cases, every fixture), `derive/synthetic` and `derive/handmade` (observations, seed rows and the six
derived tables as JSON Lines), and `pages/` (the report as the SHIELD and as the home server renders it, eight game pages, Replay, and
`context.json` with everything else the render took). `rust/golden/README.md` has the layout, formats, comparison rules and how to regenerate;
`api/README.md` is R4's stub. `schema/` is left to R1.

**Decisions.**
- **A command in `:server`, run through a Gradle task.** The generator needs `:core`'s main code and a real SQLite database (derive, story and the
  pages read the database), which `:server` has (`JdbcOpener`); the Gradle `JavaExec` task passes the fixtures path and pins the JVM's zone and
  locale. The fixtures are read from disk, not the class path, so `:core`'s test fixtures stay out of the server image. The code is about 650 lines
  in the image, unused by `serve`.
- **Behaviour unchanged, no new seams.** Everything already took its clock and zone as parameters (`ReportQueries.load(db, now, …)`,
  `Html.render(…, zone)`, `SteamParse.diff(…, observedAt)`, `EaSource` through `SourceContext.now`), so nothing in `:core` changed. The generator
  sets the default locale (en-GB), default time zone and `LocalZone.current` (Europe/London), a fixed `Platform.elapsed`, and a quiet `Journal`.
- **No CSP nonce exists.** The CSP allows inline script and style, so there is nothing random in a page. The CSRF value is derived from the receiver
  token (`ReceiverLogic.csrfValue`); the corpus uses a made-up token, `golden-receiver-token-not-a-secret`, and records both in `context.json`.
  Nothing in the corpus had to be a placeholder except the IGDB fixture's access token (only its expiry is golden).
- **Inputs are in the corpus, not regenerated in Rust.** `derive/synthetic/observations.jsonl` is `Synthetic.year(seed 7, 40 games, 8 played, 120
  days)` written out (smaller than the bench's year: 1,632 observations, 920 play days), so the Rust test needs no copy of `java.util.Random`. The
  hand-made set is 38 invented observations (merge by name, `primary`, user merge, split, reset, unknown minutes, two kinds of import, Mac and Android
  sessions including one across midnight and an open one, Nintendo days, a hidden game, a manual story decision) plus seed rows: Steam 480's
  achievements from the fixture through its parser, an invented game whose "Complete the story" achievement finishes it, Steam art hints, and
  `runs` rows (Nintendo's last run failed, so the warning shows).
- **Tables as JSON Lines** with SQLite's own types, rows ordered by every column; **parser outputs** as canonical JSON, the return values written
  by reflection (Kotlin property names, enum constant names). Only `observations` and `state_out` are a contract; the reflected shapes are for the
  Rust test to map.
- **Every fixture is covered**: the generator fails when a fixture under `testFixtures/resources` has no case.
- **CI.** `server-image.yml`'s test job runs `:server:golden` after the tests and fails when `git status` shows any change under `rust/golden/`;
  the path filters now include `rust/golden/**`.

**Findings for later steps.**
- **Embedded JSON in pages (R3).** Some page data is written with `org.json` (`Heatmap`, for one), so its key order is the JVM's `HashMap` order.
  The byte comparison holds for Rust only if the port writes those objects in the same key order; R3 should reproduce it or add a README rule
  comparing those embedded objects parsed.
- **JSON in text columns** (`story_result.members`, `achievements.detail_json`) has `HashMap` key order too; the README compares them parsed.
- **`story_result.sig`** is a hash of each game's inputs, golden here. A port that hashes differently will differ only in this column (and recompute
  once after switching).
- **Many delta days.** The hand-made set's few PSN and Steam snapshots give 88 `delta` play days, spread between snapshots by derive's rules; that is
  the Kotlin behaviour the corpus records, not a generator artefact.
- The pages are render-function output, not HTTP responses: headers, status codes and gzip are R4's.
- The page-corpus files are large (each page inlines all its CSS and scripts: about 130 KB a game page, 300 KB the report), so any change to the
  page scripts or CSS changes every page file. That is expected; regenerate in the same change.

**Evidence.**
- `./gradlew --console=plain -q :core:test :server:test testDebugUnitTest`: passes (`:server` 31 tests, including the new `GoldenJsonTest`).
- Determinism: two runs of `./gradlew :server:golden` gave identical trees (`diff -r` empty), and with the first run staged, a second run left
  `git diff -- rust/golden` empty. Locally on JDK 27; CI regenerates on Temurin 17 on Linux, which checks another JDK and OS.
- No personal data or secrets: the fixtures were already anonymised; the hand-made names, ids and times are invented; the settings values shown are
  placeholders, masked as Settings shows them.

### WP16 · R1: workspace and database (2026-12-22)

**Built.**
- **Workspace** `rust/`:
  - `rust-toolchain.toml` pins 1.100.0 with rustfmt and clippy; edition 2024, resolver 3.
  - Crates are in `rust/crates/`: `playd-db` (lib), `playd-core` and `playd-host` (empty libs), and `playd` (a bin that says it is not usable yet).
  - `Cargo.lock` is committed. The workspace forbids `unsafe_code`.
  - The only dependency is `rusqlite = "=0.44.0"` with `bundled`, which brings SQLite 3.55.0, the same as the Kotlin server's sqlite-jdbc 3.55.0.0.
    No other crate was needed: the tests use `std` only (their own temporary directories, no `tempfile`).
- **`deny.toml`**:
  - Checks the targets Playd builds for (Linux musl and gnu on amd64 and arm64, the Mac, `aarch64-linux-android`), so rusqlite's wasm-only
    dependencies are left out.
  - Fails on any advisory, unmaintained or yanked crate. Licences allowed: MIT, Apache-2.0 and Zlib (foldhash); add Unicode-3.0 when
    `unicode-normalization` arrives.
  - Fails on duplicate versions, wildcards and sources other than crates.io.
  - cargo deny can't list which crates may be *direct* dependencies, so WP16's list is held by review.
- **CI**, `.github/workflows/rust.yml`, on `rust/**` (PRs and main): `rustup toolchain install` (from the toml), then `cargo fmt --check`,
  `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked`, and `cargo deny check` (EmbarkStudios/cargo-deny-action@v2).
- **`playd-db`**:
  - `Db::open(path)` follows `JdbcOpener` and `JdbcSqlDb`. It makes the directory, then opens one writer connection (`busy_timeout` 5000,
    `synchronous=NORMAL`, `journal_mode=WAL`). Read-only reader connections are opened as needed, 2 by default; a caller waits up to 30 s
    for a free one, as in `JdbcSql`.
  - `Db::write(|tx| …)` is a `BEGIN IMMEDIATE` transaction on the writer. It commits if the closure succeeds, and rolls back on an error or a panic.
  - `Tx::nested(|tx| …)` joins the open transaction, as Android's nested `beginTransaction` does. If a nested level fails, the whole
    transaction rolls back even when the outer level carries on; `write` then answers `Error::RolledBack`.
  - A second `Db::write` or a `Db::read` on the thread that is inside a write panics with what to use instead. On Android the nested call
    joins the transaction; the closure API makes that `Tx::nested` and `tx.query`, and the panic catches a mistake that would otherwise
    deadlock, or read around the transaction's own changes.
  - `query(conn, sql, &[&str])` binds arguments as text, as Android's `rawQuery` does, and reads the rows whole into `Row`. `Row`'s getters
    convert as `RowsCursor` does: `long` of text is SQLite's longest leading number, and a real's text is written as the JVM writes a `Double`
    (`125.0`, `1.0E7`), since the corpus comes from the JDBC server.
  - Writes use rusqlite's typed parameters through `Tx` (it derefs to the `Connection`).
- **Schema**:
  - `schema_sql.rs` is `SCHEMA_V1` and `MIGRATION_V2_SQL` … `MIGRATION_V19_SQL` copied verbatim from `Db.kt`.
  - `schema::create` runs them in `Db.create`'s order. Building from v1 is required: SQLite stores each CREATE as written, and
    `ALTER TABLE ADD COLUMN` edits that stored text, so the v19 tables can't be written as one CREATE each and still match.
  - Version 11 is Kotlin code (`migrateV11`). It does nothing on an empty database; `create` checks that rather than assuming it.

**The Kotlin schema** (`rust/golden/schema/make.sh`, run on the Mac with the Bash sandbox off):
- The script builds `:server` (`./gradlew :server:installDist`), starts `playd serve` with `TZ=UTC` on an empty temporary data directory, a
  throwaway key and port 18479, waits for `/v1/health`, stops the server and folds the WAL back into the file.
- It writes `v19.sql`: `PRAGMA user_version = 19;`, then every `sqlite_master` row sorted by type and name, as
  `-- <type> <name> on <tbl_name>` followed by its SQL. That is 17 tables and 10 autoindexes, 119 lines. The test renders a Rust database
  with the same SELECT.
- It also makes `kotlin-v19.db`:
  - It posts three made-up observations to `/v1/observations`: two `mac` sessions, one with a title that has non-ASCII letters and a quote,
    and an `import:r1-fixture` total.
  - It restarts the server so the start-up derive fills `games`, `game_aliases`, `play_days`, `lifetime_totals` and `sessions`.
  - The receiver token is used once in a shell variable and never printed. No real play data or secrets are in either file; the secrets
    stay in the deleted temporary directory.

**Acceptance** (`cargo test`, `rust/crates/playd-db/tests/database.rs`; 6 unit tests, 13 integration tests, all pass):
- `a_fresh_database_has_the_kotlin_schema`:
  - The rendered `sqlite_master` and `user_version` equal `v19.sql`, both after normalising whitespace (the acceptance) and **byte for
    byte**, so the stored CREATE text is the Kotlin code's.
  - The journal mode is `wal`.
- `rust_opens_the_kotlin_servers_database_and_reads_it_back`:
  - A copy of `kotlin-v19.db` opens at 19 with the same schema.
  - Games, play days, sessions, lifetime totals (a null `first_played`), aliases, the observation title with non-ASCII letters, and the
    derive signature `{"sig":"v2:3:3|tz=UTC"}` read back as the Kotlin server wrote them.
  - The payload is compared by fields, not text: `org.json` on the JVM wrote `{"start":…,"end":…}` in HashMap order. This is the
    comparison rule WP16 already gives.
- `rust_writes_to_the_kotlin_servers_database`, `opening_again_changes_nothing`.
- Transactions: nested commit, a failed inner level rolling everything back, a constraint failure, a panic (rolled back, the database still
  usable), the reentrancy panic, a reader seeing the last commit while another thread's transaction is open (WAL), and text binding by
  affinity.
- Version refusals: 18 is refused, with the message below, and the file is left at 18; 20 is refused as newer.

```
$ cargo fmt --check                                    (no output)
$ cargo clippy --all-targets -- -D warnings            Finished `dev` profile …
$ cargo test                                           test result: ok. 6 passed … ok. 13 passed …
$ cargo deny check                                     advisories ok, bans ok, licenses ok, sources ok
```

**Decisions.**
- **No upgrades in Rust; older versions are refused** (recommended by the brief, kept). `Db::open` on a database at 1 to 18 fails with "the
  database is version N, older than this build (19): start the Kotlin image once to upgrade it, then this one", and leaves the file alone.
  The reasons:
  - Every database Rust can meet is at 19. `Db.VERSION` has been 19 since 2026-12-19 (#52), the home-server image first shipped
    2026-12-22 (#87) at 19, and the SHIELD runs 19.
  - A restore never carries an old file: `tools/restore` posts observations to `/v1/restore`, which writes into the current schema.
  - Porting migrations 2 to 18 means porting `migrateV11`, which needs the `art` decisions from core (`ArtDecisions`) and a clock, to serve
    no database that exists.
  - If a later version (20 and on) is added during the port, Rust gets the upgrade from 19 onwards, written as the Kotlin one, with a test
    from a v19 file.
- **R1 is amended** (the R1 line in WP16 says so): R1 is the connection, schema and migration layer plus the thin query API above. The
  ~2.5k lines of queries in `Db.kt` and `ReportQueries.kt` port with their callers in R2 to R5, where the corpus checks them. Each R step adds
  its queries to `playd-db` as functions over `&Connection` and `&Tx`.
- **Threads:** `Db` is `Send + Sync` (connections behind `Mutex`es) and is shared with an `Arc`. There is no async, as WP16 says.

**For R2 and later.**
- The R0 staleness check for `rust/golden/` should leave `rust/golden/schema/` out, or run `make.sh`, which needs the Kotlin server and
  sqlite3. The schema only changes with `Db.VERSION`; when it does, run `make.sh` and add the migration in the same change.
- **The SHIELD (R8):** a database made by Android's `SQLiteOpenHelper` also has an `android_metadata` table (its locale). Rust opens such a
  file unchanged (it only checks `user_version`), but its `sqlite_master` has that extra row. Keep the table, as Android expects it if the
  Kotlin app ever opens the file again.

### WP16 · R2a: core foundation and derive (2026-12-22)

**Built.** R2 is split (the R2 line in WP16 says so): R2a is the foundation the other R2 parts build on, plus derive. About 7.9k lines of
Rust with tests.
- **Crates** (WP16's list, exact versions): `serde_json` =1.0.157 (`arbitrary_precision`), `jiff` =1.1.1 (`std`, `tzdb-bundle-always`
  only), `unicode-normalization` =0.1.26. `deny.toml` now allows Unicode-3.0 (the Unicode tables). New dev-only crate `playd-golden`.
- **`playd-core`**, modules named after core's packages:
  - `model`: `Kind` with wire names, `GameKey`, `Observation` (`to_json`, `from_json`, `validate_for_receiver`, `parse_array`) and the
    limits (`MAX_FIELD`, `MAX_KEY`, `MAX_PAYLOAD`, `MAX_BATCH`). `ModelTest` is ported. `parseRestore` waits for `Export.restoreKey` (R4).
  - `json`: the org.json 20240303 meanings over `serde_json::Map` through the `OrgJson` trait, for objects and arrays: `opt`, `has`,
    `is_null`, `opt_string(_or)`, `opt_int(_or)`, `opt_long(_or)`, `opt_double(_or)`, `opt_boolean(_or)`, `opt_object`, `opt_array`,
    `opt_number_coerced`. `JNum` is the `Number` org.json makes of a value (Integer, Long, BigInteger, BigDecimal, Double), with Java's
    `intValue`/`longValue` wrapping and `toString`. `org_json_string` writes a value as `JSONObject.toString()` does (escaping, number text),
    `canonical`/`cmp_canonical` give the tie-break order below. A 47-row table of cases was made with a Java program against the org.json jar
    (`"3.9"`, `"1e3"`, `"0x1F"`, `"010"`, `"-0"`, `true`/`"TRUE"`, `NaN`, 2^31, 2^63, nulls, nested objects) and the Rust answers match it.
  - `zone`: `Zone` (`LocalZone`: London default, `parse` as Settings does, case-sensitive region ids, `UTC+01:00`-style ids,
    `signature`), `LocalDate`, and `Instant` (`Instant.parse`'s leniency and `Instant.toString`'s 3/6/9-digit fractions). There is no global
    current zone: every function takes the `Zone` (Kotlin's `LocalZone.current` is a global set by Settings).
  - `text`: the Kotlin and Java string meanings the ports need (list below), `fold_nfkd`/`fold_nfd` (normalise, then drop `\p{M}`) for
    `Games`, `Sgdb` and `GoalText`, and `pat`, a small matcher for the fixed regexes (Games' platform and edition tails, EA's year).
  - `derive`: `Derive.run`, `Totals` (with `Clock.parse`), `Games` (normalise, `genericTitle`, `pcTitle`, `matchName`, decisions, union-find),
    `ImportDays`, `Debounce`, `SessionSql`. `Synthetic` is not ported (only the corpus generator uses it).
- **`playd-db::derive`**: `read_derive_input` and `visibility_decisions` (`readKinds`: the U+001F-joined row, empty id/title/platform as
  null, unknown kinds and bad payloads skipped), `replace_derived` (`replaceDerived`, same statements and chunks, WP8's session rows kept),
  `signature` and `derived_signature`. The full signature the server stores is `zone::signature(&signature(conn)?, &zone)`, as in
  `DeriveRunner`. `Row`'s real text now uses `json::java_double_string`.
- **`playd-golden`** (dev-dependency of every crate that needs the corpus; section 4.1):
  - `read_text`, `read_json`, `read_jsonl(rel) -> Vec<Row>` (`Row` = `serde_json::Map`), `path`, `dir`.
  - `assert_table(rel, &rows, &TableRules { key, json_columns })`: one table at a time, as a multiset. On a difference it lists missing
    and extra rows, pairs them by `key` (or by most shared columns) into "changed" rows with only the differing columns, at most 25.
  - `assert_json(what, &actual, &expected)`, `json_diff` (paths like `$.games[3].minutes: expected 90, got 60`), `values_equal`
    (numbers by value).
  - `assert_html(rel, &actual)`: byte for byte after `normalise_html` (the CSRF meta), first differing line and column with context.
- **Frozen:** each file of `core/derive/` starts with "Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change."

**Decisions.**
- **`arbitrary_precision` on, `preserve_order` off.** With `arbitrary_precision` a number keeps its text, so `JNum` can answer as org.json
  does: `3.0` stays a Double, `3` an Integer, `12345678901234567890` a BigInteger, `1.10` a BigDecimal. Without it, serde_json makes
  every number an `f64`/`i64`/`u64` first, and `opt_string`, `toString` and large ids would differ. `preserve_order` is off: it pulls in
  `indexmap` and `hashbrown` versions that WP16 doesn't list. It would not help either, because Kotlin's key order isn't stable to copy.
  org.json's `JSONObject` is a `HashMap` on the JVM and a `LinkedHashMap` on Android, so the same payload prints in different orders on the
  server and the SHIELD. Rust's maps keep keys sorted. Nothing may depend on key order; compare parsed.
- **`payload.toString()` ties.** Two sorts break a tie on `observedAt` with the payload's text: `Derive.hiddenGames` (visibility decisions)
  and `Games.resolve` (alias decisions). All the other decision sorts (prefs, goals, art, `StoryOverride`, Dlc, IGDB pins) break ties by
  row id, and that ports as it is. The rule for Rust is: **compare the canonical text** (keys sorted, compact, org.json's escaping and
  number text) **in UTF-16 order**, with `json::cmp_canonical`. It is deterministic on every machine. The Kotlin order is the HashMap
  iteration order on the JVM or insertion order on Android, so the two Kotlin servers can already disagree. The corpus has no such tie
  (no two alias or visibility observations share an `observed_at`), so both agree on it. A test pins the Rust order. Other `toString`
  uses found, for their ports:
  - `Export.restoreKey` hashes `payload.toString()`, so the dedupe key depends on key order (R4 and R5 must decide how to match it).
  - `MAX_PAYLOAD` is checked on the UTF-16 length of org.json's text, where `</` is written `<\/`: use `json::utf16_len(&org_json_string(..))`.
  - `Ach.kt` compares `detail?.toString()` for equality: compare the parsed values instead.
- **Kotlin's `HashMap` iteration is replaced by sorted orders** (BTreeMap). Derive's output order is fixed by explicit sorts in Kotlin
  wherever it matters, and the corpus matches. Only pathological input could differ (a PSN lifetime list over more than one platform
  other than ps4/ps5; the same import date on two platforms of one game).
- **Int arithmetic wraps** as Kotlin's does (`wrapping_add`) where minutes are summed.

**Traps found (for the other R2 parts).** Each has a function in `text`, `json` or `zone`:
- Kotlin `String` comparison and `sorted()` are UTF-16 order, not Rust's code point order: they differ above U+FFFF. Use `text::cmp_utf16`.
- Kotlin `trim()` uses `Char.isWhitespace` (Unicode space separators, U+001C–U+001F; not U+0085, not U+200B), Rust's doesn't match:
  `kt_trim`, `kt_is_blank`.
- `lowercase()` and `uppercase()` are Java's root-locale case mappings (`İ` → `i̇`, final sigma not special): `text::lowercase`/`uppercase`.
- Java regex: `\s` is ASCII only, `IGNORE_CASE` folds ASCII only, `$` also matches before a final line terminator, and a greedy trailing `\s*`
  takes that terminator (`"Foo (2020)\n"` loses the `\n` too; checked on JDK 27). `\p{L}` is not Rust's `is_alphabetic` (that includes
  marks and circled letters), and `Character.isDigit` is Nd only: `is_letter`, `is_digit`, `is_letter_or_digit`, `is_mark`.
- org.json: `optString` of a number is its Java text (`3.0`, `1.0E10`), `optInt` of `"3.9"` is 3 and of `true` is the default; `optBoolean`
  accepts the strings `"true"`/`"false"` in any case. The parser is lenient (unquoted keys, single quotes, a trailing comma) and refuses
  duplicate keys. Rust parses strictly and keeps the last duplicate. No source sends either.
- `ZoneId.of` is case-sensitive and rejects some ids jiff accepts (`EST` on JDK 27): use `Zone::region`, never jiff's lookup directly.
- `Instant.parse` accepts offsets other than `Z` (JDK 12+) and fractions of 1 to 9 digits. `Clock.parse`'s fast path doesn't check the
  day of the month (`2026-02-31T…` is 3 March), and Rust does the same.

**Acceptance.** Derive through the corpus, in memory (`playd-core/tests/golden_derive.rs`) and through a fresh database
(`playd-db/tests/derive.rs`: the observations inserted, `read_derive_input`, derive in London, `replace_derived` twice, then each table
selected): `games`, `game_aliases`, `play_days`, `lifetime_totals` and `sessions` (with ids) match `derive/synthetic` and
`derive/handmade`. Rebuilding from the reversed input gives the same games, aliases and sessions. Every `DeriveTest` and `SessionRowsTest` rule is ported with
its name in snake case (41 in `derive_rules.rs`; the SQL one, "a rebuild replaces derived rows and keeps WP8 rows", is in `playd-db`), with
`GamesTest`, `ClockTest`, `DebounceTest` and `ModelTest` as unit tests.

```
$ cargo fmt --check                                    (no output)
$ cargo clippy --all-targets -- -D warnings            Finished `dev` profile …
$ cargo test                                           playd-core 41 + 41 + 2, playd-db 6 + 13 + 4, playd-golden 6: all pass
$ cargo deny check                                     advisories ok, bans ok, licenses ok, sources ok
$ ./gradlew --console=plain -q :core:test :server:test testDebugUnitTest      exit 0 (the freeze comments change nothing)
```

### WP16 · R2b: source parsers (2026-12-22)

**Built.** The pure parsing and diffing of every remote source, about 2.4k lines of Rust (with a few unit tests) and 1.9k of
integration tests, in `playd-core`:
- **`http`** (`Http.kt`, whole): `HttpRequest`, `HttpResult`, the `Http` trait (one `request(&mut self, &HttpRequest)`), `parse_retry_after`,
  and the Java text forms the sources need: `url_encode`/`url_decode` (`URLEncoder`/`URLDecoder`), `parse_rfc1123`
  (`RFC_1123_DATE_TIME`, for `Retry-After` and `Set-Cookie` `Expires`), `kt_to_long`/`kt_to_int` and Kotlin's `equals(ignoreCase = true)`.
  It holds no client: the client that implements `Http` is R5's, in `playd-host`.
- **`sources`**, a module per Kotlin file: `steam` (`SteamParse`), `psn` (`PsnParse` with `PsnAuth` and `PsnSchedule`), `psn_token`
  (`PsnTokenCall`), `xbox` (`XboxParse` and `XboxEdition`, plus `XboxAchievement`, the data class `achOf` fills), `nintendo`
  (`NintendoParse`), `ea` (`EaSource` and `EaSignIn`: the whole run, see below), `fake` (`FakeSource`), and `art_hint` (`ArtRole`,
  `ArtShape`, `ArtCand`, `ArtSet.hints`, `ArtHint`: only what the parsers return). `sources::Secrets` is `Model.kt`'s `Secrets`
  interface. A parser's `IllegalArgumentException` is `BadResponse(message)`; a diff returns `(Vec<Observation>, JsonObject)`.
- **EA is a whole run.** Its parsing lives in `EaSource.collect`, and the corpus runs that, so `ea::collect(&mut Io, state)` is the
  Kotlin run behind `Io { http, secrets, now, cancelled }` (`cancelled` is the `Thread.isInterrupted` check before each request).
  `exchange`, `sign_in_parse`, `sign_in_accept` and `sign_in_refusal` are `EaSignIn`'s.
- **Tests.** `tests/golden_sources.rs` loops over every file in `rust/golden/parsers/{steam,psn,xbox,nintendo,ea}` (13 cases), runs each
  from its own `inputs` and `state_in` as `GoldenParsers.kt` does (Xbox: `plan` with 5, then the stats files in turn per pick; Nintendo:
  one P01 device; EA: the fixtures as scripted `Ok` answers, the generator's made-up jar and the first run's `remid=REM2; Max-Age=100`),
  and compares the **whole file** parsed: observations, `state_out`, `parsed` (Rust values mapped to the Kotlin property names) and
  every extra. A case name the test does not list fails, so a new case fails until it is handled; a second test checks the corpus's
  own rule that a numbered case's `state_in` is the previous `state_out`. Breaking one value (Xbox's default edition) fails it with
  `$.state_out.editions.1000000001: expected 0, got 1`. `tests/source_rules.rs` ports the rule tests, one module per Kotlin class, with
  Kotlin's names in snake case: `SteamParseTest` (7), `PsnParseTest` (16), `XboxParseTest` (12), `XboxEditionTest` (the edition
  parts, 3), `XboxUnknownTest` (xuid and device flags), `NintendoParseTest` (7), `EaSourceTest` (7, plus a cancelled run),
  `EaSignInTest` (parse, accept, refusal) and `HttpAndFakeTest` (the fake source; `retryAfter` is a unit test in `http`). They read the fixtures from `android/core/src/testFixtures/resources`.
- **Frozen** (whole file ported, freeze comment at the top): `Http.kt`, `SteamParse.kt`, `PsnParse.kt`, `PsnTokenCall.kt`,
  `XboxParse.kt`, `XboxEdition.kt`, `NintendoParse.kt`, `EaSource.kt`, `EaSignIn.kt`, `FakeSource.kt`.
- **Not frozen** (mixed: the pure part is ported, the HTTP half is R5's): `SteamSource.kt`, `PsnSource.kt`, `XboxSource.kt`,
  `NintendoSource.kt`.
- No new crate. Shared modules (`model`, `json`, `zone`, `text`, `playd-golden`) are unchanged; `lib.rs` gains `pub mod http;` and
  `pub mod sources;`.

**Decisions.**
- **`Http.kt` ported now, not in R5.** It is 50 lines of types, a trait and `parseRetryAfter`, with no I/O, and EA's run and
  `PsnTokenCall.interpret` need its types. R5 writes the client (`ureq`, gzip, timeouts, spacing, `Retry-After`) as an `impl Http`.
- **The art hint types live in `sources::art_hint` until R2d's `art` lands.** The parsers return `ArtSet`/`ArtHint`, which are
  `core/art/Art.kt`'s, and R2d owns `art`. To avoid two agents writing one file, R2b has only what the parsers need; when `art` exists,
  these move there and `art_hint` re-exports them (or the second of R2b and R2d to merge does it). `ArtSink` (`ArtUrls.normalize`) is
  R2d's.
- **`XboxAchievement` is in `sources::xbox`.** In Kotlin it is in `ach/Ach.kt`, but `XboxParse.achOf` fills it. R2c's `XboxAch.rows`
  should take `sources::xbox::XboxTitle` and this type. The Xbox cases' `ach_rows` extra is `[]` because no fixture title has an
  `achievement` block; the test asserts that and fails with "xbox ach_rows need XboxAch.rows (R2c)" if one appears.
- **Errors where Kotlin throws something unexpected.** Kotlin lets some exceptions out that its sources don't catch; Rust returns
  them as errors with the same effect (the run fails): `SteamParse.parseGames` on an `appid` that is not a long (`JSONException`)
  is a `BadResponse`; `PsnAuth.authCode` on a bad `%` escape (`URLDecoder`'s `IllegalArgumentException`) is `Err`. R5 words those runs
  as the Kotlin source's catch-all would.
- **`HashMap` orders, again.** `EaSource` reads cached games with `keys()` (JVM `HashMap` order, Android insertion order); Rust's is
  sorted. With at most 40 games the only difference is the slug order inside the `recentGames` query, not the observations (they follow
  the reply). Over 40 games the batches differ, as they already do between the SHIELD and the server. `EaSignIn.parse` checks keys in
  sorted order, which only decides which message a body with two faults gets. `PsnParse.artOf`/`XboxParse.artOf` use a `HashMap` only
  for lookups.

**Kotlin oddities found (behaviour kept, not fixed).**
- `NintendoParse.diff` drops state days older than 120 days, then a play on such a day (a late answer about an old day) is "first
  sight" again and re-emits. Its dedupe key is the same as before, so the database ignores it.
- `EaSource` emits a total of 0 minutes for a game with a real last session and no playtime (`mass-effect-legendary-edition` in the
  corpus): `row.minutes > before` with `before = -1`.
- `XboxParse.parseMinutes` matches the stat name with Kotlin's `equals(ignoreCase = true)`, so `MınutesPlayed` (dotless ı) counts.
  Ported as such.
- `SteamParse.diff`: a `rtime_last_played` under 100000 falls back to the stored `lp` rather than to null.

**Small differences, all outside anything a source sends** (noted in the code):
- Kotlin's `toIntOrNull`/`toLongOrNull` and `Character.digit` read any Unicode decimal digit (`P٠١` is generation 1); Rust reads ASCII.
- `PsnParse.durationSeconds` sums `BigDecimal`s; Rust sums exactly to 18 fraction digits in `i128` (`None` past about 10^14 weeks).
- Kotlin's `toDoubleOrNull` reads Java hex floats (`0x1p3`); Rust doesn't.
- `RFC_1123_DATE_TIME` is lenient about number widths; Rust reads 1 or 2 digits for the day and 2 for hour, minute and second, 4 for
  the year (what servers send). `URLDecoder`'s replacement of bad UTF-8 is `from_utf8_lossy`'s.
- `EaSource.parseLibrary`'s `take(512)` is in UTF-16 units and can split a surrogate pair; Rust drops the whole pair.

**For R5 (what is left of the sources).** Each `collect` except EA's:
- `SteamSource`: the key (`steam.apikey`) and SteamID checks, `GetOwnedGames` daily (23 h) or `GetRecentlyPlayedGames`, the error
  texts (`steam HTTP 403 (key rejected?)` …), "no games" on an empty full fetch, `art_hints` into the art sink, `steam::diff` with
  `owned_at` on a full fetch. Port `SteamParseTest`'s two source tests.
- `PsnSource`: `psn::decide` (skip with the state unchanged), `auth_plan`, the refresh grant (`psn_token::request(refresh_body)` and
  `interpret`) and the NPSSO grant (authorize with `follow_redirects: false`, `auth_code` of `location`), storing a rotated refresh
  token and `refresh_exp`, paging with `next_offset` (200 a page, 10 pages), 1.1 s between Sony requests, the `PsnHandoff` for the
  trophy phase (R2c), `psn::diff` then `stamped`.
- `XboxSource`: title history, `art_hints`, `XboxAch.rows` into the ach sink (R2c), `plan(…, 5)`, stats calls with the 1.1 s gap, the
  12 s budget, `x-ratelimit-remaining` under 20, 429, 401/403 (`REJECTED`), other 4xx as minutes unknown, the `XboxHandoff`, then
  `xbox::diff`. Port `XboxParseTest`'s three source tests.
- `NintendoSource`: the session-token exchange, devices, daily summaries per device with the moon headers (`X-Moon-TimeZone` is the
  configured zone's id), `update_required`/401 messages, the `app_version`/`app_build` state overrides, `art_hints`, `nintendo::diff`.
- `EaSource`: build `ea::Io` from the run's context (`cancelled` from the 20 s limit) and call `ea::collect`; the receiver's
  `POST /v1/ea-session` (R4) calls `sign_in_accept` and answers `sign_in_refusal`.
- `FakeSource`: `fake::collect(now, state)`.
- The `RemoteSource` shape (`name`, `collect`) and `SourceContext` (http, secrets, log, clock, art and ach sinks) are R5's to define;
  `http::Http` and `sources::Secrets` are the traits to build them on.

**Acceptance.**

```
$ cargo fmt --check                                    (no output)
$ cargo clippy --all-targets -- -D warnings            Finished `dev` profile …
$ cargo test                                           playd-core 45 + 41 + 2 + 2 (golden_sources) + 57 (source_rules), playd-db 6 + 13 + 4,
                                                       playd-golden 6: all pass
$ cargo deny check                                     advisories ok, bans ok, licenses ok, sources ok
$ ./gradlew --console=plain -q :core:test :server:test                       exit 0 (the freeze comments change nothing)
```

### WP16 · R2c: achievements and story (2026-12-22)

**Built.** Everything in `core/ach/` that does no I/O, about 7.5k lines of Rust in `playd-core::ach` (with 40 unit tests) and 3k of
integration tests, plus the story store in `playd-db`:
- **`ach::row`** (`Ach.kt`'s `AchRow`, `AchStatus`, `AchBudget`, `AchLimits`, `XboxAch.row`/`rows`). `XboxAchievement` is R2b's
  `sources::xbox::XboxAchievement` (re-exported), and `xbox_rows` takes R2b's `XboxTitle`. `AchRow::same_as` compares `detail` parsed,
  not by `toString()` (the brief's trap).
- **`ach::steam`, `ach::psn`, `ach::items`, `ach::items_psn`, `ach::xbox_dates`**: the parsers, planners, matchers and merges of
  `AchSteam.kt`, `AchPsn.kt`, `AchItems.kt`, `AchItemsPsn.kt` and `XboxDates.kt` (Steam player stats, schema icons and global
  percentages; PSN trophy titles, the title-to-NP mapping, name matching and the multi-set rows; the item planner with its icon and
  rarity passes; PSN trophy pages and the auth plan; Xbox unlock pages, the 360 icon fallback, `summarize` and `plan`).
- **`ach::gpg`** (`AchGpg.kt`, whole): `parse` and `total_observation`.
- **`ach::story`, `ach::story_override`, `ach::story_results`, `ach::dlc`, `ach::story_coverage`** (`Story.kt`,
  `StoryOverride.kt`, `StoryResults.kt`, `Dlc.kt`, `StoryCoverage.kt`, whole): the classifier, decisions, the recompute with its
  signatures and time budget, DLC campaigns, and the coverage report.
- **`ach::jregex`**: a small backtracking engine with Java's meanings for the patterns `core/ach` uses. `Story.kt`'s patterns need
  lookahead and lookbehind (`\bat least\b(?!\s+(easy|…)\b)`), which the `regex` crate lacks and nothing on WP16's crate list has. It
  has ASCII `\s\d\w`, `\b` by `isLetterOrDigit`, `\p{L}`/`\p{N}`, lazy quantifiers, `$` before a final line terminator, and ASCII case
  folding for `(?i)`. It runs only over achievement names and descriptions (short), so backtracking cost is not a concern; the
  library-sized recompute test below is the check.
- **`ach::icon`** (the part of `ArtUrls` the icons need: `normalize`, `icon`) and **`ach::igdb_lite`** (the fields of
  `IgdbMeta.parse` the story and DLC rules read: name, genres, modes, `ttb_normally`, add-ons): local ports so R2c doesn't depend on
  R2d's `art` and `igdb`, written at the same time. Whichever of R2c and R2d merges second should switch `ach` to R2d's modules and
  delete these two.
- **`StoryStore` returns `Result`.** The trait has an associated `Error` and every method returns `Result<_, Self::Error>`;
  `recompute` is generic over the store and returns `Result<StoryStats, S::Error>`. Kotlin's store throws instead. Tests use
  `Infallible`.
- **`playd-db::story`**: `DbStoryStore` (`DbStoryStore.kt`) on a `&Connection` (the recompute runs in one `Db::write`, which makes
  its write atomic, as the Kotlin's nested transaction does), plus `trophies`, `recent_manual_finishes`, `played_finishes`
  (`PlayedChoice.finishes`), `result` (`DbStoryStore.result`) and `IGDB_SOURCE_RANK`. `why` is cut to 400 UTF-16 units like
  `take(400)`.
- **The played carry-over takes its input from the caller.** `overrides()` adds a hand "finished" on a played page (`played|<igdb
  id>`) to the library keys matched to that IGDB id, but only for ids still marked played (`Db.playedGames`). Working that set out
  needs `PlayedChoice.entries`, which checks platform ids against `PlayedPlatforms.storedIds` (built from `IgdbPlatforms.NAMES`).
  That belongs with the report port. Until then `DbStoryStore::with_played(conn, ids)` takes the set, and `new(conn)` carries nothing
  over. The corpus has no played rows, so the golden tables don't depend on it; a test covers both cases.
- **Small additive changes elsewhere.** `playd-golden` gains `read_fixture(rel)`, which reads
  `android/core/src/testFixtures/resources/<rel>` (shared fixtures, not copied). `lib.rs` gains `pub mod ach;`, and `playd-db` gains
  `pub mod story;`. R2b's `golden_sources.rs` now fills the Xbox `ach_rows` extra with `xbox_rows` instead of asserting no title has
  an `achievement` block. The corpus still has none, so the reflected shape (`detail` as its JSON) is unchecked until one appears.
  `model`, `json`, `zone` and `text` are unchanged.
- **One crate:** `sha2` (=0.11.3, `default-features = false`, on WP16's list), for `StoryResults.signature`. `cargo deny` passes with its
  dependencies (digest, block-buffer, crypto-common, hybrid-array, typenum, cpufeatures, cfg-if, libc).

**`sig` matches exactly.** `StoryResults.signature` is SHA-256 of a plain text (no JSON), first 10 bytes in hex, and the Rust builds
the same text. In `playd-db/tests/story.rs`, both golden sets (`derive/synthetic`, 41 games, and `derive/handmade` with its `seed/`
rows, 12 games) go through observations, seeds, derive and `recompute`. `story_result` then matches the Kotlin table row for row, with
`sig` compared as text and `members` compared parsed. A second recompute finds nothing stale, so the stored signatures are the ones
the next run computes. So a database the Kotlin server wrote will not be recomputed from scratch when the Rust one takes over.

**Tests.**
- `tests/golden_ach.rs` loops over every file in `rust/golden/parsers/ach` (6 cases) and maps the Rust results to the reflected
  shapes. A case it doesn't know fails.
- `tests/story_rules.rs` ports `StoryTest` (34 tests). `tests/dlc_rules.rs` ports `DlcTest` and `StoryMergeTest` (17), except the
  rendering test, which is R3's.
- `tests/story_recompute.rs` ports `StoryStage2Test`'s recompute and decision tests (12) over an in-memory store: classifier
  states, hand decisions, any-of/all-of, named campaigns, unchanged-means-no-work, changed inputs, the time budget, single-game
  recompute, stored decisions, trophy versus story decisions. The library-sized test uses a port of `java.util.Random(42)`, so it
  builds the same 350 games (20,225 items): about 7.5 s in a debug build, under a second in release. The bound is loose (20 s) because
  the Kotlin's is for the JVM.
- Unit tests port `AchItemsTest`, `AchIconsTest`, `AchTest`'s Steam/PSN/Xbox row cases, `GpgTest`'s parse tests and the
  `AchItemsPsn` cases. The page and route tests are R3's and R4's.

**Frozen** (whole file ported, freeze comment at the top): `Story.kt`, `StoryResults.kt`, `StoryOverride.kt`, `StoryCoverage.kt`,
`Dlc.kt`, `AchGpg.kt`.
**Not frozen** (pure part ported, the run is R5's): `Ach.kt` (`SteamAch`/`PsnAch`/`XboxAch` runs, `AchSink`, the handoffs),
`AchSteam.kt`, `AchPsn.kt` (`PsnAch.run`, `HttpApi`), `AchItems.kt` (`SteamItems.run`/`runIcons`/`runRarity`), `AchItemsPsn.kt`
(`PsnItems.run`, `PsnItemsAuth.fetch`/`blockedReason`), `XboxDates.kt` (`XboxDates.run`). `DbStoryStore.kt` is also unmarked: the
played carry-over's input and `playedCompletions` wait for `PlayedChoice`.

**Oddities (behaviour kept unless noted).**
- **DLC item order.** `StoryResults.recompute` passes `Dlc.resolve` the items of a `HashMap` keyed by game key, flattened in JVM hash
  order. Rust takes them in the game's key order (`game_aliases` order). Only the order of add-ons *detected from endings* in a game with
  several keys could differ. None of the corpus games does, and the stored `members` match.
- `Ach.kt` compares rows by `detail.toString()`, which depends on key order. Rust compares the parsed objects, so two rows equal in value
  but built in a different order count as the same. That only saves a write.
- `String.take(n)` can split a surrogate pair. Where Kotlin would keep the lone high surrogate, Rust either drops the pair (item
  fields) or stores U+FFFD (`why`, which SQLite would have stored as U+FFFD anyway).
- `org.json` parse leniency (single quotes, unquoted keys) isn't copied: a stored payload that only `JSONObject` would accept is skipped
  as unparseable. Every stored payload is written by the code itself, so none is like that.

**For R3 (rendering).** `AchView` and `StoryView` (the achievements and story cards, the story picker, the coverage table's page), the
DLC rendering test in `DlcTest`, `StoryStage2Test`'s card and page tests, and `AchTest`'s page parts. They read `playd-db::story::result`
and `AchRow`.

**For R5 (the collect phases).** Each one wraps a pure part already here:
- **Steam:** `SteamAch.run` over `steam::plan`/`parse`/`player_url`; `SteamItems.run`, `runIcons` and `runRarity` over `items::plan`,
  `icon_plan`, `rarity_plan`, `parse_schema`, `parse_percentages` and the URLs.
- **PSN:** `PsnAch.run` with its `HttpApi` (titles pages, the mapping call, 1.1 s spacing) over `psn::parse_page`, `parse_mapping`,
  `match_by_name` and `to_rows`; `PsnItems.run` and `PsnItemsAuth.fetch`/`blockedReason` over `items_psn::auth_plan`, `parse_page`
  and `merge`.
- **Xbox:** `XboxDates.run` with the `XboxHandoff` over `xbox_dates::plan`, `parse_page` and `summarize`; `XboxAch.rows` into the ach
  sink from R2b's title history (`row::xbox_rows`).
- **GPG:** `Db.commitGpg` and the `/v1/gpg` route over `gpg::parse`/`total_observation`.
- **Shared:** `AchSink` and the handoffs; the `Db.kt` writes (`commitAch`, `commitAchItems`, `commitIcons`, `commitRarity`,
  `commitAchDates`) and reads (`achItemCands`, `achDatesStored`); the story recompute after each run (`DbStoryStore` with the played
  set). R2c ported only the `Db.kt` parts needed to build `story_result`.

**Acceptance.**

```
$ cargo fmt --check                                    (no output)
$ cargo clippy --all-targets -- -D warnings            Finished `dev` profile …
$ cargo test                                           playd-core 85 + 41 + 17 (dlc_rules) + 1 (golden_ach) + 2 + 2 + 57
                                                       + 12 (story_recompute) + 34 (story_rules), playd-db 7 + 13 + 4 + 4 (story),
                                                       playd-golden 6: all pass
$ cargo deny check                                     advisories ok, bans ok, licenses ok, sources ok
$ ./gradlew --console=plain -q :core:test :server:test                       exit 0 (the freeze comments change nothing)
```

### WP16 · R2d: goals, prefs, art, IGDB and setup (2026-12-22)

**Built.** The pure logic of `core/goals`, `core/prefs`, `core/art`, `core/igdb` and `core/setup`, about 7.7k lines of Rust in
`playd-core` and `playd-db`, and 4k of tests:
- **`goals`** (`Goals.kt`, `GoalText.kt`, `GoalIcons.kt`): decisions and their payloads, `parse`/`parse_body`, `sheet`, `story_decision`,
  `story_differs`, `touches_story`; the text form (`goals::text`: slug, parse, format, templates, suggest); the icon set
  (`goals::icons`, the SVGs as raw strings).
- **`prefs`** (`Prefs.kt`): `Pref`, `PrefDecision` (with the platform correction), `GamePrefs`, `parse`/`parse_body`, `current`.
- **`art`**: `Art.kt` (roles, shapes, origins, statuses, `ArtHint`, `ArtSink`, `ArtCand`, `ArtSet`, `ArtRef`), `art::urls`
  (`ArtUrls`: the host list, the CSP, `normalize`, `display_url`, `large_url`, `icon`), `art::uri` (`java.net.URI`'s parser, which
  `normalize` and the Nintendo link use), `art::decision` (`ArtDecision.kt`), `art::image_choice` (`ImageChoice`, `ImageChoices`
  without `applyTo`) and `art::sgdb` (`Sgdb.kt`: the API addresses, `SgdbId`, parsing, matching, picking, the planner, the limits,
  the writes and the run's constants).
- **`igdb`**: `Igdb.kt` (queries, `IgdbId`, parsing, the platform table, matching), `igdb::meta` (`IgdbMeta.kt`: trim, parse, the
  columns, `brief`), `igdb::pin`, `igdb::run` (`IgdbRun.kt`'s planner, limits, writes, credentials, `stored_token`, `parse_token`),
  `igdb::discover` (`Discover.kt`: refresh, ranks, games, search results, rank) and `igdb::bulk_played` (`BulkPlayed.kt`, and
  `PlayedChoice.platforms`, which it needs).
- **`setup`**: `Setup.kt` (fields, shapes, masks, `parse`, `SetupStore`, `SetupActions` with save and the Nintendo sign-in),
  `setup::sign_in_code` (`SignInCode.kt`) and `setup::nintendo` (`NintendoSignIn.kt`: PKCE, the link, the exchange through the
  `Http` trait). `sha2` =0.11.3 (no default features) is the SHA-256.
- **`kt`**: the small Kotlin and Java behaviours several of these need (`take`/`takeLast` in UTF-16 units, `lines()`, `toLongOrNull`
  with Unicode digits, Java's `\b`, `isISOControl`, `URLEncoder` with `%20`).
- **`playd-db::art`** (`Db.kt`, the SQL word for word): `insert_rows`, `stamp_after`, `get_state`/`put_state`, `goal_decisions`,
  `pref_decisions`, `replay_art`, `store_art_choice` (takes the observations to store: `Resolve.ArtChoice` is R3's),
  `upsert_art_hints`, `artwork_game`, `sgdb_tracked` (the tracked part of `sgdbGames`, with every match and image row so the caller
  adds Start Playing and played games), `commit_sgdb`, `pin_sgdb`, `set_art_choice`, `igdb_plan` (the caller passes the saved IGDB
  ids), `commit_igdb`, `pin_igdb`, `igdb_briefs`, `played_briefs`, `igdb_meta_missing`.
- **Tests.** `tests/golden_igdb_sgdb.rs` loops over every file in `rust/golden/parsers/{igdb,sgdb}` (26 cases) and compares `parsed`
  and the extras (`choose`, `pick`) whole; an unknown case fails. Ported rule tests, Kotlin's names in snake case: `goals.rs`
  (`GoalsTest`, logic), `setup.rs` (`SetupTest` and `SignInCodeTest` without the routes and page), `art.rs` (`ArtDecisionTest`,
  `ImageChoiceTest`, `SgdbPinTest`, `PrefsTest`, logic), `sgdb.rs` (`SgdbTest` without the run), `igdb.rs` (`IgdbTest` without the
  run), `bulk_played.rs`, `discover_urls.rs` (`DiscoverTest`'s refresh and ranking, `ArtTest`'s URLs and sink). `playd-db/tests/art.rs`
  runs the SQL on a real file: replay once and idempotent, the user's match never overwritten, stamping, the IGDB plan and briefs.
- **Frozen**: `GoalIcons.kt`, `GoalText.kt`, `Goals.kt`, `Prefs.kt`, `Art.kt`, `ArtDecision.kt`, `IgdbMeta.kt`, `IgdbPin.kt`,
  `BulkPlayed.kt`, `Setup.kt`, `SignInCode.kt`, `NintendoSignIn.kt`.
- **Not frozen** (partly ported): `ImageChoice.kt` (`applyTo`, R3), `Sgdb.kt` (`SgdbRun.run`, R5; `SgdbId.JS`, R3), `Igdb.kt`
  (`IgdbId.JS`, R3), `IgdbRun.kt` (`run`, `search`, `ask`, the client: R5), `Discover.kt` (`Discovery.choice`, R3's `WantToPlay`).
- **Shared modules.** `sources::art_hint` now re-exports `art::{ArtCand, ArtHint, ArtRole, ArtSet, ArtShape}`; the types moved to
  `art` (R2b's decision), so the parsers compile unchanged. `lib.rs` gains `goals`, `kt`, `art`, `igdb`, `prefs`, `setup`; `playd-db`
  gains `art`. Nothing else in the shared modules changed.
- **R2c's stand-ins are gone.** `ach::icon` and `ach::igdb_lite` (R2c's local copies, written while `art` and `igdb` did not exist)
  are deleted: `ach::items`, `items_psn`, `gpg` and `xbox_dates` call `art::urls::icon`, and `ach::story` and `ach::dlc` read
  `igdb::meta::parse` (`IgdbInfo`, `IgdbRelated`; `ttb_normally` is `ttb.normally`, positive only, as before). The two parsed the same
  fields the same way, and R2c's tests (the `story_result` goldens included) pass unchanged.

**Decisions.**
- **The Nintendo sign-in and `SetupActions` are whole.** They need only the `Http` trait, so the routes in R4 call them as they are.
  The caller keeps the pending sign-in (`SetupActions.pending`, Kotlin's `@Volatile` field) and serialises calls; `SignInCode`'s
  `@Synchronized` is the caller's lock too. Randomness is passed in (`random` fills bytes or picks below a bound); R4 gives it the OS
  generator.
- **`Goals.kt`'s story types.** `story_decision` returns `GoalStory` and `ach_row` reads `GoalAchRow`, in place of R2c's
  `StoryOverride` and `AchRow`, so the two steps did not share a file; R4's `storeGoal` maps between them.
- **`storeGoal` and `storePref` are not in `playd-db` yet.** They need R2c's story overrides and R3's played games; the reads and
  `stamp_after`/`insert_rows` they are made of are here.
- **Inputs that Kotlin reads through other packages are parameters.** `igdb_plan` takes the saved ids (`wantedGames`, `playedGames`),
  `sgdb_tracked` returns the tables for `WantToPlay.artworkInput`, `tailscale_host` is a copy of `ReportLink.tailscaleHost`, and
  `PlayedPlatforms.ids`, `PlatformIcons.IDS` and `WantToPlay.MAX_TITLE` have local copies: R3 owns them and should point these at its
  own.

**Kotlin oddities found (behaviour kept, not fixed).**
- **JVM `HashMap` order.** `Discover.games` lists the feeds' keys in `HashMap` order before a stable sort by day; the port computes the
  JVM order (`String.hashCode` buckets in a table of 16: studio, similar, gems, popular, recent, soon). Android's `JSONObject` keeps
  insertion order, so the SHIELD and the server already differ on ties.
- **org.json is lax, serde is strict.** Bodies and stored JSON that org.json would accept but are not JSON (single quotes, unquoted
  keys, a trailing comma) are refused; org.json refuses repeated keys where serde keeps the last. No caller sends either.
- **Instants beyond `java.time`'s range** (a year past 1,000,000,000) throw in Kotlin; `utc_year`, `stored_token` and `parse_token`
  return `None` instead.
- **`NintendoSignIn.code`** lets `URLDecoder`'s `IllegalArgumentException` out on a bad `%` escape (a 500); the port says "That is not
  the Select this account link".
- **Kotlin `take(n)`** can split a surrogate pair; the port drops the half character (a Rust string cannot hold it).

**What R3, R4 and R5 need from R2d.**
- **R3 (views):** `ImageChoices.applyTo` with `ArtPick`, `GameArt` and `ArtRow`; `SgdbId.JS`/`IgdbId.JS` in the page script;
  `Discovery.choice` (a `WantToPlay`); `prefsByKey`, `savedArt`, `savedArtAll`, `artRows`, `igdbMatches`, `igdbDetail` in `playd-db`;
  the saved and historical inputs of `sgdbGames` on top of `sgdb_tracked`; pointing the local copies above at R3's own.
- **R4 (requests):** `POST /v1/goals` (`storeGoal`, with R2c's `StoryOverrides`), `/v1/prefs` (`storePref`), `/v1/art`
  (`Resolve.parseArt` then `store_art_choice`), `/v1/setup` and `/v1/setup/nintendo` (`SetupActions`, with a secure random and the
  secrets store as `SetupStore`), and the sign-in code route (`sign_in_code::redeem`).
- **R5 (collect):** `SgdbRun.run` and `IgdbRun.run`/`search`/`ask` over `Http`, using the planners, limits, `api` queries, parsers,
  `parse_token`/`stored_token`, `SgdbWrite`/`IgdbWrite` and `commit_sgdb`/`commit_igdb`; `Discover.refresh`'s `ask` is the same client.

**Checks** (in `rust/` unless noted):

```
$ cargo fmt --check                                    ok
$ cargo clippy --all-targets -- -D warnings            ok
$ cargo test                                           all pass (R2d adds 26 golden cases, 81 ported tests, 4 database tests)
$ cargo deny check                                     advisories ok, bans ok, licenses ok, sources ok
```

### WP16 · R3a · Shared report code and main page (2026-12-22)

- `playd-core::report::html::render` produces both forms of the main report, including Settings. The database test in
  `playd-db/tests/report_page.rs` rebuilds the handmade data, recomputes story decisions, calls `report_queries::load`
  and renders at the clock and zone in `pages/context.json`. Both `report.html` and `report-server.html` match after
  the existing CSRF normalisation. The corpus and comparison rules are unchanged.
- `report::jvm_json` writes the small JSON objects embedded in the page in JVM HashMap bucket order, including the
  heatmap. This reproduces the JVM corpus. It does not emulate tree bins for large sets of colliding keys. Observation
  payloads still use R2a's rules. The hidden games list preserves first-hide order and moves a restored game to the
  end if hidden again. Story recomputation now reads the played games from the database.
- `playd-core/build.rs` runs npm ci and tsc under Cargo's output directory using the Android core package lock,
  tsconfig and TypeScript sources. It also reads the brand SVGs and both Android colour files. Platform logos and
  app icons use include_bytes! from the core resources. R6 needs these inputs and Node with npm in the builder
  (CI uses Node 22). The runtime needs none of them on disk. No new crates.
- The fully ported Kotlin files carry the decision 11 comment. The following split covers the remaining files and
  the unfinished parts of modules R3a started. Freeze each when its last part lands.
  - **R3b** owns all eight `pages/game-*.html` files. Finish GamePage, GameHeader, AchView, AchFilter, StoryView,
    GoalView, IgdbView, ReportData's GameDetail, PlayedChoice.detail, WantToPlay.detail and PlayedPlatforms'
    tracked header and options. Reuse ArtView and AchIcon. Add ReportQueries.loadGame, loadStoryDetail,
    loadItems(keys) and Db.igdbDetail. Use the shared database builder in `playd-db/tests/common`.
  - **R3c** owns `pages/replay.html`, Replay, ReplayPage, ReplayArt, ReplayDownload, DiscoverView, BulkPlayedView,
    TvStatus, PhonePair, Qr, ReportLink.qr and ServerPanel pairing. Add ReportQueries.loadReplay and its helpers,
    loadStatus and Db.savedArt. Cover views without saved HTML with their Kotlin tests.
  - **R4** owns Resolve's request parsing and writes, ReportWeb, routing, headers, and serving the embedded assets.
    Keep shared key and address helpers consistent with the pages. R5 owns network calls and ReplayCover.

### WP16 · R3c · Replay, Discover and the remaining report views (2026-12-22)

- `playd-db/tests/replay_page.rs` uses `tests/common` to rebuild the handmade database, recomputes stories, then calls
  `report_queries::load_replay`, `replay::compute` and `replay_page::render` at the clock, year and zone in
  `pages/context.json`. The result matches `pages/replay.html` byte for byte with the existing `assert_html`.
  No golden files, comparison rules or dependencies changed. The page embeds R3a's compiled Replay and PNG download scripts.
- The query reads local play days and a wider UTC window for sessions and unlocks. The local year decides which
  timestamps count. An undated prior lifetime still gets the 1970 first-seen sentinel. Live and imported minutes
  both count, with overlapping dates counted once in the source note. The TV query reads only recent tracked days,
  their game names and sources. `saved_art` returns both the selected art and the retry and full-size poster state.
- The Discover and bulk views use R2d's catalogue logic and R3a's page helpers. Temporary samples from Kotlin's
  `REPORT_SAMPLE_OUT` matched the Rust HTML for Discover with chart history, toolbar search and pasted matches byte
  for byte. The committed tests use the Kotlin cases directly. The QR tests check all ten versions against Kotlin's
  mask and module-row checksum at capacity, read the payload back, check the error-correction blocks and reject
  a flipped module. Pairing drops an oversized MagicDNS name and retains the private LAN address.
- Added the decision 11 freeze comment to Replay, ReplayPage, ReplayArt, ReplayDownload, DiscoverView, BulkPlayedView,
  TvStatus, PhonePair, Qr, ReportLink and ServerPanel. `Discovery::choice` completes and freezes `igdb/Discover.kt`.
  R3b completes the game reads in ReportQueries. Db still has writes
  and host work. R4 owns routing, cookies, request validation and writes, including the Replay cover route.
  R5 owns ReplayCover and network access. No device or live source was used.
- Checks passed in `rust/` with `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
  `cargo test --locked` and `cargo deny check` (advisories, bans, licenses and sources). In `android/`,
  `./gradlew :core:test :server:test` passed with 780 core tests passed, 11 skipped and 31 server tests passed.

### WP16 · R3b · Game pages (2026-12-22)

- `playd-db::report_queries::load_game` resolves the current alias, reads this game's totals, days, latest facts,
  preferences, goals, artwork and cached IGDB details, and reads the newest 200 sessions with the full count.
  Imported days belong in history and before-tracking time. The detail query keeps them out of tracked time.
  The ending picker uses the stored story result and the same ordered achievement items, including icons, as
  the achievements page. Related IGDB entries link to the first matching library key outside the current game.
- `playd-core::report::game_page::render` handles tracked games, Start Playing picks and games marked played by
  hand. `ach_view::page` renders the full achievements list. Both use the shared assets and scripts from R3a.
  Session bars use local midnight boundaries, including 23-hour and 25-hour days. The timeline lists the start
  once even when a session draws on two days.
- `playd-db/tests/game_pages.rs` rebuilds the handmade database with `tests/common`, recomputes story results,
  parses each game route from `pages/context.json`, loads the detail and renders it at the corpus clock and zone.
  **All eight game pages match byte for byte** under the existing CSRF normalisation. No corpus, comparison or
  dependency changes. Two more database tests cover regrouping, session limits, IGDB pins and library links.
  The 22 tests in `playd-core/tests/game_page.rs` include the full achievements page, saved and historical games,
  collections, DLC, goals, IGDB and platform corrections. These additional views have no separate HTML corpus files.
- Passed in `rust/` with `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
  `cargo test --locked` (535 passed) and `cargo deny check`. In `android/`, `./gradlew :core:test :server:test`
  passed. No device changes or live source calls.
- The eleven completed Kotlin report files carry the decision 11 freeze comment. With R3c merged, ReportQueries.kt is also complete and frozen.
  Db.kt still has other callers to port. R3c owns Replay, the remaining views, pairing, status and saved artwork.
  R4 must wire the game and achievements routes, saved-game lookups and edit actions into the receiver.
  Network fetches stay in R5.

### WP16 · R4a · HTTP receiver and differential suite (2026-12-22)

- `playd-core::receiver` parses the Latin-1 head and handles token, cookie, CSRF, origin and size checks.
  `playd-host::receiver::serve` takes an already bound listener and an injected Host. The caller blocks in accept.
  At most eight workers handle one request each with ten-second socket timeouts. Buffered and close-delimited
  responses share the same writer. No new external dependencies, production entry point or image changes.
- Authentication precedes body reads. Only the root accepts a token link. The derived cookie opens game,
  achievements, Replay and cover routes. The phone token can request that cookie through POST /v1/report-session.
  Origin takes priority over Referer and Kotlin compares the host and port case-insensitively. The scheme is
  not compared. A preconnect closes silently. Kotlin consumes the first byte beyond 16 KiB before returning 400.
  Leaving that byte unread caused a TCP reset in the first Mac boundary test.
- Real R3 reads cover GET /, /game/<key>, /game/<key>/achievements, /replay and /replay/cover/<id>.
  Saved and played keys must be active before any cache lookup. R5 will refresh missing metadata and art and
  implement ReplayCover's bounded HTTPS stream. GET /v1/health, /ea-signin, /favicon.svg, /manifest.webmanifest,
  the four app icons and bundled /platforms/ logos are public. POST /v1/search and /v1/observations exercise the
  receiver with fake services. Neither the search backend nor observation storage is complete.
- The test JVM uses the real ReceiverLogic and Response with an ephemeral loopback socket. The Replay year check
  now takes the same injectable clock as the render, defaulting to Instant.now in production. ReportWeb.gamePage
  takes saved-detail and art lookups so the test can use only SQLite. The two copies come from the same closed
  Golden.handmadeDb. The script checks every table against the seed at the end of each mode. There are no
  post-write claims yet. No Kotlin file newly qualifies for a freeze. ReceiverHttp, ReportWeb, ReceiverServer,
  Host and Db each have work left.

**Remaining R4 ownership.** Extend the same script and test hosts. For each write or rejected write, compare
all tables immediately after the request and again after any queued derive runs under test control. Use sorted
rows with ids, parsed JSON in JSON columns and byte equality for blobs. Inject clocks and deterministic ids at
creation, including dedupe keys. Keep the page corpus and its comparison rules unchanged.

- **R4b · Ingest, backup and phone data.** Finish POST /v1/observations with the real sink, GET /v1/export,
  POST /v1/restore and /v1/gpg, and GET and POST /v1/android-icon/<package>. Add the shared after-write
  comparison to the suite. Check duplicates, restore keys, export cursor headers and NDJSON by row, Android
  and GPG runs, achievements, icon bytes, replayed art and derived tables. Exercise 1 MiB, 5,000 rows,
  export byte paging, GPG counts, PNG limits, bearer scopes and rollback.
- **R4c · Report decisions.** POST /v1/resolve, /v1/art, /v1/story, /v1/goals and /v1/prefs. Include attach
  of a Played entry, decision ordering, synchronous rebuild, manual observations, art and match tables,
  story recomputation, goal progress and invalid decisions. Compare the reloaded pages after edits.
- **R4d · Lists and catalogue.** POST /v1/continue, /v1/want, /v1/want/move, /v1/want/search,
  /v1/discover and /v1/played/bulk. Finish /v1/search and include /v1/art-options and legacy /v1/thumbnails
  (also present in ReceiverHttp). Use fixture services for IGDB and SteamGridDB. Compare escaped results,
  saved ordering, played platforms, bulk cache eligibility and atomic saves, completion rows and cache changes.
- **R4e · Setup and scheduling.** POST /v1/setup, /v1/setup/nintendo, /v1/ea-session, /v1/sign-in,
  /v1/server and /v1/refresh. Compare fake secret-store changes, one-time code consumption, cookies, QR output,
  run records and booked jobs, including SHIELD exclusions, wrong-origin cases and the smaller body limits.
  R5 supplies real secrets, scheduler, source clients, search and cover fetches behind the tested interfaces.

**Checks.** In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
`cargo test --locked` (568 passed) and `cargo deny check` passed. In android/,
`./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (780 core passed, 11 skipped,
31 server passed). Regeneration left the corpus unchanged. `python3 rust/golden/api/run.py` matched 494 cases
(242 each for home and SHIELD, five saved and five unprovisioned), with both copies unchanged in every mode.
No device, real credential, user database or live source was used.

### WP16 · R4b · Ingest, backup and phone data (2026-12-23)

- The Rust receiver now writes observations and restores through the same transaction. Only a new row requests
  derive. An accepted batch containing Android data gets one Android run even on an all-duplicate retry, with
  the number stored across the whole batch. A restore with new rows and any art decision replays the SGDB
  and IGDB choices and advances their separate markers. The data commit, run and art replay are separate as in Kotlin.
- Export estimates the page from SQLite blob lengths plus 160 bytes per row, reads one extra id for `X-More`,
  then streams the chosen id range. An append between the headers and body cannot change that range. Restore
  ignores exported ids. For a missing key the hash includes the JVM's payload text, including insertion order
  within a HashMap bucket. The restore parser recovers that order from the input for nested objects too.
  The shared JVM writer has the same limitation as R3 for pathological treeified HashMap buckets.
- GPG totals, achievement summaries and items share a transaction. A successful push queues derive and story
  even without new totals. The run counts new items, while the response counts new observations. An aborted
  item insert rolls everything back before the failed run is recorded. SQL and request data stay out of that error.
- Phone uploads check the package against aliases and hidden keys, then decode and re-encode a 144×144 PNG.
  GET requires the report cookie. The suite checks bytes in SQLite and on the wire. The phone draws ARGB_8888.
  Direct-colour PNGs use ImageIO's unfiltered rows, level-four zlib and 32 KiB chunks. The pure Rust deflater
  produced different bytes. WP16's `png` =0.18.1 and `flate2` =1.1.9 with the zlib backend share one
  `miniz_oxide` version, keeping the duplicate ban. R6 should check static zlib linkage in the musl builds.
  Byte equivalence for unusual palette and transparency conversions outside the phone fixtures is unverified.
- Newly frozen Kotlin files are `Export.kt`, `db/PhoneIconRows.kt` and `host/PhoneIcons.kt`. Model still has
  source interfaces, and Db, ReceiverHttp and ReceiverServer have other writes and host work left. No image,
  production entry point, device, real credentials, live source or user database was involved.

**For R4c–e.** Add cases through `suite`'s `request` and `post` in `rust/golden/api/run.py`. After every POST,
including rejected ones, `compare` reads every table in both disposable copies, with sorted rows, ids, parsed
JSON columns and exact blobs. It runs again after `drain` on the two child processes' stdin. Both must report
the same queue state. Kotlin `ReceiverWrites` takes a clock and request callback. Rust uses `Host::now` and
`Host::request_derive`. In the test hosts a flag defers work until drain, then the normal signature check,
rebuild, derive run and story recompute execute with the London corpus clock and zero CPU time. Keep synchronous
rebuilds inside their route. Supply ids at decision creation as in the saved fixture. The seed triggers abort
on observation key or item id `fixture-failure`, so rollback tests can fail after earlier inserts succeed.

**Checks.** In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
`cargo test --locked` (572 passed) and `cargo deny check` passed. In android/ with JDK 17,
`./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (780 core passed, 11 skipped,
31 server passed). Regeneration left the corpus unchanged. `python3 rust/golden/api/run.py` matched 708 cases
(349 each for home and SHIELD, five saved and five unprovisioned).

### WP16 · R4e · Setup and scheduling (2026-12-23)

- `playd-host::setup_routes` serves POST /v1/setup, /v1/setup/nintendo, /v1/ea-session, /v1/sign-in, /v1/server and
  /v1/refresh. The shared dispatch gains one line. The home-server routes return 404 on the SHIELD, as Kotlin does when
  its hooks are null. Setup and Nintendo use R2d's whole `SetupActions`. The waiting Nintendo sign-in is a
  process-wide mutex, like Kotlin's one `SetupActions` per receiver. Another mutex stands in for `SignInCode`'s
  `@Synchronized` across issue and redeem. The EA route calls R2b's `sign_in_accept` and answers with `sign_in_refusal`.
  It stores the jar, records an `ea` run and books a catch-up.
- `Host` gains `secrets` (a `SecretStore` trait), `book_soon`, `book_refresh`, `http`, `random` and `set_zone`.
  `random` defaults to `os_random`, which reads `/dev/urandom` through std. `getrandom` is on WP16's list, but its
  wasm and UEFI dependencies would enter the lock file. No crate was added. R6 should confirm the image has
  `/dev/urandom` (Docker provides it even `FROM scratch`). `SecureRandom.nextInt` is ported exactly for the sign-in
  code: four bytes big-endian, `>>> 1`, then Java's rejection loop.
- `playd-core::refresh` is `Refresh.kt` (parse, `run_at`, `force_psn`, the constants), with RefreshTest's rule tests.
  The scheduler is R5's. Both test hosts book with the server Scheduler's rule as if no early run has started.
- `/v1/server` `time-zone` sets the zone, keeps or removes `time.zone` and rebuilds synchronously only when the zone
  changed. It records the derive run with the host clock and zero CPU, then recomputes story results either way, as
  `DeriveRunner.runNow` does. A failed rebuild records `SQLiteException`, the server JDBC driver's class. That path is
  unverified. `urls` and `default_zone` come from `Host::server_status`, so R5 may want a cheaper accessor.
- Kotlin test seams, no behaviour change. `ServerActions.handle` takes `random` (default `SecureRandom()`).
  `DeriveRunner.clock` replaces `Instant.now()` in its `runs` rows. `ReportWeb.setupActions` builds Settings'
  `SetupActions` with its `changed` hook. `ReceiverSecrets` (in ReceiverServer.kt) holds the EA and sign-in writes with
  an injected client factory, clock and booking. ReceiverServer creates it per request with `UrlHttp(5_000, 8_000)`,
  as before.
- The test hosts share fakes. The secret store is seeded with a 64-zero `phone.token` (pairing checks its shape;
  routes still check the placeholder), `psn.refresh` and the IGDB token keys, so clearing is visible. The scheduler
  records `{"soon"}` and `{"refresh","run_at","force_psn"}`. The client logs each request and answers by fixture
  value (Nintendo codes `fixture-code-*`; EA cookies `fixture-ok`, `-blank`, `-refused`, `-down`, `-busy`, others
  503). Random bytes count up from 0. Each host rewrites `<host>.fakes.json` on every change, and `compare` checks
  both after every POST and drain. ea.session and the code record are compared parsed: org.json writes HashMap order.
- Cases: auth, CSRF and Origin/Referer; 411/413/truncation at 64 KiB, 4 KiB and 1 KB; every Setup shape and the keys
  it clears; bookings, except for the Tailscale name. Nintendo covers the start URL, state, link errors, four
  exchange failures, success and replay. EA covers scope, body errors, 422 and 502 kinds, rotated cookies and a
  4,096-byte body. Refresh covers bad consoles and booking moves. On the home server: pairing before and after a
  Tailscale name, five zone changes with two rebuilds, and codes. Codes cover links and QR, forgiving input,
  first and later sign-ins with cookies, a counted wrong try, replacement, five wrong tries and a used code. The
  SHIELD returns 404 for /v1/server and /v1/sign-in. Unprovisioned: 503 for sign-in and 401 for browser routes;
  refresh still books.
- Unit tests in `setup_routes` cover what the fixed context cannot reach: no `PLAYD_URL` (the browser's address, or
  the "Set PLAYD_URL" refusal), a missing phone token, HTTPS-only addresses and `nextInt`'s rejection branch.
- Unverified: the Nintendo 15-minute expiry and the code's expiry (the corpus clock is fixed; R2d's unit tests cover
  both), a booking failure's 500 "not booked", the Journal lines (Rust has no log yet; Kotlin's say which action ran,
  never a code), and concurrent requests racing the Nintendo sign-in.
- Newly frozen: `Refresh.kt`. ServerActions (`status`, `startZone`), ReceiverServer, ReportWeb, DeriveRunner
  (`request`) and ReceiverHttp still have unported parts.

**What R5 still needs.** A real `SecretStore` (the AES-GCM files and key, and the CLI's `secret`/`setup-code`, which
should share `CODES`). The Scheduler's hourly, catch-up and early runs behind `book_soon`/`book_refresh`, with
`lastEarlyStart`, the PSN force carried into the run, and `force_psn` at run time. `UrlHttp` behind `Host::http`. A
journal for the routes' log lines. `ServerActions.status`/`startZone` and the zone at start-up. Derive CPU time and
the story budget in `derive_now`.

**Conflicts to expect with R4c/R4d.** `playd-host/src/lib.rs` (the new `Host` methods at the end of the trait),
`receiver.rs` (one dispatch line), `examples/golden_api.rs` (imports, `Fixture` fields and the new trait methods),
`GoldenApi.kt` (imports, fakes and the hook list), `run.py` (the `setup_cases` call before `storage_cases`, and the
fakes check at the end of `compare`), and `ReportWeb.kt` (the hook list).

**Checks.** In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
`cargo test --locked` (579 passed) and `cargo deny check` passed. In android/ with JDK 17,
`./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (780 core passed, 11 skipped,
31 server passed). Regeneration left the corpus unchanged. `python3 rust/golden/api/run.py` matched 1,001 cases
(518 home, 464 SHIELD, 5 saved and 14 unprovisioned). The fake comparison was checked by changing one Rust booking
label, which failed at the first EA sign-in. No device, real credential, user database, Keychain or live source was used.

### WP16 · R4c · Report decisions (2026-12-23)

- The Rust receiver now serves POST /v1/resolve, /v1/art, /v1/story, /v1/goals and /v1/prefs from `playd-host::decisions`,
  behind the shared browser-action checks and the 64 KiB limit. `playd-core::report::resolve` ports Resolve's parsing and
  observations. `playd-db::decisions` ports storeStoryOverride, storePlayedCompletion, attachPlayed, storeGoal and storePref,
  each inside one write transaction. `/v1/art` uses R2d's `store_art_choice`, so the art and match tables change with the
  stored decision. A refusal is a 400 with Kotlin's message and anything else a 500 "storage failed".
- Resolve folds a merge with a played entry into the tracked game first. Each attach commits separately, and a
  Completed carried to an unfinished game recomputes its story. The remaining actions are stamped one second apart
  after the latest alias, assign or visibility row. Derive and the story recompute then run inside the request
  (`playd-host::derive::run_now`, DeriveRunner.runNow). Resolve, goal and story requests share one lock, as Kotlin's
  resolveLock. A goal list or story-goal progress stores the story decision R2d's GoalStory implies when it differs from
  the latest in force, then recomputes that game. Trophy decisions skip the recompute.
- Kotlin test seams, no behaviour change: `ReportWeb.Decisions` holds the five hooks with an injected clock, id
  source, derive runner and story runner, and `hooks` passes `Instant.now`, random UUIDs and the Host runners as
  before. The Db writers and `ImageChoice.observations` take `newId`; DeriveRunner.runNow and StoryRunner.run gain Db
  overloads, and runNow takes a clock. Both test hosts number ids `fixture-<n>` per process, so a refused request that
  already took ids must take the same number in Rust. The `Host` trait gains `new_id`, plus `cpu_ms` (0, as
  `Platform.cpu`) and `elapsed_ms` (monotonic) with defaults. The Rust test host's server panel now reads the
  observation count live, as Golden.status does.
- Kotlin oddities kept: GameHeader's `data-saved` lists the saved preferences in a `HashMap<Pref, Int>`'s order. Enum
  hashes are identity hashes, so with two or more of rating, favourite and bookmark the order changes between JVM runs.
  Rust uses declaration order, and the suite reloads only game pages with at most one of them set. A resolve whose
  attach succeeds but whose later action is refused answers 400 with the attach committed; the suite does not send one.
  A played entry with an unknown platform id is skipped entirely (both sides agree).
- Unverified: a derive failure's run record names "SQLiteException" or "Exception" (no test forces one). Rust writes
  no journal lines yet. Bodies use serde, so org.json's lenient non-JSON is refused, as in R2d.
- No Kotlin file is newly frozen. Resolve.kt keeps `KeyRef.catalogueTitle`. ReportWeb, ReceiverHttp, Db, DeriveRunner
  (`request`, the debounce) and StoryRunner (journal lines) have parts left. No new crates.

**For R5.** A production `Host` needs a random UUID for `new_id` (no crate on the list makes one yet) and the
platform's CPU time. The Journal lines of the decision hooks, DeriveRunner and StoryRunner remain to port.

**Checks.** In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
`cargo test --locked` (585 passed, 13 of them new in `playd-core/tests/resolve.rs`, from ResolveTest) and `cargo deny check` passed.
In android/ with JDK 17, `./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (780 core passed,
11 skipped, 31 server passed); IgdbPageTest's source-text check follows the new `newId` argument. A forced regeneration left
the corpus unchanged. `python3 rust/golden/api/run.py` matched 1,214 cases (602 each for home and SHIELD, five saved and five
unprovisioned). No device, real credential, user database or live source was used.
After rebasing onto R4e: DeriveRunner.runNow's `clock` defaults to R4e's `DeriveRunner.clock`, so one clock serves both. Together
with R4e, `cargo test --locked` passed 592 and `run.py` matched 1,507 cases (771 home, 717 SHIELD, five saved, 14 unprovisioned).

### WP16 · R4d · Lists and catalogue (2026-12-23)

- The Rust receiver now answers POST /v1/continue, /v1/want, /v1/want/move, /v1/want/search, /v1/search, /v1/discover,
  /v1/played/bulk, /v1/art-options and the legacy /v1/thumbnails, all through `reportAction`'s checks and 64 KiB body.
  The routes and `DiscoverStore`'s search, bulk and report logic are in `playd-host::catalogue`. The list writes and
  Discover's reads are in `playd-db::lists`, with `Db.kt`'s and `DiscoverStore.kt`'s SQL word for word. The dispatch
  table gains one arm, which replaces R4a's search arm. No new crates.
- IGDB and SteamGridDB are reached only through the `Catalogue` trait (`Host::catalogue`). `igdb_ask(endpoint, query)`
  stands for `IgdbPhase.ask`: `Err(Invalid)` for busy, not set up or paused, `Ok(None)` for a failed request. Rust owns
  `IgdbRun.search`'s query, the parse, the cut to ten and the "IGDB is unavailable" answer. `saved_details` stands for
  `IgdbPhase.savedDetails`, `art_options` for `SgdbPhase.artOptions`, `igdb_configured` for `IgdbPhase.configured`.
  `Host::new_id` gives decision ids and replaces `Host::search`. Kotlin's `recent` and `offered` maps are process-wide
  statics, as Kotlin's `object` holds them. The `recent` lock also serialises search and report, like `@Synchronized`.
- Kotlin seams, with no behaviour change: the list writes (`storeContinue`, `storeWant`, `moveWant`, `storePlayed`,
  `storePlayedMany`, the private `storeListDecision`) take a clock and an id supplier with today's defaults.
  `ContinueChoice.observation` and `WantToPlay.Move.observation` take an id. `DiscoverStore` is public. Its `bulk` and
  `report` have overloads with an `IgdbAsk` interface, a saved-details function, the UTC day, clock and ids. The
  production overloads delegate to them with `IgdbPhase` and `LocalDate.now(UTC)`.
- The suite's two hosts answer from the invented `rust/golden/api/catalogue.json` (see the api README). Each IGDB answer
  leads with a game named after the query's hash, so query text is compared too. GoldenApi.kt fills Discover's shelves
  with `DiscoverStore.refresh` before copying and adds a trigger that aborts IGDB game 1009's completion row. A counter
  in each host supplies decision ids. The Rust host now counts observations for the server card at render time, as
  `Golden.status` does, so reloaded home-server pages match. `catalogue_cases` covers auth, CSRF, the limits and wrong
  methods on each path, and the main report and game pages reloaded after writes. It also covers drops across a merged
  game's keys, escaped titles, Start Playing order including a refused move, which takes an id in both, and both
  searches with their failures. Discover covers marks, unmarks, `open`, platform edits as sets, dismissals and
  restores, and shelves from tracked and historical tastes. Bulk covers browse and match pages, saves with duplicates,
  already played games, completions, unoffered ids, and fetched or missed details. One save rolls back after its played
  rows are inserted. The artwork picker covers all five roles and the legacy addresses. Matches and ratings come from
  restored decisions.
- `playd-db/tests/lists.rs` covers stamping a second apart, one drop per key, the played-many rules and a refused move.

**Unverified edges.** Bodies that org.json accepts but are not JSON, and repeated keys, behave as R2d describes.
The "Not interested" list uses R3's JVM order. Colliding HashMap buckets keep sorted insertion order, which matched
with three dismissals but is not proven for larger sets. A played preference with a non-numeric key fails Discover
with a 500 in both (Kotlin's `toLong` throws).

**Frozen.** No Kotlin file is newly complete. `DiscoverStore.kt` keeps `refresh` and `due` for R5. `Db.kt`,
`ReceiverHttp.kt`, `ReceiverServer.kt` and `ReportWeb.kt` have other routes.

**What R5 needs.** Implement `Catalogue` for the real server. `igdb_ask` is `IgdbPhase.ask` over `IgdbRun.ask`, with
the lock, credentials, `block_until` state and the one-request-a-second client. `saved_details` is `fetchSaved`: the
missing ids, the pause, credentials, plan, run and `commit_igdb`, swallowing failures. `art_options` is
`SgdbPhase.artOptions`, checking the lock, pause and key before `artwork_game`, then one `SgdbRun` fetch whose pick is
not stored. `igdb_configured` reads the secrets. `new_id` is a random UUID. `DiscoverStore.refresh` and `due` remain
for the collect run.

**Checks.** In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`,
`cargo test --locked` (576 passed) and `cargo deny check` passed. In android/ with JDK 17,
`./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (780 core passed, 11 skipped,
31 server passed). Regeneration left the corpus unchanged. `python3 rust/golden/api/run.py` matched 1,188 cases
(589 each for home and SHIELD, five saved and five unprovisioned). No device, real credential, user database or live
source was used.

After rebasing onto R4e and R4c: the list writes share R4c's one id counter (`fixture-<n>` in both test hosts, one
`Host::new_id`), R4a's `Host::search` is gone in favour of `Host::catalogue`, and `catalogue_cases` runs before
`decision_cases` because its artwork cases expect the seed's matches. Together `cargo test --locked` passed 596 and
`run.py` matched 1,987 cases (1,011 home, 957 SHIELD, five saved, 14 unprovisioned).

### WP16 · R5a · Host foundation (2026-12-23)

- **HTTP client** (`playd-host::http_client`, `UrlHttp.kt`). `UrlHttp::new()` (10 s connect, 15 s read) or `with_timeouts`
  gives an `Arc` with the per-host spacing table. `handle(Cancel)` gives an `impl Http` that refuses to send once its
  cancel flag is set. It uses ureq without its own redirects, status errors, idle connections or proxy, and rustls with
  ring and webpki-roots. The JDK's rules it keeps:
  - redirects followed by hand: 300 to 307 except 304 to 306, same scheme only, POST becomes GET except on 307, 20 at
    most, 308 not followed;
  - the JVM's `User-Agent: Java/17` and `Accept` when a request sets none, and `Accept-Encoding: gzip`, decoded with flate2
    when `Content-Encoding` says gzip in any case;
  - response headers lower-cased, keeping the **first** value of a repeated header (`getHeaderFields` lists them in
    reverse and Kotlin takes `last()`), `Set-Cookie` lines in reverse, and `Retry-After` from the **last** one;
  - 4 MiB for a 2xx body, 4,096 bytes for an error body, lossy UTF-8;
  - each failure reported by its Java class name (`SocketTimeoutException`, `UnknownHostException`, `ConnectException`,
    `SSLHandshakeException`, `ZipException`, …).
  Spacing waits before a request and stamps after the response, as Kotlin does. Seven tests run against a scripted
  loopback server.
- **Secrets** (`secrets.rs`, `FileSecrets.kt`). `<key>.enc` is a 12-byte IV, then AES-256-GCM ciphertext and its tag,
  with the key name as AAD. Files are written through `<key>.tmp` with mode 0600, in a directory with mode 0700. The key
  file is 32 raw bytes, or a passphrase of at least 32 characters after Kotlin's `trim`, hashed with SHA-256. Lookup is
  `PLAYD_KEY_FILE`, then `/run/secrets/playd_key`, then `/keys/playd.key`, which is made on first start; a key inside the
  data directory is refused. Kotlin's messages and its `ensureToken` log lines are unchanged. Seven tests.
- **CLI** (`cli.rs` plus `playd/src/main.rs`, `Cli.kt`/`Main.kt`): `serve` (the default), `token`, `setup-code`,
  `secret set|list|delete` and `help`. Values come from stdin, or from a no-echo prompt (`stty -echo`) when both ends are
  a terminal; never from argv. Usage errors exit 2 and failures print `playd: …` and exit 1. Sign-in codes use
  `setup::sign_in_code` through the store, the same records as the route's. The development-only `golden` command stays
  Kotlin's.
- **Collect run** (`collect.rs`, `Collect.kt`). `RemoteSource { name, collect(&mut SourceContext, Option<JsonObject>) ->
  Result<Diff, CollectError> }`. `SourceContext` holds the client, `HostSecrets`, zone, `ArtSink`, `AchSink`, clock and
  cancel flag. Each source runs on its own thread, limited to the lesser of 20 s and what remains of the 60 s cap; a
  timeout sets the flag and logs "timed out". It handles the PSN force, the commit, the hand-overs and art hints, a `runs`
  row with CPU time and byte deltas, and the journal line. Then the phases in Kotlin's order with the same time checks:
  achievements (over 12 s left), derive and story (already whole), SteamGridDB and IGDB (over 8 s each), with their
  catch-up bookings. `run_with` takes the client factory and sources, so tests inject them.
- **Scheduler** (`scheduler.rs`, `Scheduler.kt`). One "collect" thread waits on a Condvar until the soonest booking:
  hourly, one catch-up or one early run. It has no other timer, and with nothing due it sleeps once. Every Kotlin rule
  is kept: `collect.json`, `firstDelay`, `bookRefresh` through `Refresh.runAt` and `lastEarlyStart`, the PSN force
  carried into the run, and the log lines. Four unit tests.
- **Production host** (`server_host.rs`, `ServerHost.kt` plus `ServerPlatform` plus `ServerActions.status`/`startZone`).
  - Ids are random UUID v4 from getrandom.
  - CPU time is utime plus stime from `/proc/self/stat` at 10 ms a tick; bytes are `/proc/self/net/dev` without `lo`.
    Off Linux they are 0 and -1, as `Platform`'s defaults.
  - Log lines go to `StdoutJournal`: machine-zone stamps, the last 40 kept for Settings.
  - The zone at start-up is Settings', else `TZ`.
  - `server_status` is Settings' panel. `Host::http` is the real client at 5 s/8 s. `request_derive` is the debounced
    runner.
  - `Catalogue` is `Unavailable` until R5c: IGDB answers "unavailable", artwork options are refused and saved games fetch
    nothing. `replay_cover` is `None`.
- **`playd` binary.** It runs Kotlin's `serve` sequence. A manual run on a temp data directory and port 18473 served the
  sign-in page (401 at `/`), `/v1/health` (`{"ok":true}`), `setup-code` and `secret list`, then stopped.

**Decisions.**
- rustls uses ring, not aws-lc-rs, so the musl build needs no CMake. The ring provider constructor is marked deprecated
  in 0.23.49 and is used under an `allow` with a comment.
- The JVM's request defaults are copied (User-Agent, Accept), so servers see the same headers as from the Kotlin image.
  Connections are closed after each request, as Kotlin's `disconnect()` does.
- Sources run on threads that can't be killed. A timed-out source's thread is left behind with its sinks, and its flag
  makes every further request fail at once (Kotlin's `future.cancel(true)` interrupts it). Its sinks are dropped, so
  late hints or hand-overs are lost, as in Kotlin.
- Before calling R5b, the stub sources repeat their Kotlin source's checks that make no request:
  - Steam: the API key, then the id;
  - PSN: the schedule's skip with its log line, the forced fetch and the NPSSO check (`auth_plan`);
  - Nintendo: the session; Xbox: the OpenXBL key.
  So a server without keys writes the same `runs` rows as Kotlin. The phase stubs do nothing, which is what the Kotlin
  phases do without keys.
- The machine zone is `TZ`, else UTC. The image has no zoneinfo; only a Mac without `TZ` differs, where the JVM reads
  `/etc/localtime`.
- No shutdown hook: catching SIGTERM needs `unsafe` (forbidden) or a crate, so there is no "stopping" line. Writes are
  atomic (SQLite and rename), so a kill loses at most the request in flight.
- The receiver binds `0.0.0.0:<port>`, like `InetSocketAddress(port)`. A failure is logged as "receiver cannot listen on
  N: BindException" (or `SocketException`, or `IllegalArgumentException` outside 0 to 65535).

**Kotlin changes.**
- Test seams: `Collect.run` gains `http` and `now` parameters defaulting to `UrlHttp()` and `Instant::now`, so behaviour
  is unchanged. `Scheduler.earlyForcesPsn` and `lastEarlyStart` become `internal`.
- New test-source probe: `HostProbe.kt`.
- **Newly frozen:** `FileSecrets.kt`, `Cli.kt`, `Scheduler.kt`, `Main.kt` (except `golden`), `Inbox.kt` (`plan` ported
  too), `NetBytes.kt`, `core/host/Http.kt` (`UrlHttp`), `Collect.kt` and `Sources.kt`. The sources and phases they call
  keep their own status.
- Not frozen: `ServerHost.kt` (its `Catalogue` and `ReplayCover` are R5c's).

**Unverified edges.**
- TLS was not tried against real hosts. webpki-roots is not the JDK's cacerts; HTTP/2 is never used, and neither is it
  by `HttpURLConnection`.
- CPU time assumes `USER_HZ` is 100.
- PID 1 in a container ignores SIGTERM without a handler. R6's compose file needs `init: true` (or tini), or `docker
  stop` waits 10 s and kills.
- A source stuck in a blocking read past its 20 s keeps its thread until the read times out (at most 15 s more).
- On a Mac without `TZ`, the journal stamps and default zone are UTC where Kotlin's are local.
- `next_run` counts from the monotonic clock, as Kotlin's `getDelay`.

**What R5b plugs into.** Replace the bodies of `SteamSource`, `PsnSource`, `NintendoSource` and `XboxSource` in
`playd-host::sources` (each returns `NOT_PORTED` after its first checks).
- Each source's `collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError>`
  uses:
  - `ctx.http` (`Box<dyn Http + Send>`; set `min_spacing_ms: 1000` for PSN and Nintendo);
  - `ctx.secrets` (`HostSecrets`: `get`, `put`, `has`);
  - `ctx.now()`, `ctx.clock()`, `ctx.log()` and `ctx.is_cancelled()`;
  - `ctx.art.add(...)` for artwork hints;
  - for PSN and Xbox, `ctx.ach.psn = Some(PsnHandoff { access, titles, now })` and `ctx.ach.xbox = Some(XboxHandoff {
    titles, xuid, remaining, now })`, plus `ctx.ach.add(row)` for Xbox's achievement rows.
- `CollectError::Source(msg)` is a `SourceException`. `Unexpected(class)` is anything else; `?` on a `SourceException`
  converts.
- The run already handles the PSN force (`with_force_next`), commits, stores the hand-overs, art hints and ach rows
  (through `phases::commit_ach_rows`, which R5c fills), and writes the `runs` row.
- Test each through `collect::run_with` with a fake `MakeHttp`, as `examples/host_probe.rs` does for EA.

**What R5c plugs into.**
- `playd-host::phases`: `achievements(&mut Phase, Option<PsnHandoff>, Option<XboxHandoff>) -> Result<i32, String>`,
  `sgdb(&mut Phase) -> Result<(), String>`, `igdb(&mut Phase) -> Result<i32, String>` and `commit_ach_rows(&dyn Host,
  &[AchRow])`.
- `Phase { host, http, rx_so_far, wall_left_ms, now }`. `Err` is the Java class name the run logs. Each module's doc
  comment lists the R2c/R2d parts to wrap.
- A real `Catalogue` for `ServerHost` (replacing `server_host::Unavailable`), as R4d's notes describe, and
  `Host::replay_cover` (`ReplayCover`).
- `DiscoverStore.refresh`/`due` go inside `igdb`.

**Checks.**
- In rust/: `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` (625
  passed) and `cargo deny check` passed.
- In android/ with JDK 17: `./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (791 core
  passed, 11 skipped; 31 server passed). Regeneration left the corpus unchanged.
- `python3 rust/golden/api/run.py` matched 1,987 cases (1,011 home, 957 SHIELD, five saved, 14 unprovisioned).
- The new `python3 rust/golden/host/run.py` matched:
  - secrets in four write/read directions (raw and passphrase keys, each side writing for the other);
  - 29 CLI commands (stdout, stderr and exit codes, then each store read by both sides);
  - 46 scheduler cases (10 first delays, 36 booking sequences);
  - one collect run with Steam, PSN, Nintendo, Xbox, EA and the fake source at a fixed clock with scripted EA answers.
    It compared 17 tables, the log, the requests, the bookings and the secrets afterwards. JSON is compared by value
    (org.json writes keys in hash order) and derive's own timings are masked.
- No device, real credential, user database, Keychain or live source was used. Secret values were compared by SHA-256
  and never printed.

### WP16 · R5b · Sources (2026-12-23)

- **Sources** (`playd-host::sources::{steam, psn, nintendo, xbox}`, `SteamSource.kt`, `PsnSource.kt`, `NintendoSource.kt`,
  `XboxSource.kt`). R5a's stubs are replaced by the whole `collect` of each, over R2b's parsers:
  - Steam: `GetOwnedGames` when `owned_at` is missing or 23 h old, else `GetRecentlyPlayedGames`; "no games" on an empty
    full fetch; art hints; `steam::diff` with `owned_at` on a full fetch.
  - PSN: the schedule's skip, the refresh grant, then the NPSSO grant (authorize without redirects, the code from
    `location`, the token call); a rotated refresh token is written to the secrets with `refresh_exp`; 200-title pages
    with `next_offset`, at most 10; the `PsnHandoff`; `psn::diff`, then `stamped` and `refresh_exp`.
  - Nintendo: the session-token exchange (POST), owned devices, then daily summaries per device with the moon headers
    (`X-Moon-TimeZone` is the context's zone), the `update_required`/401 messages, the `app_version`/`app_build`
    overrides kept on the state.
  - Xbox: title history, art hints, `xbox_rows` into `ctx.ach`, `plan(…, 5)`, stats calls with 10 s and 6 s timeouts,
    stopping on `x-ratelimit-remaining` under 20, a 429, a failed call or the 12 s budget; 401/403 is `REJECTED`, other
    4xx is minutes unknown; the `XboxHandoff` when the history has a xuid; `xbox::diff`.
  - Error texts, log lines and the order of requests are the Kotlin ones.
- **Spacing** (`sources::pace`). Kotlin's three unofficial sources space their own requests (`lastRequestAt + GAP_MS`,
  then `Thread.sleep`) and leave `minSpacingMs` at 0. A `Spacer` does the same: 1,100 ms for PSN, Nintendo and Xbox,
  counted from the end of the previous answer, and the first request never waits. `Pace` is the seam: `Pace::real()`
  is a monotonic clock and the cancel flag's sleep, and tests pass a fake clock. `sources::enabled_with(host, pace)` builds
  the list; `enabled(host)` uses the real pace.
- **Tests** (`playd-host/tests/sources.rs`, 10, plus one unit test). They port `SteamParseTest`'s two source tests and
  `XboxParseTest`'s three, in snake case. Rust-only tests cover the time budget on the fake clock, the 1,100 ms sleeps
  asked for by PSN and Nintendo, the refresh token rotation and hand-over, a cancelled sleep that sends nothing more (real
  pace, under a second), and one `collect::run_with` run with a fake factory (the `runs` rows and state).
- **Differential** (`python3 rust/golden/host/run.py`; `--sources` runs only this part). A new probe command, `sources
  <dir> <case.json>`, is a section at the end of `HostProbe.kt` and `examples/host_probe/r5b_sources.rs` (two lines in
  `host_probe.rs`). Each of 68 cases is one or more collect runs on one database:
  - the answers are scripted from the fixtures, with fake tokens only;
  - a fake millisecond clock is moved on by each answer's latency and by the sleeps the sources ask for.
  Both sides must give the same tables, log, requests (time, method, URL, headers in order, body, spacing, redirects,
  timeout), sleeps, bookings, secrets (by SHA-256), the hand-overs (token and xuid hashed) and the Xbox ach rows. On top:
  - two requests of one spaced source are at least 1,100 ms apart on the fake clock;
  - each case's log has a line chosen for it, so a case can't drift into matching trivially.
  The cases cover:
  - every source over four runs (Steam full, recent, then full a day on; PSN fetch, skip, then due with a rotated token;
    Nintendo twice; Xbox plans);
  - PSN: forced by an early run; paging by `nextOffset` and by `totalItemCount`; the 10-page cap; refresh rejected then
    NPSSO; NPSSO only; titles 401 then NPSSO; all rejected; the authorize answering 200, 401, 500 or a bad `%` escape;
    the token answering bad JSON, no access token, 429, a network error or 503; titles that are bad JSON, 401 on page 2
    or 429; no keys; an expired or kept `refresh_exp`; a seeded skip;
  - Steam: 401, 403, 500, 429, a network error, no games, bad JSON, a non-numeric `appid`, an empty recent list, no id,
    and an id given as a profile URL with a key that needs encoding;
  - Nintendo: the token answering 400, 401, 500, bad JSON, an empty `id_token` or only an `access_token`;
    `update_required` with a seeded override, and the override kept; moon 400, 401, 429 or a network error; bad
    devices or daily summaries;
  - Xbox: ach rows; a low budget on the history or after a stats call; no rate-limit header; 429 with and without
    Retry-After; stats 401, 500, a network error or bad JSON; the time budget; the history answering 403, 404, 429, a
    network error or bad JSON; no xuid;
  - no keys at all.

**Decisions.**
- **Spacing lives in the source, not the client.** R5a suggested `min_spacing_ms: 1000` on PSN and Nintendo requests.
  Kotlin's requests carry 0 and the sources sleep 1.1 s themselves, so the port does the same. That keeps the requests
  identical, and the gap is Kotlin's 1,100 ms. The brief's "1 s for Nintendo" is a lower bound; Kotlin uses 1.1 s.
- **Nintendo's token body is the JVM's text.** `JSONObject().put(…).toString()` on the server writes keys in `HashMap`
  order: `session_token`, `grant_type`, `client_id`, quoted as org.json quotes. A unit test pins it. The SHIELD's Android
  org.json writes insertion order, which the server doesn't need to match.
- **Exceptions Kotlin doesn't catch are recorded by class name**, as its catch-all does:
  - Steam's non-numeric `appid` is `JSONException` (R2b's parser error now has a constant, `steam::APPID_NOT_A_NUMBER`);
  - PSN's bad `%` escape in the code is `IllegalArgumentException`;
  - `refresh_exp` past `Instant.MAX` is `DateTimeException`;
  - a sleep cut short by the 20 s limit is `InterruptedException`. That result is dropped anyway, as Kotlin's is after
    `future.cancel(true)`.
- **The differential stops each run after Xbox's `runs` row.** The phases and derive aren't run:
  - the Kotlin probe interrupts its own thread on that journal line, and Rust's `stopped` turns true;
  - the phases are R5c's, Rust's are still stubs, and Kotlin's would use the PSN hand-over;
  - derive is compared elsewhere.
  Each source is wrapped in a `Watch`. It records the hand-over and drains the ach rows, so the rows are compared as R5b's
  output, and their commit (`phases::commit_ach_rows`) stays R5c's to test.
- The probes run with `TZ=America/New_York`, so the PSN skip line's local time is a real conversion, the same on both
  sides.

**Kotlin oddities found (behaviour kept).**
- PSN: when the refresh grant's titles are refused, the NPSSO grant runs next. If it gives no refresh token, the
  `refresh_exp` from the refused step is still written (case `psn-titles-401-then-npsso`).
- PSN: a refresh token rotated by a grant is stored even when its titles are then refused and the run fails.
- Xbox: the 12 s budget is checked only before each stats call, so a slow call can run until its 6 s timeout.
- The spacing gap counts from the end of the previous answer, so a slow answer doesn't shorten the next sleep.

**Kotlin changes.**
- Test seams, defaults unchanged:
  - `PsnSource`, `NintendoSource` and `XboxSource` take `clockMs` and `sleep` (defaults `System::currentTimeMillis` and
    `Thread.sleep`);
  - `Collect.run` takes `sources` (default `Sources.enabled(c)`) before `now`.
- `CollectJob.kt` names its `catchUp` argument. Since R5a's `http`/`now` parameters, its trailing lambda bound to `now`,
  and `:app:compileDebugKotlin` failed on main. It compiles again, and behaviour is unchanged.
- **Newly frozen:** `SteamSource.kt`, `PsnSource.kt`, `XboxSource.kt`, `NintendoSource.kt`.

**Unverified edges.**
- No real host was called: TLS, gzip and real Sony, Nintendo, OpenXBL and Steam answers are R5a's client and the R0
  fixtures.
- No case times a source out. The 20 s limit is wall time, so a source cut off in the middle isn't compared; the
  cancelled sleep is tested on the Rust side only.
- `Pace::real` is monotonic; Kotlin's `currentTimeMillis` follows the wall clock, so a clock step changes Kotlin's gap,
  not Rust's.
- `refresh_exp` years past 9999 (`Instant.toString()`'s `+` form) are not checked.

**For R5c.** Nothing in `phases` or `collect.rs` changed. The hand-overs and rows arrive as R5a described:
- `ctx.ach.psn`: the access token, every title of the fetch, and `now`;
- `ctx.ach.xbox`: the titles, the xuid, the requests left and `now`;
- `ctx.ach.add`: one Xbox row per title with an `achievement` block, through `phases::commit_ach_rows`.
When `commit_ach_rows` lands, the probe's `Watch` can stop draining the rows, so the `ach` table is compared too.

**Checks.**
- In rust/, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` and
  `cargo deny check` passed: 636 tests, 11 of them new.
- In android/ with JDK 17, `./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed: 791 core
  tests (11 skipped) and 31 server tests. Regenerating left the corpus unchanged. `:app:compileDebugKotlin` passed.
- `python3 rust/golden/api/run.py` matched 1,987 cases: 1,011 home, 957 SHIELD, five saved and 14 unprovisioned.
- `python3 rust/golden/host/run.py` matched:
  - secrets in four directions, 29 CLI commands, 46 scheduler cases and the R5a collect run;
  - the 68 source cases: 167 requests, with 89 spaced gaps checked.
- No device, real credential, user database, Keychain or live source was used. Secrets and tokens in the probes are
  `FIXTURE-…` values, compared by SHA-256 in the output.

### WP16 · R5c · Collect phases and catalogue (2026-12-23)

**What was done.** The three collect phases, the real `Catalogue` and `ReplayCover` are now in Rust, with Kotlin's
requests, table writes, `runs` rows, error texts, budgets, pauses and log lines.
- **Achievement runs** (`playd-core::ach::runs`, from `AchSteam.kt`, `AchPsn.kt`, `AchItems.kt`, `AchItemsPsn.kt` and
  `XboxDates.kt`). They cover:
  - `SteamAch`, plus `SteamItems` with its icons and rarity passes;
  - `PsnAch` over `HttpApi`, `PsnItems` and `PsnItemsAuth`'s token refresh (one request a second);
  - `XboxDates` with the hand-over.
  Each takes the host's sleep, so tests and the probe record waits rather than sleep through them.
- **Achievement storage** (`playd-db::ach`, `Db.kt`). The achievement, item, icon, rarity and unlock-date writes, the item
  candidates, the stored dates and `last_run`.
- **Achievements phase** (`phases::achievements`, `AchPhase.kt`). It has:
  - the 36 s deadline less what the run used, with 8 s kept back;
  - the Steam, PSN, PSN items and Xbox blocks in Kotlin's order, each within `AchBudget`;
  - each commit in its own write, failing as "X not stored: Class";
  - the per-block log lines and a `runs` row with CPU time and byte deltas.
  It returns the item backlog that books a catch-up. `commit_ach_rows` stores Xbox's hand-over rows. Story recompute is
  derive's, as before.
- **SteamGridDB** (`playd-core::art::sgdb_run`, `phases::sgdb`; `SgdbRun` in `Sgdb.kt` and `SgdbPhase.kt`). The phase:
  - takes a lock shared with the catalogue;
  - skips when the key is missing or the API is paused;
  - limits itself to `bytes_for(rx, 950000, 200000)`, skipping under 20,000 bytes, 40 requests, and the lesser of 20 s
    and what the run has left less 6 s;
  - plans 200 games and commits;
  - sets or clears the pause from 401, 429 and `Retry-After`;
  - writes its log line and a `runs` row.
- **IGDB** (`playd-core::igdb::client`, `phases::igdb`; `IgdbRun.kt` and `IgdbPhase.kt`). The client:
  - requests a token, stores it and renews it a day before it ends;
  - renews once on a 401; a second 401 or a refused token gives a 12 h pause;
  - stops on 429, server errors and network errors;
  - runs pinned details, slug pins, the external-id batches of 40, then rounds of one details batch of 25 and ten
    searches, within 30 requests, 300,000 bytes and 20 s.
  The phase:
  - plans from Start Playing's saved ids;
  - returns the due count when it has under 30,000 bytes;
  - runs Discover's refresh (`DiscoverStore.refresh`/`due`, ported into `phases::discover_refresh`) once a UTC day when
    90,000 bytes remain, sharing the run's budget and stops. When a request stopped the run, Discover writes nothing.
  `igdb_meta` text is written with keys in JVM `HashMap` order, because `igdbPlan` matches a prefix of it with LIKE.
- **Catalogue** (`live_catalogue.rs`; the `Catalogue` parts of `IgdbPhase.kt` and `SgdbPhase.kt`). IGDB and SteamGridDB
  each have their own client, as Kotlin's `searchHttp` and `reportHttp` do. It provides:
  - `igdb_ask` with Kotlin's busy, not-set-up and paused messages;
  - `igdb_configured`;
  - `saved_details` (12 requests, 1.5 MB, 15 s, batches of 50);
  - `saved_detail` (4 requests, 300,000 bytes, 8 s);
  - `saved_art` (5 requests, 200,000 bytes, 8 s);
  - `art_options` (1 request).
  Each shares the phase's lock and pause. The game page now calls `saved_detail` and `saved_art` before it reads, as
  Kotlin's does. `ServerHost` uses `LiveCatalogue` in place of `Unavailable` (the type is kept, because R5a's probe uses
  it).
- **ReplayCover** (`replay_cover.rs`, `ReplayCover.kt`). It:
  - normalises the URL;
  - uses HTTPS only, follows no redirects, connects within 4 s and reads within 5 s, with the JVM's headers;
  - requires status 200 and a declared length of at most 5 MiB;
  - trims and lower-cases the type and checks it against the image list;
  - streams at most 5 MiB with `nosniff`.
  Four unit tests.

**Decisions.**
- `Host::sleep_ms` (default `thread::sleep`) is the one place phases wait. Kotlin's `Platform` gains matching `now` and
  `sleep` seams.
- The phases and the catalogue share process-wide `try_lock` mutexes (`SGDB_LOCK`, `IGDB_LOCK`). A poisoned lock is still
  taken, because a panicked phase must not stop the next run.
- Report requests use the host's elapsed clock for `IgdbLimits`; Kotlin uses `System.currentTimeMillis`. Only the
  20 s cap reads it.

**Kotlin changes.**
- Test seams only, each defaulting to today's behaviour:
  - `Platform.now` and `Platform.sleep`;
  - `AchPhase` passes `Platform.sleep` to every run;
  - `SgdbPhase` and `IgdbPhase` read `Platform.now`;
  - `SgdbPhase.reportHttp` and `IgdbPhase.searchHttp` are settable;
  - `ReplayCover` is public with a settable `connect`.
- `HostProbe.kt` gains a "phase" section.
- **Newly frozen:** `Ach.kt`, `AchSteam.kt`, `AchPsn.kt`, `AchItems.kt`, `AchItemsPsn.kt`, `XboxDates.kt`, `Sgdb.kt`,
  `IgdbRun.kt`, `DiscoverStore.kt`, `AchPhase.kt`, `SgdbPhase.kt`, `IgdbPhase.kt` and `ReplayCover.kt`.

**Unverified edges.**
- Two PSN state orders follow JVM `HashMap` iteration (`jvm_hash_order`): hash ties in the legacy `rq` state, and the
  order of duplicate Steam play ids. Neither occurs in the fixtures.
- ReplayCover's TLS was not tried against a real host; only the faked connection was compared.
- `saved_igdb_detail.detail_json` text differs between the sides, but each reads back its own. The pages compared equal.
- When `savedArt` throws, Kotlin returns an empty `GameArt()`; Rust shows the cached art.
- `replay_art` reads Kotlin's own `Instant.now` inside `Db`. The cases have no art observations, so this was not
  compared.

**Checks.**
- In rust/: `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` (662
  passed, including 12 new IGDB, 10 SteamGridDB and 10 achievement run tests ported from `IgdbTest`, `SgdbTest`,
  `AchItemsTest` and the Xbox tests) and `cargo deny check` passed.
- In android/ with JDK 17: `./gradlew -Pplayd.serverOnly=true :core:test :server:test :server:golden` passed (791 core
  passed, 11 skipped; 31 server passed). Regeneration left the corpus unchanged.
- `python3 rust/golden/api/run.py` matched 1,987 cases (1,011 home, 957 SHIELD, five saved, 14 unprovisioned).
- `python3 rust/golden/host/run.py` matched R5a's cases unchanged, and 75 phase and catalogue cases (381 rows):
  - 22 achievement cases: Steam (private profile, 429, network, slow, bad JSON, bytes spent, wall time, items), PSN
    (hand-over, 401, items refresh, paging, rejected, no refresh, 404) and Xbox (items, low quota, 401, paging);
  - 13 SteamGridDB and 13 IGDB cases: no credentials, success, stored token, 401, 429 with and without `Retry-After`,
    server errors, paused and pause over, byte and time budgets, request caps, bad JSON and Discover;
  - 16 catalogue cases: ask, configured, saved details, saved art and art options;
  - 11 ReplayCover cases: types, SVG, a missing type, redirects, declared and streamed size, upgrade, another host, none
    and an I/O error.
  Each compared the tables, the log, the requests (secrets masked), the sleeps and the secrets by SHA-256.
- No device, real credential, user database, Keychain or live source was used.

After rebasing onto R5b: `rust/golden/host/run.py` keeps R5b's section, then R5c's, whose `ok` helper is renamed `phase_ok`
(Python would otherwise bind R5b's cases to it) and which shares R5b's `FIXTURES`. Together `cargo test --locked` passed 673,
`api/run.py` matched 1,987 cases, `host/run.py` matched every R5a case, R5b's 68 source cases and R5c's 75 phase and catalogue
cases, and `:app:compileDebugKotlin` passed.

### WP16 · R6 · The Rust server's image (2026-12-23)

**The image** (`docker/rust/Dockerfile`, with its own context filter `docker/rust/Dockerfile.dockerignore`; the Kotlin
`Dockerfile` is unchanged and stays for rollback until after R7):
- **Build.** One builder on `$BUILDPLATFORM` (`rust:1.100.0-slim-trixie`, with Node 22 copied from `node:22-trixie-slim`
  for playd-core's `build.rs`) cross-compiles both `x86_64-unknown-linux-musl` and `aarch64-unknown-linux-musl`, so
  there is no QEMU.
  - The C code (rusqlite's SQLite, ring, zlib) is compiled with zig 0.15.2, downloaded and checked against ziglang.org's
    sha256. zig carries musl's headers for every architecture. `docker/rust/zig-cc` swaps cc-rs's `--target` triple for
    zig's.
  - rustc's own `rust-lld` links against the musl libc and start files the Rust targets ship, with no zig link step.
  - `docker/rust/build.sh <amd64|arm64>` is the same build on any machine (it also ran on the Mac). It sets
    `LIBZ_SYS_STATIC=1`, so libz-sys always builds zlib from source and never picks up a system libz through pkg-config.
    It also strips symbols (`CARGO_PROFILE_RELEASE_STRIP=symbols`), with no change to `Cargo.toml`'s profiles.
  - The context holds only `rust/` (without `target` and `golden`), `docker/rust/`, `brand/`, `android/core`'s package
    files, tsconfig, TypeScript and resources, and the app's two `colors.xml` (the R3a note). None of it reaches the
    runtime.
- **Runtime.** `FROM scratch` with only `/usr/local/bin/playd` and the following:
  - `/data` and `/keys` (mode 700) owned by 10001:10001, and `/tmp` (1777);
  - `USER 10001:10001`, `PLAYD_DATA=/data`, `EXPOSE 8473`, `VOLUME /data /keys`, `ENTRYPOINT playd`, `CMD serve`.
  These match the Kotlin image, so `compose.yaml`, `docker exec playd playd …` and the volumes work unchanged.
- **Nothing else is needed at run time.**
  - TLS roots are inside the binary (webpki-roots).
  - Zones come from jiff's bundled tzdb (`tzdb-bundle-always`, no `tzdb-zoneinfo`), and `TZ` is read only as a name
    (`journal::machine_zone`).
  - Docker provides `/dev/urandom` and `/proc` even `FROM scratch`. The smoke test's `setup-code` reads `/dev/urandom`,
    and the `runs` rows read `/proc/self/stat`.
  - SQLite's temp store is memory (`SQLITE_TEMP_STORE=2` in libsqlite3-sys's bundled build); `/tmp` is there anyway.
- **Static.** Both binaries have no ELF interpreter and no `NEEDED` entry: amd64 is `static-pie`, arm64 `statically
  linked`. zlib is the C library built by libz-sys: on the unstripped Mac builds `nm` shows `deflate`, `inflate`,
  `deflateInit2_` and `zlibVersion` as local text symbols, and none undefined. CI checks each image's binary with
  `file`/`readelf` and for zlib's own `inflate.c` message, which miniz_oxide and fdeflate don't have.

**Shutdown: `init: true` in `compose.yaml`.** Without it, `docker stop` took the full 10 s (10.14 s in CI), because PID 1
gets no default SIGTERM action. With Docker's init (tini) as PID 1, the signal reaches `playd` as an ordinary process,
which the default action ends at once (0.15 s).
- A handler in the binary was not added. The standard library has no signal API, the workspace forbids `unsafe`, and
  `signal-hook` or `libc` is not on WP16's list. The R5a note already makes an abrupt end safe: SQLite transactions and
  the secrets' rename are atomic, so a kill loses at most the request or collect phase in flight. The next start books
  the run as usual.
- `init: true` is harmless for the Kotlin image, whose JVM runs its shutdown hooks on the forwarded SIGTERM.
- `docker run` without `--init` still works; it only waits the 10 s.

**CI** (`.github/workflows/rust-image.yml`; paths `rust/**`, `docker/rust/**`, `android/core/**`, the colour files,
`brand/**` and the workflow itself):
- `smoke` builds amd64 and arm64 separately with `load` (GHA cache scopes `rust-image-amd64`/`-arm64`) and checks both
  binaries. It then runs `docker/rust/smoke/smoke.py --image playd:smoke`:
  - fresh volumes, `--init`, `--memory 128m`, `TZ=Europe/London`;
  - waits for `/v1/health`, then the unprovisioned sign-in page (401);
  - `docker exec … playd setup-code` and a sign-in with that code, giving the cookie and the receiver token;
  - the time zone from `TZ`, and `Asia/Tokyo` chosen as Settings does (`POST /v1/server`), then back;
  - `seed.py`'s made-up history through `/v1/restore`;
  - waits for the first collect run's derive, measures idle memory, then times `docker stop`;
  - restarts and times the first served report;
  - five rounds of the report, Replay (this year and last) and a game page, then the memory high-water mark;
  - the image sizes, a second stop, and a stop without `--init` for the record.
  It fails on no health within 30 s, a wrong status or page, a broken setup code, sign-in or zone, or a stop of 9 s or
  more. Its table goes to the job summary.
- `image` (after `smoke`) builds both platforms together from those caches. It pushes only on a push to main, as
  `ghcr.io/<owner>/playd:rust-<short sha>` (metadata-action `type=sha,prefix=rust-`, `latest=false`). `latest` and the
  version tags stay with `server-image.yml` until R7.
- **Data** (`docker/rust/smoke/seed.py`). Invented, no real data:
  - 500 games across PS5, PS4, Steam, Deck and Xbox, over the 3 years to today, about 3 played a day;
  - each play day as two `total` snapshots (a session's start with the old minutes, then its end), so derive puts the
    play on that day as with real hourly runs (one snapshot per play day spreads each delta back to the last one, which
    gave 145k play days);
  - Mac sessions every third day.
  In all 7,134 rows: 493 games, 3,750 play days, 366 sessions. That is more than the SHIELD's real database when it
  moved (392 games, 730 play days; WP15 step 5).

**Measurements** against the Rust server budget (WP16, section 7). CI is GitHub's `ubuntu-latest` (amd64; run
51317227796). The Mac rows are the native arm64 macOS binary, not musl.

| Measure | Limit | Measured |
|---|---|---|
| Image | ≤ 25 MB | amd64 12.3 MB unpacked (5.7 MB compressed), arm64 10.7 MB (5.3 MB). It is one file; `docker image ls` says 18 and 16 MB "disk usage", which counts containerd's compressed copy too |
| Memory idle after a run (container) | ≤ 20 MB | 5.5 MiB `docker stats`; process RSS 12.9 MiB (CI, after the first run's derive of the seeded data) |
| Memory peak, report and Replay rendering | ≤ 48 MB | process high-water RSS 17.4 MiB, container `memory.peak` 10.1 MiB since the restart (CI, 5 rounds; pages 794 KB, 92 KB, 92 KB, 280 KB). Mac native: 21 MB max RSS |
| Start-up to a served report | ≤ 1 s on a Raspberry Pi 4 | 0.29 s from `docker start` to the report, with data (CI runner, Docker's own start included); 0.07 s native on the Mac. **Not measured on a Pi: left to R7** |
| Hourly run: CPU, wall time, network | ≤ 5 s, ≤ 60 s, ≤ 1 MB | not measured here: the run had no keys, so every source stopped at "not set" (derive of the seeded data: 90 ms CPU). R7's shadow run measures it with sources on |
| Receiver idle | 0 % CPU, no timers but the scheduler's sleep | not sampled. Threads and one Condvar sleep by design (R5a) |
| `docker stop` | inside Docker's 10 s | 0.15 s and 0.16 s with `--init`; 10.14 s without |

Every measured limit holds with room to spare, so the table is unchanged. `mem_limit` stays 256m in `compose.yaml` until
R7 switches the image (the Kotlin image needs it). The smoke test runs the Rust image at 128m. The process RSS is
above the container figure because it includes the binary's mapped pages. The cgroup counts those as page cache, and
not at all when another process read the file first.

**Checks.**
- In rust/: `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` (673
  passed) and `cargo deny check` passed. `python3 golden/api/run.py` matched 1,987 cases, and `python3
  golden/host/run.py` matched every R5a, R5b and R5c case. No Rust source changed.
- The musl cross builds of both arches ran on the Mac (`docker/rust/build.sh amd64|arm64` with zig 0.15.2 for macOS,
  about 20 s each). `file` gave static-pie x86-64 and static aarch64, both stripped.
- The smoke test's native mode (`smoke.py --native rust/target/release/playd`) passed on the Mac. CI ran the Docker
  mode.
- There is no Docker on this Mac, so every image figure comes from CI. No device, real credential, user database or
  live source was used: the token and setup code are the fresh container's own and are never printed.

**Left for R7.**
- The Raspberry Pi 4 start-up and memory figures. arm64 was built and checked for static linking, but never run.
- A collect run with keys: CPU, wall time and network.
- The shadow week.
- `mem_limit: 128m` in `compose.yaml` together with the switch of `latest`.

### WP16 · R8 · The SHIELD app on the Rust core (2026-12-23)

**Decision recorded first (user, 2026-12-23; decision 12 in section 7 and WP16's R7 line).** R7 is shortened: no Raspberry Pi is
available and the week-long side-by-side run is dropped. Back up the database, switch the home server to the `rust-<sha>` image, watch a
day of hourly runs and the report, then move `latest` to the Rust image. Rollback is pointing compose at the Kotlin image's sha tag; the
database and secrets are shared formats. R8 runs alongside R7 rather than after it.

**Built** (D1 option a). Not installed: the install is asked for first and done by the coordinator.
- **`rust/crates/playd-android`**, a `cdylib` (`libplayd_android.so`) and an `rlib` for the tests. It depends on `playd-core`, `playd-db`,
  `playd-host` and `serde_json` only; no new crate. The workspace's `forbid(unsafe_code)` cannot be lifted, so this crate has its own lints:
  `unsafe_code` and `unsafe_op_in_unsafe_fn` denied, clippy's `undocumented_unsafe_blocks` and `multiple_unsafe_ops_per_block` denied.
  Only `jni.rs` allows unsafe, and each unsafe block (one operation each) has a SAFETY comment.
  - `host.rs`: `AndroidHost`, the `Host` on the SHIELD (the mapping table below).
  - `app.rs`: the process's state behind the JNI functions: open `play.db` on first use (retried after a failure), start and stop the
    receiver, the start-up derive, the inbox, a collect run, its stop flag, the status JSON and QR codes.
  - `status.rs`: the status screen's content as JSON (`TvStatus`, `Fmt.minutes`/`dateTime`/`ago`/`clock`, the observation count) and the
    QR codes (`ReportLink.qr`, `PhonePair.qr`) as rows of modules.
  - `jni.rs`: the hand-written JNI layer (below). `build-android.sh`: the NDK build. `jvm-check/`: the JNI layer on a real JVM.
- **`playd-host` changes** (no behaviour change on the server; the differential suites are unchanged):
  - `Host::build_steam_id` (default empty) and `sources::steam_id` falling back to it, as `Sources.steamId` does with `buildSteamId`.
  - `Host::reencode_icon` (default: the server's ImageIO-equivalent re-encode); the icon route calls it.
  - `receiver::serve_until(listener, host, stop)` and `receiver::wake(port)`: `ReceiverServer.stop` closes the socket, which a blocking
    `std` accept cannot be told to do. Stop sets the flag and connects once to wake `accept`; the loop ends and the listener closes.
  - `server_host::setup_shown(host)`, shared by both hosts.
- **`:app` is a Kotlin shell and no longer depends on `:core`** (nor on any library). `AndroidHost.kt`, `AndroidSql.kt` and
  `DeriveBenchReceiver.kt` are gone; `Native.kt` is new. `:core` and `:server` are untouched apart from one test line
  (`ArtMigrationTest` checked the deleted `AndroidSql.kt`'s version-7 file cleanup; Rust refuses databases older than 19, see R1).
- **Gradle.** `:app:cargoAndroid` (an `Exec` task before `preBuild`) runs `build-android.sh` with the NDK of `android.ndkVersion`
  (30.0.16248370) into `build/rustJniLibs`, which is `main`'s `jniLibs` directory; `abiFilters` is `arm64-v8a`. The task's inputs are
  `rust/` (without `target` and `golden`), the page scripts, the brand SVGs and the two colour files; cargo decides what to rebuild (about a
  second when nothing changed). Cargo is taken from the PATH, else `$CARGO_HOME/bin` or `~/.cargo/bin` (a daemon outside a login shell).
- **CI.** `android-apps.yml` now also runs on `rust/**`, installs the toolchain with `aarch64-linux-android`, the NDK through
  `sdkmanager`, builds `:app:assembleDebug` (not only compiles it) and checks the APK holds `lib/arm64-v8a/libplayd_android.so`.
  `rust.yml` runs `jvm-check/run.sh` after the parity suites.

**The NDK build.** `aarch64-linux-android` at API 28 (`:app`'s minSdk; the SHIELD runs Android 11, API 30). The NDK's
`aarch64-linux-android28-clang` compiles the C code (SQLite, ring) and links; `llvm-ar` archives. No other toolchain change (no
`cargo-ndk`). The `.so` needs only `libz.so`, `libc.so`, `libm.so` and `libdl.so`, all NDK system libraries (flate2's zlib is Android's
own `libz`, which the NDK guarantees; the static zlib of R6 is for musl), and exports exactly `JNI_OnLoad` and the nine `Java_…` entry
points. Its segments are 16 KB aligned. Profile, set by environment so `Cargo.toml`'s release profile stays the server's: symbols stripped,
fat LTO, one codegen unit, `opt-level = "s"`:

| Profile | `.so` |
|---|---|
| release as the server's, stripped | 10.6 MB |
| + fat LTO, one codegen unit | 9.9 MB |
| + `opt-level = "s"` (**chosen**) | 8.26 MB (3.77 MB gzipped) |
| + `opt-level = "z"` | 7.3 MB |

`s` rather than `z`: derive and the report's rendering are the only CPU-heavy work, and `z` gives up loop speed for 1 MB more. AGP stores
the `.so` uncompressed and page-aligned in the APK, so Android maps it from the APK: no extracted copy on disk, and its code pages are clean
(they count towards PSS only when touched, and can be dropped).

**The JNI surface** (`jni.rs`, `Native.kt`). No `jni` crate (not on WP16's list): the 14 functions of the VM's tables it needs, by their
index in the NDK's `jni.h` (checked by script against the header). Kotlin to Rust, static methods of `Native`:
`init(shell, filesDir, dbPath, buildSteamId, debug)`, `startReceiver(port)`, `stopReceiver()`, `deriveNow()`, `ingestInbox()`,
`collect(refreshPsn, jobId, early)`, `stopCollect()`, `statusJson(lastStart, intervalMs, flexMs)`, `qrJson(kind, lan)`. Rust to Kotlin,
methods of the `NativeShell` instance `init` received: `secretGet`, `secretPut` (null, or the failure's class name), `secretRemove`,
`secretHas`, `bookSoon`, `bookRefresh(console, delayMs, atMs, ps5)`, `catchUp(waiting, what, runningJob)`, `log`, `traffic(sent)`,
`reencodeIcon`. Rules:
- Text crosses as UTF-8 `byte[]`, never `jstring` (JNI's modified UTF-8 writes characters outside the BMP differently).
- A global reference to the shell and the method ids are found once in `init`; a missing method fails `init` (false), so a signature
  mismatch between Kotlin and Rust shows at start, not at the first callback.
- Threads Rust starts (receiver requests, a run's sources, the debounced derive) attach as daemons on their first callback, and a
  thread-local guard detaches them when they end. Local references are deleted before each callback returns.
- No panic crosses into the VM: each entry point is inside `catch_unwind` and logs "<what> failed: RuntimeException", as Kotlin's
  catch-alls log the class. An exception thrown in a callback is cleared, never described (its text might hold a value), and the call
  counts as failed. Every `NativeShell` method also catches everything itself.
- Secrets cross only as arguments and return values of the four secret calls. They are never logged, written in the clear or put in an
  exception: `secretPut`'s failure is the class name only.

**`AndroidHost.kt` against `playd-host`'s `Host`, line by line** (where the SHIELD's Kotlin host differs from the server's, the SHIELD's is
followed):

| Kotlin on the SHIELD | Rust |
|---|---|
| `db`: `Db.get(app)`, `SQLiteOpenHelper` on `databases/play.db` | `Db::open` on the same path (`getDatabasePath("play.db")`), in place |
| `secrets`: `KeystoreSecrets` | `ShellSecrets`: the Kotlin store through `NativeShell`; names checked with `inbox::is_valid_key` first |
| `filesDir`, `debug`, `buildSteamId` | `files_dir`, `debug`, `build_steam_id`, passed to `init` |
| `bookSoon` → `CollectJob.bookSoon` | `shell.book_soon` → the same Kotlin |
| `bookRefresh` → `CollectJob.bookRefresh` (`Refresh.runAt` with `lastRefreshStart` in memory) | `run_at` in Rust with the host's last early start (set when `collect` is called with `early`), the JobScheduler part in Kotlin; `false` is Kotlin's "not booked" |
| `reencodeIcon`: `BitmapFactory` and `Bitmap.compress` | `shell.reencode_icon` → the same Kotlin (the server's ImageIO-style encoder gives other bytes) |
| `signInByCode` false, `server` null | `sign_in_by_code` false, `server_status` `None` (404 for `/v1/server` and `/v1/sign-in`) |
| `Journal.sink` = `FileJournal.log` | `journal::set_sink` → `shell.log` → `FileJournal.log`: one file, one format, logcat tag PlayTracker |
| `Platform.cpu` = `Process.getElapsedCpuTime` | `/proc/self/stat` user + system time (the same process counters) |
| `Platform.rx`/`tx` = `TrafficStats.getUid…Bytes` | `shell.traffic`: the uid's counters. `/proc/self/net/dev`, the server's, counts the whole device's traffic on Android |
| `Platform.elapsed` = `SystemClock.elapsedRealtime` | the default monotonic clock (`CLOCK_MONOTONIC`, which stops in deep sleep; only budgets inside one run read it) |
| `LocalZone.current`: London (nothing sets it on the SHIELD) | `Zone::london()` |
| `ReportWeb` hooks: `IgdbPhase`/`SgdbPhase`, `ReplayCover`, `UrlHttp(5_000, 8_000)`, random UUIDs, `DeriveRunner.request` | the server host's: `LiveCatalogue`, `HttpsOpener`, the same client, UUIDs, `derive::request` |

**What moved where, and why.**
- *Into the library:* the receiver socket and routes, the collect run and its phases, derive and story, the database, the inbox ingest
  (`Inbox.plan`/`parseValue` are core logic; Rust has them since R5a), the status screen's content and the QR codes.
- *Stays Kotlin:* the foreground service and `BootReceiver`; `CollectJob` (JobScheduler ids 1 to 6, `collect.json`, the audio deferral with
  `isMusicActive` and active players, at most 8 in a row, the catch-up and early-run bookings and their turn-taking, the stale periodic
  job repair); `KeystoreSecrets` (the key cannot leave the Keystore) with the token generation and the debug export; `FileJournal`; the
  status screen's views; `TokenExportActivity`.
- *`TokenExportActivity` stays* unchanged: it only reads the Keystore store and writes the outbox file `tools/get-receiver-token` reads, and
  needs no library.
- *`DeriveBenchReceiver` goes.* It timed the Kotlin derive and report over `Synthetic.year` (`java.util.Random`), which Rust does not have
  (R0 put the synthetic data in the corpus instead). The Rust numbers come from the desktop run below and, on the device, from the `runs`
  rows (`derive` records its CPU time) that `tools/perf-check` prints.
- *The store's own name check stays in Kotlin* (`KeystoreSecrets.isValidKey`, the `Inbox.isValidKey` rule), as a guard that no name leaves
  `files/secrets/`. Rust checks every name before calling in.
- *Stop.* `onStopJob` sets the library's stop flag (`stopCollect`) besides interrupting the worker; the run ends after its current step,
  as with Kotlin's interrupt. The flag is cleared when a run starts, so a stop in the instant between the worker starting and the native
  call is not seen (the system stops the job again).

**The database upgrades in place.** Proved by `an_installed_apps_database_upgrades_in_place` (`crates/playd-android/tests/android.rs`):
R1's `kotlin-v19.db` (written by the Kotlin code's `Db.create`, the SQL `SQLiteOpenHelper.onCreate` runs) plus Android's
`android_metadata` table, in each journal mode Android leaves a file in (`wal`, `delete`, `truncate`). The library opens it at 19, the
start-up derive finds the Kotlin signature current and changes nothing (observations, games, aliases, play days, sessions and
`sqlite_master` byte for byte as before), `android_metadata` is kept, the file is in WAL afterwards, a new observation is stored and
derived, and a plain SQLite opens the result at 19. A fresh install gets the v19 schema. There is no Android-written file in the repo:
nothing here may touch a device, so the Android-specific part (the metadata table, the journal modes) is made by the test.

**Tests.**
- `cargo test -p playd-android`, 7 tests with a fake `Shell`: the upgrade above; a new install; the receiver (health, the token link's
  303 with the token from the shell, 404 for the home server's routes, `POST /v1/refresh` booking job 5 three minutes on with PSN forced,
  the ten-minute cooldown after an early run, stop freeing the port); the host's SHIELD differences (no code sign-in, no server panel,
  London, the uid's traffic, the build Steam id as fallback, icons to Android, a store failure logged by class name only); the inbox
  (stored, discarded, empty, in progress, a failed put; files deleted; no value logged); a collect run without keys (each source's
  `runs` row, no request made); the status JSON and the three QR codes with their errors.
- `crates/playd-android/jvm-check/run.sh`: the real JNI entry points on a JVM with `-Xcheck:jni`, through Java classes with
  `Native.kt`'s and `NativeShell.kt`'s methods and descriptors. It checks a data directory and a secret value outside the BMP both ways, a
  null `byte[]`, a callback that throws, 20 token-link requests whose `secretGet` runs on receiver threads (attached and detached), the
  refresh booking, a collect run whose sources call back from their own threads (callbacks seen on 26 threads), the status and QR JSON,
  stop and start again on the same port, and no token in the log. On the Mac's Temurin 17, `-Xcheck:jni` prints one warning about
  critical regions from the JDK's own file code (before the library's first call, and during a call that makes no JNI call); the script
  ignores that line and fails on any other complaint.

**Measurements without the device.**
- **`.so`, per ABI:** arm64-v8a only (the SHIELD), 8,258,000 bytes; no other ABI is built.
- **APK** (clean builds, no `playtracker.steamId`): debug 6.05 MB → 11.15 MB; release (unsigned, not minified) 5.01 MB → 10.65 MB.
  The dex shrinks with `:core` gone (release `classes.dex` 4.72 MB → 2.36 MB, most of what is left is the Kotlin standard library) and the
  `.so` adds 8.26 MB stored.
- **Memory and CPU, desktop** (`crates/playd-android/examples/desktop_run.py`: the library with a stand-in shell on the Mac, arm64, built
  with the Android profile). It starts the receiver, inbox and start-up derive on an empty database, then seeds R6's made-up 7,134 rows
  (493 games, 3 years) through `/v1/restore`, lets the debounced derive run, does a collect run without keys, then five rounds of the
  report (776 KB), Replay (92 KB) and a game page (132 KB):

  | Step | RSS | CPU so far |
  |---|---|---|
  | started, receiver idle | 5.4 MiB | 0.02 s |
  | seeded and derived | 29.2 MiB | 0.10 s |
  | after a collect run | 29.5 MiB | 0.10 s |
  | after 5 rounds of pages | 35.0 MiB | 0.27 s |
  | idle 5 s later | 35.0 MiB | 0.27 s |

  `vmmap` at the end: physical footprint 30.0 MB, of which the malloc zone holds 4.8 MB live and 24.2 MB freed but kept (84 %
  fragmentation): macOS's allocator keeps freed pages, which is what RSS shows. The live heap after the work is about 5 MB. Android's
  allocator returns freed pages on its own schedule, so the SHIELD's PSS is for `perf-check` to say. The Kotlin app measured 28 to 30 MB PSS
  idle (WP12), most of it the JVM heap and ART; the shell still runs ART, with a much smaller heap.
  The receiver is idle as before: one thread blocked in `accept`, no timer; the debounced derive thread exists only for a minute after a
  write. CPU time per collect run is not measured on the Mac (`/proc` is Linux's); on the device it is each `runs` row's `cpu_ms`.

**On the device (left to the coordinator; ask the user before installing).** Check `playtracker.steamId` is set (it is the Steam
fallback) and that the branch has main merged. Then:
1. `cd android && ./gradlew :app:assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk` (the Kotlin app's database,
   secrets, doze allowlist and job survive `install -r`).
2. Open Playd once from the launcher. `adb shell run-as io.github.robhannan.playtracker tail -n 30 files/log.txt` should show
   "receiver listening on 8473" and no "database cannot be opened" or "… failed: RuntimeException". The status screen should show the
   same week, sources and job as before; try "Show phone link" and "Pair Android phone" (QR codes).
3. `tools/perf-check --cpu-secs 60` while idle: the main process's PSS (budget ≤ 40 MB; Kotlin was 28 to 30 MB) and `ticks_used=0`.
4. A collect run without forcing job 1 (section 4.4a): either wait for the hourly run, or book the early run as the TV does with
   `curl -s -X POST -H 'Content-Type: application/json' --data '{"console":"xbox"}' http://<shield-ip>:8473/v1/refresh` (job 5, three
   minutes on). Then `tools/perf-check` at about +5 s, +60 s and +180 s: PSS just after the run and settled, and the `runs` table (each
   source's `cpu_ms` ≤ 5000, wall ≤ 60 s, rx/tx per run ≤ 1 MB on average).
5. Open the report five times (`tools/open-report`), a game page and Replay, then `tools/perf-check` again (PSS after report loads).
6. A day later: `tools/perf-check` (hourly runs kept, no wake locks, database size).
Rollback: install the APK of the previous main build over it (`install -r`). The database stays at version 19 in the same file and the
secrets in the same Keystore store, so the Kotlin app opens them as they are.

**Unverified.**
- Nothing ran on Android: the `.so` was built and inspected, the JNI layer ran on HotSpot, not ART. ART's checks (`-Xcheck:jni` is on for
  debuggable apps) may find what HotSpot's did not.
- The SHIELD's real database (it has a WAL with Android's settings and years of rows) was not opened; the test makes one of the same shape.
- Memory and CPU on the SHIELD (above), and how Android's allocator returns the heap after derive and the report.
- TLS from the SHIELD: webpki-roots is used, not Android's CA store (as on the server).
- A receiver request in flight during `stopReceiver` finishes; the service only stops on uninstall or a crash.

**Left for later.** Deleting `:core` (and `:server`, with the Kotlin `Dockerfile`) after R7's release for rollback; then the golden corpus
generator (`:server`'s `playd golden`) goes with them or moves. Until then a change to the SHIELD's behaviour is made in Rust only, and
`:core` is the Kotlin server's.

**Checks.**
- In rust/: `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` (680 passed, 7 new) and
  `cargo deny check` passed. `python3 golden/api/run.py` matched 1,987 cases (1,011 home, 957 SHIELD, 5 saved, 14 unprovisioned) and
  `python3 golden/host/run.py` matched every R5a, R5b and R5c case, both with JDK 17. `crates/playd-android/jvm-check/run.sh` passed.
- In android/ with JDK 17: `./gradlew :app:assembleDebug :app:testDebugUnitTest :core:test :server:test :phone:compileDebugKotlin`
  passed (`:app` has no unit tests; 791 core tests, 11 skipped; 31 server tests). `:app:assembleRelease` also builds.
- No device, adb, real credential, user database or live source was used. The tokens in the tests are made-up or the run's own, never
  printed.

**Installed on the SHIELD (2026-12-23, from main at c6bfc52, then with the User-Agent fix below).** Backup of `play.db` (version 19,
integrity ok, 1,985 observations), `collect.json` and the previous APK taken first, outside the repository. The library opened the
database in place; the log showed `receiver listening on 8473` and no open or runtime failures; report (1.1 MB, 0.96 s), game page,
achievements and Replay all answered 200; the status screen drew all 11 sources ok; the `:ui` process exited on Home.
- `tools/perf-check --cpu-secs 60`, idle: receiver process 35.9 MB PSS just after install and page loads, 30.7 MB after a collect run
  (budget 40 MB; Kotlin 28 to 30 MB); `ticks_used=0`. The `:ui` process is about 120 MB while the status screen is open, as before.
- Early runs (`POST /v1/refresh` xbox): Steam, PSN, Nintendo, Xbox, achievements, Steam items and story over real HTTPS, each 10 to 50 ms
  CPU. EA failed the first time: `EA network error (SocketTimeoutException)` after 16 s.
- **EA and the User-Agent.** EA's GraphQL edge (`service-aggregation-layer.juno.ea.com`) stalls any request whose User-Agent is
  `Java/17` until the read times out, and answers at once for Android's `Dalvik/2.1.0 (…)` or a browser's (checked with curl). The
  Kotlin app sent Android's `http.agent` through Android's `HttpURLConnection`; R8's client sent the JVM server's `Java/17`. Fix:
  `playd_host::http_client::set_user_agent`, which `Native.init` calls with `System.getProperty("http.agent")`, so the library sends
  what the Kotlin app sent (all sources and Replay covers). After it, the next early run had every source ok, EA in 1 s.
- The home server image still sends `Java/17`, as the Kotlin server did, so EA would time out there too. Left for the server's own fix
  (send a browser User-Agent on EA's GraphQL query, as its sign-in exchange already does) when someone runs the image.

### WP16 · Cleanup after R8: the Kotlin server and core retired (2026-12-23)

**Decision recorded first (user, 2026-12-23; decision 13 in section 7, replacing decision 12 where they conflict).** No feature freeze, no
shadow run (there is no home server or Raspberry Pi; the SHIELD is the only always-on device), fix forward. The real-world validation is the
R8 SHIELD install, done separately by the user. New feature work goes into Rust only. The Kotlin `:server` is not kept for rollback.

**Tests made Rust-owned first, then the Kotlin code deleted.** Until now `rust/golden` was written by Kotlin (`./gradlew :server:golden`,
checked in CI) and `golden/api/run.py` and `golden/host/run.py` ran Kotlin and Rust side by side. Their coverage is kept without a JVM:
- **Corpus** (`parsers/`, `derive/`, `pages/`): kept as it is (the files Kotlin last wrote). `playd-golden` gained a bless mode:
  `PLAYD_BLESS=1 cargo test` makes `assert_table`, the new `assert_json_file(rel, pointer, value)` and `assert_html` write the Rust result
  into the golden file instead of failing, and only when it differs by the comparison rules, so blessing a clean tree changes nothing. The
  JSON tests now name their file (`golden_sources`, `golden_ach`, `golden_igdb_sgdb`) so bless knows where to write. A table keeps its
  surviving rows in order and appends new ones (order is cosmetic: tables compare as multisets); case files are written two-space, keys
  sorted, which reproduced the case file tried (`sgdb/search-portal2.json`) byte for byte. Checked by breaking a table row, a parser case and a page, then
  blessing: all three came back (the table row moved to the end).
- **Schema.** `playd-db`'s fresh-schema test compares with `schema/v<VERSION>.sql`; a new version's file is written by bless. `v19.sql` and
  `kotlin-v19.db` stay as the Kotlin server's reference (Rust must keep opening databases it made); `make.sh` went with `:server`.
- **Receiver suite** (`golden/api/run.py`): runs the Rust `golden_api` host only. Before the deletion the Kotlin host (`GoldenApi.kt`)
  recorded each mode once: its seed database as a `sqlite3` dump with `user_version` (`api/seed/handmade.sql`, `saved.sql`; the other three
  modes share the first), and its run as `api/expected/<mode>.jsonl`: per request the first line and length, status, headers and body (JSON
  parsed with numbers by value, long strings and bodies by SHA-256 and length, short text as is), per checkpoint the rows each table gained
  or lost (over 40 by count and hash) and the fakes that changed, and each drain's `derived`/`idle`. 5,609 lines, 1.2 MB with the seeds. The
  Rust host then matched every line (1,987 cases: 1,011 home, 957 SHIELD, 5 saved, 14 unprovisioned, the same counts as the live
  comparison) on a seed restored from the dump, and `--bless` from Rust rewrote the four files byte for byte. The request's own bytes are
  not hashed: a restore sends back what the export answered, in that host's key order (Kotlin's `HashMap`, Rust's sorted).
- **Host suite** (`golden/host/run.py`): runs the Rust `playd` and `host_probe` only, against `host/expected/{cli,scheduler,collect,sources,
  phases}.json` (784 KB), recorded from the Kotlin `HostProbe.kt` and `playd` with the old runner's Kotlin-only normalising (its extra
  `golden` usage lines; temp paths as `<data>`/`<tmp>`). Rust matched all of it (29 CLI runs, 46 scheduler cases, the collect run's 17
  tables and 25 rows, 68 source cases with 167 requests and 89 spaced gaps, 75 phase cases with 381 rows), and `--bless` reproduced it.
  Secrets: Rust writes and reads its own store (raw and passphrase keys), and reads `host/kotlin-secrets/{raw,passphrase}/`, stores the
  Kotlin server wrote under the fixed fake keys beside them (64 KB, placeholder values only), to the same values. Those are not blessed.
- **Regenerating on purpose:** `PLAYD_BLESS=1 cargo test --locked` (add `--no-fail-fast` to bless every test binary in one run), `python3
  golden/api/run.py --bless`, `python3 golden/host/run.py --bless`, from `rust/`, then review `git diff rust/golden`. CI runs the compare
  side only. README: `rust/golden/README.md` (and `api/README.md`).

**What moved where** (the Rust build read these from `android/core`):
- The report's page scripts and their build (`package.json`, `package-lock.json`, `tsconfig.json`, `src/main/ts`) and the report assets
  (web app icons, `platforms/` logos) → `rust/crates/playd-core/web/` (`ts/`, `assets/`). Inside the crate that compiles and embeds them,
  so `include_bytes!` paths are short, the crate is self-contained and the image's context filter only needs `rust/`. A top-level `web/`
  was the other option; nothing outside playd-core reads these files. `tsconfig.json`'s `rootDir` is `ts`, so the compiled names and text
  are unchanged.
- The trimmed API fixtures (`src/testFixtures/resources`) → `rust/golden/fixtures/` (the corpus's `inputs` are relative, so unchanged).
- The report colours stay in `:app`'s `values{,-night}/colors.xml`: Android needs them as resources and `build.rs` reads them, so there is
  one source of truth.
- `build.rs`, `web_app.rs`, `platform_logos.rs`, the tests' fixture paths, `docker/rust/Dockerfile` (copies only the two colour files from
  `android/`), its `.dockerignore`, the workflows' path filters and `:app`'s `cargoAndroid` inputs follow. The root `.dockerignore` (the
  Kotlin image's) is gone too.

**Deleted:** `android/core` and `android/server` (with their tests), the top-level `Dockerfile`, `.github/workflows/server-image.yml`,
`rust/golden/schema/make.sh`, the Kotlin parts of `rust.yml` (the parity runs need no JVM; a JDK stays only for the JNI check, which drives
the library from plain Java classes), `settings.gradle.kts`'s `:core`, `:server` and `playd.serverOnly`, and the catalog's
`sqlite-jdbc` and `kotlin-jvm` entries. A stray `rust/golden/host/__pycache__/*.pyc` that was committed is removed.

**Images and compose.** `rust-image.yml` publishes what the Kotlin image did: `latest` from main, `<version>` from a `v*` tag, `sha-<short>`,
plus R6's `rust-<short>`; a manual run publishes too, as before. `compose.yaml` builds `docker/rust/Dockerfile` and `mem_limit` is 128m
(R6 measured 10 MiB peak; the smoke test runs at 128m). README's home server section describes the Rust image and the move from the
Kotlin one (same volumes; back up first).

**Tools.** Only `tools/story-coverage` used Kotlin (it ran `:core`'s `StoryCoverageRunTest` through Gradle). It now runs
`cargo run -p playd-core --example story_coverage` over the existing Rust `story_coverage::report`; checked on an invented database. No
other tool used Gradle or `android/core`.

**Checks.** In rust/: `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`, `cargo test --locked` (680 passed) and
`cargo deny check` passed; `python3 golden/api/run.py` and `python3 golden/host/run.py` matched as above (they start no JVM); `PLAYD_BLESS=1 cargo test` and both `--bless` runs left the tree unchanged. `crates/playd-android/jvm-check/run.sh` passed. In
android/ (JDK 17): `./gradlew :app:assembleDebug :phone:compileDebugKotlin` passed, the APK carries `lib/arm64-v8a/libplayd_android.so`.
No device, adb, real credential, user database or live source was used.

**Not verified here.** The image build: there is no Docker on this Mac, so `docker/rust/Dockerfile`'s narrower `COPY` and context filter
are checked by CI's `rust-image.yml` smoke job on the PR. The publish tags only show on the first push to main or a `v*` tag.

**Left as history.** Sections 4.2 to 4.5 and the WP texts still name Kotlin files (`core/Model.kt`, `android/Secrets.kt`, …) where they
describe contracts as built; the Rust modules keep the meanings (each says which Kotlin file it ports). Updating those names is
documentation work for later.

### WP7 · Derive: stale Steam last played (2026-12-23)

**Found.** Super Battle Golf, played on the Deck on 2026-12-22 just before Castle Crashers, was missing from that day. Steam
did report it: the 21:18 run stored a Deck total of 972 minutes, up from 939 on 2026-12-15. But the hourly
`GetRecentlyPlayedGames` answer has no `rtime_last_played`, so `sources/steam.rs` (as `SteamParse.diff` did) carries the
stored one forward, 2026-09-26. Derive put the delta on the later snapshot's `last_played`, so the 33 minutes landed on 26
September. Castle Crashers was right only because it had no stored last-played (first Steam play), so derive used the
snapshot's own time. Any Steam game picked up again after a gap had the same fault.

**Changed** (`playd-core/src/derive/totals.rs`). When the later snapshot's `last_played` is missing or no later than the
earlier snapshot's observation, the whole delta goes on the local date of the later snapshot. It is no longer spread back to
the earlier snapshot either, because snapshots are stored only on a change (the earlier one may be weeks old) while
sources are polled hourly. A fresh `last_played` behaves as before, including the spread over days without runs. The
derive signature is now `v3:` (`playd-db/src/derive.rs`), so the first derive after the install rebuilds every day from
the observations and moves the 33 minutes to 2026-12-22. Test:
`a_stale_or_missing_last_played_dates_the_delta_by_the_snapshot_that_saw_it`. The golden recordings change only in that
signature (`api/run.py --bless`, `host/run.py --bless`).

**Limit.** A play that ends just before midnight and is first seen by the run after it is dated the next day.

### WP17 · S1 · 3DS token and pairing code (2026-12-23)

**Built.** The server side of the 3DS uploader (WP17), on both hosts, Rust only apart from one Kotlin button.

- **Core** `playd_core::setup::pair_3ds`: the code (8 of `sign_in_code::ALPHABET`, which already leaves out 0/O/1/I/L; shown `ABCD-EFGH`;
  input normalised as the sign-in code's), `issue` (makes `3ds.token` from 32 random bytes when there is no valid one, then a code
  replacing any other; only a SHA-256 of `playd 3ds pair\n<code>` is kept, with the expiry and tries) and `redeem` (`Token`, `Refused`,
  `Limited`). Picking a character rejects the biased top of a random byte. A shared `LOCK` serialises issuing and redeeming, since on the
  SHIELD the status screen and the receiver run in one process.
- **Host** `playd_host::pair_3ds`: `issue` over the secrets store (logs "3ds token generated" the first time and "3DS pairing code made"),
  and the route `POST /v1/pair-3ds` (no auth, 1 KiB, 200 `{"token"}`, bare 401, 429 over the minute's limit, 400 bad body; logs "3DS
  paired"). `POST /v1/observations` now tells three senders apart (receiver, phone, 3DS); the 3DS token's batch must be all
  `import:3ds`/`daily`/`nintendo3ds` (403 "the 3DS token may only send 3DS play days"), and an accepted one records a `runs` row
  (`storage::record_send`). Every other route compares only the receiver or phone token, so the 3DS token is a wrong token there (401).
  `reason(429)` is "Too Many Requests".
- **Home server:** Settings "This server", Devices card, a third button "Pair a 3DS" (`pair-3ds` action of `POST /v1/server`): the
  answer is the code, `host:port` of the first private-IPv4 `http` address among `PLAYD_URL`'s and the browser's
  (`server_panel::lan_address`, the phone pairing's rule), and the minutes; `settings.ts` shows it as text (no QR) for those 10 minutes.
  The CLI treats `3ds.token` as a token (`playd secret set 3ds.token` takes only 64 hex; `secret delete` refuses it) and the two code keys
  as Playd's own.
- **SHIELD:** status screen button "Pair 3DS" calls the existing `Native.qr(…, "3ds", lan)` (no new JNI function), which `App::qr` routes to
  `status::pair_3ds`: the code, `<lan>:8473` and the minutes, or `{"error":"address"}` without a private address (no code made then).
  The note stays up for the code's 10 minutes with the window marked secure, like the QR codes.
- **Sources:** `import:3ds` shows "Last send" (report and TV screen) with the 3DS icon.

**Decisions.**
- **The token is made with the first code, not at start.** The SHIELD's tokens are made by the Kotlin shell at start (`Secrets.kt`); making
  this one in Rust when first needed keeps the new logic out of Kotlin and is the same on both hosts. A user who never pairs a 3DS has no
  3DS token at all.
- **The minute's limit is in the secrets store, not in memory**, so it holds across codes and processes (the SHIELD's activity issues,
  its service redeems) and tests stay independent. It is written only while a code exists, so tries against no code cost nothing; at
  most 5 wrong tries per code and 10 tries a minute in all. A try over the limit gets 429 rather than 401, so the 3DS can say "wait a
  minute" instead of "wrong code"; it reveals nothing about the code.
- **The 3DS token's scope is the three fields** the plan named (source, kind, platform); `source_game_id` and `dedupe_key` shapes are
  left to the parser, as for the phone. A 3DS token batch cannot touch another source's keys anyway.
- **Only 3DS-token sends write a `runs` row**, so "Last send" means the 3DS itself; `tools/import-3ds` (receiver token) writes none, as
  before.

**Tests (2026-12-23).** `cd rust && cargo test --locked`: all pass, including `pair_3ds` unit tests in core (one use with case and
dashes ignored, expiry at 10 minutes, a new code replacing the old and keeping the token, 5 wrong tries void, 10 a minute across codes,
no writes without a code, a pushed token kept and a malformed one replaced), `server_panel::lan_address`, a `setup_routes` test (no address
→ no code and no token; the token made once), `playd-host/tests/three_ds.rs` over a real socket (Settings code → `/v1/pair-3ds` → token;
used, replaced and expired codes 401; 400 and 413; 5 wrong tries void; 429 then 200 after a minute; the 3DS batch stored with a `runs`
row per batch; mixed platform, kind and source 403 with nothing stored; the phone token cannot send them; restore, export, gpg,
report-session, ea-session, resolve, setup, server, goals, android-icon and `/?t=` all 401), `playd-android/tests/android.rs`
(the status screen's `3ds` kind: address error, code, address, token made, nothing logged but the line) and `report_html` (the 3DS card's
"Last send"). `python3 golden/api/run.py`: new cases for `/v1/pair-3ds` (both modes) and, on the home server, the `pair-3ds` action, the
exchange, the token's 403s and 401s, and one accepted batch at the very end (so earlier game ids stay); re-blessed, the diff checked to be
only those cases, the secrets snapshots now holding the 3DS keys, and the report page's new bytes. `golden/pages` re-blessed for the
settings script and the new button only. `python3 golden/host/run.py`, `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D
warnings`, `crates/playd-android/jvm-check/run.sh` and `./gradlew :app:compileDebugKotlin`: pass. Nothing installed; no device touched.

**Open.** S2 to S4. The 3DS app should treat 429 as "wait a minute" and 401 as "ask for a new code"; it keeps the token in its own save
data and re-pairs on a 401 from `/v1/observations`.

### WP17 · S2: shared Rust crate for the 3DS play history (2026-12-23)

**What moved.** Everything in `tools/import-3ds.ts` that was not I/O is now `rust/crates/playd-3ds` (workspace member, no dependencies,
not even the workspace's: SHA-256 for the partition-table hashes is hand-written and checked against the FIPS vectors; the JSON is
written by hand with `JSON.stringify`'s escaping). Modules: `container` (`disa_partitions`, `diff_data`, the DIFI/IVFC/DPFS partition,
`save_files`, `extdata_files`, `play_history_file`), `history` (`events`, plus `entries` for the bare 12-byte entries `ptm:play`
`GetPlayHistory` gives; `credit`, `plan` and the constants: `LAUNCH`, `HOME_MENU`, `SYSTEM`, `GAME_HIGH`, `DS_HIGH`), `date` (`Date`, days
since 2000-01-01; `Date::of_minute` is `dateOf`), `names` (`console_names`; `console_names_from_extdata(|n| Option<bytes of DIFF file n>)`
instead of a folder path), `observations` (`build` returns the JSON array as a `String`, `per_title`, `dedupe_key`, `CHUNK`), `upload`
(`pending`, below). The library takes byte slices and returns values: no file system, network or clock. Offsets read from files stay
`u64` until checked against the slice, every read is bounds-checked (a damaged file is an `Error`, never a panic: a test flips every byte
of a save image and reads every prefix) and a DPFS level larger than its partition is refused before allocating; slices clamp as the
TypeScript `subarray` did, so real files read the same. `cargo check -p playd-3ds --target armv7-unknown-linux-gnueabihf --all-targets`
and clippy on that target pass (the 3DS target itself, `armv6k-nintendo-3ds`, is tier 3 and needs nightly `build-std`: S3's job).
Two differences from the TypeScript, both on input no console writes: a name's lone UTF-16 surrogate becomes U+FFFD (JavaScript kept
it), and a history made only of clock-change events has no last day (JavaScript threw a TypeError). Name trimming follows JavaScript's
`trim` exactly (U+FEFF trimmed, U+0085 kept; tested).

**The binary and the tool.** `playd-3ds observations FILE --console DIR [--date D] [--skip-unnamed]` prints the array `tools/import-3ds`
posts (an unnamed title is an error without `--skip-unnamed`); `playd-3ds plan ...` prints one JSON object with the counts, each title's
totals and name and the named observations. `tools/import-3ds.ts` (403 lines before, 132 now) runs `cargo run -q --release --locked -p
playd-3ds -- plan` in `rust/` and keeps argument parsing, the report lines, the Keychain and curl; its CLI, messages and output are
unchanged. Its tests are now three: the observations it would send equal the golden file byte for byte, the dry-run text, and the
unnamed/error/usage paths. The first run builds the binary (a few seconds; the crate has no dependencies).

**Cross-check.** Before the TypeScript logic was deleted, both implementations ran on the same inputs: the made-up golden inputs
(`rust/golden/3ds/input/`: a DISA image whose history has a reset clock, a clock change, a suspend under the HOME Menu, an applet, sleep
over midnight, a DS session, an unnamed homebrew title, a system app and an incomplete last day; and an `f000000b` folder whose names
need escaping, Japanese only, a DS publisher line and a short name only) gave byte-identical observation arrays, now
`expected/observations.json`; on the real save and name cache (outside the repo) the arrays were byte-identical too (1,094 observations,
312,148 bytes), and the tool's whole dry-run output before and after the change is identical (93 games, 1,100 days, 1,497.1 h, 1,094
observations with names, 2 titles unnamed). `cargo test -p playd-3ds` checks the binary against `expected/` (`PLAYD_BLESS=1` rewrites
inputs and expectations), and `node --test tools/import-3ds.test.ts` checks the tool against the same file.

**The receiver and a repeated daily dedupe key.** `POST /v1/observations` stores with `INSERT OR IGNORE` on `dedupe_key`
(`playd-db` `art::insert_rows`): a second row with a key already stored is counted as a duplicate and dropped, whatever its minutes.
(Derive would take the latest `observed_at` per series and date if two rows with different keys existed, but the 3DS keys are per
title and day, so it never sees a second one.) So a partial day must never be sent: it could never be corrected. `plan` already leaves
out the history's last day, and the incremental API keeps that rule.

**Uploads after the first (`upload::pending(&plan, sent_through) -> Pending { days, sent_through, clock }`).** The uploader keeps one
value, the last day already sent, not an event index: the plan is recomputed from the whole history every time (a game left running over
midnight credits the next day from the day before's events), and an index says nothing about which days are complete. `pending` sends
the plan's days after `sent_through` and gives the new value to save after every request was answered 200: the day before the history's
last day. A resend after a lost answer repeats the same dedupe keys (duplicates, nothing stored); the day that was the last, incomplete
one at the previous upload is after `sent_through` and goes out complete the next time. It sends nothing and keeps the position when the
history's last day is before the 3DS launch (`Clock::BeforeLaunch`: a reset clock) or not after `sent_through` (`Clock::Behind`: the clock
went back), as docs/LEGACY-CONSOLES.md asks ("refuse to upload while the clock looks wrong"). docs/LEGACY-CONSOLES.md's "keeps the event
index it got to" now says the last day sent.

**Checks** (in `rust/` unless noted). `cargo test --locked`: 707 passed, 26 of them `playd-3ds`'s (21 ported and new rule, container and
upload tests, 3 golden/binary tests, 2 unit tests); `cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings` and `cargo deny
check` pass; `python3 golden/api/run.py` (shield 957, saved 5, unprovisioned 14 cases matched), `python3 golden/host/run.py` (all sections
matched) and `crates/playd-android/jvm-check/run.sh` (jni check: ok) pass; the armv7 check above; `node --test tools/import-3ds.test.ts`:
3 passed. Broken on purpose, each failing a test: crediting time after a boot that follows no applet
(`a_clock_change_..._add_nothing`), Japanese before English (`console_names_...`), keeping a DS title's publisher line, sending the last
day, not escaping `"`, ignoring an applet's region-free id, ignoring the DPFS selector bit, trying the stale DIFF table only (the golden
binary test), flooring minutes (`a_minute_is_rounded_half_up_...`), and saving the last day as sent (both upload tests).

**Open points.** (1) Unnamed titles on the console: `build` writes `"title":null`, which the receiver accepts; the uploader has to choose
between sending them so (Playd then shows the bare id until another source names it) and leaving them out, which with a date position
loses those days for good. (2) Play recorded while the clock was set back and later forward again lands on days already sent and is not
sent (the full import would include it, unless those days were already stored). (3) The crate is checked for 32-bit ARM but its tests run
only on the Mac; S3 builds it for `armv6k-nintendo-3ds`.

### WP17 · S3a · 3DS app skeleton and system access (2026-12-23)

- **What.** `apps/3ds/`: a Rust app on ctru-rs that builds `out/Playd.3dsx` and `out/Playd.cia` with one command
  (`apps/3ds/build.sh`; `build.sh test` runs the portable tests). A text UI (A upload, X pair, Y check system access,
  START exit) over a core flow behind two traits: `System` (history, name cache, state load/save, HTTP POST, clock,
  Wi-Fi; `sys.rs` is the console's, the tests use a fake) and `Planner` (history + names + position → observation batches
  and a new position), which S3b implements with `rust/crates/playd-3ds`; until then A says the logic is coming. Portable
  code (state file, pairing rules, clock, flow) has 15 tests on the Mac (`cargo test`; ctru-rs is a `target_os =
  "horizon"` dependency only). `cargo clippy -D warnings` is clean on both the Mac and the 3DS target.
- **Tools.** devkitARM r68-1 (gcc 16.1.0), libctru 2.7.1-1, 3dstools 1.3.1-3 (devkitPro pacman, `/opt/devkitpro`);
  Rust nightly-2026-12-23 (rustc 1.103.0-nightly 7e1da703d, rust-src) pinned in `apps/3ds/rust-toolchain.toml`;
  cargo-3ds 0.1.5; ctru-rs 0.7.1 / ctru-sys 0.5.0 from git 6c51d77, pinned by `Cargo.lock` (no `rev` in Cargo.toml:
  pthread-3ds and shim-3ds name the same repo without one, and only one `links = "ctru"` crate may exist). ctru-rs's CI
  still names nightly-2025-07-25, which lacks `allocator_ext` and fails to build it. makerom 0.19.0 (macOS arm64) and
  bannertool 1.2.2 (x86_64 only, under Rosetta) are downloaded by `build.sh` into the gitignored `apps/3ds/tools/`,
  SHA-256 checked. ctrtool 1.3.0 was used once to read the CIA's exheader back.
- **Artifacts.** `Playd.3dsx` 411,596 bytes, `Playd.cia` 326,080 bytes (release, LTO, `opt-level = "s"`). Title id
  `000400000FA7D200` (unique id `0xFA7D2`, homebrew range), title "Playd", product code `CTR-H-PLYD`, 256 KiB save.
  Icon (48×48) and banner (256×128) are scaled from `brand/`.
- **Play history: the `ptm:play` service.** GetPlayHistoryStart (`0x08080000`), GetPlayHistoryLength (`0x08090000`)
  and GetPlayHistory (`0x08070082`: start, count, a write buffer of `count × 12` bytes; returns the end index) give the
  same 12-byte events as `PlayHistory.dat`, read in chunks of 2,048 from the 73,000-event ring. libctru 2.7.1 has
  wrappers (`PTMPLAYS_*`, added 2025-11), but its `ptmPlaysInit` asks for `"ptm:plays"`: nine characters, one more than
  a service name can have, and the service is `ptm:play` (Azahar, Panda3DS, 3dmoo and mikage name it so; makerom
  refuses `ptm:plays` in an RSF). So the app opens `ptm:play` itself and sends the three commands with libctru's
  headers (taken from disassembling `libctru.a`). RSF: service `ptm:play`. Fallback when the service is refused:
  `PlayHistory.dat` in PTM's system save (`ARCHIVE_SYSTEM_SAVEDATA2`, path `{NAND, 0x00010022}`; RSF
  `SystemSaveDataId1: 0x00010022`); its header is read as (start, count), which only the unwrapped case confirms.
- **Name cache.** `ARCHIVE_SHARED_EXTDATA` with path `{NAND, 0xF000000B, 0x00048000}`, files `/user/idbt.dat` and
  `/user/idb.dat` (the archive root as a fallback), read as plain files: FS decrypts and unwraps DIFF and VSXE. RSF FS
  access: CategorySystemApplication, CategoryFileSystemTool, CategoryHomeMenu, CtrNandRo (Luma also patches Process9's
  archive checks; these keep the app from depending on that).
- **State.** The app's own save (`ARCHIVE_SAVEDATA`), `/playd.state`, a versioned `key=value` text file (address,
  token, position, last upload time and summary), committed after each write. A fresh install's save is formatted when
  FS answers "not formatted" (0xC8A04554) and never on any other error. A `.3dsx` (`envIsHomebrew()`) runs inside the
  launcher's title, so it keeps state in memory only and says so on screen.
- **HTTP, Wi-Fi, clock.** httpc (`http:C`): POST with JSON, bearer token, keep-alive off, 15 s timeouts, answers ≤
  64 KiB. `ac:u` for Wi-Fi (off, not connected, connected). `osGetTime()`: uploads refused before 2011-02-26 or behind
  the last upload. Pairing: `POST /v1/pair-3ds {"code"}` → `{"token"}` (401 wrong code), address normalised to
  `http://host:port` (8473 by default, `https://` refused), the keyboard starts from the console's own /24 (`soc:U`).
  The position moves only when every batch is stored; 401/403 asks to pair again.
- **Verified only by building.** Every service call and archive above: nothing has run on a console. An emulator check
  was skipped: Azahar registers `ptm:play` but leaves GetPlayHistory unimplemented. The on-device checklist (what each
  screen should show, and what to report) is in `apps/3ds/README.md`.
- **Open.** On the console: the `ptm:play` commands (and whether GetPlayHistory's end index is start + count), the
  shared extdata path form and folder, whether a CIA's save needs formatting, httpc's POST size limit (S3b should batch).
  The `Planner` position should name the last event sent rather than an index into the ring, which shifts once it wraps.

### WP17 · S3b · The 3DS app uploads with the shared crate (2026-12-23)

**Merged in.** This step sits on `t3/3ds-import-activity-log-dates` with S1 (PR #117), S2 (PR #118) and S3a (PR #119) merged
(only docs/PLAN.md conflicted: section 8's three entries are kept in order; Cargo.lock merged cleanly).

**Planner.** `apps/3ds/src/planner.rs` (`Shared`) implements S3a's `Planner` over `rust/crates/playd-3ds` (path dependency):
`history::entries` on the `ptm:play` buffer, `history::plan`, `upload::pending`, `names::console_names` on the `idbt.dat`/`idb.dat`
bytes FS gives, `observations::build` per request. The crate builds for `armv6k-nintendo-3ds` with the app's nightly `build-std`
unchanged (nothing in it needed fixing for the target). The decisions, as given:
- **Position = S2's `sent_through`,** saved as `position=YYYY-MM-DD` (replacing S3a's planned event index; a date survives the
  ring wrapping). It moves only after every request of the upload got 200; an empty plan still moves it (to the day before
  the history's last). An unparseable position counts as none (a resend meets only duplicates). `Clock::BeforeLaunch` and
  `Clock::Behind` are errors telling the user to set the date and time ("Nothing was sent"); S3a's own clock checks (now before
  2011-02-26, now behind the last upload) stay in front of them.
- **Unnamed titles are sent** with `"title":null`, never skipped. When the name cache can't be read (the FS call fails, or
  the bytes don't parse) the days are still sent, all without names, and the message says so.
- **200 observations a request** (`planner::BATCH`, about 60 KB; the real backup's 1,100 days are 6 requests); the crate's
  `CHUNK` (500) stays the Mac tool's.
- **Answers.** Upload 401/403: the token is forgotten (state saved without it), "press X to pair again", the position kept.
  Pairing 401: "Wrong or expired code: get a new one in Playd …"; 429: "Too many tries: wait a minute". Network errors and
  other statuses: "Nothing is lost: try again later", position unchanged. After an upload: days sent, stored, already there,
  and a note on unnamed titles or an unreadable name cache.
- **Playd's own title is not play.** Installed as a CIA, the uploader (`000400000FA7D200`, an application id) is logged in the
  history like a game and would upload itself. `history::is_game` now leaves out `history::PLAYD_APP`, in the crate, so the app
  and `tools/import-3ds` agree (test: `plan_sends_game_days_only_…` has two minutes of it, counted as not a game).

**The receiver now reads an unread body before closing (playd-host `receiver::handle`).** Found by the end-to-end run: a 401 to
`POST /v1/observations` is answered before the body is read; closing the socket with the body unread made the kernel reset
the connection, and the client (which, like httpc, sends the whole body and then reads) got "connection reset" instead of the
401, so the app would have said "try again later" forever instead of "pair again". `handle` counts what the route read and,
after the answer is written, reads and drops the rest of a declared body (at most `MAX_BODY`), so no reset. Responses are
unchanged (both golden suites match). New test `three_ds::a_refused_large_body_still_gets_its_answer` (200 rows with a wrong
token and the phone token on `/v1/gpg`, 20 times each): fails with "Connection reset by peer" without the change.

**End to end on the Mac, no console.** On the Mac the app's binary is a runner (`src/host.rs`, not in the console build): a
`System` over files (the PTM save or bare entries, the `f000000b` folder, a state folder) and `std::net` (HTTP/1.1 POST as httpc
sends it), with `pair`, `upload`, `pending` and `entries` commands. `apps/3ds/e2e.py` builds `playd` from `rust/`, runs `playd
serve` on a free port with a temporary data directory and a key made there (`PLAYD_URL` a made-up private address), gets the
receiver token with `playd token` (kept in memory) and makes codes as Settings' "Pair a 3DS" does (`POST /v1/server`
`pair-3ds`, the receiver token standing in for the report cookie, as `three_ds.rs` does). Run 2026-12-23, all 28 checks passed,
on the made-up inputs of `rust/golden/3ds/input/`:
a wrong code 401 → the wrong-code message; pairing with the code typed in lower case with a space; first upload "10 game days
sent, 10 stored, 0 already there" plus "1 title(s) have no name"; the database has 10 `import:3ds` rows, "Cart" with its three
days (89 minutes the first), the homebrew day `import:3ds:00040000000f8000:2012-06-03` with a null title; position
2014-12-31. A second upload: "Nothing new", nothing posted, still 10 rows. A resend with the position lost: "10 game days sent,
0 stored, 10 already there". New made-up events on 2015-01-02: only 2015-01-01 (the day that was incomplete) goes out, 1 row,
50 minutes; events on 2015-01-03: only 2015-01-02, 1 row (Cart, 60 minutes); 12 rows, position 2015-01-02. A history ending
behind the position: refused ("clock went back … Set the date and time"), nothing sent; a clock behind the last upload:
refused. No `--names`: the day is sent with a null title and the message says the name cache couldn't be read. The 3DS
token: 401 on `/v1/gpg` and `/v1/restore` (receiver-only), 403 for a row with platform `switch`. `playd secret set 3ds.token`
(a new value): the next upload gets 401, "press X to pair again", the token is forgotten and the position kept; after pairing
with a new code the waiting day goes out.
Then **the real backup**, read only from `~/play-tracker-data/3ds/extract/` (`ptm-00010022.disa`, `f000000b/`), into a second
throwaway server: "1100 game days sent, 1100 stored, 0 already there"; the database holds 1,100 observations of 93 games, 6 of
them with a null title (2 unnamed games); a second upload: "Nothing new". This matches S2's dry run of the Mac tool (93 games,
1,100 days, 1,094 observations with names, 2 titles unnamed): the 1,094 named rows plus the 6 days of the 2 unnamed titles, now
sent rather than skipped. Every temporary directory (data, key, the app's state with the throwaway token) was deleted by the
script; nothing of the backup entered the repo.

**Styling (user request).** `src/text.rs` (pure, 4 tests): word wrap at spaces for the 50/40-column screens (a word longer
than a line is cut; line breaks kept; characters, not bytes), the title bar (white on magenta, SGR `37;45`, padded to 50
columns, placed with `ESC[1;1H` and followed by `ESC[3;1H`, so the console's own wrap doesn't decide the layout), and tones:
green (32) for success and "ok"/"Connected", yellow (33) for what the user can fix (pairing, clock, Wi-Fi, name notes), red (31)
for failures, bold (1) for a pending count above 0. Only codes libctru documents: its colored-text example lists 0, 2, 7,
30–37 and 40–47 and `ESC[r;cH`; bold is a flag of libctru 2.7's `console.h` (an unsupported SGR code is ignored). Not checked on
a console: whether a line of exactly 50 (40) characters followed by a newline leaves a blank line (libctru wraps before the next
character, as libnds does, as far as known): on the checklist. The icon is unchanged: the built SMDH's icon bytes equal
`smdhtool`'s from `apps/3ds/icon.png`, and both `out/Playd.3dsx` and `out/Playd.cia` contain them.

**Artifacts.** `out/Playd.3dsx` 462,088 bytes, `out/Playd.cia` 361,920 bytes (S3a: 411,596 and 326,080).

**Checks (2026-12-23).** `apps/3ds`: `build.sh test` 29 passed (14 new: planner 6, flow 4, text 4),
`cargo fmt --check`, `cargo clippy --all-targets -- -D warnings` (Mac) and `cargo 3ds clippy --release -- -D warnings`
(armv6k-nintendo-3ds) clean; `python3 apps/3ds/e2e.py` (and `--real`) as above. `rust/`: `cargo test --locked` 721 passed,
`cargo fmt --check`, `cargo clippy --locked --all-targets -- -D warnings`; `python3 golden/api/run.py` (shield 961, saved 5,
unprovisioned 14 matched); `python3 golden/host/run.py` (all sections matched); `crates/playd-android/jvm-check/run.sh` ("jni
check: ok" with JDK 17; with Homebrew's JDK 27 first on the PATH it exits 1 on the JDK's own "restricted method" warnings,
which the script's `warning` grep catches: an environment matter, the same without this change); `node --test
tools/import-3ds.test.ts` 3 passed. Broken on purpose, each failing tests: the position saved before returning a failed
request's error (`a_failed_batch_keeps_the_position`, `a_failed_request_of_a_long_upload_keeps_the_position`); unnamed
titles left out of the plan (6 tests, among them `the_first_upload_sends_every_complete_day_unnamed_titles_as_null`); Playd's
own title counted as a game (`plan_sends_game_days_only_…`); the receiver change removed (`a_refused_large_body_…`).

**Open (S4, only the console can say).** The `ptm:play` commands and the name cache path (S3a's list); httpc's POST of a
~60 KB body and its reading of the answer; how long the first upload takes; whether a refused token's 401 reaches httpc (the
receiver fix is for this); the colours, the title bar and the wrap at exactly 40/50 characters; that FBI installs the CIA and the
HOME Menu shows the icon. Nothing has run on a console; the SHIELD, the TV and the 3DS were not touched.


### WP17 · S4 · The CIA hung on the boot logo (2026-12-23)

**Seen.** On the user's 3DS XL (Luma3DS), the installed CIA showed the "homebrew" boot logo (`Logo: Homebrew` in the RSF)
and never drew its screen; no Luma crash screen. Attaching devkitARM gdb to Rosalina's debugger (`target extended-remote
<3ds-ip>:4003`) crashed Rosalina itself (data abort) and the console had to shut down: don't use the console's debugger.

**Emulator.** Azahar 2127.1.1 (portable, in a temp folder) runs both the `.3dsx` and the installed CIA past start-up to the
main screen (title bar, colours, the `ptm:play` calls Azahar leaves unimplemented). So the code and the CIA's exheader start
fine; the hang is something only the console does.

**Likely cause, not confirmed on the console.** The app opened services and read its save and the play history before
presenting its first frame, so any wait there leaves the boot logo up. libctru's `srvGetServiceHandle` blocks by default
while a service's port is full (session limit), and Azahar has no such limit; `ptm:play` (the Activity Log's service, with
few sessions) is the prime suspect.

**Fix** (`apps/3ds/src/ui.rs`). `srvSetBlockingPolicy(true)` before any service is opened, so a busy service is an error
(and a busy `ptm:play` falls back to `PlayHistory.dat` in PTM's save, which the RSF already allows); and the screens are
presented first, with each start-up step on the bottom screen ("Opening the app's save data…", "Reading the play
history…"), so if anything else stalls on the console the screen says where. Checked: `build.sh test` (29 pass), fmt,
clippy for the 3DS target, and the CIA in Azahar reaching the main screen. The console run is the real check.

**Cause found on the console: the RSF's `Dependency` list.** The fix above still hung on the logo, so the hang was before
`main`. The same build as a `.3dsx` (Homebrew Launcher) reached the main screen on the console (clock right, 1,100 pending
days, as on the Mac), so the code was fine and the exheader was not. Five test CIAs (own unique ids 0xFA7D4–0xFA7D8), each
dropping one part of the RSF: FS access plus the PTM save id; save size 0; the `Dependency` list; the services the app adds;
all four. Only the one without the `Dependency` list started. The list is gone from `meta/playd.rsf` (every service the app
uses runs from boot; homebrew RSFs normally have none). The memory mappings and New 3DS settings from the usual homebrew
template made no difference ("Playd test" CIA).

**Second console-only difference: an unformatted save is 0xC8A04555** (FS, invalid state, description 341), where Azahar
gives 0xC8A04554; the app formatted only on the latter and stopped with "Couldn't read the app's save data". `sys.rs` now
formats on either full code and nothing else. The installed CIA then reached the main screen with no error. The
start-up screens above stay (the screen says where any later stall is); the non-blocking service policy did not (below).

**Getting builds onto the console.** FBI's remote install (Receive URLs over the network) failed twice with 0xD8A0A028 (HTTP
invalid state), clock right or wrong. ftpd (already on the card, port 5000) works: `curl -T out/Playd.cia
ftp://<3ds-ip>:5000/cias/`, read back and compared, then install in FBI.

**Pairing and the first upload, four more console-only problems** (each fixed in turn, the CIA sent with ftpd):
- *X froze the console, the `.3dsx` too:* opening `soc:U` (for the console's address, to suggest Playd's) was the first
  suspect and is gone (the address box starts at `http://192.168.1.`), but the freeze was in the keyboard launch.
- *The keyboard launch froze with libctru's own `swkbdInputText` as well* (FBI's keyboard worked): the app had set
  `srvSetBlockingPolicy(true)` (above), and libctru's APT code opens an `APT:U` session per command, which may find the
  port full while an applet starts. Removed; libctru's default (wait) stays. The keyboard is libctru's `swkbdInputText`
  now, not ctru-rs's Rust copy, which never sets the initial text's offset (the address box came up empty).
- *Then a data abort* (Luma's screen, FAR 0x1F4C7800, PC in libctru's `aptConvertScreenForCapture`): starting an applet
  captures the screen and reads the displayed framebuffer from VRAM, which the RSF didn't map. `MemoryMapping:
  1f000000-1f5fffff:r`, as in the usual homebrew template.
- *Pairing then failed at the body* (0xD8A0A003 from `httpcAddPostDataRaw`): `httpcInit(0)` gives http:C no shared memory,
  and a real 3DS puts a request body there. 256 KiB now (a batch of 200 days is about 60 KB; a larger body is an error).
- Also: the console font has no "…", so the screens say "...".

**Result on the console (2026-12-23 16:51).** Paired with the SHIELD (`http://192.168.1.40:8473`, code from "Pair 3DS");
the upload sent 1,100 game days, 1,100 stored, 0 already there; pending 0 after. 2 titles had no name in the console's
cache (the Mac's backup run had 6). The 3DS clock had jumped to 2038 and 2050 before this and was set right; the
2038/2050 events are dropped as after the history's last day.

**Open (done in S5).** A clock set far ahead at upload time would set `sent_through` ahead and block later uploads as "clock behind":
compare with the receiver's clock (its HTTP `Date`) before sending. The test titles ("Playd test", "Playd A"–"E",
unique ids 0xFA7D3–0xFA7D8) can be deleted in FBI.

### WP17 · S5 · The 3DS clock checked against Playd's (2026-12-23)

**Why.** This console's clock has reset or jumped three times (2011, 2038, 2050). The history's last day is the console's
date (opening the app is the history's latest event), and an upload keeps the day before it as `sent_through`. An upload
with the clock years ahead would send the real days, then set `sent_through` years ahead, and every later upload would
be refused as "clock behind" (S4's open point).

**Done.** The receiver answers `GET /v1/time` with `{"today":"YYYY-MM-DD"}` in Playd's zone (no auth, no data; `/v1/health`
is left as it is: the phone, the Android test and the golden files read its exact answer). Before an upload, after the
Wi-Fi check and before the history is read, the app asks for it and refuses when the console's date is more than a day
from it (time zones, midnight), saying both dates; nothing is sent and nothing saved. A Playd without the route (404)
gets "update it", not a skipped check. The main screen's pending count stays local (no request).

**Checked.** App tests (31; `clock_disagrees`, `Date::parse`, and the flow: 2050 refused with no POST, a day apart sent,
404, an unreadable date, 500, no answer); `e2e.py` against `playd serve` from this branch (its runs now use today's
date, since the server's real clock answers; a clock 40 days ahead is refused, the position kept); the API golden suite
checks the route's shape, unrecorded since the date changes; `cargo test` (722), clippy, fmt; the 3DS build and clippy.
Needs the SHIELD on this build before the 3DS app: an older SHIELD answers 404 and the app says to update Playd.

### WP17 · Library: imported 3DS days count as last played (2026-12-23)

**Found.** Sorted by last played, the imported 3DS games sat at the bottom of the Library with the games that have no
date, though they sorted correctly by first played. The 3DS history arrives as `import:3ds` daily observations, which
derive stores as play days of basis `import` plus a lifetime row (the sum, first played the first day).
`load_totals` (`playd-db/src/report_queries.rs`) reads tracked minutes, days and last played only from days whose basis
is not `import`, so these games had a first played (the lifetime row) and no last played. The 3DS app sends no `total`,
so the reported last-played fallback had nothing either.

**Changed.** `load_totals` also takes each game and platform's latest `import` day, and uses it as last played when it is
later than the tracked one. Tracked minutes, days and "tracked since" still leave imports out, so nothing is counted
twice. This also gives Sony data-report games with no later tracked play their last imported day. The card's "Last
played", the Library sort and the header's last-played pick all read this value. Test:
`imported_days_set_last_played_but_not_tracked_time` (fails without the change). The golden pages don't change (the
handmade database has no imported days). `cargo test` (workspace), clippy and fmt pass.

### WP9 · Play again replaces the bookmark (2026-12-23)

**Why.** The game toolbar's bookmark was stored (`pref` observations, `/v1/prefs`) but nothing ever read it: no list, filter
or shelf. The user agreed to replace it with a button that does something.

**What.** A played game's toolbar now has **Play again** where the bookmark was. It uses the Replay icon (`brand::PLAYD_REPLAY`,
22 px, stroke 7 of 100 to match the 2 px toolbar icons) and turns violet (`#b49cff`) when pressed. It puts the game on Start
Playing or takes it off (`/v1/want`), so it replaces the More menu's "Drop from Start Playing" on played games. Pressed means the
game has a Start Playing pick (`want_to_play::match_`, by IGDB id, else by name). A game with no pick sends a new one: the game's
name, its IGDB id and release year when known, no cover (the shelf uses the played game's own art). A game that has one sends that
pick, so the drop removes the same entry. Like the rating, the button changes at once, and on failure it goes back with a toast.
It sets `playedGameChanged` so the report reloads Start Playing on Back. The label stays "Play again" with `aria-pressed`;
the tooltip says "Add to Start Playing" or "On Start Playing". The Start Playing shelf already shows tracked games (it links them
to their game page). A game marked played by hand (since #131 it has the same toolbar) gets Play again too: its page now loads its
pick (`pages.rs`, matched by its IGDB id), its card on the shelf links to its played page (`played|<id>`) instead of the empty Start
Playing page, and its artwork keeps the played entry's key.

**Bookmark left as data.** The page no longer sends or shows bookmarks, and the old localStorage move no longer covers them.
`Pref::Bookmark` stays in `prefs.rs` and `/v1/prefs` still accepts it, so stored observations and the golden API runs read as
before. Existing bookmarks are not moved to Start Playing.

**Checks.** `game_page.rs` tests the button's off and on states, its add payload, that played games no longer show "Drop from
Start Playing", and a hand-marked game's payload (its IGDB id). `report_shelves.rs`
(`start_playing_links_a_game_played_by_hand_to_its_played_page`) tests the shelf link. Golden game pages blessed (`PLAYD_BLESS=1`; the
button, its CSS and script, and the bookmark code removed), and `golden/api/run.py --bless` (only page lengths and hashes change).
`cargo test` (workspace), `run.py`, clippy and fmt pass.

### WP9 · Searches show bundles (2026-12-24)

**Why.** Super Mario All-Stars never showed up in a search. IGDB files it as a bundle (`game_type` 3), and every search asked
only for `ACCEPTED_TYPES` (main game, standalone expansion, remake, remaster, expanded game, port).

**What.** A search the person types now also asks for bundles: `api::person_search` with `SEARCH_TYPES` (the accepted types and
3), used by the toolbar search (`/v1/search`) and Start Playing's search (`/v1/want/search`). Browsing in Add played games
(`bulk_played::browse_query`, `browse_results`) shows bundles too. Automatic matching keeps to `ACCEPTED_TYPES`, so a title never
lands on a compilation without the person choosing it: imports (`IgdbRun`, `api::search`, `igdb_match::choose`) and pasted lines
in Add played games (`match_query`, `match_results`). DLC, expansions, episodes, seasons, mods and packs stay hidden.

**Checks.** `igdb.rs` tests the person's query; `bulk_played.rs`
(`browsing_shows_bundles_but_pasted_lines_never_match_one`) tests that browsing keeps a bundle and a pasted line does not match
it. `golden/api/run.py --bless`: only the search answers' lengths and hashes change, because the fixture names its first hit after
the query's hash. The cargo and host recordings did not change. The whole CI list passes.

### WP9 · Share card on the game page (2026-12-24)

**What.** Share in the game page header used to share the game's name as text. It now opens a dialog with a card for the game:
the Replay summary card's gradient and rings, the backdrop faded behind them, the poster (or monogram), the name, release year and
developer, the person's rating and favourite, the completion seal ("100% complete" or "Story completed"), and up to six numbers:
playtime, days played, achievements, goals, first and last played (a Start Playing entry shows its status and release date; a played
game added by hand shows "Played"). **Share image** (shown when `navigator.canShare` accepts a PNG file, and always in the phone app) and
**Save image** use one PNG, made when either is first tapped and kept for the next tap, so opening the card costs nothing. Browsers allow
`navigator.share` for a few seconds after the tap, which covers making it (about 0.3 s on the Mac against the SHIELD, the card art route
answering in under 0.25 s).

**Decisions.**
- **Same painter approach as the Replay card, separate code.** `share-card.ts` is adapted from `replay-download.ts`: it lays out a copy
  400 px wide and paints the gradient, backdrop, rings, wordmark, platform mark, poster, seal and the text line by line on a canvas.
  The Replay script is unchanged. Its selectors are specific to the Replay card, and the game page already uses `.card`, `.ci` and
  `.k` for other things, so the card's classes are `gc-*`.
- **Art through the receiver, as for Replay covers.** `GET <game page>/card-art/poster|backdrop` loads the page's own detail (the
  same queries as the page, without the saved-game fetch) and streams its poster or backdrop through `Host::replay_cover`: approved
  HTTPS hosts only, no redirects, 5 MiB cap, no client-supplied URL, behind the session cookie. This covers every page kind (tracked,
  Start Playing, played by hand), which the `/replay/cover/<gameId>` route can't. Same-origin art, such as phone icons, is drawn directly.
- **Completion as Playd medallions.** The header's text pill ("Story completed") was replaced by medallions with the report's own
  brand marks: the Playd trophy on gold for 100% ("100% · Complete"), and the controller mark (or the stacked collection mark) on
  mint for a finished story ("Completed · Story · <date>", the date when one is known). A game can show both. The marks are inlined
  from `brand/` without their `<title>`, so the canvas can trace their paths as it does the wordmark.
- **Dates side by side.** First played always starts a row of the numbers grid (`grid-column:1`), so it and Last played share one
  row even when an odd number of cells comes before them, which leaves a gap beside the last of those.
- **The phone app (2026-12-24, after the first install).** Opened in the phone app, the card took a long time on "Preparing image…" (then
  made as the dialog opened), and Save image and Share did nothing: the app's WebView has no `navigator.share` and ignores `<a download>`
  of a blob. The report screen now adds one JavaScript interface, `PlaydApp` (`share`, `save`), the first in that WebView. The page passes
  the PNG as base64. `phone/core/ShareImage` accepts only a JPEG or PNG of at most 8 MiB, under a name of plain characters. The bridge acts
  only while the WebView shows the report's own origin. Share writes the one image to `cache/shared/` and opens the share sheet through a
  non-exported provider (`ShareFiles`, read-only, per-share grant). Save goes to Pictures/Playd through MediaStore, which needs no
  permission on minSdk 29. A JPEG export (8× smaller, 7× faster to encode on the Mac) was tried and dropped: the user preferred the
  PNG's rounded corners, and making the image only on tap removed the wait on opening.
- **The loader, and the Replay card too.** While the image is made, the Playd loader covers the card (after the usual 200 ms, so a
  quick tap never flashes it) until the image is handed over. The user then asked for the Replay summary card to get the same buttons,
  so the buttons, the bridge, the loader and making the image on tap moved into `card-share.ts` (`cardActions`) and
  `share_card::{wait, actions, ACTIONS_CSS}`. Each card keeps its own painter. The Replay's round download icon in the card's header
  became Share image and Save image under the card; they are hidden without JavaScript. The Replay page has no reload dialog to
  reference, so it carries the loader inline.
- **Icon buttons.** At the user's request the Share image and Save image pills became round icon buttons: the header's share mark and a
  download arrow, with the old labels as `aria-label` and `title`. The game card's Close became a × to match. Share stays white where
  it shows; otherwise download is the white one.
- **Nothing private in the card.** No report address or link, only the game's name, art and numbers.
- **Several platforms.** At first the card showed only the most played platform, so a PS5 + Steam Deck game read as "PS5". A game
  played on more than one now shows every platform's mark in the header (most played first), and under the numbers a bar of each
  platform's share of the known time with a legend: mark, name and time. The colours are the Replay's (`replay_page::colour`). Up to
  four platforms are named, and any more are counted as "+ N more". The bar is left out when no time is known.

**Checks.** `game_page.rs` (`share_card_shows_the_art_and_key_numbers_without_links`): escaping, art, rating, the 100% medallion, no links, and a
game without art or play (only the monogram); `share_card_splits_playtime_across_platforms`: the dates' row, order, bar shares, legend
times, and no split for one platform; `replay.rs`: the Replay card's cover, inline loader and buttons; `ShareImageTest` (phone): image types, size cap, refused input and file names. `golden/api/run.py` checks the route: 401 without the cookie, the poster's bytes, and
404 for an empty or unknown kind, an extra path part and unknown games. Blessed all three recordings: the game pages change by the
card's CSS, markup and script; the API logs by the new cases (later case numbers shift). In headless Chrome at 500 px wide, with
made-up art, the dialog and the exported PNG matched. Not tried on a phone or the SHIELD. The whole CI list passes.

### Plays API for TV clients (2026-12-26)

**Asked.** A GET endpoint for the play of a range, for a games mode in the Rewind screensaver (`~/dev/rewind-webos`, a Trakt screensaver)
and for a webOS "last played" rating widget like the Trakt card (`~/dev/tv-scrobbler/cleanyourtv/`).

**Decision.** `GET /v1/plays?from=&to=` (4.4), one route for both rather than WP13's planned `GET /v1/card`: the card asks for a short
range (`from` a week or a month back) and shows `games[0]`; "this week's minutes" is the same request from Monday. The screensaver asks
for up to a year and gets the art, days and sessions to build slides from. Rating goes back through the existing `POST /v1/prefs` with
the bearer token and the `game` object as given (`{"game":…,"pref":"rating","value":1..5}`; 0 clears it).
- **Receiver token only.** Both clients run on the TV, where the Trakt card already keeps its token, and talk to the receiver from Node
  (no browser, so no CORS). The narrow tokens (phone, 3DS) get 401, as on every read route.
- **Local days, inclusive, at most 366.** Dates are the report's local days (the zone is in the answer). A year's range on the user's
  data is a few thousand day rows: one indexed read of `play_days` and `sessions`, then names, keys, art and prefs of only the games
  played (art read per game up to 16 games, else one read of all of it, as the report does). Nothing is cached and nothing runs until a
  request arrives, so the receiver stays idle (section 3 budget).
- **Order.** The banner's rule (section 8, "Report: hero last played, day-only sources"): last day, then the latest moment of play
  that day (a session's end, else `seen_at` on that day or the next), then that day's minutes, then game id. `last_played` gives that
  moment, null when only the day is known.
- **Imports included.** Approximate import days (3DS history) are in `days` with `approx: true`, so a screensaver can show anniversaries
  from before tracking; a client wanting only tracked play skips them.

**Checks.** `plays.rs` unit tests: range defaults and refusals (bad and impossible dates, reversed, 367 days), ordering by moment then
minutes, a session counted on its London day across midnight UTC, unknown minutes, import days, art and prefs.
`golden/api/run.py`: 401 without the receiver token (none, phone, cookie, wrong), four 200 ranges (hashed), five 400s and a POST 404;
`three_ds.rs`: the 3DS token gets 401. Blessed the API recordings (home and shield: only the 14 new cases, later case numbers shift);
the host and Rust recordings are unchanged. Not tried on the SHIELD or the TV.

**Landscape art (2026-12-26).** The TV card (tv-scrobbler's Playd card) asked for the horizontal art Continue Playing shows rather than
the poster or the hero. `art.landscape` is that shelf's lead image (`GameArt::wide_images`): the user's own thumbnail pick, else the
landscape role (SteamGridDB's 920x430 / 460x215 grids), the large size as for the other roles. Null when neither, and when the user
chose the backdrop as the thumbnail: Continue Playing's later fallbacks are backdrops, and `backdrop` has them already (it still falls
back to the landscape art, unchanged for older clients). Checks: `plays.rs`
(`landscape_art_is_continue_playings_lead_image`: large size, the pick first, never the hero, a non-wide image refused). Blessed the API
recordings: home and shield, only cases 236 to 239 (the 200 ranges) by the new key; host and Rust recordings unchanged. The whole CI
list passes. Not yet tried on the SHIELD.
