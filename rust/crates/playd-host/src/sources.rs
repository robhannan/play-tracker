//! `Sources.kt` and the sources' `collect` (WP16 R5a): which sources a run has, and their [`RemoteSource`]s.
//!
//! EA and the fake source are whole. Steam, PSN, Nintendo and Xbox are **stubs for R5b**: each makes the Kotlin source's
//! first checks (the keys it needs, and PSN's schedule and sign-in plan, all without a request), so a server without
//! keys records the same runs as the Kotlin one, then fails with [`NOT_PORTED`]. R5b replaces each stub's body after
//! those checks with the port of the rest of its `collect` (requests through `ctx.http`, art hints into `ctx.art`,
//! Xbox rows and the PSN/Xbox hand-overs into `ctx.ach`, then the R2b diff).
use crate::Host;
use crate::collect::{CollectError, RemoteSource, SourceContext};
use crate::journal;
use playd_core::json::{JsonObject, OrgJson};
use playd_core::setup;
use playd_core::sources::{Diff, Secrets, ea, fake, nintendo, psn, steam, xbox};
use playd_core::zone::Instant;

/// `Sources.FAKE_FLAG`: the fake source is opt-in, a debug server AND this file in the data directory.
pub const FAKE_FLAG: &str = "debug-fake-source";
/// What a stub source records once its keys are set, until R5b ports it.
pub const NOT_PORTED: &str = "not ported to the Rust server yet (WP16 R5b)";

/// `Sources.steamId`: the SteamID64 saved in Settings (`steam.id`), normalised; empty when none (a server has no
/// build-time ID).
pub fn steam_id(host: &dyn Host) -> String {
    host.secrets()
        .get(setup::STEAM_ID)
        .and_then(|v| setup::field(setup::STEAM_ID).and_then(|f| f.normalise(&v)))
        .unwrap_or_default()
}

/// `Sources.enabled`, in the Kotlin order.
pub fn enabled(host: &dyn Host) -> Vec<Box<dyn RemoteSource>> {
    let mut out: Vec<Box<dyn RemoteSource>> = vec![
        Box::new(SteamSource {
            steam_id: steam_id(host),
        }),
        Box::new(PsnSource),
        Box::new(NintendoSource),
        Box::new(XboxSource),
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

fn key(ctx: &SourceContext, k: &str) -> String {
    playd_core::text::kt_trim(&ctx.secrets.get(k).unwrap_or_default()).to_string()
}

fn not_ported() -> CollectError {
    CollectError::Source(NOT_PORTED.into())
}

/// `SteamSource` (R5b: from the `GetOwnedGames`/`GetRecentlyPlayedGames` request on).
pub struct SteamSource {
    pub steam_id: String,
}

impl RemoteSource for SteamSource {
    fn name(&self) -> &'static str {
        steam::SOURCE
    }
    fn collect(&mut self, ctx: &mut SourceContext, _state: Option<JsonObject>) -> Result<Diff, CollectError> {
        if key(ctx, "steam.apikey").is_empty() {
            return Err(not_set("steam.apikey"));
        }
        if self.steam_id.is_empty() {
            return Err(CollectError::Source(
                "steam id not set (Settings, Accounts and keys)".into(),
            ));
        }
        Err(not_ported())
    }
}

/// `PsnSource` (R5b: from the token request on).
pub struct PsnSource;

/// `PsnSource.NPSSO_KEY`.
pub const PSN_NPSSO_KEY: &str = "psn.npsso";

impl RemoteSource for PsnSource {
    fn name(&self) -> &'static str {
        psn::SOURCE
    }
    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let now = ctx.now();
        let decision = psn::decide(state.as_ref(), now);
        if !decision.fetch
            && let Some(state) = state
        {
            // No Sony request at all (not even a token refresh): ok with nothing new and the state unchanged.
            let next = decision.next_after.unwrap_or(now);
            let local = journal::stamp(&journal::machine_zone(), next);
            ctx.log(&format!("psn: skipped, next titles fetch after {}", &local[11..16]));
            return Ok((Vec::new(), state));
        }
        if decision.reason == "forced" {
            ctx.log("psn: fetch forced (force_next)");
        }
        let refresh = key(ctx, psn::REFRESH_KEY);
        let npsso = key(ctx, PSN_NPSSO_KEY);
        let refresh_exp = state
            .as_ref()
            .map(|s| s.opt_string_or("refresh_exp", ""))
            .filter(|s| !s.is_empty())
            .and_then(|s| Instant::parse(&s));
        if psn::auth_plan(now, None, refresh_exp, !refresh.is_empty(), !npsso.is_empty()).is_empty() {
            return Err(CollectError::Source(psn::NEEDS_NPSSO.into()));
        }
        Err(not_ported())
    }
}

/// `NintendoSource` (R5b: from the session-token exchange on).
pub struct NintendoSource;

/// `NintendoSource.SESSION_KEY`.
pub const NINTENDO_SESSION_KEY: &str = "nintendo.session";

impl RemoteSource for NintendoSource {
    fn name(&self) -> &'static str {
        nintendo::SOURCE
    }
    fn collect(&mut self, ctx: &mut SourceContext, _state: Option<JsonObject>) -> Result<Diff, CollectError> {
        if key(ctx, NINTENDO_SESSION_KEY).is_empty() {
            return Err(not_set(NINTENDO_SESSION_KEY));
        }
        Err(not_ported())
    }
}

/// `XboxSource` (R5b: from the title history request on).
pub struct XboxSource;

/// `XboxSource.KEY`.
pub const XBOX_KEY: &str = "xbox.openxbl";

impl RemoteSource for XboxSource {
    fn name(&self) -> &'static str {
        xbox::SOURCE
    }
    fn collect(&mut self, ctx: &mut SourceContext, _state: Option<JsonObject>) -> Result<Diff, CollectError> {
        if key(ctx, XBOX_KEY).is_empty() {
            return Err(not_set(XBOX_KEY));
        }
        Err(not_ported())
    }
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
