# Golden corpus and recorded suites

What Playd's Rust code is expected to produce for fixed inputs. The Kotlin code wrote all of it first (WP16 R0 to R5, so
the Rust port could be tested against it); since the Kotlin `:core` and `:server` were removed after R8 it is Rust-owned:
**when behaviour changes on purpose, bless the change and commit the new expectations in the same change**, and the
reviewer reads `git diff rust/golden`. Nothing here is real play data or a secret: the API fixtures are trimmed and
anonymised, the hand-made set is invented, and the tokens and keys (`golden-receiver-token-not-a-secret`,
`host/kotlin-secrets/*.key`) are placeholders.

## Running and blessing

From `rust/`:

| What | Compare | Bless (an intended change) |
|---|---|---|
| The corpus below (`parsers/`, `derive/`, `pages/`) and `schema/` | `cargo test --locked` | `PLAYD_BLESS=1 cargo test --locked` |
| The receiver suite (`api/`) | `python3 golden/api/run.py` | `python3 golden/api/run.py --bless` |
| The host suite (`host/`) | `python3 golden/host/run.py` | `python3 golden/host/run.py --bless` |

Then `git diff rust/golden` shows exactly what changed. Blessing rewrites a file only where the result differs by the
comparison rules below, so blessing an unchanged tree changes nothing (CI runs the compare side only). A test that fails
for any other reason (a panic, a broken assertion inside a runner) fails under bless too: bless records outputs, it does
not excuse errors. `cargo test` stops at the first failing test binary; add `--no-fail-fast` to bless everything in one
run.

- **Corpus** (`playd-golden`: `assert_table`, `assert_json_file`, `assert_html`). A table file keeps the rows that are
  still there in their order and gets new rows at the end (tables compare as a multiset, so order is cosmetic); a case
  file gets the changed value at the compared key (`parsed`, `choose.result`, `pick`, or the whole case for the five
  collect sources), written with two-space indent and sorted keys; a page is written as rendered.
- **Schema.** `schema/v19.sql` and `schema/kotlin-v19.db` were made by the Kotlin server (R1) and stay as the reference
  for databases it made: Rust must keep opening `kotlin-v19.db`. A migration to a new `user_version` N makes
  `playd-db`'s schema test look for `schema/vN.sql`, which bless writes from a fresh Rust database.
- **Receiver suite** (`api/`): see [api/README.md](api/README.md). `api/expected/<mode>.jsonl` is the recorded run;
  `api/seed/*.sql` the seed databases.
- **Host suite** (`host/run.py`): `host/expected/<section>.json` per section (`cli`, `scheduler`, `collect`, `sources`,
  `phases`). Secrets are checked both ways in Rust and against `host/kotlin-secrets/` (stores the Kotlin server wrote
  under the fixed fake keys beside them, which Rust must keep reading); those are not blessed.

The inputs are not blessed: `fixtures/` (API answers), `derive/*/observations.jsonl` and `params.json`,
`derive/handmade/seed/`, `pages/context.json`, `api/catalogue.json`, `api/seed/` and the cases in the runners. Change
them by hand (an invented value, never real data) and bless the outputs.

The corpus is the same bytes on every run and machine: the clock, time zone (Europe/London), locale (en-GB), CSRF token
and inputs are all fixed.

## Layout

```
rust/golden/
  README.md                 this file (hand-written)
  fixtures/<source>/        the API answers the parsers and tests read (the Kotlin test fixtures until R8)
  parsers/<source>/<case>.json
  derive/synthetic/         params.json, observations.jsonl, <table>.jsonl
  derive/handmade/          observations.jsonl, seed/<table>.jsonl, <table>.jsonl
  pages/                    context.json, <page>.html
  schema/                   R1: sqlite_master and user_version, and a database the Kotlin server made
  api/                      R4's receiver suite: run.py, README.md, catalogue.json, seed/*.sql, expected/<mode>.jsonl
  host/                     R5's host suite: run.py, expected/<section>.json, kotlin-secrets/
  3ds/                      WP17: playd-3ds's made-up inputs (input/: a PTM save, an f000000b extdata folder; written by its
                            tests' builders under bless) and the binary's output (expected/observations.json, plan.json), which
                            tools/import-3ds.test.ts checks too; `PLAYD_BLESS=1 cargo test -p playd-3ds`
```

