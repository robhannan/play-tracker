# Receiver suite (WP16 R4)

From the repository root, with Python 3.9+, Node and npm, and the pinned Rust toolchain installed, run

```sh
python3 rust/golden/api/run.py            # compare with expected/<mode>.jsonl
python3 rust/golden/api/run.py --bless    # an intended change: rewrite them, then review git diff rust/golden/api
```

The script builds the test host (the `golden_api` example of `playd-host`) with Cargo and runs it four times (modes `home`,
`shield`, `saved` and `unprovisioned`). The receiver uses no live sources. The script accepts no server addresses, database
paths or credentials. CI runs the compare side in the Rust workflow.

**Where the expectations come from.** Until R8 the script ran the Kotlin receiver (`GoldenApi.kt`) and the Rust one side by side
and compared them live. Before the Kotlin code was removed, that Kotlin host recorded each mode once: `seed/handmade.sql` and
`seed/saved.sql` are the seed databases it built (`sqlite3`'s dump with its `user_version`), and `expected/<mode>.jsonl` is
its run. The Rust host matched the recording, and a `--bless` run reproduces it byte for byte.

**The recording** (`Recorder` in run.py), one JSON object a line, numbered by case:
- per request: its first line and length; the status line, every header, and the body: JSON parsed (strings over 600 characters,
  and bodies over 6,000, by SHA-256 and length), short text as itself, HTML pages, images and other long bodies by SHA-256 and length;
- per checkpoint (initial, after each POST and after its drain, final): the rows each table gained or lost since the last
  checkpoint (more than 40 at once by count and SHA-256), JSON columns parsed, and the fakes (secrets, bookings, outbound
  requests) that changed;
- after each POST, whether the drain ran derive (`derived`) or not (`idle`).

Comparing stops at the first line that differs and prints it with the lines before it. The per-request checks in the script
(the pages against `pages/*.html`, security headers, cookies, rejected writes leaving storage alone, rollback cases) run as before.

For each mode the runner loads the seed into `handmade.db` in an empty temporary directory and copies it to `rust.db`, which the
host opens. The home server and SHIELD modes use the two original reports; the saved-game mode's seed adds two fixed manual
entries; the unprovisioned mode withholds the receiver token. The seed holds the hand-made corpus data, Discover's shelves from
`catalogue.json` and the triggers that make later inserts fail (below).

All times use the corpus clock and London zone. Only placeholder tokens and masked settings are supplied.

## Coverage

- Both reports, all eight game fixtures, saved and played games, achievements, Replay years and cover selection, EA help,
  health, favicon, manifest, icons and platform logos. Check redirects, cookie derivation and flags, phone report sessions,
  authorisation failures, security headers, caching, malformed paths and wrong methods.
- A fake search service exercises the shared browser action checks, including CSRF and Origin or Referer.
  Cover bytes come from a fake stream selected by the stored artwork URL.
- Idle and malformed requests, 64 headers, 16 KiB head, missing or invalid length, transfer encoding, truncation,
  64 KiB action, 1 MiB ingest and 5,000 observations. Unit tests inject a read timeout without sleeping.
- Record status lines and headers, checking Content-Length against each byte body and its absence on the stream.
  JSON is recorded parsed (numbers by value) and everything else as bytes or their hash. The fixed token makes even CSRF
  fixed. There is no nonce. Check the existing HTML files directly and verify all tables against the seed before the
  write cases.
- Real observation and restore transactions, duplicate sends, phone scope, runs, art and match replay, achievement
  updates, hidden games and PNG re-encoding. Triggers on the disposable seed force a failure during insertion of a
  later observation or achievement. The GPG failure leaves one failed run. All its data writes roll back.
- Continue Playing, Start Playing (saves, removals, moves), toolbar and Start Playing searches, Discover (mark, unmark,
  platform edits, dismiss, restore, shelves with tastes), Add played games (browse, match, save) and the artwork picker
  with its legacy `/v1/thumbnails`. The host answers IGDB and SteamGridDB from the invented `catalogue.json` (as the
  Kotlin host did): every IGDB answer leads with a game named after the query's `String.hashCode`, so a different query changes the
  results. Searches naming `busy`, `offline`, `garbled` or `nothing` refuse, fail, return non-JSON or return nothing.
  Saved details write the fixture's trimmed details, or a cached miss, for ids with no `igdb_meta` row. The seed holds
  Discover's shelves filled from the same answers and a trigger that aborts the completion of IGDB game 1009, so a bulk
  save can fail after its played rows. Decision ids come from a counter in the host.
- Export checks close-delimited NDJSON one parsed row at a time in id order, with cursor headers, empty and
  capped pages, and a page cut by UTF-8 byte length. GPG covers 2,000 games and 20,000 items. Icon tests compare
  the actual stored and downloaded bytes for both a small image and an image spanning three IDAT chunks.
- Report decisions (`decision_cases`): resolve, art, story, goal and preference refusals and writes, ids taken by a refused
  resolve, ordering within and across requests, attaching games added by hand, the synchronous derive and story runs, and
  reloaded report, game and achievements pages after each group of edits.

- Setup, Nintendo sign-in, the phone's EA sign-in, sign-in codes, Settings' server buttons and the TV's refresh run
  against fakes in the host: a secret store, a scheduler that records bookings, an HTTP client that answers by the
  fixture value it is sent, and random bytes 0, 1, 2, …. The host rewrites `rust.fakes.json` on every change, and
  `compare` records what changed after every POST and drain, with JSON secrets parsed. The fakes are not
  part of the 4xx rule, so `setup_cases` checks secrets and bookings itself, except where a wrong code counts a try.

## Adding write cases

Use `request` and `post` in `suite`, or pass them into a group like `storage_cases`. Every POST automatically
records all tables after the response and again after draining the host. Failed requests go through the same path.
The runner also checks 4xx responses against the previous state. For a new kind of rejection that intentionally
writes, assert its exact effect separately. Put large fixtures last to keep snapshot costs low. A new case changes the
recording: run `--bless` and check that the diff adds only the new case's lines (and shifts the case numbers after it).

`snapshot` opens each file read-only. It includes every column, id and duplicate row, parses the columns in
`JSON_COLUMNS` and keeps blobs as bytes. Add new JSON columns to that set. Never rewrite ids, times or keys in the comparison.

`golden_api.rs` keeps a pending flag. Only the runner's stdin line `drain` consumes it.
The host replies on stdout with `idle` or `derived` after the work finishes. Reserve stdout for the initial port
and these acknowledgements. Keep synchronous actions synchronous. Use the corpus clock, zero CPU and elapsed time,
and supply deterministic ids when constructing decisions. See section 8 of [the plan](../../../docs/PLAN.md).
