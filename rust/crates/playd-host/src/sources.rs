//! `Sources.kt` and the sources' `collect` (WP16 R5a): which sources a run has, and their [`RemoteSource`]s.
//!
//! Every source is whole: EA and the fake source since R5a, and Steam, PSN, Nintendo and Xbox since R5b, each in its own
//! module ([`steam`], [`psn`], [`nintendo`], [`xbox`]) over R2b's parsers. PSN, Nintendo and Xbox space their own
//! requests through a [`Pace`] (the real clock and sleep, or a test's).
use crate::Host;
use crate::collect::{CollectError, RemoteSource, SourceContext};
use playd_core::json::JsonObject;
use playd_core::setup;
use playd_core::sources::{Diff, Secrets, ea, fake};
use playd_core::zone::Instant;

pub mod nintendo;
pub mod pace;
pub mod psn;
pub mod steam;
pub mod xbox;

pub use nintendo::NintendoSource;
pub use pace::Pace;
pub use psn::PsnSource;
pub use steam::SteamSource;
pub use xbox::XboxSource;

/// `Sources.FAKE_FLAG`: the fake source is opt-in, a debug server AND this file in the data directory.
pub const FAKE_FLAG: &str = "debug-fake-source";
/// `PsnSource.NPSSO_KEY`.
pub const PSN_NPSSO_KEY: &str = psn::NPSSO_KEY;
/// `NintendoSource.SESSION_KEY`.
pub const NINTENDO_SESSION_KEY: &str = nintendo::SESSION_KEY;
/// `XboxSource.KEY`.
pub const XBOX_KEY: &str = xbox::KEY;

/// `Sources.steamId`: the SteamID64 saved in Settings (`steam.id`), normalised, else the build's
/// ([`Host::build_steam_id`]: the SHIELD's `playtracker.steamId`; empty on a server).
pub fn steam_id(host: &dyn Host) -> String {
    host.secrets()
        .get(setup::STEAM_ID)
        .and_then(|v| setup::field(setup::STEAM_ID).and_then(|f| f.normalise(&v)))
        .unwrap_or_else(|| host.build_steam_id())
}

/// `Sources.enabled`, in the Kotlin order.
pub fn enabled(host: &dyn Host) -> Vec<Box<dyn RemoteSource>> {
    enabled_with(host, Pace::real())
}

/// [`enabled`] with the clock and sleep PSN, Nintendo and Xbox space their requests with (tests pass a fake one).
pub fn enabled_with(host: &dyn Host, pace: Pace) -> Vec<Box<dyn RemoteSource>> {
    let mut out: Vec<Box<dyn RemoteSource>> = vec![
        Box::new(SteamSource {
            steam_id: steam_id(host),
        }),
        Box::new(PsnSource::new(pace.clone())),
        Box::new(NintendoSource::new(pace.clone())),
        Box::new(XboxSource::new(pace)),
    ];
    if host.secrets().has(ea::KEY) {
        out.push(Box::new(EaSource));
    }
    if host.debug() && host.files_dir().is_some_and(|d| d.join(FAKE_FLAG).exists()) {
        out.push(Box::new(FakeSource));
    }
    out
}

/// The names a run has, for the report's "not run yet" list (`Sources.enabled(app).map { it.name }`).
pub fn names(host: &dyn Host) -> Vec<String> {
    enabled(host).iter().map(|s| s.name().to_string()).collect()
}

fn not_set(key: &str) -> CollectError {
    CollectError::Source(format!("{key} not set"))
}

/// `ctx.secrets.get(k)?.trim().orEmpty()`.
fn key(ctx: &SourceContext, k: &str) -> String {
    playd_core::text::kt_trim(&ctx.secrets.get(k).unwrap_or_default()).to_string()
}

/// `now.plusSeconds(s)`; Java's `DateTimeException` past `Instant.MAX`/`MIN` (not caught by the sources).
fn now_plus_seconds(now: Instant, s: i64) -> Result<Instant, CollectError> {
    const MIN: i64 = -31_557_014_167_219_200;
    const MAX: i64 = 31_556_889_864_403_199;
    now.second
        .checked_add(s)
        .filter(|x| (MIN..=MAX).contains(x))
        .map(|second| Instant { second, nano: now.nano })
        .ok_or_else(|| CollectError::Unexpected("DateTimeException".into()))
}

/// `EaSource`: R2b's whole run behind the context's client, secrets, clock and cancel flag.
pub struct EaSource;

impl RemoteSource for EaSource {
    fn name(&self) -> &'static str {
        ea::SOURCE
    }
    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let clock = ctx.clock();
        let cancel = ctx.cancel_flag();
        let mut io = ea::Io {
            http: &mut *ctx.http,
            secrets: &mut ctx.secrets,
            now: &|| clock(),
            cancelled: &|| cancel.is_cancelled(),
        };
        Ok(ea::collect(&mut io, state.as_ref())?)
    }
}

/// `FakeSource`: one observation a run (debug only).
pub struct FakeSource;

impl RemoteSource for FakeSource {
    fn name(&self) -> &'static str {
        fake::NAME
    }
    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        Ok(fake::collect(ctx.now(), state.as_ref()))
    }
}
