//! `IgdbRun`'s client, `run`, `search` and `ask` (WP16 R5c), over [`Http`] and R2d's planner, parsers and matching.
//! The token is read from the secrets (`igdb.token`, `igdb.token.expires`) or fetched from Twitch and stored there; a 401
//! renews it once.
use super::run::{
    BATCH, IgdbCreds, IgdbGameIn, IgdbLimits, IgdbOutcome, IgdbPlan, IgdbWrite, KEY_BLOCK, KEYS_REJECTED,
    LIMIT_BLOCK_MIN, SEARCH_STEP, TOKEN, TOKEN_EXPIRES, parse_token, planner, stored_token,
};
use super::{IgdbConfidence, api, discover, igdb_match, meta, parse, platforms};
use crate::art::ArtStatus;
use crate::art::sgdb::planner::backoff;
use crate::art::sgdb_run::{after, catalogue_title};
use crate::http::{Http, HttpRequest, HttpResult};
use crate::json::{JsonObject, OrgJson, utf16_len};
use crate::model::GameKey;
use crate::report::jvm_json::{self, J, Obj};
use crate::sources::Secrets;
use crate::zone::Instant;
use serde_json::Value;
use std::collections::HashSet;

/// `IgdbMeta.trim(...).toString()` as the JVM writes it: keys in `HashMap` order, in `trim`'s insertion order within a
/// bucket. The order matters: `Db.igdbPlan` counts a row as current only when its text starts with `{"v":<VERSION>,`.
pub fn meta_text(o: &JsonObject) -> String {
    const ORDER: [&str; 24] = [
        "v", "n", "s", "r", "rd", "g", "t", "m", "pp", "dev", "pub", "fr", "ar", "arc", "ur", "urc", "u", "wo", "ws",
        "ww", "yt", "sim", "dlc", "ttb",
    ];
    let mut obj = Obj::new();
    let mut keys: Vec<&str> = ORDER.iter().copied().filter(|k| o.contains_key(*k)).collect();
    keys.extend(o.keys().map(String::as_str).filter(|k| !ORDER.contains(k)));
    for k in keys {
        let v = &o[k];
        match (k, v) {
            ("ttb", Value::Object(t)) => {
                let mut inner = Obj::new();
                for tk in ["h", "n", "c", "k"] {
                    if let Some(x) = t.get(tk) {
                        inner.put(tk, J::V(x.clone()));
                    }
                }
                obj.put(k, inner);
            }
            _ => {
                obj.put(k, J::V(v.clone()));
            }
        }
    }
    jvm_json::write(&J::O(obj))
}

enum Reply {
    Body(String),
    NotFound,
    Server(i32),
    Bad(i32),
    Unauthorized,
    Limited(Option<i64>),
    Net(String),
}

/// `IgdbRun.Stop`: ends a run; `block_until` asks the phase to stay away (`Instant.toString()`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Stop {
    pub error: String,
    pub block_until: Option<String>,
}

/// `IgdbRun.Client`.
pub struct Client<'a> {
    http: &'a mut dyn Http,
    secrets: &'a mut dyn Secrets,
    creds: &'a IgdbCreds,
    now: Instant,
    pub limits: &'a mut IgdbLimits,
    token: Option<String>,
    renewed: bool,
    server_errors: i32,
}

