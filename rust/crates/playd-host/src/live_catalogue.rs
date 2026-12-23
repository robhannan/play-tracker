//! The real [`Catalogue`] (WP16 R5c): `IgdbPhase.ask`/`configured`/`savedDetails` and `SgdbPhase.artOptions`. Each call is
//! one request the person asked for in the report; it shares its lock, credentials and pause with the hourly phase
//! ([`crate::phases`]). IGDB and SteamGridDB each have their own client (Kotlin's `searchHttp` and `reportHttp`), so
//! their spacing carries over from call to call.
use crate::phases::{
    IGDB_LOCK, IGDB_STATE, SGDB_KEY, SGDB_LOCK, SGDB_STATE, blocked_until, class, igdb_credentials, put_block, secret,
    try_lock,
};
use crate::{Catalogue, Host, ServiceError, collect::HostSecrets, journal};
use playd_core::art::ArtRole;
use playd_core::art::image_choice::ImageChoice;
use playd_core::art::sgdb::{SgdbLimits, SgdbTask, planner as sgdb_planner};
use playd_core::art::sgdb_run::sgdb_run;
use playd_core::http::Http;
use playd_core::igdb::client;
use playd_core::igdb::run::{IgdbLimits, planner};
use playd_core::report::want_to_play::WantToPlay;
use playd_db::{art as db_art, report_queries};
use std::sync::{Arc, Mutex, OnceLock, PoisonError, Weak};

fn invalid(m: &str) -> ServiceError {
    ServiceError::Invalid(m.to_string())
}

/// The catalogue of a host. Made before the host it serves; [`LiveCatalogue::attach`] gives it the host.
pub struct LiveCatalogue {
    host: OnceLock<Weak<dyn Host>>,
    igdb_http: Mutex<Box<dyn Http + Send>>,
    sgdb_http: Mutex<Box<dyn Http + Send>>,
}

impl LiveCatalogue {
    /// On the production client (`UrlHttp()`, one for each service).
    pub fn new() -> LiveCatalogue {
        let igdb = crate::http_client::UrlHttp::new();
        let sgdb = crate::http_client::UrlHttp::new();
        let cancel = crate::http_client::Cancel::default;
        LiveCatalogue::with_http(Box::new(igdb.handle(cancel())), Box::new(sgdb.handle(cancel())))
    }

    /// With given clients (the differential's fake).
    pub fn with_http(igdb: Box<dyn Http + Send>, sgdb: Box<dyn Http + Send>) -> LiveCatalogue {
        LiveCatalogue {
            host: OnceLock::new(),
            igdb_http: Mutex::new(igdb),
            sgdb_http: Mutex::new(sgdb),
        }
    }

    pub fn attach(&self, host: Weak<dyn Host>) {
        let _ = self.host.set(host);
    }

    fn host(&self) -> Result<Arc<dyn Host>, ServiceError> {
        self.host.get().and_then(Weak::upgrade).ok_or(ServiceError::Failed)
    }

    fn clock(host: &Arc<dyn Host>) -> Box<dyn Fn() -> i64> {
        let h = host.clone();
        Box::new(move || h.elapsed_ms())
    }

    /// `fetchSaved`: details for saved IGDB ids with no `igdb_meta` row yet. Busy, blocked or unconfigured: nothing.
    fn fetch_saved(&self, ids: &[i64], limits: (i32, i64, i64), batch: usize) {
        let Some(_guard) = try_lock(&IGDB_LOCK) else { return };
        let Ok(host) = self.host() else { return };
        let h: &dyn Host = &*host;
        let r: Result<(), String> = (|| {
            let missing = h
                .db()
                .read(|c| db_art::igdb_meta_missing(c, ids))
                .map_err(|e| class(&e))?;
            let now = h.now();
            if missing.is_empty() || blocked_until(h, IGDB_STATE)?.is_some_and(|b| b > now) {
                return Ok(());
            }
            let Some(creds) = igdb_credentials(h) else {
                return Ok(());
            };
            let saved: Vec<(i64, Option<String>)> = missing.iter().map(|id| (*id, None)).collect();
            let plan = planner::plan(&[], now, &saved, &[]);
            let mut limits = IgdbLimits::new(limits.0, limits.1, limits.2, Self::clock(&host));
            let mut secrets = HostSecrets(host.clone());
            let mut http = self.igdb_http.lock().unwrap_or_else(PoisonError::into_inner);
            let out = client::run(&mut **http, &mut secrets, &creds, &plan, now, &mut limits, batch, None);
            if let Some(b) = &out.block_until {
                put_block(h, IGDB_STATE, b)?;
            }
            h.db()
                .write(|t| db_art::commit_igdb(t, &out.writes))
                .map_err(|e| class(&e))
        })();
        if let Err(what) = r {
            journal::log(&format!("IGDB saved game lookup failed: {what}"));
        }
    }
}

impl Default for LiveCatalogue {
    fn default() -> Self {
        LiveCatalogue::new()
    }
}