### parsers/

One file per case, for every fixture (the generator fails if a fixture has no case). Every file has the same keys:

| Key | Meaning |
|---|---|
| `source`, `case` | the fixture folder and the case name; numbered cases of one source run in order |
| `inputs` | the fixture files read, relative to `fixtures/`, in the order the source reads them |
| `observed_at` | the run's clock (ISO UTC), or null when the parser takes none |
| `state_in` | the source state given to the diff (`source_state.state`); a numbered case's `state_in` is the previous case's `state_out` |
| `parsed` | what the parse function returns (see "Reflected values") |
| `observations` | the observations emitted, in order, in the receiver's wire shape (`Observation.toJson`) |
| `state_out` | the new source state |

Per source:

- **steam**: `SteamParse.parseGames` then `diff`; 01 the owned list first (full fetch: `owned_at` set), 02 the recent list an hour later.
  Extra `art_hints`.
- **psn**: `PsnParse.parsePage` then `diff`; 01 first run, 02 the same answer an hour later (no observations). Extra `art_hints`,
  `next_offset_from_0`.
- **xbox**: as `XboxSource.collect`: `parseTitles`, `plan(titles, state, 5)`, one stats answer per pick (`stats_answers`: title id and
  file; 01 alternates `stats.json` and `stats-none.json`, 02 uses `stats.json`), `parseMinutes` into `fetched`, then `diff`. Extra
  `xuid`, `art_hints`, `ach_rows` (`XboxAch.rows`).
- **nintendo**: `parseDaily` as one Switch 2 device, then `diff`; 02 the same answer an hour later.
- **ea**: EA's parsing lives in `EaSource.collect`, which runs against the fixtures in order through a scripted HTTP client with a made-up
  cookie jar (as the unit test does): 01 first run, 02 an hour later (no library fetch), 03 a day later. Extra `cookie_jar_after` (the jar
  after rotation). 04 and 05 are the answers that stop a run: `error` is the message, no observations.
- **igdb**: `IgdbParse.external`, `games`, `search`, `slug`, `timeToBeat`; `token` is `IgdbRun.parseToken` with the token value replaced
  by `<access token>` (only its expiry is golden).
- **sgdb**: `SgdbParse.game`, `search` (with `choose`: `SgdbMatch.choose(name, null, candidates)`), `images` (with `pick`:
  `SgdbPick.poster` for grids, `backdrop` for heroes, `logo`, `icon`).
- **ach**: `SteamAch.parse` (`reply` names the result type), `SteamItems.parsePercentages`, `SteamItems.parseSchema(…, "4000")`,
  `PsnItems.parsePage` for both trophy files and `PsnItems.merge("PPSA1", …)`, `XboxDates.parsePage` with its items as `AchItem`s.

**Reflected values.** `parsed` and the extras are the return values written field by field in the shape the Kotlin generator used:
keys are the Kotlin property names (camelCase, like `sourceGameId`), enums are their constant name (`POSTER`, `EXACT`), `Instant`s are
ISO text, `Pair` is a two-element array, a Kotlin `object` is `{"object": "<name>"}`. The Rust types need not look like this; the tests
map them (and blessing writes the mapped value). The `observations` and
`state_out` are the contract (they go into the database) and must match exactly.

### derive/

Two data sets, each run through a fresh database at the current schema exactly as the server does after a collect run: insert the
observations (ids 1, 2, … in file order), a forced derive in Europe/London, then the story recompute with no time budget.

- **synthetic**: the Kotlin bench generator's `Synthetic.year` with the parameters in `params.json` (smaller than the bench's year, to
  keep the corpus small). The tests read `observations.jsonl`; nothing reimplements the generator.
