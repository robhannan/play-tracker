//! `AndroidHost.kt` (WP16 R8): [`Host`] on the SHIELD. Line by line against the Kotlin host and the server's:
//!
//! | `AndroidHost.kt` (and what it plugged into core) | here |
//! |---|---|
//! | `db`: `Db.get(app)`, Android's SQLite on `databases/play.db` | [`Db::open`] on the same file (rusqlite), opened by [`crate::App`] |
//! | `secrets`: `KeystoreSecrets` | [`ShellSecrets`]: each call goes to the Kotlin store through [`Shell`] |
//! | `filesDir`: `app.filesDir` | [`Host::files_dir`]: the debug flag files, `collect.json` stays Kotlin's |
//! | `debug`: `BuildConfig.DEBUG` | [`Host::debug`], passed in at start |
//! | `buildSteamId`: `BuildConfig.STEAM_ID` | [`Host::build_steam_id`] |
//! | `bookSoon`: `CollectJob.bookSoon` | [`Shell::book_soon`] |
//! | `bookRefresh`: `CollectJob.bookRefresh` (`Refresh.runAt` with the last early start in memory) | `run_at` here with [`AndroidHost`]'s last early start, the JobScheduler booking through [`Shell::book_refresh`] |
//! | `reencodeIcon`: `BitmapFactory` and `Bitmap.compress` | [`Shell::reencode_icon`] |
//! | `signInByCode`: false (default) | false: the TV's QR link signs browsers in |
//! | `server`: null (default) | [`Host::server_status`] `None`: `/v1/server` and `/v1/sign-in` are 404 |
//! | `FileJournal.init`: `Journal.sink` | `journal::set_sink` to [`Shell::log`] ([`crate::App::new`]) |
//! | `Platform.elapsed`: `SystemClock.elapsedRealtime` | the default monotonic clock (`CLOCK_MONOTONIC`; it stops in deep sleep, which only budgets inside one run read) |
//! | `Platform.cpu`: `Process.getElapsedCpuTime` | `/proc/self/stat`'s user and system time, as the server reads it |
//! | `Platform.rx`/`tx`: `TrafficStats.getUidRx/TxBytes` | [`Shell::traffic`]: the uid's counters (`/proc/self/net/dev` would count every app's traffic) |
//! | `LocalZone.current`: London (nothing sets it on the SHIELD) | [`Zone::london`] |
//!
//! The rest is what the Kotlin receiver's hooks used on either platform and the server host already does: the live
//! IGDB and SteamGridDB catalogue, Replay covers over HTTPS, `UrlHttp(5_000, 8_000)` for the sign-in checks, random
//! UUIDs for decision ids, and the debounced derive after a receiver write.
use crate::shell::Shell;
use playd_core::http::Http;
use playd_core::refresh::{self, Console};
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::zone::{Instant, Zone};
use playd_db::Db;
use playd_host::http_client::{Cancel, UrlHttp};
use playd_host::live_catalogue::LiveCatalogue;
use playd_host::replay_cover::{self, HttpsOpener};
use playd_host::{Catalogue, Host, SecretStore, derive, server_host, sources};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock, PoisonError, Weak};

pub const RECEIVER_TOKEN: &str = playd_host::cli::RECEIVER_TOKEN;
pub const PHONE_TOKEN: &str = playd_host::cli::PHONE_TOKEN;

/// The Keystore store seen as [`SecretStore`]. Rust checks each name first (`Inbox.isValidKey`, as `KeystoreSecrets`
/// did), so a bad name never reaches Kotlin.
pub struct ShellSecrets(pub Arc<dyn Shell>);

impl SecretStore for ShellSecrets {
    fn get(&self, key: &str) -> Option<String> {
        if !playd_core::inbox::is_valid_key(key) {
            return None;
        }
        self.0.secret_get(key)
    }
    /// `put` throws in Kotlin when the store fails; the trait has no error, so the failure is logged by class name.
    fn put(&self, key: &str, value: &str) {
        if !playd_core::inbox::is_valid_key(key) {
            playd_host::journal::log("secret not stored: IllegalArgumentException");
            return;
        }
        if let Err(class) = self.0.secret_put(key, value) {
            playd_host::journal::log(&format!("secret {key} not stored: {class}"));
        }
    }
    fn remove(&self, key: &str) {
        if playd_core::inbox::is_valid_key(key) {
            self.0.secret_remove(key)
        }
    }
    fn has(&self, key: &str) -> bool {
        playd_core::inbox::is_valid_key(key) && self.0.secret_has(key)
    }
}

pub struct AndroidHost {
    db: Db,
    shell: Arc<dyn Shell>,
    secrets: ShellSecrets,
    files: PathBuf,
    debug: bool,
    build_steam_id: String,
    zone: Mutex<Zone>,
    /// `CollectJob.lastRefreshStart`: when the last early run started, in memory (the receiver and the job share this
    /// process), for `Refresh.COOLDOWN`.
    last_early_start: Mutex<Option<Instant>>,
    me: OnceLock<Weak<AndroidHost>>,
    catalogue: LiveCatalogue,
    covers: HttpsOpener,
}

