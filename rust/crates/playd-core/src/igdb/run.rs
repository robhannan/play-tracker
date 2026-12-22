//! The pure parts of `igdb/IgdbRun.kt`: the stored match, the planner, the run's limits, the writes, the token rules and
//! the constants. The HTTP client and `IgdbRun.run`, `search` and `ask` are R5's.

use std::collections::HashMap;

use super::igdb_id;
use crate::art::ArtStatus;
use crate::json::{OrgJson, Value};
use crate::kt::{self, DAY, HOUR, MINUTE};
use crate::model::GameKey;
use crate::text::{cmp_utf16, is_kt_whitespace, kt_is_blank, kt_trim};
use crate::zone::Instant;

/// `IgdbMatchRow`: the stored match for a game's key (`igdb_game`). A user row with no id and a name is a slug pin
/// waiting for its lookup.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbMatchRow {
    pub status: ArtStatus,
    pub igdb_id: Option<i64>,
    pub name: Option<String>,
    pub tries: i32,
    pub next_try: Option<String>,
    pub how: Option<String>,
}

impl IgdbMatchRow {
    pub fn by_user(&self) -> bool {
        self.how.as_deref() == Some("user")
    }
}

/// `IgdbGameIn`: one merged game as the IGDB phase sees it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbGameIn {
    pub key: GameKey,
    pub name: String,
    pub steam_app_id: Option<String>,
    pub psn_concept_id: Option<i64>,
    pub xbox_title_id: Option<i64>,
    /// Our platform ids, for the tie rules.
    pub platforms: Vec<String>,
    pub last_played: Option<String>,
    pub match_: Option<IgdbMatchRow>,
    /// When the matched id's `igdb_meta` row was fetched (`None`: none).
    pub meta_fetched_at: Option<String>,
    pub year: Option<i32>,
}

/// `IgdbPlan`: the work, by kind and in priority order.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct IgdbPlan {
    pub pinned_details: Vec<i64>,
    /// The games pinned to each id, in plan order (Kotlin's `LinkedHashMap`).
    pub pinned: Vec<(i64, Vec<IgdbGameIn>)>,
    pub slugs: Vec<IgdbGameIn>,
    pub steam: Vec<IgdbGameIn>,
    pub psn: Vec<IgdbGameIn>,
    pub xbox: Vec<IgdbGameIn>,
    pub search: Vec<IgdbGameIn>,
    pub details: Vec<i64>,
}

impl IgdbPlan {
    pub fn is_empty(&self) -> bool {
        self.pinned_details.is_empty()
            && self.slugs.is_empty()
            && self.search.is_empty()
            && self.details.is_empty()
            && self.steam.is_empty()
            && self.psn.is_empty()
            && self.xbox.is_empty()
    }

    pub fn pinned_to(&self, id: i64) -> Option<&Vec<IgdbGameIn>> {
        self.pinned.iter().find(|(i, _)| *i == id).map(|(_, g)| g)
    }
}

/// `IgdbPlanner`.
pub mod planner {
    use super::*;

    /// Seconds.
    pub const NONE_RETRY: i64 = 30 * DAY;
    pub const META_REFRESH: i64 = 180 * DAY;
    /// Start Playing picks not yet out (or with no date) are asked about weekly.
    pub const UPCOMING_REFRESH: i64 = 7 * DAY;
    pub const EXT_BATCH: usize = 40;

    fn wait_over(next: Option<&str>, now: Instant) -> bool {
        next.and_then(Instant::parse).is_none_or(|t| t <= now)
    }

    /// `metaDue`: the stored details are missing, unreadable, or `every` seconds old.
    pub fn meta_due(fetched_at: Option<&str>, now: Instant, every: i64) -> bool {
        fetched_at.and_then(Instant::parse).is_none_or(|t| {
            Instant {
                second: t.second + every,
                nano: t.nano,
            } <= now
        })
    }