impl<'a> Client<'a> {
    pub fn new(
        http: &'a mut dyn Http,
        secrets: &'a mut dyn Secrets,
        creds: &'a IgdbCreds,
        now: Instant,
        limits: &'a mut IgdbLimits,
    ) -> Client<'a> {
        Client {
            http,
            secrets,
            creds,
            now,
            limits,
            token: None,
            renewed: false,
            server_errors: 0,
        }
    }

    fn stop_for(&mut self, r: &Reply) -> Option<Stop> {
        match r {
            Reply::Limited(s) => Some(Stop {
                error: "igdb rate limited (429)".into(),
                block_until: Some(after(self.now, LIMIT_BLOCK_MIN.max(s.unwrap_or(0)))),
            }),
            Reply::Net(what) => Some(Stop {
                error: format!("igdb network error ({what})"),
                block_until: None,
            }),
            Reply::Server(status) => {
                self.server_errors += 1;
                (self.server_errors >= 2).then(|| Stop {
                    error: format!("igdb server error (HTTP {status})"),
                    block_until: None,
                })
            }
            _ => None,
        }
    }

    fn rejected(&self) -> Stop {
        Stop {
            error: KEYS_REJECTED.into(),
            block_until: Some(after(self.now, KEY_BLOCK)),
        }
    }

    fn send(&mut self, req: &HttpRequest) -> Reply {
        match self.http.request(req) {
            HttpResult::Ok { body, .. } => {
                self.limits.spent(utf16_len(&body) as i64);
                self.server_errors = 0;
                Reply::Body(body)
            }
            HttpResult::RateLimited { retry_after_seconds } => {
                self.limits.spent(0);
                Reply::Limited(retry_after_seconds)
            }
            HttpResult::NetworkError { what } => {
                self.limits.spent(0);
                Reply::Net(what)
            }
            HttpResult::Failure { status, body, .. } => {
                self.limits.spent(utf16_len(&body) as i64);
                match status {
                    401 => Reply::Unauthorized,
                    404 => Reply::NotFound,
                    s if s >= 500 => Reply::Server(s),
                    s => Reply::Bad(s),
                }
            }
        }
    }

    /// Asks Twitch for a token and stores it. A refused request (400/401/403) ends the run.
    fn fetch_token(&mut self) -> Result<String, Stop> {
        let req = HttpRequest {
            method: "POST".into(),
            headers: vec![
                ("Content-Type".into(), "application/x-www-form-urlencoded".into()),
                ("Accept".into(), "application/json".into()),
            ],
            body: Some(self.creds.body()),
            timeout_ms: Some(8_000),
            ..HttpRequest::get(api::TOKEN_URL)
        };
        let r = match self.http.request(&req) {
            HttpResult::Ok { body, .. } => {
                self.limits.spent(utf16_len(&body) as i64);
                Reply::Body(body)
            }
            HttpResult::RateLimited { retry_after_seconds } => {
                self.limits.spent(0);
                Reply::Limited(retry_after_seconds)
            }
            HttpResult::NetworkError { what } => {
                self.limits.spent(0);
                Reply::Net(what)
            }
            HttpResult::Failure { status, body, .. } => {
                self.limits.spent(utf16_len(&body) as i64);
                match status {
                    400 | 401 | 403 => Reply::Unauthorized,
                    s if s >= 500 => Reply::Server(s),
                    s => Reply::Bad(s),
                }
            }
        };
        if matches!(r, Reply::Unauthorized) {
            return Err(self.rejected());
        }
        if let Some(s) = self.stop_for(&r) {
            return Err(s);
        }
        let parsed = match &r {
            Reply::Body(text) => parse_token(text, self.now),
            _ => None,
        };
        let Some((token, end)) = parsed else {
            return Err(Stop {
                error: "igdb token request failed".into(),
                block_until: None,
            });
        };
        self.secrets.put(TOKEN, &token);
        self.secrets.put(TOKEN_EXPIRES, &end.second.to_string());
        Ok(token)
    }

    /// One API query (`POST /v4/<endpoint>`), 300 ms apart.
    fn api(&mut self, endpoint: &str, query: &str) -> Result<Reply, Stop> {
        if self.token.is_none() {
            let stored = {
                let t = self.secrets.get(TOKEN);
                let e = self.secrets.get(TOKEN_EXPIRES);
                stored_token(t.as_deref(), e.as_deref(), self.now).map(str::to_string)
            };
            self.token = Some(match stored {
                Some(t) => t,
                None => {
                    let t = self.fetch_token()?;
                    self.renewed = true;
                    t
                }
            });
        }
        let go = |c: &mut Client| {
            let req = HttpRequest {
                method: "POST".into(),
                headers: vec![
                    ("Client-ID".into(), c.creds.client_id.clone()),
                    (
                        "Authorization".into(),
                        format!("Bearer {}", c.token.as_deref().unwrap_or("")),
                    ),
                    ("Accept".into(), "application/json".into()),
                    ("Content-Type".into(), "text/plain".into()),
                ],
                body: Some(query.as_bytes().to_vec()),
                min_spacing_ms: super::run::GAP_MS,
                timeout_ms: Some(8_000),
                ..HttpRequest::get(api::endpoint(endpoint))
            };
            c.send(&req)
        };
        let mut r = go(self);
        if matches!(r, Reply::Unauthorized) {
            if self.renewed {
                return Err(self.rejected());
            }
            self.renewed = true;
            self.token = Some(self.fetch_token()?);
            r = go(self);
            if matches!(r, Reply::Unauthorized) {
                return Err(self.rejected());
            }
        }
        if let Some(s) = self.stop_for(&r) {
            return Err(s);
        }
        Ok(r)
    }

    /// The answer's text when it was a 2xx.
    pub fn text(&mut self, endpoint: &str, query: &str) -> Result<Option<String>, Stop> {
        Ok(match self.api(endpoint, query)? {
            Reply::Body(t) => Some(t),
            _ => None,
        })
    }
}

