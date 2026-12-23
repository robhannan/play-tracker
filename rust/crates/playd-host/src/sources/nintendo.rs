//! `NintendoSource.kt` (WP16 R5b): Nintendo Switch 2 via Parental Controls (unofficial).
//!
//! Each run: session token (`nintendo.session`) -> id token (never kept) -> owned devices -> daily summaries per device,
//! all GET except the token exchange, at least [`GAP_MS`] apart. When Nintendo answers 400 `update_required`, the fix is
//! [`APP_VERSION`] and [`APP_BUILD`], or `app_version`/`app_build` in this source's state row. Read-only. Tokens, ids
//! and URLs are never logged or put in an error.
use super::key;
use super::pace::{Pace, Spacer};
use crate::collect::{CollectError, RemoteSource, SourceContext};
use playd_core::http::{HttpRequest, HttpResult, url_encode};
use playd_core::json::{JsonObject, OrgJson, Value, quote};
use playd_core::sources::nintendo::{self, NintendoDevicePlays};
use playd_core::sources::{BadResponse, Diff};

/// `NintendoSource.SESSION_KEY`.
pub const SESSION_KEY: &str = "nintendo.session";
pub const NEEDS_SIGN_IN: &str = "Nintendo needs a new sign-in: run tools/auth-nintendo.ts start/finish";
pub const NEEDS_UPDATE: &str =
    "Nintendo needs a newer Parental Controls app version (update the version/build constants)";
/// The Parental Controls app version Nintendo accepts (pynintendoparental's const.py).
pub const APP_VERSION: &str = "2.7.0";
pub const APP_BUILD: &str = "740";
const BASE: &str = "https://app.lp1.znma.srv.nintendo.net";
const TOKEN_URL: &str = "https://accounts.nintendo.com/connect/1.0.0/api/token";
const CLIENT_ID: &str = "54789befb391a838";
const GRANT: &str = "urn:ietf:params:oauth:grant-type:jwt-bearer-session-token";
/// At least this long between two Nintendo requests (Kotlin's `GAP_MS`).
pub const GAP_MS: i64 = 1100;

/// `NintendoSource`.
pub struct NintendoSource {
    spacer: Spacer,
}

impl NintendoSource {
    pub fn new(pace: Pace) -> NintendoSource {
        NintendoSource {
            spacer: Spacer::new(pace, GAP_MS),
        }
    }
}

fn fail(r: &HttpResult) -> CollectError {
    CollectError::Source(match r {
        HttpResult::RateLimited { .. } => "nintendo rate limited (429)".into(),
        HttpResult::Failure { status, .. } => format!("nintendo HTTP {status}"),
        HttpResult::NetworkError { what } => format!("nintendo network error ({what})"),
        HttpResult::Ok { .. } => "nintendo unexpected response".into(),
    })
}

fn parse_or_fail<T>(what: &str, r: Result<T, BadResponse>) -> Result<T, CollectError> {
    r.map_err(|_| CollectError::Source(format!("nintendo {what} response not understood")))
}

/// `JSONObject().put("client_id", …).put("session_token", …).put("grant_type", …).toString()` on the JVM server, whose
/// org.json keeps keys in a `HashMap`: that order is `session_token`, `grant_type`, `client_id`.
fn token_body(session: &str) -> String {
    format!(
        "{{\"session_token\":{},\"grant_type\":{},\"client_id\":{}}}",
        quote(session),
        quote(GRANT),
        quote(CLIENT_ID)
    )
}

impl NintendoSource {
    fn id_token(&mut self, ctx: &mut SourceContext, session: &str) -> Result<String, CollectError> {
        let req = HttpRequest {
            method: "POST".into(),
            headers: vec![
                ("Content-Type".into(), "application/json".into()),
                ("Accept".into(), "application/json".into()),
                ("User-Agent".into(), "Dalvik/2.1.0 (Linux; U; Android 8.0.0)".into()),
            ],
            body: Some(token_body(session).into_bytes()),
            ..HttpRequest::get(TOKEN_URL)
        };
        let text = match self.spacer.call(ctx, &req)? {
            HttpResult::Ok { body, .. } => body,
            HttpResult::Failure { status, .. } if status == 400 || status == 401 => {
                return Err(CollectError::Source(NEEDS_SIGN_IN.into()));
            }
            r => return Err(fail(&r)),
        };
        let not_understood = || CollectError::Source("nintendo token response not understood".into());
        let o = match serde_json::from_str::<Value>(&text) {
            Ok(Value::Object(o)) => o,
            _ => return Err(not_understood()),
        };
        let mut t = o.opt_string_or("id_token", "");
        if t.is_empty() {
            t = o.opt_string_or("access_token", "");
        }
        if t.is_empty() {
            return Err(not_understood());
        }
        Ok(t)
    }