    /// `plan`: pinned games first, then the most recently played; ties by key. `saved_fetched_at` is Start Playing's ids
    /// with their details' fetch time, in the order the caller's map iterates (Kotlin's `Map`); `saved_upcoming` are the
    /// ones not out yet, refreshed weekly.
    pub fn plan(
        games: &[IgdbGameIn],
        now: Instant,
        saved_fetched_at: &[(i64, Option<String>)],
        saved_upcoming: &[i64],
    ) -> IgdbPlan {
        let mut ordered: Vec<&IgdbGameIn> = games.iter().collect();
        let rank = |g: &IgdbGameIn| {
            if g.match_
                .as_ref()
                .is_some_and(|m| m.by_user() && m.status == ArtStatus::Ok)
            {
                0
            } else {
                1
            }
        };
        ordered.sort_by(|a, b| {
            rank(a)
                .cmp(&rank(b))
                .then(cmp_utf16(
                    b.last_played.as_deref().unwrap_or(""),
                    a.last_played.as_deref().unwrap_or(""),
                ))
                .then(cmp_utf16(&a.key.source, &b.key.source))
                .then(cmp_utf16(&a.key.source_game_id, &b.key.source_game_id))
        });
        let mut plan = IgdbPlan::default();
        let mut details: Vec<i64> = Vec::new();
        let add = |d: &mut Vec<i64>, id: i64| {
            if !d.contains(&id) {
                d.push(id);
            }
        };
        for (id, fetched) in saved_fetched_at {
            let every = if saved_upcoming.contains(id) {
                UPCOMING_REFRESH
            } else {
                META_REFRESH
            };
            if meta_due(fetched.as_deref(), now, every) {
                add(&mut details, *id);
            }
        }
        for g in ordered {
            let m = g.match_.as_ref();
            if let Some(m) = m
                && m.status == ArtStatus::Ok
                && let Some(id) = m.igdb_id
            {
                if m.by_user() {
                    match plan.pinned.iter_mut().find(|(i, _)| *i == id) {
                        Some((_, list)) => list.push(g.clone()),
                        None => plan.pinned.push((id, vec![g.clone()])),
                    }
                }
                if meta_due(g.meta_fetched_at.as_deref(), now, META_REFRESH) {
                    add(&mut details, id);
                }
                continue;
            }
            if let Some(m) = m
                && m.by_user()
            {
                if m.status == ArtStatus::Ok
                    && m.igdb_id.is_none()
                    && m.name
                        .as_deref()
                        .is_some_and(|n| !n.is_empty() && igdb_id::valid_slug(n))
                    && m.tries == 0
                {
                    plan.slugs.push(g.clone());
                }
                continue;
            }
            if m.is_some_and(|m| !wait_over(m.next_try.as_deref(), now)) {
                continue;
            }
            plan.search.push(g.clone());
            if g.steam_app_id.is_some() {
                plan.steam.push(g.clone());
            }
            if g.psn_concept_id.is_some() {
                plan.psn.push(g.clone());
            }
            if g.xbox_title_id.is_some() {
                plan.xbox.push(g.clone());
            }
        }
        plan.pinned_details = plan
            .pinned
            .iter()
            .map(|(id, _)| *id)
            .filter(|id| details.contains(id))
            .collect();
        plan.details = details
            .into_iter()
            .filter(|id| !plan.pinned_details.contains(id))
            .collect();
        plan
    }
}

/// `IgdbLimits`: one run's caps on requests, response bytes and time. `clock` gives milliseconds.
pub struct IgdbLimits {
    pub max_requests: i32,
    pub max_bytes: i64,
    pub max_ms: i64,
    clock: Box<dyn Fn() -> i64>,
    started: i64,
    requests: i32,
    bytes: i64,
}

impl IgdbLimits {
    /// The defaults are 30 requests, 300,000 bytes and 20 s.
    pub fn new(max_requests: i32, max_bytes: i64, max_ms: i64, clock: Box<dyn Fn() -> i64>) -> IgdbLimits {
        let started = clock();
        IgdbLimits {
            max_requests,
            max_bytes,
            max_ms,
            clock,
            started,
            requests: 0,
            bytes: 0,
        }
    }

    pub fn requests(&self) -> i32 {
        self.requests
    }

    pub fn bytes(&self) -> i64 {
        self.bytes
    }

    pub fn allows(&self) -> bool {
        self.requests < self.max_requests && self.bytes < self.max_bytes && (self.clock)() - self.started < self.max_ms
    }

    /// `room`: room for `n` more requests (a details batch needs two).
    pub fn room(&self, n: i32) -> bool {
        self.allows() && self.requests + n <= self.max_requests
    }

    pub fn spent(&mut self, response_bytes: i64) {
        self.requests += 1;
        self.bytes += response_bytes;
    }

    /// `bytesFor`: what is left under the run's cap (0.95 MB) when `rx_so_far` was already received, at most `own`
    /// (300 KB).
    pub fn bytes_for(rx_so_far: i64, run_cap: i64, own: i64) -> i64 {
        own.min(0_i64.max(run_cap - rx_so_far.max(0)))
    }
}