/// `IgdbRun.SearchResult`: the answer (`None` when the request failed) and the pause it asks for.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SearchResult<T> {
    pub games: Option<T>,
    pub block_until: Option<String>,
}

/// `IgdbRun.ask`: one request the person asked for, with default limits.
#[allow(clippy::too_many_arguments)]
pub fn ask<T>(
    http: &mut dyn Http,
    secrets: &mut dyn Secrets,
    creds: &IgdbCreds,
    now: Instant,
    endpoint: &str,
    query: &str,
    clock: Box<dyn Fn() -> i64>,
    parse: impl FnOnce(&str) -> Option<T>,
) -> SearchResult<T> {
    let mut limits = IgdbLimits::new(30, 300_000, 20_000, clock);
    let mut client = Client::new(http, secrets, creds, now, &mut limits);
    match client.text(endpoint, query) {
        Ok(body) => SearchResult {
            games: body.as_deref().and_then(parse),
            block_until: None,
        },
        Err(stop) => SearchResult {
            games: None,
            block_until: stop.block_until,
        },
    }
}

/// What Discover's refresh asks through during a run (`discover { endpoint, query -> … }`).
pub struct DiscoverAsk<'c, 'a> {
    client: &'c mut Client<'a>,
    notes: &'c mut Vec<String>,
    stop: Option<Stop>,
}

impl DiscoverAsk<'_, '_> {
    fn can(&self) -> bool {
        self.client.limits.room(3)
            && self.client.limits.max_bytes - self.client.limits.bytes() >= discover::RESERVE_BYTES
    }

    /// One request; `None` when it failed, the budget is gone or the run stopped.
    pub fn ask(&mut self, endpoint: &str, query: &str) -> Option<String> {
        if self.stop.is_some() || !self.can() {
            return None;
        }
        match self.client.api(endpoint, query) {
            Ok(Reply::Body(t)) => Some(t),
            Ok(Reply::Bad(status)) => {
                self.notes.push(format!("Discover {endpoint} HTTP {status}"));
                None
            }
            Ok(_) => None,
            Err(s) => {
                self.stop = Some(s);
                None
            }
        }
    }

    /// A request ended the run (Kotlin's `Stop` thrown out of the refresh): nothing more may be stored.
    pub fn stopped(&self) -> bool {
        self.stop.is_some()
    }
}

/// The Discover step of a run: `Err` is a failure's Java class name (noted, library writes kept).
pub type DiscoverStep<'f> = &'f mut dyn FnMut(&mut DiscoverAsk) -> Result<(), String>;

