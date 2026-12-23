//! Playd for the 3DS: reads the console's play history and name cache and posts `import:3ds` days to Playd.
//! The console parts (`sys`, `ui`) build only for the 3DS; the rest is tested on the Mac with `cargo test`.
#![allow(non_snake_case)]
// the binary is "Playd", the title cargo-3ds puts in the SMDH
// On the Mac only the tests use the portable modules; the console UI uses them on the 3DS.
#![cfg_attr(not(target_os = "horizon"), allow(dead_code))]

mod clock;
mod flow;
mod pairing;
mod state;
#[cfg(target_os = "horizon")]
mod sys;
#[cfg(target_os = "horizon")]
mod ui;

#[cfg(target_os = "horizon")]
fn main() {
    ui::run();
}

#[cfg(not(target_os = "horizon"))]
fn main() {
    eprintln!(
        "Playd for the 3DS: build it with `make` (cargo 3ds build --release); `cargo test` runs the portable tests."
    );
}
