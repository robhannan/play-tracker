//! Playd's host. The embedding application supplies the listener and services.
pub mod catalogue;
pub mod cli;
pub mod collect;
mod decisions;
pub mod derive;
pub mod http_client;
mod icons;
pub mod journal;
pub mod live_catalogue;
mod pages;
pub mod pair_3ds;
pub mod phases;
pub mod receiver;
pub mod replay_cover;
mod response;
pub mod scheduler;
pub mod secrets;
pub mod server_host;
mod setup_routes;
pub mod sources;
mod storage;

pub use catalogue::Catalogue;
use playd_core::{
    http::Http,
    refresh::Console,
    report::{html::SetupShown, server_panel::ServerStatus},
    zone::{Instant, Zone},
};
use playd_db::Db;
pub use response::Response;

pub trait Host: Send + Sync + 'static {
    fn db(&self) -> &Db;
    fn now(&self) -> Instant;
    fn zone(&self) -> Zone;
    /// Empty until provisioned. Read afresh for each request.
    fn receiver_token(&self) -> String;
    fn phone_token(&self) -> String;
    fn sign_in_by_code(&self) -> bool;
    fn expected_sources(&self) -> Vec<String>;
    /// Only the public and masked Settings values.
    fn setup_shown(&self) -> SetupShown;
    fn server_status(&self) -> Option<ServerStatus>;

    fn replay_cover(&self, _url: &str) -> Option<Response> {
        None
    }
    fn request_derive(&self);

    // R4e: secrets, scheduling and outbound sign-in checks. R5 supplies the real store, scheduler and client.
    /// The encrypted secrets store (4.5). Never log or echo a value read from it.
    fn secrets(&self) -> &dyn SecretStore;
    /// One catch-up collect run about ten minutes on, unless one is booked already. Failures are ignored, as Kotlin's
    /// `runCatching` does.
    fn book_soon(&self, why: &str);
    /// The early run for a console that stopped being used; when it starts, or None when it could not be booked.
    fn book_refresh(&self, console: Console) -> Option<Instant>;
    /// The outbound client for the EA and Nintendo sign-in checks (Kotlin's `UrlHttp(5_000, 8_000)`).
    fn http(&self) -> Box<dyn Http + '_>;
    /// Fills `buf` with secure random bytes (`SecureRandom.nextBytes`). Test hosts make this deterministic.
    fn random(&self, buf: &mut [u8]) {
        os_random(buf)
    }
    /// `LocalZone.current = zone`: Settings' time zone on the home server.
    fn set_zone(&self, zone: Zone);
    /// A fresh id for a decision's dedupe key (`UUID.randomUUID()` in Kotlin).
    fn new_id(&self) -> String;
    /// The process's CPU milliseconds for run records (`Platform.cpu`: 0 unless the platform supplies it).
    fn cpu_ms(&self) -> i64 {
        0
    }
    /// `Thread.sleep` between requests to one service (`Platform.sleep`): the collect phases' spacing. Test hosts record
    /// it and move their clock on instead.
    fn sleep_ms(&self, ms: u64) {
        std::thread::sleep(std::time::Duration::from_millis(ms))
    }
    /// Monotonic milliseconds for the story budget (`Platform.elapsed`).
    fn elapsed_ms(&self) -> i64 {
        static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
        START.get_or_init(std::time::Instant::now).elapsed().as_millis() as i64
    }
    /// IGDB and SteamGridDB for the report's lists and artwork picker.
    fn catalogue(&self) -> &dyn Catalogue;

    // R5a: what the collect run reads from the platform (`Platform`, `Host.debug`, `Host.filesDir`).
    /// Bytes received over the network so far (`Platform.rx`); -1 when unknown.
    fn rx_bytes(&self) -> i64 {
        -1
    }
    /// Bytes sent (`Platform.tx`); -1 when unknown.
    fn tx_bytes(&self) -> i64 {
        -1
    }
    /// A debug server (`PLAYD_DEBUG=1`): the flag files in [`Host::files_dir`] are read.
    fn debug(&self) -> bool {
        false
    }
    /// The data directory (the SHIELD's `files/`): the debug flag files.
    fn files_dir(&self) -> Option<&std::path::Path> {
        None
    }

    // R8: where the SHIELD's host differs from the server's (`AndroidHost.kt`).
    /// `Host.buildSteamId`: the SteamID64 the build was given (`playtracker.steamId`), the fallback when Settings has
    /// none; empty when neither (a server has no build-time ID).
    fn build_steam_id(&self) -> String {
        String::new()
    }
    /// `Host.reencodeIcon`: a phone icon as a 144×144 PNG re-encoded by the platform's own decoder, or `None` when
    /// `bytes` is not one. The server's is ImageIO's (byte for byte, WP16 R4b); the SHIELD's is Android's
    /// `BitmapFactory` and `Bitmap.compress`.
    fn reencode_icon(&self, bytes: &[u8]) -> Option<Vec<u8>> {
        icons::reencode(bytes)
    }
}

/// The secrets store's operations (`SecretStore`). Implementations serialise their own writes.
pub trait SecretStore: Send + Sync {
    fn get(&self, key: &str) -> Option<String>;
    fn put(&self, key: &str, value: &str);
    fn remove(&self, key: &str);
    /// `has`: whether a value is stored (without decrypting it, for the file store).
    fn has(&self, key: &str) -> bool {
        self.get(key).is_some()
    }
}

/// The wall clock as an [`Instant`] (`Instant.now()`).
pub fn now() -> Instant {
    let d = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default();
    Instant {
        second: d.as_secs() as i64,
        nano: d.subsec_nanos(),
    }
}

/// The kernel's generator, as `SecureRandom` reads it on Linux and macOS. No crate needed for one file read.
pub fn os_random(buf: &mut [u8]) {
    use std::io::Read;
    std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(buf))
        .expect("the system random generator is readable")
}

pub enum ServiceError {
    Invalid(String),
    Failed,
}