/// `IgdbRun.run`: pinned details, slug pins, the external-id batches (Steam, PlayStation, 360, Android), then rounds of
/// one details batch and up to [`SEARCH_STEP`] name searches until a cap is reached, then Discover's refresh when room
/// is left.
#[allow(clippy::too_many_arguments)]
pub fn run(
    http: &mut dyn Http,
    secrets: &mut dyn Secrets,
    creds: &IgdbCreds,
    plan: &IgdbPlan,
    now: Instant,
    limits: &mut IgdbLimits,
    batch: usize,
    discover: Option<DiscoverStep>,
) -> IgdbOutcome {
    let mut st = RunState {
        writes: Vec::new(),
        notes: Vec::new(),
        at: now.iso(),
        now,
        resolved: HashSet::new(),
        fresh: Vec::new(),
        done: HashSet::new(),
    };
    let mut client = Client::new(http, secrets, creds, now, limits);
    let result = st.go(&mut client, plan, batch, discover);
    let (error, block_until) = match result {
        Ok(()) => (None, None),
        Err(s) => (Some(s.error), s.block_until),
    };
    IgdbOutcome {
        writes: st.writes,
        requests: client.limits.requests(),
        bytes: client.limits.bytes(),
        error,
        block_until,
        notes: st.notes,
    }
}

/// `IgdbRun.run` with the default batch and no Discover step.
pub fn run_plain(
    http: &mut dyn Http,
    secrets: &mut dyn Secrets,
    creds: &IgdbCreds,
    plan: &IgdbPlan,
    now: Instant,
    limits: &mut IgdbLimits,
) -> IgdbOutcome {
    run(http, secrets, creds, plan, now, limits, BATCH, None)
}

struct RunState {
    writes: Vec<IgdbWrite>,
    notes: Vec<String>,
    at: String,
    now: Instant,
    resolved: HashSet<GameKey>,
    fresh: Vec<i64>,
    done: HashSet<i64>,
}

impl RunState {
    fn failed(&mut self, g: &IgdbGameIn) {
        let tries = g.match_.as_ref().map_or(0, |m| m.tries) + 1;
        self.writes.push(IgdbWrite::Match {
            key: g.key.clone(),
            status: ArtStatus::Failed,
            igdb_id: None,
            name: None,
            how: "failed".into(),
            tries,
            next_try: Some(after(self.now, backoff(tries))),
            at: self.at.clone(),
        });
    }

    fn matched(&mut self, g: &IgdbGameIn, id: i64, name: Option<String>, how: &str) {
        self.writes.push(IgdbWrite::Match {
            key: g.key.clone(),
            status: ArtStatus::Ok,
            igdb_id: Some(id),
            name,
            how: how.into(),
            tries: 0,
            next_try: None,
            at: self.at.clone(),
        });
        self.resolved.insert(g.key.clone());
        if !self.done.contains(&id) && !self.fresh.contains(&id) {
            self.fresh.push(id);
        }
    }

    fn details(&mut self, c: &mut Client, plan: &IgdbPlan, ids: &[i64]) -> Result<(), Stop> {
        self.done.extend(ids.iter().copied());
        let list = c.text("games", &api::games(ids))?.as_deref().and_then(parse::games);
        let Some(list) = list else {
            self.notes.push("details answer not understood".into());
            return Ok(());
        };
        let ttb = if !list.is_empty() && c.limits.allows() {
            let ids: Vec<i64> = list.iter().map(|g| g.opt_long("id")).collect();
            c.text("game_time_to_beats", &api::time_to_beat(&ids))?
                .as_deref()
                .and_then(parse::time_to_beat)
                .unwrap_or_default()
        } else {
            Default::default()
        };
        let mut got = HashSet::new();
        for g in &list {
            let id = g.opt_long("id");
            got.insert(id);
            let json = meta::trim(g, ttb.get(&id));
            self.writes.push(IgdbWrite::Meta {
                igdb_id: id,
                json: meta_text(&json),
                genres: meta::genres_column(&json),
                released: meta::released_column(&json),
                at: self.at.clone(),
                cover_id: meta::cover_id(g),
            });
        }
        for &id in ids {
            if got.contains(&id) {
                continue;
            }
            self.writes.push(IgdbWrite::Meta {
                igdb_id: id,
                json: "{}".into(),
                genres: None,
                released: None,
                at: self.at.clone(),
                cover_id: None,
            });
            for g in plan.pinned_to(id).into_iter().flatten() {
                self.writes.push(IgdbWrite::Match {
                    key: g.key.clone(),
                    status: ArtStatus::Failed,
                    igdb_id: Some(id),
                    name: g.match_.as_ref().and_then(|m| m.name.clone()),
                    how: "user".into(),
                    tries: g.match_.as_ref().map_or(0, |m| m.tries) + 1,
                    next_try: None,
                    at: self.at.clone(),
                });
            }
        }
        Ok(())
    }

