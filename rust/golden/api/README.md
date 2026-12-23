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

## Coverage in R4a

- Both reports, all eight game fixtures, saved and played games, achievements, Replay years and cover selection, EA help,
  health, favicon, manifest, icons and platform logos. Check redirects, cookie derivation and flags, phone report sessions,
  authorisation failures, security headers, caching, malformed paths and wrong methods.
- A fake search service exercises the shared browser action checks, including CSRF and Origin or Referer.
  A counting observation sink exercises bearer scope, batch validation and storage failure. Cover bytes come from a fake
  stream selected by the stored artwork URL. There are no real writes through these services.
- Idle and malformed requests, 64 headers, 16 KiB head, missing or invalid length, transfer encoding, truncation,
  64 KiB action, 1 MiB ingest and 5,000 observations. Unit tests inject a read timeout without sleeping.
- Compare status lines and headers, checking Content-Length against each byte body and its absence on the stream.
  Compare JSON parsed and everything else as bytes. The fixed token makes even CSRF identical. There is no nonce.
  Also check the existing HTML files directly and verify all table rows stayed identical to the seed.

R4b onward must compare both databases after each write, including failures, using the sorted-row and parsed-JSON
rules in the parent README. See the R4a notes in section 8 of [the plan](../../../docs/PLAN.md) for route ownership.
