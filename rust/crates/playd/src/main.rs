//! The Playd home server (WP16). The commands and environment variables of `android/server/.../Main.kt` arrive in R5;
//! until then this binary only says so.

use std::process::ExitCode;

fn main() -> ExitCode {
    eprintln!("playd (Rust): not usable yet; run the Kotlin image (WP16 R1)");
    ExitCode::from(2)
}