impl Catalogue for LiveCatalogue {
    fn igdb_ask(&self, endpoint: &str, query: &str) -> Result<Option<String>, ServiceError> {
        let Some(_guard) = try_lock(&IGDB_LOCK) else {
            return Err(invalid("IGDB is busy. Try again shortly."));
        };
        let host = self.host()?;
        let h: &dyn Host = &*host;
        let Some(creds) = igdb_credentials(h) else {
            return Err(invalid("IGDB isn’t set up: add its client ID and secret in Settings."));
        };
        let now = h.now();
        if blocked_until(h, IGDB_STATE)
            .map_err(|_| ServiceError::Failed)?
            .is_some_and(|b| b > now)
        {
            return Err(invalid("IGDB requests are paused. Try again later."));
        }
        let mut secrets = HostSecrets(host.clone());
        let result = {
            let mut http = self.igdb_http.lock().unwrap_or_else(PoisonError::into_inner);
            client::ask(
                &mut **http,
                &mut secrets,
                &creds,
                now,
                endpoint,
                query,
                Self::clock(&host),
                |s| Some(s.to_string()),
            )
        };
        if let Some(b) = &result.block_until {
            put_block(h, IGDB_STATE, b).map_err(|_| ServiceError::Failed)?;
        }
        Ok(result.games)
    }

    fn igdb_configured(&self) -> bool {
        self.host().is_ok_and(|h| igdb_credentials(&*h).is_some())
    }

    fn saved_details(&self, ids: &[i64]) {
        self.fetch_saved(ids, (12, 1_500_000, 15_000), 50)
    }

    fn saved_detail(&self, id: i64) {
        self.fetch_saved(&[id], (4, 300_000, 8_000), playd_core::igdb::run::BATCH)
    }

    /// `SgdbPhase.savedArt`: up to five requests within 8 s for the entry's missing art. Busy, blocked or unconfigured:
    /// nothing (the page shows what is stored).
    fn saved_art(&self, entry: &WantToPlay, steam_url: Option<&str>) {
        let Some(_guard) = try_lock(&SGDB_LOCK) else { return };
        let Ok(host) = self.host() else { return };
        let h: &dyn Host = &*host;
        let r: Result<(), String> = (|| {
            let (input, _) = h
                .db()
                .read(|c| report_queries::saved_art(c, entry, steam_url))
                .map_err(|e| class(&e))?;
            let now = h.now();
            let plan = sgdb_planner::plan(std::slice::from_ref(&input), now, 200);
            if plan.is_empty() || blocked_until(h, SGDB_STATE)?.is_some_and(|b| b > now) {
                return Ok(());
            }
            let key = secret(h, SGDB_KEY);
            if key.is_empty() {
                return Ok(());
            }
            let mut limits = SgdbLimits::new(5, 200_000, 8_000, Self::clock(&host));
            let out = {
                let mut http = self.sgdb_http.lock().unwrap_or_else(PoisonError::into_inner);
                sgdb_run(&mut **http, &key, &plan, now, &mut limits, None)
            };
            if let Some(b) = &out.block_until {
                put_block(h, SGDB_STATE, b)?;
            }
            h.db()
                .write(|t| db_art::commit_sgdb(t, &out.writes))
                .map_err(|e| class(&e))
        })();
        if let Err(what) = r {
            journal::log(&format!("SteamGridDB saved game lookup failed: {what}"));
        }
    }

    fn art_options(&self, id: i64, role: ArtRole) -> Result<Vec<ImageChoice>, ServiceError> {
        let Some(_guard) = try_lock(&SGDB_LOCK) else {
            return Err(invalid("Artwork is refreshing. Try again shortly."));
        };
        let host = self.host()?;
        let h: &dyn Host = &*host;
        let now = h.now();
        if blocked_until(h, SGDB_STATE)
            .map_err(|_| ServiceError::Failed)?
            .is_some_and(|b| b > now)
        {
            return Err(invalid("SteamGridDB is temporarily unavailable."));
        }
        let key = secret(h, SGDB_KEY);
        if key.is_empty() {
            return Err(invalid("SteamGridDB is not configured."));
        }
        let game = h
            .db()
            .read(|c| db_art::artwork_game(c, id))
            .map_err(|_| ServiceError::Failed)?
            .ok_or_else(|| invalid("Reload the game to check its artwork match."))?;
        let task = SgdbTask::Fetch {
            game,
            role,
            backfill: false,
        };
        let mut images: Option<Vec<ImageChoice>> = None;
        let mut seen = |v: Vec<ImageChoice>| images = Some(v);
        let mut limits = SgdbLimits::new(1, 200_000, 20_000, Self::clock(&host));
        let out = {
            let mut http = self.sgdb_http.lock().unwrap_or_else(PoisonError::into_inner);
            sgdb_run(&mut **http, &key, &[task], now, &mut limits, Some(&mut seen))
        };
        if let Some(b) = &out.block_until {
            put_block(h, SGDB_STATE, b).map_err(|_| ServiceError::Failed)?;
        }
        images.ok_or_else(|| invalid("Could not load images. Try again later."))
    }
}
