//! Playd's host. The embedding application supplies the listener and services.
pub mod catalogue;
mod decisions;
pub mod derive;
mod icons;
mod pages;
pub mod receiver;
mod response;
mod setup_routes;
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
    /// Monotonic milliseconds for the story budget (`Platform.elapsed`).
    fn elapsed_ms(&self) -> i64 {
        static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
        START.get_or_init(std::time::Instant::now).elapsed().as_millis() as i64
    }
    /// IGDB and SteamGridDB for the report's lists and artwork picker.
    fn catalogue(&self) -> &dyn Catalogue;
}

/// The secrets store's operations (`SecretStore`). Implementations serialise their own writes.
pub trait SecretStore: Send + Sync {
    fn get(&self, key: &str) -> Option<String>;
    fn put(&self, key: &str, value: &str);
    fn remove(&self, key: &str);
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