/// `IgdbWrite`: what to store after a run. `Meta.json` is the trimmed JSON (`{}` when IGDB has no such game).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum IgdbWrite {
    Match {
        key: GameKey,
        status: ArtStatus,
        igdb_id: Option<i64>,
        name: Option<String>,
        how: String,
        tries: i32,
        next_try: Option<String>,
        at: String,
    },
    Meta {
        igdb_id: i64,
        json: String,
        genres: Option<String>,
        released: Option<String>,
        at: String,
        cover_id: Option<String>,
    },
}

/// `IgdbOutcome`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbOutcome {
    pub writes: Vec<IgdbWrite>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
    pub block_until: Option<String>,
    pub notes: Vec<String>,
}

impl IgdbOutcome {
    pub fn matched(&self) -> usize {
        self.writes
            .iter()
            .filter(|w| {
                matches!(
                    w,
                    IgdbWrite::Match {
                        status: ArtStatus::Ok,
                        ..
                    }
                )
            })
            .count()
    }

    pub fn details(&self) -> usize {
        self.writes
            .iter()
            .filter(|w| matches!(w, IgdbWrite::Meta { json, .. } if json != "{}"))
            .count()
    }
}

/// `IgdbCreds`: the client id and secret (the Keystore secrets `igdb.clientid` and `igdb.secret`). Never printed.
#[derive(Clone)]
pub struct IgdbCreds {
    pub client_id: String,
    secret: String,
}

impl IgdbCreds {
    pub fn new(client_id: String, secret: String) -> IgdbCreds {
        IgdbCreds { client_id, secret }
    }

    /// The token request's body.
    pub fn body(&self) -> Vec<u8> {
        super::api::token_body(&self.client_id, &self.secret)
    }
}

impl std::fmt::Debug for IgdbCreds {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("IgdbCreds(...)")
    }
}

pub const KEYS_REJECTED: &str = "igdb keys rejected";
pub const GAP_MS: i64 = 300;
pub const BATCH: usize = 25;
pub const SEARCH_STEP: usize = 10;
/// The secret names of the stored token and its end (epoch seconds).
pub const TOKEN: &str = "igdb.token";
pub const TOKEN_EXPIRES: &str = "igdb.token.expires";
/// Seconds.
pub const KEY_BLOCK: i64 = 12 * HOUR;
pub const LIMIT_BLOCK_MIN: i64 = 15 * MINUTE;
/// The stored token is renewed a day before it expires.
pub const TOKEN_MARGIN: i64 = DAY;

/// The largest epoch second `java.time.Instant` holds.
const MAX_INSTANT: i64 = 31_556_889_864_403_199;

/// `storedToken`: the stored token (`secrets[TOKEN]`) if it is still good for a day (`secrets[TOKEN_EXPIRES]`). An end
/// beyond `Instant`'s range, which Kotlin throws on, is treated as no token.
pub fn stored_token<'a>(token: Option<&'a str>, expires: Option<&str>, now: Instant) -> Option<&'a str> {
    let t = token.filter(|t| !kt_is_blank(t))?;
    let exp = kt::to_long_or_null(kt_trim(expires?))?;
    if !(-MAX_INSTANT..=MAX_INSTANT).contains(&exp) {
        return None;
    }
    (Instant::of_epoch_second(exp - TOKEN_MARGIN) > now).then_some(t)
}

/// `parseToken`: `{"access_token", "expires_in", "token_type": "bearer"}` to the token and when it ends; `None` when it
/// is not that (or the end is beyond `Instant`'s range, which Kotlin throws on).
pub fn parse_token(body: &str, now: Instant) -> Option<(String, Instant)> {
    let o = match serde_json::from_str::<Value>(body) {
        Ok(Value::Object(o)) => o,
        _ => return None,
    };
    let t = o
        .opt_str("access_token")
        .filter(|t| !kt_is_blank(t) && !t.chars().any(is_kt_whitespace))?;
    let n = o.opt_number("expires_in").map(|n| n.long_value()).filter(|&n| n > 0)?;
    let type_ = o.opt_string_or("token_type", "bearer");
    if !crate::http::equals_ignore_case(&type_, "bearer") {
        return None;
    }
    let end = now.second.checked_add(n).filter(|&e| e <= MAX_INSTANT)?;
    Some((
        t.to_string(),
        Instant {
            second: end,
            nano: now.nano,
        },
    ))
}

/// The id-to-games map the run reads (`plan.pinned`), for callers that want a map.
pub fn pinned_map(plan: &IgdbPlan) -> HashMap<i64, &Vec<IgdbGameIn>> {
    plan.pinned.iter().map(|(i, g)| (*i, g)).collect()
}
