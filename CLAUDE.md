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

## Before every commit: run what CI runs

`cargo test` alone is not enough. The `rust` workflow also checks the recorded receiver and host suites, and those fail
whenever a page, script or API answer changes. Run all of it from `rust/`, every time, and push only when it all passes:

```sh
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked --no-fail-fast      # --no-fail-fast: a failure in one crate must not hide the next
python3 golden/api/run.py               # receiver suite: hashes every page, so any HTML/CSS/TS change moves it
python3 golden/host/run.py              # host suite
crates/playd-android/jvm-check/run.sh   # JNI layer
cargo deny check                        # when Cargo.toml or Cargo.lock changed
```

When output changes on purpose, bless **all three** recordings, not just the one that failed first:
`PLAYD_BLESS=1 cargo test --locked --no-fail-fast`, `python3 golden/api/run.py --bless`, `python3 golden/host/run.py --bless`.
Then rerun the list above and read `git diff rust/golden`. Only the changes you meant to make should be there (for a page
change, just that page's lengths and hashes). Commit the blessed files with the change. After merging `main`, run the whole
list again, because both sides may have moved the same recordings. If `android/` changed, also run
`./gradlew :app:assembleDebug :phone:compileDebugKotlin` in `android/`.