impl AndroidHost {
    pub fn new(db: Db, shell: Arc<dyn Shell>, files: &Path, debug: bool, build_steam_id: &str) -> Arc<AndroidHost> {
        let host = Arc::new(AndroidHost {
            db,
            secrets: ShellSecrets(shell.clone()),
            shell,
            files: files.to_path_buf(),
            debug,
            build_steam_id: build_steam_id.chars().filter(char::is_ascii_digit).collect(),
            zone: Mutex::new(Zone::london()),
            last_early_start: Mutex::new(None),
            me: OnceLock::new(),
            catalogue: LiveCatalogue::new(),
            covers: HttpsOpener::new(),
        });
        let _ = host.me.set(Arc::downgrade(&host));
        host.catalogue.attach(Arc::downgrade(&host) as Weak<dyn Host>);
        host
    }

    pub fn shell(&self) -> &Arc<dyn Shell> {
        &self.shell
    }

    /// An early run (job 5 or 6) is starting: `lastRefreshStart.set(Instant.now())`.
    pub fn early_run_started(&self, at: Instant) {
        *self.last_early_start.lock().unwrap_or_else(PoisonError::into_inner) = Some(at);
    }

    fn arc(&self) -> Option<Arc<dyn Host>> {
        self.me.get()?.upgrade().map(|h| h as Arc<dyn Host>)
    }
}

pub fn millis(i: Instant) -> i64 {
    i.second * 1000 + i64::from(i.nano / 1_000_000)
}

pub fn from_millis(ms: i64) -> Instant {
    Instant {
        second: ms.div_euclid(1000),
        nano: (ms.rem_euclid(1000) * 1_000_000) as u32,
    }
}

impl Host for AndroidHost {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        playd_host::now()
    }
    fn zone(&self) -> Zone {
        self.zone.lock().unwrap_or_else(PoisonError::into_inner).clone()
    }
    fn receiver_token(&self) -> String {
        self.secrets.get(RECEIVER_TOKEN).unwrap_or_default()
    }
    fn phone_token(&self) -> String {
        self.secrets.get(PHONE_TOKEN).unwrap_or_default()
    }
    fn sign_in_by_code(&self) -> bool {
        false
    }
    fn expected_sources(&self) -> Vec<String> {
        let mut names = sources::names(self);
        names.push("derive".into());
        names
    }
    fn setup_shown(&self) -> SetupShown {
        server_host::setup_shown(self)
    }
    fn server_status(&self) -> Option<ServerStatus> {
        None
    }
    fn replay_cover(&self, url: &str) -> Option<playd_host::Response> {
        replay_cover::get(Some(url), &self.covers)
    }
    fn request_derive(&self) {
        if let Some(me) = self.arc() {
            derive::request(me);
        }
    }
    fn secrets(&self) -> &dyn SecretStore {
        &self.secrets
    }
    fn book_soon(&self, why: &str) {
        self.shell.book_soon(why)
    }
    /// `CollectJob.bookRefresh`: `Refresh.runAt(now, lastRefreshStart)`, then the JobScheduler booking in Kotlin, which
    /// logs the line and answers whether it booked (Kotlin threw "not booked" otherwise).
    fn book_refresh(&self, console: Console) -> Option<Instant> {
        let now = self.now();
        let last = *self.last_early_start.lock().unwrap_or_else(PoisonError::into_inner);
        let at = refresh::run_at(now, last);
        let booked = self.shell.book_refresh(
            console.wire(),
            millis(at) - millis(now),
            millis(at),
            console == Console::Ps5,
        );
        booked.then_some(at)
    }
    fn http(&self) -> Box<dyn Http + '_> {
        Box::new(UrlHttp::with_timeouts(5_000, 8_000).handle(Cancel::default()))
    }
    fn random(&self, buf: &mut [u8]) {
        server_host::random(buf)
    }
    fn set_zone(&self, zone: Zone) {
        *self.zone.lock().unwrap_or_else(PoisonError::into_inner) = zone;
    }
    fn new_id(&self) -> String {
        let mut b = [0u8; 16];
        server_host::random(&mut b);
        server_host::uuid(b)
    }
    fn cpu_ms(&self) -> i64 {
        server_host::cpu_ms()
    }
    fn catalogue(&self) -> &dyn Catalogue {
        &self.catalogue
    }
    fn rx_bytes(&self) -> i64 {
        self.shell.traffic(false)
    }
    fn tx_bytes(&self) -> i64 {
        self.shell.traffic(true)
    }
    fn debug(&self) -> bool {
        self.debug
    }
    fn files_dir(&self) -> Option<&Path> {
        Some(&self.files)
    }
    fn build_steam_id(&self) -> String {
        self.build_steam_id.clone()
    }
    fn reencode_icon(&self, bytes: &[u8]) -> Option<Vec<u8>> {
        self.shell.reencode_icon(bytes)
    }
}
