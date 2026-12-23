//! `XboxSource.kt` (WP16 R5b): Xbox through OpenXBL (the key goes in the `X-Authorization` header).
//!
//! Each run: one title history request, then stats (`MinutesPlayed`) for the titles [`xbox::plan`] picks, at most
//! [`MAX_STATS`], at least [`GAP_MS`] apart. The stats calls stop early (the run still succeeds with what it has) on a
//! 429, when `x-ratelimit-remaining` is below [`MIN_REMAINING`], or after [`BUDGET_MS`]. Read-only. The key, the xuid,
//! gamertags and URLs are never logged or put in an error.
use super::key;
use super::pace::{Pace, Spacer};
use crate::collect::{CollectError, RemoteSource, SourceContext};
use playd_core::ach::row::xbox_rows;
use playd_core::ach::sink::XboxHandoff;
use playd_core::http::{HttpRequest, HttpResult, kt_to_int};
use playd_core::json::JsonObject;
use playd_core::sources::{Diff, xbox};
use playd_core::text::kt_trim;
use std::collections::HashMap;

/// `XboxSource.KEY`.
pub const KEY: &str = "xbox.openxbl";
pub const REJECTED: &str = "OpenXBL key rejected: create a new key at xbl.io and run tools/push-secret xbox.openxbl";
const BASE: &str = "https://xbl.io/api/v2";
/// Stats calls per run.
pub const MAX_STATS: usize = 5;
pub const MIN_REMAINING: i32 = 20;
/// The title history (about 77 KB).
pub const HISTORY_TIMEOUT_MS: i32 = 10_000;
/// A hung stats call must not eat the whole 20 s run.
pub const TIMEOUT_MS: i32 = 6_000;
pub const GAP_MS: i64 = 1100;
pub const BUDGET_MS: i64 = 12_000;

/// `XboxSource`.
pub struct XboxSource {
    spacer: Spacer,
}

impl XboxSource {
    pub fn new(pace: Pace) -> XboxSource {
        XboxSource {
            spacer: Spacer::new(pace, GAP_MS),
        }
    }

    fn call(
        &mut self,
        ctx: &mut SourceContext,
        key: &str,
        url: String,
        timeout_ms: i32,
    ) -> Result<HttpResult, CollectError> {
        let req = HttpRequest {
            headers: vec![
                ("X-Authorization".into(), key.into()),
                ("Accept".into(), "application/json".into()),
            ],
            timeout_ms: Some(timeout_ms),
            ..HttpRequest::get(url)
        };
        self.spacer.call(ctx, &req)
    }
}

/// `x-ratelimit-remaining` of a 2xx answer.
fn remaining(r: &HttpResult) -> Option<i32> {
    match r {
        HttpResult::Ok { headers, .. } => headers.get("x-ratelimit-remaining").and_then(|v| kt_to_int(kt_trim(v))),
        _ => None,
    }
}

fn fail(r: &HttpResult) -> CollectError {
    CollectError::Source(match r {
        HttpResult::RateLimited { .. } => "xbox rate limited (429)".into(),
        HttpResult::Failure { status, .. } if *status == 401 || *status == 403 => REJECTED.into(),
        HttpResult::Failure { status, .. } => format!("xbox HTTP {status}"),
        HttpResult::NetworkError { what } => format!("xbox network error ({what})"),
        HttpResult::Ok { .. } => "xbox unexpected response".into(),
    })
}

impl RemoteSource for XboxSource {
    fn name(&self) -> &'static str {
        xbox::SOURCE
    }

    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError> {
        let key = key(ctx, KEY);
        if key.is_empty() {
            return Err(super::not_set(KEY));
        }
        let started = self.spacer.now_ms();
        let hist = self.call(ctx, &key, format!("{BASE}/player/titleHistory"), HISTORY_TIMEOUT_MS)?;
        let HttpResult::Ok { body, .. } = &hist else {
            return Err(fail(&hist));
        };
        let titles = xbox::parse_titles(body)
            .map_err(|_| CollectError::Source("xbox title history response not understood".into()))?;
        for h in xbox::art_hints(&titles) {
            ctx.art.add(h);
        }
        // Achievements ride on the history already fetched: no extra request.
        for r in xbox_rows(&titles, ctx.now()) {
            ctx.ach.add(r);
        }
        let mut remaining_now = remaining(&hist);
        let picks: Vec<String> = xbox::plan(&titles, state.as_ref(), MAX_STATS)
            .into_iter()
            .map(|t| t.id.clone())
            .collect();
        let mut fetched: HashMap<String, Option<i32>> = HashMap::new();
        let mut stopped: Option<String> = None;
        for id in &picks {
            if let Some(r) = remaining_now
                && r < MIN_REMAINING
            {
                stopped = Some(format!("rate budget low ({r} left)"));
                break;
            }
            if self.spacer.now_ms() - started > BUDGET_MS {
                stopped = Some("time budget".into());
                break;
            }
            let r = self.call(ctx, &key, format!("{BASE}/achievements/stats/{id}"), TIMEOUT_MS)?;
            match &r {
                HttpResult::Ok { body, .. } => {
                    let m = xbox::parse_minutes(body)
                        .map_err(|_| CollectError::Source("xbox stats response not understood".into()))?;
                    fetched.insert(id.clone(), m);
                    remaining_now = remaining(&r).or(remaining_now);
                }
                HttpResult::RateLimited { retry_after_seconds } => {
                    let after = retry_after_seconds.map_or("?".to_string(), |s| s.to_string());
                    stopped = Some(format!("rate limited (429, retry after {after} s)"));
                    break;
                }
                HttpResult::Failure { status, .. } if *status == 401 || *status == 403 => {
                    return Err(CollectError::Source(REJECTED.into()));
                }
                // No stats for this title: minutes unknown.
                HttpResult::Failure { status, .. } if (400..=499).contains(status) => {
                    fetched.insert(id.clone(), None);
                }
                _ => {
                    stopped = Some("stats call failed".into());
                    break;
                }
            }
        }
        if let Some(xuid) = xbox::parse_xuid(body) {
            ctx.ach.xbox = Some(XboxHandoff {
                titles: titles.clone(),
                xuid,
                remaining: remaining_now,
                now: ctx.now(),
            });
        }
        let stopped = stopped.map_or(String::new(), |s| format!(", stopped: {s}"));
        let left = remaining_now.map_or("?".to_string(), |r| r.to_string());
        ctx.log(&format!(
            "xbox: {} titles, {}/{} stats fetched{stopped}, {left} requests left this hour",
            titles.len(),
            fetched.len(),
            picks.len()
        ));
        Ok(xbox::diff(&titles, &fetched, state.as_ref(), ctx.now()))
    }
}
