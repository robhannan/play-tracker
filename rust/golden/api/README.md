# Receiver parity suite (WP16 R4)

From the repository root, with JDK 17 on JAVA_HOME, Python 3.9+, Node and npm, and the pinned Rust toolchain installed, run

```sh
python3 rust/golden/api/run.py
```

The script builds both test hosts with Gradle and Cargo. As for the unit tests, a first build needs the build dependencies.
The receivers use no live sources. The script accepts no server addresses, database paths or credentials. CI runs it in
the Rust workflow, including on changes to the Kotlin receiver.

For each mode the test JVM uses Golden.handmadeDb to create and close a fresh SQLite file in an empty temporary directory.
It makes two copies before opening either. The inputs are the same invented observations, seed rows, derive and story
classification behind [the corpus](../README.md). The home server and SHIELD cases use the two original reports. A separate
saved-game case adds two fixed manual entries before copying. The unprovisioned case withholds the receiver token.

GoldenApi.kt calls ReceiverLogic.handle and Response.writeTo on a test socket with real queries and renderers.
The Rust example golden_api uses playd_host::receiver::serve. Both bind 127.0.0.1 on port zero. The runner reads the
assigned ports, sends identical bytes over a fresh connection per request, stops both processes and removes the directory.
All times use the corpus clock and London zone. Only placeholder tokens and masked settings are supplied.

## Coverage

- Both reports, all eight game fixtures, saved and played games, achievements, Replay years and cover selection, EA help,
  health, favicon, manifest, icons and platform logos. Check redirects, cookie derivation and flags, phone report sessions,
  authorisation failures, security headers, caching, malformed paths and wrong methods.
- A fake search service exercises the shared browser action checks, including CSRF and Origin or Referer.
  Cover bytes come from a fake stream selected by the stored artwork URL.
- Idle and malformed requests, 64 headers, 16 KiB head, missing or invalid length, transfer encoding, truncation,
  64 KiB action, 1 MiB ingest and 5,000 observations. Unit tests inject a read timeout without sleeping.
- Compare status lines and headers, checking Content-Length against each byte body and its absence on the stream.
  Compare JSON parsed and everything else as bytes. The fixed token makes even CSRF identical. There is no nonce.
  Check the existing HTML files directly and verify all tables against the seed before the write cases.
- Real observation and restore transactions, duplicate sends, phone scope, runs, art and match replay, achievement
  updates, hidden games and PNG re-encoding. Triggers on the disposable seed force a failure during insertion of a
  later observation or achievement. The GPG failure leaves one failed run. All its data writes roll back.
- Continue Playing, Start Playing (saves, removals, moves), toolbar and Start Playing searches, Discover (mark, unmark,
  platform edits, dismiss, restore, shelves with tastes), Add played games (browse, match, save) and the artwork picker
  with its legacy `/v1/thumbnails`. Both hosts answer IGDB and SteamGridDB from the invented `catalogue.json`, the same
  way: every IGDB answer leads with a game named after the query's `String.hashCode`, so a different query changes the
  results. Searches naming `busy`, `offline`, `garbled` or `nothing` refuse, fail, return non-JSON or return nothing.
  Saved details write the fixture's trimmed details, or a cached miss, for ids with no `igdb_meta` row. Before copying,
  GoldenApi.kt fills Discover's shelves from the same answers and adds a trigger that aborts the completion of IGDB game
  1009, so a bulk save can fail after its played rows. Decision ids come from a counter in each host.
- Export checks close-delimited NDJSON one parsed row at a time in id order, with cursor headers, empty and
  capped pages, and a page cut by UTF-8 byte length. GPG covers 2,000 games and 20,000 items. Icon tests compare
  the actual stored and downloaded bytes for both a small image and an image spanning three IDAT chunks.
- Report decisions (`decision_cases`): resolve, art, story, goal and preference refusals and writes, ids taken by a refused
  resolve, ordering within and across requests, attaching games added by hand, the synchronous derive and story runs, and
  reloaded report, game and achievements pages after each group of edits.

- Setup, Nintendo sign-in, the phone's EA sign-in, sign-in codes, Settings' server buttons and the TV's refresh run
  against fakes in both hosts: a secret store, a scheduler that records bookings, an HTTP client that answers by the
  fixture value it is sent, and random bytes 0, 1, 2, …. Each host rewrites `kotlin.fakes.json` or `rust.fakes.json`
  on every change, and `compare` checks them after every POST and drain, with JSON secrets parsed. The fakes are not
  part of the 4xx rule, so `setup_cases` checks secrets and bookings itself, except where a wrong code counts a try.

## Adding write cases

Use `request` and `post` in `suite`, or pass them into a group like `storage_cases`. Every POST automatically
compares all tables after the response and again after draining each host. Failed requests go through the same path.
The runner also checks 4xx responses against the previous state. For a new kind of rejection that intentionally
writes, assert its exact effect separately. Put large fixtures last to keep snapshot costs low.

`snapshot` opens each file read-only. It includes every column, id and duplicate row, parses the columns in
`JSON_COLUMNS` and keeps blobs as bytes. `compare` reports the stage, table, row and column at the first difference.
Add new JSON columns to that set. Never rewrite ids, times or keys in the comparison.

`GoldenApi.kt` and `golden_api.rs` keep a pending flag. Only the runner's stdin line `drain` consumes it.
The hosts reply on stdout with `idle` or `derived` after the work finishes. Reserve stdout for the initial port
and these acknowledgements. Keep synchronous actions synchronous. Use the corpus clock, zero CPU and elapsed time,
and supply deterministic ids when constructing decisions. See section 8 of [the plan](../../../docs/PLAN.md).