- **handmade**: an invented set (the Kotlin `GoldenData.kt` wrote it; the files are now the source), one rule each: Starfall Odyssey
  (PS5 and Deck merged by name, the Steam key's name chosen with `primary`, two days from Sony's data report), Lantern Keep (PS4 and Xbox under different names merged by
  the user, a manual "finished" story decision), Ember Trail (Steam and Switch 2 merged by name, then the Switch key split off), Moss
  Garden (merged by name, split, then reset), Iron Harbor (Xbox, minutes unknown), Tide Pool Tales and Pebble Post (Play Activity
  imports, at least 12 hours and unknown), Lighthouse Shift (Mac sessions and an open one that is not listed), Puzzle Box (Android
  sessions, one across midnight), Example Quest (Steam 480 with the Steam achievement fixture's items), Paper Crown (a story finished by an
  achievement), Demo Disc (hidden). `seed/` holds the rows written after the observations and before derive: `achievements`,
  `ach_items`, `art` (platform art hints) and `runs`. The pages are rendered from this same database.

Tables, one file each: `games`, `game_aliases`, `play_days`, `lifetime_totals`, `sessions` (only `basis = 'exact'`, derive's own rows)
and `story_result`.

### pages/

HTML from the hand-made database. `context.json` has everything the render took besides the database: the clock (`now`), zone, locale,
receiver token and CSRF value, the expected sources, Settings' shown values (`setup`, secrets masked as Settings shows them), the server
status, the Replay year, and per page its route and game key.

| File | Route | What |
|---|---|---|
| `report.html` | `/` | the report with Settings, as the SHIELD renders it (no "This server") |
| `report-server.html` | `/` | the same as the home server renders it: Settings has "This server" (fixed status: address, runs, size, log) |
| `game-merged.html` | `/game/steam%7C900001` | merged by name, `primary`, imported days |
| `game-user-merged.html` | `/game/psn%7CCUSA90002_00` | merged by the user, manual story decision |
| `game-unknown-time.html` | `/game/xbox%7C9000006` | Xbox, minutes unknown |
| `game-achievements.html` | `/game/steam%7C480` | achievements and items |
| `game-story.html` | `/game/steam%7C900008` | story finished by an achievement |
| `game-android.html` | `/game/android%7Ccom.example.puzzlebox` | Android phone sessions |
| `game-mac.html` | `/game/mac%7Ccom.example.lighthouse` | Mac sessions |
| `game-import.html` | `/game/import%3Aplay-activity%7Ctitle%3Atide-pool-tales` | an import only |
| `replay.html` | `/replay` | the Replay of `replay_year` |

The pages are the render functions' output (`html::render`, `game_page::render`, `replay_page::render`), not HTTP responses: headers,
status codes and gzip belong to R4's suite.

## Formats

- **JSON** (`*.json`): canonical text, two-space indent, keys sorted, UTF-8 with non-ASCII characters as themselves, a final newline.
- **JSON Lines** (`*.jsonl`): one canonical JSON object per line, keys sorted, `\n` after each. Table rows map column name to value with
  SQLite's own type: integer, real, text or null (no blobs are written). Rows are ordered by every column in table order.
- **HTML** (`*.html`): the page text exactly as rendered, UTF-8.

## Comparison rules (WP16, "How it stays safe")

- **Tables are compared as sorted rows**: as a multiset of rows, order ignored. Every column counts, ids included (`games.id` is the
  key everything else refers to; `sessions.id` is assigned in insert order, which derive fixes).
- **JSON is compared parsed, not as text**: key order and spacing never matter. That includes JSON held in text columns
  (`story_result.members`, `achievements.detail_json`) and an observation's `payload`, whose key order the Kotlin code's org.json left
  to a `HashMap` (databases it wrote still hold that order). Numbers compare by value (`2.0` equals `2`).
- **HTML is compared byte for byte** after replacing only the CSP nonce and the CSRF value: the CSRF value is the
  `<meta name="csrf" content="…">` value (`csrf` in `context.json`); there is no nonce today (the CSP allows inline script and style),
  so that rule only applies once one is added. Spacing, attribute order and number formats all count.
- **Values that are not fixed.** `story_result.sig` is a hash of the game's inputs, used only to skip unchanged games; it is golden
  here, and hashing differently shows (a differing sig only causes one recompute: databases the Kotlin code wrote hold its sigs).
  Nothing else in the corpus depends on the machine, the time of the run or randomness.

**Embedded JSON in pages.** Some pages embed JSON objects (script data in `<script>` blocks and `data-` attributes) in the key order
the Kotlin code's `org.json` wrote (the JVM's `HashMap` order), which the Rust port reproduces (R3) so the bytes match. A change that
reorders them shows in the page diff; bless it if it is intended.