    fn queue(&self, plan: &IgdbPlan) -> Vec<i64> {
        let mut out = Vec::new();
        for id in self.fresh.iter().chain(plan.details.iter()) {
            if !self.done.contains(id) && !out.contains(id) {
                out.push(*id);
            }
        }
        out
    }

    fn external(
        &mut self,
        c: &mut Client,
        label: &str,
        games: &[&IgdbGameIn],
        uid: &dyn Fn(&IgdbGameIn) -> Option<String>,
        query: &dyn Fn(&[&IgdbGameIn]) -> String,
    ) -> Result<(), Stop> {
        let todo: Vec<&IgdbGameIn> = games
            .iter()
            .copied()
            .filter(|g| !self.resolved.contains(&g.key))
            .collect();
        for chunk in todo.chunks(planner::EXT_BATCH) {
            if !c.limits.allows() {
                self.notes.push("budget reached".into());
                return Ok(());
            }
            let rows = c
                .text("external_games", &query(chunk))?
                .as_deref()
                .and_then(parse::external);
            let Some(rows) = rows else {
                self.notes.push(format!("{label} answer not understood"));
                continue;
            };
            for g in chunk {
                let u = uid(g);
                let mine: Vec<_> = rows.iter().filter(|r| Some(&r.uid) == u.as_ref()).cloned().collect();
                if let Some(hit) = igdb_match::single(&mine) {
                    let (id, name) = (hit.game_id, hit.name.clone());
                    self.matched(g, id, name, label);
                }
            }
        }
        Ok(())
    }

    fn refs(v: &[IgdbGameIn]) -> Vec<&IgdbGameIn> {
        v.iter().collect()
    }

