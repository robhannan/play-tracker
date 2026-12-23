//! Playd on the SHIELD (WP16 R8, D1 option a): the receiver, the collect run, derive and the database of `playd-host`
//! in a library that `:app`'s Kotlin shell loads. What only Android can do stays in Kotlin and is reached through
//! [`Shell`]: the Keystore secrets store, JobScheduler bookings, the log (logcat and `files/log.txt`), the uid's
//! network counters and Android's PNG codec for phone icons.
//!
//! - [`host::AndroidHost`] is `AndroidHost.kt`: `playd-host`'s [`playd_host::Host`] on the SHIELD.
//! - [`app::App`] is the process's state behind the JNI functions: start and stop the receiver, a collect run, the
//!   start-up derive, the secrets inbox, the status screen's content ([`status`]) and its QR codes.
//! - `jni` is the hand-written JNI surface, the only module with `unsafe` code.
//!
//! Everything but `jni` is safe Rust and runs in `cargo test` on the Mac with a fake [`Shell`].
pub mod app;
pub mod host;
mod jni;
pub mod shell;
pub mod status;

pub use app::{App, Config};
pub use host::AndroidHost;
pub use shell::Shell;
