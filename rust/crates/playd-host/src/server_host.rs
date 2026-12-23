//! `ServerHost.kt`, `ServerPlatform` and `ServerActions.status`/`startZone` (WP16 R5a): the production [`Host`] of the
//! home server. The database and key-file secrets in the data directory, the [`Scheduler`] for bookings, the journal,
//! this process's CPU time and the network namespace's bytes.
use crate::catalogue::Catalogue;
use crate::http_client::{Cancel, UrlHttp};
use crate::journal::StdoutJournal;
use crate::live_catalogue::LiveCatalogue;
use crate::replay_cover::{self, HttpsOpener};
use crate::scheduler::Scheduler;
use crate::secrets::FileSecrets;
use crate::{Host, SecretStore, ServiceError, derive, sources};
use playd_core::art::ArtRole;
use playd_core::art::image_choice::ImageChoice;
use playd_core::http::Http;
use playd_core::refresh::Console;
use playd_core::report::{html::SetupShown, server_panel::ServerStatus};
use playd_core::setup;
use playd_core::zone::{self, Instant, Zone};
use playd_db::Db;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock, PoisonError, Weak};

pub const RECEIVER_TOKEN: &str = crate::cli::RECEIVER_TOKEN;
pub const PHONE_TOKEN: &str = crate::cli::PHONE_TOKEN;

pub struct ServerHost {
    data: PathBuf,
    db: Db,
    secrets: FileSecrets,
    debug: bool,
    urls: Vec<String>,
    zone: Mutex<Zone>,
    default_zone: Zone,
    journal: Arc<StdoutJournal>,
    scheduler: OnceLock<Arc<Scheduler>>,
    me: OnceLock<Weak<ServerHost>>,
    catalogue: LiveCatalogue,
    covers: HttpsOpener,
}

impl ServerHost {
    /// Opens `<data>/play.db` (creating or checking the schema). `zone` is the start-up zone ([`start_zone`]).
    pub fn open(
        data: &Path,
        secrets: FileSecrets,
        debug: bool,
        urls: Vec<String>,
        zone: Zone,
        default_zone: Zone,
        journal: Arc<StdoutJournal>,
    ) -> playd_db::Result<Arc<ServerHost>> {
        let db = Db::open(data.join("play.db"))?;
        let host = Arc::new(ServerHost {
            data: data.to_path_buf(),
            db,
            secrets,
            debug,
            urls,
            zone: Mutex::new(zone),
            default_zone,
            journal,
            scheduler: OnceLock::new(),
            me: OnceLock::new(),
            catalogue: LiveCatalogue::new(),
            covers: HttpsOpener::new(),
        });
        let _ = host.me.set(Arc::downgrade(&host));
        let weak: Weak<dyn Host> = Arc::downgrade(&host) as Weak<dyn Host>;
        host.catalogue.attach(weak);
        Ok(host)
    }

    /// The scheduler is made after the host (its run needs the host); bookings before this are dropped.
    pub fn set_scheduler(&self, s: Arc<Scheduler>) {
        let _ = self.scheduler.set(s);
    }

    pub fn file_secrets(&self) -> &FileSecrets {
        &self.secrets
    }

    fn arc(&self) -> Option<Arc<dyn Host>> {
        self.me.get()?.upgrade().map(|h| h as Arc<dyn Host>)
    }
}

/// `ReportWeb.setupShown`: what Settings may show for each key; the Steam ID normalised (with the SHIELD's build-time
/// fallback, [`Host::build_steam_id`]).
pub fn setup_shown(host: &dyn Host) -> SetupShown {
    setup::shown_keys()
        .into_iter()
        .map(|key| {
            let v = if key == setup::STEAM_ID {
                Some(sources::steam_id(host)).filter(|s| !s.is_empty())
            } else {
                setup::shown(key, host.secrets().get(key).as_deref())
            };
            (key.to_string(), v)
        })
        .collect()
}

/// `ServerActions.startZone`: Settings' zone when there is a valid one, else the machine's.
pub fn start_zone(secrets: &dyn SecretStore, default_zone: &Zone) -> Zone {
    Zone::parse(secrets.get(zone::KEY).as_deref()).unwrap_or_else(|| default_zone.clone())
}

impl Host for ServerHost {
    fn db(&self) -> &Db {
        &self.db
    }
    fn now(&self) -> Instant {
        crate::now()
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
    /// No status screen to scan a link from: `playd setup-code` and the report's sign-in page.
    fn sign_in_by_code(&self) -> bool {
        true
    }
    /// `Sources.enabled(app).map { it.name } + "derive"`.
    fn expected_sources(&self) -> Vec<String> {
        let mut names = sources::names(self);
        names.push("derive".into());
        names
    }
    fn setup_shown(&self) -> SetupShown {
        setup_shown(self)
    }
    /// `ServerActions.status`.
    fn server_status(&self) -> Option<ServerStatus> {
        let s = self.scheduler.get();
        let observations = self
            .db
            .query("SELECT COUNT(*) FROM observations", &[])
            .ok()
            .and_then(|r| r.first().map(|r| r.long(0)))
            .unwrap_or(0);
        let db_bytes = ["play.db", "play.db-wal"]
            .iter()
            .map(|f| std::fs::metadata(self.data.join(f)).map_or(0, |m| m.len() as i64))
            .sum();
        Some(ServerStatus {
            urls: self.urls.clone(),
            last_run: s.and_then(|s| s.last_run()),
            next_run: s.and_then(|s| s.next_run()),
            observations,
            db_bytes,
            log: self.journal.recent(),
            zone: self.zone(),
            zone_from_settings: Zone::parse(self.secrets.get(zone::KEY).as_deref()).is_some(),
            default_zone: self.default_zone.clone(),
        })
    }
    /// `ReplayCover.get`.
    fn replay_cover(&self, url: &str) -> Option<crate::Response> {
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
        if let Some(s) = self.scheduler.get() {
            s.book_soon(why)
        }
    }
    fn book_refresh(&self, console: Console) -> Option<Instant> {
        self.scheduler.get()?.book_refresh(console)
    }
    /// `UrlHttp(5_000, 8_000)`, as the receiver's sign-in checks use.
    fn http(&self) -> Box<dyn Http + '_> {
        Box::new(UrlHttp::with_timeouts(5_000, 8_000).handle(Cancel::default()))
    }
    fn random(&self, buf: &mut [u8]) {
        random(buf)
    }
    fn set_zone(&self, zone: Zone) {
        *self.zone.lock().unwrap_or_else(PoisonError::into_inner) = zone;
    }
    /// `UUID.randomUUID().toString()`.
    fn new_id(&self) -> String {
        let mut b = [0u8; 16];
        random(&mut b);
        uuid(b)
    }
    fn cpu_ms(&self) -> i64 {
        cpu_ms()
    }
    fn catalogue(&self) -> &dyn Catalogue {
        &self.catalogue
    }
    fn rx_bytes(&self) -> i64 {
        net_bytes(0)
    }
    fn tx_bytes(&self) -> i64 {
        net_bytes(8)
    }
    fn debug(&self) -> bool {
        self.debug
    }
    fn files_dir(&self) -> Option<&Path> {
        Some(&self.data)
    }
}

