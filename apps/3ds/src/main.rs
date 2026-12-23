//! Playd for the 3DS: reads the console's play history and name cache and posts `import:3ds` days to Playd.
//! The console parts (`sys`, `ui`) build only for the 3DS; the rest is tested on the Mac with `cargo test`, and on the
//! Mac the binary is `host`'s runner (files and `std::net` in place of the console), for `e2e.sh`.
#![allow(non_snake_case)]
// the binary is "Playd", the title cargo-3ds puts in the SMDH
// On the Mac the console UI's helpers (the check screen, the Wi-Fi states) go unused.
#![cfg_attr(not(target_os = "horizon"), allow(dead_code))]

mod clock;
use playd_3ds as _;
mod flow;
#[cfg(not(target_os = "horizon"))]
mod host;
mod pairing;
mod planner;
mod state;
#[cfg(target_os = "horizon")]
mod sys;
mod text;
#[cfg(target_os = "horizon")]
mod ui;

#[cfg(target_os = "horizon")]
fn main() {
    ui::run();
}

#[cfg(not(target_os = "horizon"))]
fn main() -> std::process::ExitCode {
    host::main()
}
