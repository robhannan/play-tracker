//! `PsnSource.kt` (WP16 R5b): PlayStation (unofficial, reverse-engineered).
//!
//! Auth, in order: the refresh token in `psn.refresh` (rotated when Sony issues a new one), then the NPSSO in `psn.npsso`
//! (authorize with the cookie, a 302 whose Location carries a code, exchanged at the token endpoint). The access token
//! lives only in this run (and the trophy phase's hand-over). When both are rejected the run fails with "PSN needs a new
//! NPSSO". Read-only: the titles list only, at most every 3 h (a skipped run makes no request), at least [`GAP_MS`]
//! between any two Sony requests. Tokens, codes, the cookie and URLs are never logged or put in an error.
use super::pace::{Pace, Spacer};
use super::{key, now_plus_seconds};
use crate::collect::{CollectError, RemoteSource, SourceContext};
use crate::journal;
use playd_core::ach::sink::PsnHandoff;
use playd_core::http::{HttpRequest, HttpResult};
use playd_core::json::{JsonObject, OrgJson, utf16_len};
use playd_core::sources::psn::{PsnAuthStep, PsnTitle, PsnTokens};
use playd_core::sources::{Diff, Secrets, psn, psn_token};
use playd_core::zone::Instant;

/// `PsnSource.NPSSO_KEY`.
pub const NPSSO_KEY: &str = "psn.npsso";
const GAMES_BASE: &str = "https://m.np.playstation.com/api/gamelist/v2/users/me/titles";
const CLIENT_ID: &str = "09515159-7237-4370-9b40-3806e67c0891";
const REDIRECT_URI: &str = "com.scee.psxandroid.scecompcall://redirect";
const CATEGORIES: &str = "ps4_game,ps5_native_game";
pub const PAGE: i32 = 200;
pub const MAX_PAGES: i32 = 10;
/// At least this long between two Sony requests.
pub const GAP_MS: i64 = 1100;

/// `PsnSource`.
pub struct PsnSource {
    spacer: Spacer,
}

impl PsnSource {
    pub fn new(pace: Pace) -> PsnSource {
        PsnSource {
            spacer: Spacer::new(pace, GAP_MS),
        }
    }
}

fn label(s: PsnAuthStep) -> &'static str {
    match s {
        PsnAuthStep::Refresh => "refresh token",
        PsnAuthStep::Npsso => "NPSSO",
        PsnAuthStep::UseAccess => "cached access token",
    }
}

/// `fail`: the run's error for a Sony answer it can't use.
fn fail(r: &HttpResult) -> CollectError {
    CollectError::Source(match r {
        HttpResult::RateLimited { .. } => "psn rate limited (429)".into(),
        HttpResult::Failure { status, .. } => format!("psn HTTP {status}"),
        HttpResult::NetworkError { what } => format!("psn network error ({what})"),
        HttpResult::Ok { .. } => "psn unexpected response".into(),
    })
}

impl PsnSource {
    /// Tokens, or `None` when Sony rejected the grant. Other failures end the run.
    fn token_call(&mut self, ctx: &mut SourceContext, body: &str) -> Result<Option<PsnTokens>, CollectError> {
        let r = self.spacer.call(ctx, &psn_token::request(body))?;
        match psn_token::interpret(&r) {
            psn_token::Reply::Tokens(t) => Ok(Some(t)),
            psn_token::Reply::Rejected => Ok(None),
            psn_token::Reply::NotUnderstood => Err(CollectError::Source("psn token response not understood".into())),
            psn_token::Reply::Failed(r) => Err(fail(&r)),
        }
    }

    /// NPSSO -> authorization code (302 Location) -> tokens. `None` when the NPSSO is rejected.
    fn npsso_grant(&mut self, ctx: &mut SourceContext, npsso: &str) -> Result<Option<PsnTokens>, CollectError> {
        let q = psn_token::form(&[
            ("access_type", "offline"),
            ("client_id", CLIENT_ID),
            ("redirect_uri", REDIRECT_URI),
            ("response_type", "code"),
            ("scope", psn_token::SCOPE),
        ]);
        let req = HttpRequest {
            headers: vec![("Cookie".into(), format!("npsso={npsso}"))],
            follow_redirects: false,
            ..HttpRequest::get(format!("{}/authorize?{q}", psn_token::AUTH_BASE))
        };
        let res = self.spacer.call(ctx, &req)?;
        let code = match &res {
            HttpResult::Failure { status, headers, .. } if (300..=399).contains(status) => {
                // `URLDecoder`'s IllegalArgumentException on a bad escape isn't caught by the Kotlin source.
                psn::auth_code(headers.get("location").map(String::as_str))
                    .map_err(|_| CollectError::Unexpected("IllegalArgumentException".into()))?
            }
            HttpResult::Failure { status, .. } if (400..=403).contains(status) => None,
            HttpResult::Ok { .. } => None,
            _ => return Err(fail(&res)),
        };
        let Some(code) = code else { return Ok(None) };
        let body = psn_token::form(&[
            ("code", &code),
            ("redirect_uri", REDIRECT_URI),
            ("grant_type", "authorization_code"),
            ("token_format", "jwt"),
        ]);
        self.token_call(ctx, &body)
    }