/// The OS generator through `getrandom` (already in the tree with ring; `SecureRandom` on the JVM).
pub fn random(buf: &mut [u8]) {
    getrandom::getrandom(buf).expect("the system random generator is readable")
}

/// A version 4 UUID in Java's text form (lower-case hex, 8-4-4-4-12).
pub fn uuid(mut b: [u8; 16]) -> String {
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h = crate::secrets::hex(&b);
    format!(
        "{}-{}-{}-{}-{}",
        &h[0..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..32]
    )
}

/// This process's CPU milliseconds (`processCpuTime`): user and system time of every thread from `/proc/self/stat`,
/// in clock ticks of 10 ms (`USER_HZ` is 100 on every Linux Playd runs on). 0 where there is no `/proc` (the Mac), as
/// `Platform.cpu`'s default.
pub fn cpu_ms() -> i64 {
    std::fs::read_to_string("/proc/self/stat")
        .ok()
        .and_then(|s| parse_stat_cpu_ms(&s))
        .unwrap_or(0)
}

/// Fields 14 and 15 (`utime`, `stime`) after the parenthesised command name, which may itself hold spaces.
pub fn parse_stat_cpu_ms(stat: &str) -> Option<i64> {
    let rest = &stat[stat.rfind(')')? + 1..];
    let f: Vec<&str> = rest.split_whitespace().collect();
    // After ")": state is field 3, so utime (14) and stime (15) are at 11 and 12.
    let utime: i64 = f.get(11)?.parse().ok()?;
    let stime: i64 = f.get(12)?.parse().ok()?;
    Some((utime + stime) * 10)
}

/// `ServerPlatform.netBytes`: bytes over every interface but loopback from `/proc/self/net/dev`, field `field` after the
/// name (0 received, 8 sent); -1 where there is no such file (not Linux). Inside a container that is the container's
/// traffic, the receiver's included.
pub fn net_bytes(field: usize) -> i64 {
    std::fs::read_to_string("/proc/self/net/dev")
        .ok()
        .and_then(|s| parse_net_dev(&s, field))
        .unwrap_or(-1)
}

pub fn parse_net_dev(text: &str, field: usize) -> Option<i64> {
    let mut sum = 0i64;
    for line in text.lines().skip(2) {
        let (name, rest) = line.split_once(':')?;
        if name.trim() == "lo" {
            continue;
        }
        sum += rest.split_whitespace().nth(field)?.parse::<i64>().ok()?;
    }
    Some(sum)
}

/// The catalogue until R5c: IGDB answers "unavailable" (a failed request), SteamGridDB's picker says it is not
/// available, and nothing is fetched for saved games.
pub struct Unavailable;

impl Catalogue for Unavailable {
    fn igdb_ask(&self, _endpoint: &str, _query: &str) -> Result<Option<String>, ServiceError> {
        Ok(None)
    }
    fn igdb_configured(&self) -> bool {
        false
    }
    fn saved_details(&self, _ids: &[i64]) {}
    fn art_options(&self, _id: i64, _role: ArtRole) -> Result<Vec<ImageChoice>, ServiceError> {
        Err(ServiceError::Invalid(
            "SteamGridDB is unavailable. Try again later.".into(),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn meters_and_ids() {
        let stat =
            "123 (playd (x) y) S 1 123 123 0 -1 4194560 100 0 0 0 250 75 0 0 20 0 9 0 1000 1 1 18446744073709551615";
        assert_eq!(parse_stat_cpu_ms(stat), Some(3_250));
        let dev = "Inter-|   Receive |  Transmit\n face |bytes packets errs drop fifo frame compressed multicast|bytes packets\n    lo: 500 5 0 0 0 0 0 0 500 5 0 0 0 0 0 0\n  eth0: 1000 10 0 0 0 0 0 0 300 3 0 0 0 0 0 0\n  eth1: 24 1 0 0 0 0 0 0 6 1 0 0 0 0 0 0\n";
        assert_eq!((parse_net_dev(dev, 0), parse_net_dev(dev, 8)), (Some(1024), Some(306)));
        let id = uuid([0xff; 16]);
        assert_eq!(id, "ffffffff-ffff-4fff-bfff-ffffffffffff");
        assert_eq!(uuid([0; 16]), "00000000-0000-4000-8000-000000000000");
    }
}