    fn go(
        &mut self,
        c: &mut Client,
        plan: &IgdbPlan,
        batch: usize,
        discover: Option<DiscoverStep>,
    ) -> Result<(), Stop> {
        loop {
            let ids: Vec<i64> = plan
                .pinned_details
                .iter()
                .copied()
                .filter(|i| !self.done.contains(i))
                .take(batch)
                .collect();
            if ids.is_empty() || !c.limits.room(2) {
                break;
            }
            self.details(c, plan, &ids)?;
        }
        for g in &plan.slugs {
            if !c.limits.allows() {
                self.notes.push("budget reached".into());
                break;
            }
            let slug = g.match_.as_ref().and_then(|m| m.name.clone()).unwrap_or_default();
            let r = c.api("games", &api::slug(&slug))?;
            let hit = match &r {
                Reply::Body(t) => parse::slug(t),
                _ => None,
            };
            if let Some((id, name)) = hit {
                self.writes.push(IgdbWrite::Match {
                    key: g.key.clone(),
                    status: ArtStatus::Ok,
                    igdb_id: Some(id),
                    name,
                    how: "user".into(),
                    tries: 0,
                    next_try: None,
                    at: self.at.clone(),
                });
                self.resolved.insert(g.key.clone());
                if !self.done.contains(&id) {
                    self.fresh.insert(0, id);
                }
            } else if matches!(r, Reply::Body(_) | Reply::NotFound) {
                self.writes.push(IgdbWrite::Match {
                    key: g.key.clone(),
                    status: ArtStatus::Failed,
                    igdb_id: None,
                    name: Some(slug),
                    how: "user".into(),
                    tries: 1,
                    next_try: None,
                    at: self.at.clone(),
                });
            }
        }
        self.external(
            c,
            "steam",
            &Self::refs(&plan.steam),
            &|g| g.steam_app_id.clone(),
            &|gs| {
                api::steam(
                    &gs.iter()
                        .map(|g| g.steam_app_id.clone().unwrap_or_default())
                        .collect::<Vec<_>>(),
                )
            },
        )?;
        self.external(
            c,
            "psn",
            &Self::refs(&plan.psn),
            &|g| g.psn_concept_id.map(|i| i.to_string()),
            &|gs| api::psn(&gs.iter().map(|g| g.psn_concept_id.unwrap_or(0)).collect::<Vec<_>>()),
        )?;
        self.external(
            c,
            "xbox",
            &Self::refs(&plan.xbox),
            &|g| g.xbox_title_id.map(api::x360_uid),
            &|gs| api::xbox(&gs.iter().map(|g| g.xbox_title_id.unwrap_or(0)).collect::<Vec<_>>()),
        )?;
        let android: Vec<&IgdbGameIn> = plan.search.iter().filter(|g| g.key.source == "android").collect();
        self.external(c, "android", &android, &|g| Some(g.key.source_game_id.clone()), &|gs| {
            api::android(&gs.iter().map(|g| g.key.source_game_id.clone()).collect::<Vec<_>>())
        })?;
        let searches: Vec<&IgdbGameIn> = plan.search.iter().filter(|g| !self.resolved.contains(&g.key)).collect();
        let mut next = 0;
        while c.limits.allows() {
            let did = if c.limits.room(2) {
                let ids: Vec<i64> = self.queue(plan).into_iter().take(batch).collect();
                if ids.is_empty() {
                    false
                } else {
                    self.details(c, plan, &ids)?;
                    true
                }
            } else {
                false
            };
            let mut n = 0;
            while n < SEARCH_STEP && next < searches.len() && c.limits.allows() {
                let g = searches[next];
                next += 1;
                if self.resolved.contains(&g.key) {
                    continue;
                }
                n += 1;
                let title = catalogue_title(&g.key, &g.name);
                let list = c
                    .text("games", &api::search(&title, false, false))?
                    .as_deref()
                    .and_then(parse::search);
                let Some(list) = list else {
                    self.failed(g);
                    continue;
                };
                let candidates: Vec<_> = if g.key.source == "android" {
                    list.into_iter()
                        .filter(|x| x.platforms.contains(&platforms::ANDROID))
                        .collect()
                } else {
                    list
                };
                let ids = platforms::ids_for(g.platforms.iter().map(String::as_str));
                let m = igdb_match::choose(&title, g.year, &ids, &candidates);
                let how = m.confidence.name().to_lowercase();
                match (m.confidence, m.game) {
                    (IgdbConfidence::Exact | IgdbConfidence::Near, Some(game)) => {
                        self.matched(g, game.id, Some(game.name), &how)
                    }
                    _ => self.writes.push(IgdbWrite::Match {
                        key: g.key.clone(),
                        status: ArtStatus::None,
                        igdb_id: None,
                        name: None,
                        how,
                        tries: 0,
                        next_try: Some(after(self.now, planner::NONE_RETRY)),
                        at: self.at.clone(),
                    }),
                }
            }
            if !did && n == 0 {
                break;
            }
        }
        let can_discover =
            |c: &Client| c.limits.room(3) && c.limits.max_bytes - c.limits.bytes() >= discover::RESERVE_BYTES;
        if let Some(step) = discover
            && can_discover(c)
        {
            let mut a = DiscoverAsk {
                client: c,
                notes: &mut self.notes,
                stop: None,
            };
            let r = step(&mut a);
            if let Some(s) = a.stop.take() {
                return Err(s);
            }
            if let Err(class) = r {
                self.notes.push(format!("Discover: {class}"));
            }
        }
        if !c.limits.allows() && (!self.queue(plan).is_empty() || next < searches.len()) {
            self.notes.push("budget reached".into());
        }
        Ok(())
    }
}