    fn moon(
        &mut self,
        ctx: &mut SourceContext,
        path: &str,
        id_token: &str,
        version: &str,
        build: &str,
    ) -> Result<String, CollectError> {
        let h = |k: &str, v: String| (k.to_string(), v);
        let req = HttpRequest {
            headers: vec![
                h("Accept", "application/json".into()),
                h(
                    "User-Agent",
                    format!("moon_ANDROID/{version} (com.nintendo.znma; build:{build}; ANDROID 34)"),
                ),
                h("X-Moon-App-Id", "com.nintendo.znma".into()),
                h("X-Moon-Os", "ANDROID".into()),
                h("X-Moon-Os-Version", "34".into()),
                h("X-Moon-Model", "Pixel 4 XL".into()),
                h("X-Moon-TimeZone", ctx.zone.id().to_string()),
                h("X-Moon-Os-Language", "en-GB".into()),
                h("X-Moon-App-Language", "en-GB".into()),
                h("X-Moon-App-Display-Version", version.into()),
                h("X-Moon-App-Internal-Version", build.into()),
                h("Authorization", format!("Bearer {id_token}")),
            ],
            ..HttpRequest::get(format!("{BASE}{path}"))
        };
        match self.spacer.call(ctx, &req)? {
            HttpResult::Ok { body, .. } => Ok(body),
            HttpResult::Failure { status: 400, body, .. } if nintendo::is_update_required(Some(&body)) => {
                Err(CollectError::Source(NEEDS_UPDATE.into()))
            }
            HttpResult::Failure { status: 401, .. } => Err(CollectError::Source(NEEDS_SIGN_IN.into())),
            r => Err(fail(&r)),
        }
    }
}

/// `state?.optString(k, "")?.ifEmpty { null }`.
fn state_str(state: Option<&JsonObject>, k: &str) -> Option<String> {
    state.map(|s| s.opt_string_or(k, "")).filter(|s| !s.is_empty())
}

impl RemoteSource for NintendoSource {
    fn name(&self) -> &'static str {
        nintendo::SOURCE
    }

    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let session = key(ctx, SESSION_KEY);
        if session.is_empty() {
            return Err(super::not_set(SESSION_KEY));
        }
        let state_version = state_str(state.as_ref(), "app_version");
        let state_build = state_str(state.as_ref(), "app_build");
        let version = state_version.clone().unwrap_or_else(|| APP_VERSION.into());
        let build = state_build.clone().unwrap_or_else(|| APP_BUILD.into());

        let id_token = self.id_token(ctx, &session)?;
        let body = self.moon(ctx, "/v3/actions/user/fetchOwnedDevices", &id_token, &version, &build)?;
        let devices = parse_or_fail("devices", nintendo::parse_devices(&body))?;
        let mut plays = Vec::new();
        for (id, platform) in &devices {
            let path = format!(
                "/v2/actions/playSummary/fetchDailySummaries?deviceId={}",
                url_encode(id)
            );
            let body = self.moon(ctx, &path, &id_token, &version, &build)?;
            plays.push(NintendoDevicePlays {
                platform: platform.to_string(),
                plays: parse_or_fail("daily summaries", nintendo::parse_daily(&body))?,
            });
        }
        let days: usize = plays.iter().map(|d| d.plays.len()).sum();
        ctx.log(&format!("nintendo: {} device(s), {days} game-days", devices.len()));
        for h in nintendo::art_hints(&plays) {
            ctx.art.add(h);
        }
        let (obs, mut ns) = nintendo::diff(&plays, state.as_ref(), ctx.now());
        if let Some(v) = state_version {
            ns.insert("app_version".into(), v.into());
        }
        if let Some(b) = state_build {
            ns.insert("app_build".into(), b.into());
        }
        Ok((obs, ns))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_body_is_the_jvm_org_json_text() {
        assert_eq!(
            token_body("FIXTURE.session-token_x"),
            "{\"session_token\":\"FIXTURE.session-token_x\",\"grant_type\":\"urn:ietf:params:oauth:grant-type:jwt-bearer-session-token\",\"client_id\":\"54789befb391a838\"}"
        );
        assert_eq!(
            token_body("a</b\"c"),
            "{\"session_token\":\"a<\\/b\\\"c\",\"grant_type\":\"urn:ietf:params:oauth:grant-type:jwt-bearer-session-token\",\"client_id\":\"54789befb391a838\"}"
        );
    }
}