    /// All pages of played titles, or `None` when the first page says the access token is rejected (401/403).
    fn fetch_titles(&mut self, ctx: &mut SourceContext, access: &str) -> Result<Option<Vec<PsnTitle>>, CollectError> {
        let mut all = Vec::new();
        let mut offset = 0;
        for page in 0..MAX_PAGES {
            let q = psn_token::form(&[
                ("categories", CATEGORIES),
                ("limit", &PAGE.to_string()),
                ("offset", &offset.to_string()),
            ]);
            let req = HttpRequest {
                headers: vec![
                    ("Authorization".into(), format!("Bearer {access}")),
                    ("Content-Type".into(), "application/json".into()),
                ],
                ..HttpRequest::get(format!("{GAMES_BASE}?{q}"))
            };
            let body = match self.spacer.call(ctx, &req)? {
                HttpResult::Ok { body, headers, .. } => {
                    if page == 0 {
                        let enc = headers.get("content-encoding").map_or("none", String::as_str);
                        ctx.log(&format!(
                            "psn: titles page: content-encoding={enc}, {} chars",
                            utf16_len(&body)
                        ));
                    }
                    body
                }
                HttpResult::Failure { status, .. } if (status == 401 || status == 403) && page == 0 => {
                    return Ok(None);
                }
                r => return Err(fail(&r)),
            };
            let p = psn::parse_page(&body)
                .map_err(|_| CollectError::Source("psn titles response not understood".into()))?;
            let next = psn::next_offset(&p, offset);
            all.extend(p.titles);
            match next {
                Some(n) => offset = n,
                None => return Ok(Some(all)),
            }
        }
        ctx.log(&format!(
            "psn: page cap ({MAX_PAGES}) reached; the rest is picked up next run"
        ));
        Ok(Some(all))
    }
}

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
        let npsso = key(ctx, NPSSO_KEY);
        let stored_exp = state
            .as_ref()
            .map(|s| s.opt_string_or("refresh_exp", ""))
            .filter(|s| !s.is_empty());
        let refresh_exp = stored_exp.as_deref().and_then(Instant::parse);
        let steps = psn::auth_plan(now, None, refresh_exp, !refresh.is_empty(), !npsso.is_empty());
        if steps.is_empty() {
            return Err(CollectError::Source(psn::NEEDS_NPSSO.into()));
        }
        let mut new_refresh_exp: Option<String> = None;
        for step in steps {
            let tokens = match step {
                PsnAuthStep::Refresh => self.token_call(ctx, &psn_token::refresh_body(&refresh))?,
                PsnAuthStep::Npsso => self.npsso_grant(ctx, &npsso)?,
                PsnAuthStep::UseAccess => None,
            };
            let Some(tokens) = tokens else {
                ctx.log(&format!("psn: auth via {} rejected", label(step)));
                continue;
            };
            if let Some(r) = &tokens.refresh {
                ctx.secrets.put(psn::REFRESH_KEY, r);
                new_refresh_exp = match tokens.refresh_expires_in_seconds {
                    Some(s) => Some(now_plus_seconds(now, s)?.iso()),
                    None => None,
                };
            }
            let Some(titles) = self.fetch_titles(ctx, &tokens.access)? else {
                ctx.log(&format!("psn: titles rejected after {}", label(step)));
                continue;
            };
            let stored = if tokens.refresh.is_some() {
                ", refresh token stored"
            } else {
                ""
            };
            ctx.log(&format!(
                "psn: auth via {}{stored}; {} titles",
                label(step),
                titles.len()
            ));
            for h in psn::art_hints(&titles) {
                ctx.art.add(h);
            }
            let (obs, mut ns) = psn::diff(&titles, state.as_ref(), now);
            // For the trophy phase (memory only).
            ctx.ach.psn = Some(PsnHandoff {
                access: tokens.access,
                titles,
                now,
            });
            psn::stamped(&mut ns, now);
            if let Some(exp) = new_refresh_exp.or_else(|| stored_exp.clone()) {
                ns.insert("refresh_exp".into(), exp.into());
            }
            return Ok((obs, ns));
        }
        Err(CollectError::Source(psn::NEEDS_NPSSO.into()))
    }
}
