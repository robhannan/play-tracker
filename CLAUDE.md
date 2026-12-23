# play-tracker

Read `docs/PLAN.md` first: section 3 (Shared rules, including the SHIELD performance budget) and section 4 (Contracts)
apply to all work, then the work package you were given. Record findings and decisions in that WP's part of section 8.

- The always-on part is the SHIELD app: a thin Kotlin shell (no third-party libraries) over Playd's Rust code in `rust/`,
  where all logic lives and is tested on the Mac (`cargo test`, `rust/golden/`). New features go into Rust only.
- Secrets live only in the app's Keystore-encrypted store (pushed through stdin, never on an adb command line) and the
  Mac Keychain; never print, log, commit or put them in fixtures.
- Sources are read-only; unofficial APIs (PSN, Nintendo) get at most one request a second.
- On the TV: never call `eim/getHDMISignalInfo`, never grab input devices. On the SHIELD: leave the scrobbler and
  back-to-tv alone.
- Commit only when asked.
