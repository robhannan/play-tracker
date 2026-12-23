//! The achievement fetch loops (WP16 R5c): `SteamAch.run`, `SteamItems.run`/`runIcons`/`runRarity`, `PsnAch.run` with
//! its `HttpApi`, `PsnItems.run`, `PsnItemsAuth.fetch`/`blockedReason` and `XboxDates.run`. Each wraps R2c's planners and
//! parsers over [`Http`]; the requests (address, headers, timeouts), the spacing (`sleep`), the limits, the state they
//! keep and the error texts are the Kotlin ones. `sleep` is the caller's (`Thread.sleep` in production).
use super::items::{self, AchItem, ItemCand, ItemResult};
use super::psn::{self, TrophyPage, TrophyTitle};
use super::row::{self, AchLimits, AchRow};
use super::xbox_dates::{self, DateRow, XItem};
use super::{items_psn, steam, story};
use crate::http::{Http, HttpRequest, HttpResult, url_encode};
use crate::json::{JsonObject, OrgJson, utf16_len};
use crate::report::jvm_json::string_hash;
use crate::sources::Secrets;
use crate::sources::psn::{self as psn_source, PsnTitle};
use crate::sources::psn_token;
use crate::sources::xbox::XboxTitle;
use crate::text::cmp_utf16;
use crate::zone::{Instant, Zone};
use serde_json::{Value, json};
use std::cmp::Ordering;
use std::collections::{HashMap, HashSet, VecDeque};

/// `AchOutcome`: what one provider's run produced. `error` is a safe message (no keys, no URLs); partial work is kept.
#[derive(Clone, Debug, PartialEq)]
pub struct AchOutcome {
    pub rows: Vec<AchRow>,
    pub state: Option<JsonObject>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
    pub notes: Vec<String>,
    /// Steam only: the items of the games this run fetched (the same answer as the summary).
    pub items: Vec<AchItem>,
}

/// `ItemsOutcome`.
#[derive(Clone, Debug, PartialEq)]
pub struct ItemsOutcome {
    pub items: Vec<AchItem>,
    pub results: Vec<ItemResult>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
    pub notes: Vec<String>,
}

/// `body.length`: UTF-16 units, as Kotlin counts a response.
fn len(body: &str) -> i32 {
    utf16_len(body) as i32
}

fn plus(now: Instant, seconds: i64) -> Instant {
    Instant {
        second: now.second + seconds,
        nano: now.nano,
    }
}

fn nanos(i: Instant) -> i128 {
    i128::from(i.second) * 1_000_000_000 + i128::from(i.nano)
}

fn ts(s: Option<&str>) -> Option<Instant> {
    s.filter(|s| !s.is_empty()).and_then(Instant::parse)
}

/// The order a `java.util.HashSet`/`HashMap` of these strings iterates (keys in insertion order): by bucket of the spread
/// `String.hashCode` in the table a `new HashMap()` grows to, ties in insertion order.
pub fn jvm_hash_order(keys: Vec<String>) -> Vec<String> {
    let mut cap = 16usize;
    while keys.len() > cap * 3 / 4 {
        cap *= 2;
    }
    let mut v: Vec<(u32, usize, String)> = keys
        .into_iter()
        .enumerate()
        .map(|(i, k)| {
            let h = string_hash(&k) as u32;
            ((h ^ (h >> 16)) & (cap as u32 - 1), i, k)
        })
        .collect();
    v.sort_by_key(|(b, i, _)| (*b, *i));
    v.into_iter().map(|(_, _, k)| k).collect()
}

/// `optJSONObject(k) ?: JSONObject().also { put(k, it) }`, taken out of `o` (the caller puts it back).
fn take_object(o: &mut JsonObject, k: &str) -> JsonObject {
    match o.remove(k) {
        Some(Value::Object(m)) => m,
        _ => JsonObject::new(),
    }
}

// ---- Steam ----

enum SteamReply {
    Got(steam::Reply),
    Stop(String),
}

/// `SteamAch.run`: the games of `steam::plan` (at most `limits.max_requests`), one `GetPlayerAchievements` each, 250 ms
/// apart. State `{"g": {"<appid>": {"s", "m", "lp", "t", "r"?, "f"?}}}`.
#[allow(clippy::too_many_arguments)]
pub fn steam_ach(
    http: &mut dyn Http,
    key: &str,
    steam_id: &str,
    play_state: Option<&JsonObject>,
    state: Option<&JsonObject>,
    limits: &mut AchLimits,
    now: Instant,
    sleep: &mut dyn FnMut(u64),
) -> AchOutcome {
    let picks = steam::plan(play_state, state, limits.max_requests.max(0) as usize);
    let mut next = state.cloned().unwrap_or_default();
    let mut g = take_object(&mut next, "g");
    let mut play: HashMap<i64, steam::Play> = HashMap::new();
    for p in steam::plays(play_state) {
        play.insert(p.appid, p);
    }
    let mut rows = Vec::new();
    let mut items = Vec::new();
    let mut error = None;
    let mut notes = Vec::new();
    for id in picks {
        if !limits.allows() {
            notes.push("budget reached".to_string());
            break;
        }
        let Some(p) = play.get(&id) else { continue };
        if limits.requests() > 0 {
            sleep(steam::GAP_MS);
        }
        let res = http.request(&HttpRequest {
            timeout_ms: Some(8_000),
            ..HttpRequest::get(steam::player_url(key, steam_id, id))
        });
        let k = id.to_string();
        let old = g.opt_object(&k).cloned();
        let dirty = old
            .as_ref()
            .is_some_and(|o| o.opt_int_or("m", -1) != p.minutes || o.opt_long_or("lp", -1) != p.lp);
        let reply = match &res {
            HttpResult::Ok { status, body, .. } => {
                limits.spent(len(body));
                SteamReply::Got(steam::parse(*status, body, Some(&k), &now.iso()))
            }
            HttpResult::Failure { status, body, .. } => {
                limits.spent(len(body));
                SteamReply::Got(steam::parse(*status, body, None, ""))
            }
            HttpResult::RateLimited { .. } => {
                limits.spent(0);
                SteamReply::Stop("steam achievements rate limited (429)".into())
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                SteamReply::Stop(format!("steam achievements network error ({what})"))
            }
        };
        let r = match reply {
            SteamReply::Stop(why) => {
                error = Some(why);
                break;
            }
            SteamReply::Got(r) => r,
        };
        let at = now.iso();
        let entry = |s: &str| {
            let mut e = JsonObject::new();
            e.insert("s".into(), json!(s));
            e.insert("m".into(), json!(p.minutes));
            e.insert("lp".into(), json!(p.lp));
            e.insert("t".into(), json!(now.second));
            if dirty && s != "err" {
                e.insert("r".into(), json!(1));
            }
            e
        };
        match r {
            steam::Reply::Ok {
                earned,
                total,
                last_unlock,
                items: got,
            } => {
                g.insert(k.clone(), Value::Object(entry("ok")));
                rows.push(AchRow {
                    last_unlock: last_unlock.map(|t| Instant::of_epoch_second(t).iso()),
                    fetched_at: at,
                    ..AchRow::new(steam::SOURCE, &k, earned, Some(total))
                });
                items.extend(got);
            }
            steam::Reply::NoStats => {
                g.insert(k.clone(), Value::Object(entry("none")));
                rows.push(AchRow {
                    fetched_at: at,
                    status: row::NONE.into(),
                    ..AchRow::new(steam::SOURCE, &k, 0, Some(0))
                });
            }
            steam::Reply::Private => {
                error = Some("steam achievements: profile game details are private".into());
                break;
            }
            steam::Reply::Failed(status) => {
                let f = old.as_ref().map_or(0, |o| o.opt_int_or("f", 0)) + 1;
                let mut e = entry("err");
                e.insert("f".into(), json!(f));
                g.insert(k.clone(), Value::Object(e));
                notes.push(format!("HTTP {status} for one game"));
            }
        }
    }
    next.insert("g".into(), Value::Object(g));
    AchOutcome {
        rows,
        state: Some(next),
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
        notes,
        items,
    }
}

/// `SteamItems.run`: the player's achievements with names and descriptions for `picks`, inside the shared Steam limits.
#[allow(clippy::too_many_arguments)]
pub fn steam_items(
    http: &mut dyn Http,
    key: &str,
    steam_id: &str,
    picks: &[ItemCand],
    limits: &mut AchLimits,
    now: Instant,
    sleep: &mut dyn FnMut(u64),
) -> ItemsOutcome {
    let (mut out, mut results, mut notes) = (Vec::new(), Vec::new(), Vec::new());
    let mut error = None;
    for c in picks {
        if !limits.allows() {
            notes.push("budget reached".to_string());
            break;
        }
        let Some(app_id) = super::to_long(&c.id) else { continue };
        if limits.requests() > 0 {
            sleep(steam::GAP_MS);
        }
        let res = http.request(&HttpRequest {
            timeout_ms: Some(8_000),
            ..HttpRequest::get(steam::player_url(key, steam_id, app_id))
        });
        let reply = match &res {
            HttpResult::Ok { status, body, .. } | HttpResult::Failure { status, body, .. } => {
                limits.spent(len(body));
                steam::parse(*status, body, Some(&c.id), &now.iso())
            }
            HttpResult::RateLimited { .. } => {
                limits.spent(0);
                error = Some("steam items rate limited (429)".to_string());
                break;
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                error = Some(format!("steam items network error ({what})"));
                break;
            }
        };
        match reply {
            steam::Reply::Ok { items: got, .. } => {
                let cand = story::has_candidate(&got);
                out.extend(got);
                results.push(result(c, "ok", cand));
            }
            steam::Reply::NoStats => results.push(result(c, "none", false)),
            steam::Reply::Private => {
                error = Some("steam items: profile game details are private".into());
                break;
            }
            steam::Reply::Failed(status) => {
                results.push(result(c, "err", false));
                notes.push(format!("HTTP {status} for one game"));
            }
        }
    }
    ItemsOutcome {
        items: out,
        results,
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
        notes,
    }
}

pub fn result(c: &ItemCand, status: &str, story_candidate: bool) -> ItemResult {
    ItemResult {
        cand: c.clone(),
        status: status.into(),
        story_candidate,
    }
}

/// `SteamItems.IconOutcome`: appid to (apiname to icons); a game that answered with none has an empty list.
#[derive(Clone, Debug, PartialEq)]
pub struct IconOutcome {
    pub by_app: Vec<(String, Vec<(String, items::SchemaIcon)>)>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
}

/// `LinkedHashMap.put`: a repeated key keeps its place and takes the new value.
fn put<K: PartialEq, V>(m: &mut Vec<(K, V)>, k: K, v: V) {
    match m.iter_mut().find(|(x, _)| *x == k) {
        Some(e) => e.1 = v,
        None => m.push((k, v)),
    }
}

/// `SteamItems.runIcons`: one schema request per game, counted in the shared Steam limits.
pub fn steam_icons(
    http: &mut dyn Http,
    key: &str,
    app_ids: &[String],
    limits: &mut AchLimits,
    sleep: &mut dyn FnMut(u64),
) -> IconOutcome {
    let mut out = Vec::new();
    let mut error = None;
    for id in app_ids {
        if !limits.allows() {
            break;
        }
        if limits.requests() > 0 {
            sleep(steam::GAP_MS);
        }
        match http.request(&HttpRequest {
            timeout_ms: Some(8_000),
            ..HttpRequest::get(items::schema_url(key, id))
        }) {
            HttpResult::Ok { body, .. } => {
                limits.spent(len(&body));
                put(&mut out, id.clone(), items::parse_schema(&body, id));
            }
            HttpResult::Failure { status, body, .. } => {
                limits.spent(len(&body));
                if (400..=499).contains(&status) {
                    put(&mut out, id.clone(), Vec::new());
                }
            }
            HttpResult::RateLimited { .. } => {
                limits.spent(0);
                error = Some("steam icons rate limited (429)".to_string());
                break;
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                error = Some(format!("steam icons network error ({what})"));
                break;
            }
        }
    }
    IconOutcome {
        by_app: out,
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
    }
}

/// `SteamItems.RarityOutcome`: appid to (apiname to percent); a game that answered with nothing has an empty list.
#[derive(Clone, Debug, PartialEq)]
pub struct RarityOutcome {
    pub by_app: Vec<(String, Vec<(String, f64)>)>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
}

/// `SteamItems.runRarity`: the global percentages (no key, one request each).
pub fn steam_rarity(
    http: &mut dyn Http,
    app_ids: &[String],
    limits: &mut AchLimits,
    sleep: &mut dyn FnMut(u64),
) -> RarityOutcome {
    let mut out = Vec::new();
    let mut error = None;
    for id in app_ids {
        if !limits.allows() {
            break;
        }
        if limits.requests() > 0 {
            sleep(steam::GAP_MS);
        }
        match http.request(&HttpRequest {
            timeout_ms: Some(8_000),
            ..HttpRequest::get(items::percentages_url(id))
        }) {
            HttpResult::Ok { body, .. } => {
                limits.spent(len(&body));
                put(&mut out, id.clone(), items::parse_percentages(&body));
            }
            HttpResult::Failure { status, body, .. } => {
                limits.spent(len(&body));
                if (400..=499).contains(&status) {
                    put(&mut out, id.clone(), Vec::new());
                }
            }
            HttpResult::RateLimited { .. } => {
                limits.spent(0);
                error = Some("steam rarity rate limited (429)".to_string());
                break;
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                error = Some(format!("steam rarity network error ({what})"));
                break;
            }
        }
    }
    RarityOutcome {
        by_app: out,
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
    }
}

// ---- PlayStation trophy summaries ----

/// `PsnAch.Reply`.
#[derive(Clone, Debug, PartialEq)]
pub enum PsnReply<T> {
    Ok(T, i32),
    NotFound,
    /// Stop the run; `rejected`: Sony refused the token or scope (401/403), so back off.
    Stop(String, bool),
}

/// `PsnAch.Api`: the trophy list and the title-to-set mapping.
pub trait PsnApi {
    fn list(&mut self, offset: i32, limit: i32) -> PsnReply<TrophyPage>;
    fn mapping(&mut self, ids: &[String]) -> PsnReply<Vec<(String, Vec<TrophyTitle>)>>;
}

/// `PsnAch.HttpApi`: the two GETs over [`Http`], every call after the first [`psn::GAP_MS`] after the last.
pub struct PsnHttpApi<'a> {
    pub http: &'a mut dyn Http,
    pub access: &'a str,
    pub sleep: &'a mut dyn FnMut(u64),
    calls: i32,
}

impl<'a> PsnHttpApi<'a> {
    pub fn new(http: &'a mut dyn Http, access: &'a str, sleep: &'a mut dyn FnMut(u64)) -> Self {
        PsnHttpApi {
            http,
            access,
            sleep,
            calls: 0,
        }
    }

    fn get<T>(&mut self, path: &str, parse: impl FnOnce(&str) -> Result<T, String>) -> PsnReply<T> {
        if self.calls > 0 {
            (self.sleep)(psn::GAP_MS);
        }
        self.calls += 1;
        let req = HttpRequest {
            headers: vec![
                ("Authorization".into(), format!("Bearer {}", self.access)),
                ("Content-Type".into(), "application/json".into()),
            ],
            timeout_ms: Some(10_000),
            ..HttpRequest::get(format!("{}{path}", psn::BASE))
        };
        match self.http.request(&req) {
            HttpResult::Ok { body, .. } => match parse(&body) {
                Ok(v) => PsnReply::Ok(v, len(&body)),
                Err(_) => PsnReply::Stop("psn trophies response not understood".into(), false),
            },
            HttpResult::Failure { status, .. } => match status {
                404 => PsnReply::NotFound,
                401 | 403 => PsnReply::Stop(format!("psn trophies rejected (HTTP {status})"), true),
                _ => PsnReply::Stop(format!("psn trophies HTTP {status}"), false),
            },
            HttpResult::RateLimited { .. } => PsnReply::Stop("psn trophies rate limited (429)".into(), false),
            HttpResult::NetworkError { what } => PsnReply::Stop(format!("psn trophies network error ({what})"), false),
        }
    }
}

impl PsnApi for PsnHttpApi<'_> {
    fn list(&mut self, offset: i32, limit: i32) -> PsnReply<TrophyPage> {
        self.get(&format!("/trophyTitles?limit={limit}&offset={offset}"), psn::parse_page)
    }
    fn mapping(&mut self, ids: &[String]) -> PsnReply<Vec<(String, Vec<TrophyTitle>)>> {
        let ids: Vec<String> = ids.iter().map(|i| url_encode(i)).collect();
        self.get(
            &format!("/titles/trophyTitles?npTitleIds={}", ids.join(",")),
            psn::parse_mapping,
        )
    }
}

/// The whole list again after this long.
pub const PSN_FULL_EVERY_S: i64 = 7 * 86_400;
/// After Sony refuses the trophy endpoints, leave them alone this long.
pub const PSN_BACKOFF_S: i64 = 12 * 3600;
/// After the seeding, only titles played within this long are looked up.
pub const PSN_RECENT_S: i64 = 24 * 3600;

fn strings(v: Option<&Vec<Value>>) -> Vec<String> {
    v.map(|a| a.iter().map(super::value_text).collect()).unwrap_or_default()
}

/// The PSN state's maps and lists during [`psn_ach`].
struct PsnRun<'a> {
    tm: JsonObject,
    lu: JsonObject,
    sm: JsonObject,
    rows: Vec<(String, AchRow)>,
    now: Instant,
    by_id: &'a HashMap<String, &'a PsnTitle>,
}

impl PsnRun<'_> {
    fn sets_of(&self, title: &str) -> Vec<String> {
        let Some(e) = self.tm.opt_object(title) else {
            return Vec::new();
        };
        match e.opt_array("cs") {
            Some(cs) if cs.len() > 1 => (0..cs.len()).map(|i| cs.opt_string(i)).collect(),
            _ => vec![e.opt_string("c")],
        }
    }

    fn map(&mut self, t: &PsnTitle, list: &[TrophyTitle]) {
        let mut e = JsonObject::new();
        e.insert("c".into(), json!(list[0].np_communication_id));
        if list.len() > 1 {
            let nps: Vec<&str> = list.iter().map(|s| s.np_communication_id.as_str()).collect();
            e.insert("cs".into(), json!(nps));
            for s in list {
                self.sm
                    .insert(s.np_communication_id.clone(), Value::Object(s.to_json()));
            }
        }
        self.tm.insert(t.title_id.clone(), Value::Object(e));
        for s in list {
            self.lu.insert(s.np_communication_id.clone(), json!(s.signature()));
        }
        let r = psn::to_rows(&t.title_id, &t.platform, list, self.now);
        put(&mut self.rows, t.title_id.clone(), r);
    }
}

/// `ownSets`: the sets Sony returned for `t`, those of its platform, else all of them (each set once, Sony's order).
fn own_sets(t: &PsnTitle, own: &[TrophyTitle]) -> Vec<TrophyTitle> {
    let mut d: Vec<TrophyTitle> = Vec::new();
    for s in own {
        if !d.iter().any(|x| x.np_communication_id == s.np_communication_id) {
            d.push(s.clone());
        }
    }
    let mine: Vec<TrophyTitle> = d
        .iter()
        .filter(|s| s.platform.as_deref() == Some(t.platform.as_str()))
        .cloned()
        .collect();
    if mine.is_empty() { d } else { mine }
}

fn lookup<'a>(m: &'a [(String, Vec<TrophyTitle>)], id: &str) -> &'a [TrophyTitle] {
    m.iter().find(|(k, _)| k == id).map_or(&[], |(_, v)| v.as_slice())
}

fn newest_played(a: &&PsnTitle, b: &&PsnTitle) -> Ordering {
    let p = |t: &PsnTitle| ts(t.last_played.as_deref()).unwrap_or(Instant::of_epoch_second(0));
    p(b).cmp(&p(a)).then_with(|| cmp_utf16(&a.title_id, &b.title_id))
}

/// `PsnAch.run`: one trophy pass after a PSN titles fetch (`titles` is that run's play list). See the Kotlin for the
/// state's shape: the list (newest first, more pages only while they hold sets updated after `seen`, the whole list for
/// the seeding and weekly), rows for mapped titles whose set moved, mapping new titles (by name among the sets read, then
/// the npTitleIds call), and the one-time re-check of titles mapped before several sets were kept.
pub fn psn_ach(
    api: &mut dyn PsnApi,
    titles: &[PsnTitle],
    state: Option<&JsonObject>,
    now: Instant,
    limits: &mut AchLimits,
) -> AchOutcome {
    let mut st = state.cloned().unwrap_or_default();
    let done = |st: JsonObject, rows, error, notes, limits: &AchLimits| AchOutcome {
        rows,
        state: Some(st),
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
        notes,
        items: Vec::new(),
    };
    if ts(Some(&st.opt_string_or("backoff_until", ""))).is_some_and(|b| b > now) {
        return done(
            st,
            Vec::new(),
            None,
            vec!["trophies backing off after a refusal".to_string()],
            limits,
        );
    }
    st.remove("backoff_until");
    let tm = take_object(&mut st, "tm");
    let mut none = take_object(&mut st, "none");
    let lu = take_object(&mut st, "lu");
    let sm = take_object(&mut st, "sm");
    if !st.has("rcv") {
        st.insert("rcv".into(), json!(1));
        // `JSONArray(tm.keys())`: the JVM HashMap's order (ties in the stored order, here the keys' text order).
        let keys = jvm_hash_order(tm.keys().cloned().collect());
        st.insert("rq".into(), json!(keys));
    }
    let mut rq: Vec<String> = Vec::new();
    for k in strings(st.opt_array("rq")) {
        if !rq.contains(&k) {
            rq.push(k);
        }
    }
    let mut solo: Vec<String> = Vec::new();
    for k in strings(st.opt_array("solo")) {
        if !solo.contains(&k) {
            solo.push(k);
        }
    }
    let seeded = st.opt_boolean_or("seeded", false);
    let seen = ts(Some(&st.opt_string_or("seen", "")));
    let full_due = !seeded
        || ts(Some(&st.opt_string_or("full_at", "")))
            .is_none_or(|f| nanos(now) - nanos(f) >= i128::from(PSN_FULL_EVERY_S) * 1_000_000_000);
    let mut by_id: HashMap<String, &PsnTitle> = HashMap::new();
    for t in titles {
        by_id.insert(t.title_id.clone(), t);
    }
    let mut run = PsnRun {
        tm,
        lu,
        sm,
        rows: Vec::new(),
        now,
        by_id: &by_id,
    };
    let mut notes = Vec::new();
    let mut error: Option<String> = None;

    // 1. the list
    let mut sets: Vec<(String, TrophyTitle)> = Vec::new();
    let mut offset = if !seeded && full_due {
        st.opt_int_or("off", 0)
    } else {
        0
    };
    let mut complete = false;
    let mut pages = 0;
    while !complete && pages < psn::MAX_LIST_PAGES && limits.allows() {
        match api.list(offset, psn::LIMIT) {
            PsnReply::Ok(page, bytes) => {
                limits.spent(bytes);
                pages += 1;
                for t in &page.titles {
                    put(&mut sets, t.np_communication_id.clone(), t.clone());
                }
                let n = page.titles.len() as i32;
                let next = page
                    .next_offset
                    .filter(|o| *o > offset)
                    .or_else(|| (n > 0 && page.total.is_some_and(|total| offset + n < total)).then_some(offset + n));
                let oldest = ts(page.titles.last().and_then(|t| t.last_updated.as_deref()));
                match next {
                    _ if next.is_none() || n == 0 => complete = true,
                    _ if !full_due && seen.is_some() && oldest.is_some_and(|o| o <= seen.unwrap()) => complete = true,
                    Some(o) => offset = o,
                    None => unreachable!(),
                }
            }
            PsnReply::NotFound => {
                limits.spent(0);
                error = Some("psn trophy list not found".into());
                break;
            }
            PsnReply::Stop(why, rejected) => {
                limits.spent(0);
                error = Some(why);
                if rejected {
                    st.insert("backoff_until".into(), json!(plus(now, PSN_BACKOFF_S).iso()));
                }
                break;
            }
        }
    }
    if !complete && error.is_none() && pages >= psn::MAX_LIST_PAGES {
        notes.push("list page cap; continues next run".to_string());
    }
    if !seeded && full_due {
        if complete {
            st.remove("off");
        } else if error.is_none() {
            st.insert("off".into(), json!(offset));
        }
    }
    if complete {
        if let Some(m) = sets.iter().filter_map(|(_, s)| ts(s.last_updated.as_deref())).max()
            && seen.is_none_or(|s| m > s)
        {
            st.insert("seen".into(), json!(m.iso()));
        }
        if full_due {
            st.insert("full_at".into(), json!(now.iso()));
        }
    }

    // 2. rows for mapped titles whose set moved
    let mut rev: HashMap<String, Vec<String>> = HashMap::new();
    for k in jvm_hash_order(run.tm.keys().cloned().collect()) {
        for np in run.sets_of(&k) {
            rev.entry(np).or_default().push(k.clone());
        }
    }
    let mut dirty: Vec<String> = Vec::new();
    for (np, t) in &sets {
        let Some(ids) = rev.get(np) else { continue };
        if run.sm.has(np.as_str()) {
            run.sm.insert(np.clone(), Value::Object(t.to_json()));
        }
        if run.lu.opt_string(np.as_str()) == t.signature() {
            continue;
        }
        for id in ids {
            if !dirty.contains(id) {
                dirty.push(id.clone());
            }
        }
        run.lu.insert(np.clone(), json!(t.signature()));
    }
    for title in &dirty {
        let nps = run.sets_of(title);
        let list: Vec<Option<TrophyTitle>> = nps
            .iter()
            .map(|np| {
                sets.iter().find(|(k, _)| k == np).map(|(_, t)| t.clone()).or_else(|| {
                    run.sm
                        .opt_object(np.as_str())
                        .and_then(|o| TrophyTitle::from_json(np, o))
                })
            })
            .collect();
        if list.is_empty() || list.iter().any(Option::is_none) {
            continue;
        }
        let list: Vec<TrophyTitle> = list.into_iter().flatten().collect();
        let Some(plat) = run
            .by_id
            .get(title)
            .map(|t| t.platform.clone())
            .or_else(|| list[0].platform.clone())
        else {
            continue;
        };
        let r = psn::to_rows(title, &plat, &list, now);
        put(&mut run.rows, title.clone(), r);
    }

    // 3. mapping new titles
    let played = |t: &PsnTitle| ts(t.last_played.as_deref());
    let mapped: HashSet<String> = run.tm.keys().cloned().collect();
    let mut cands: Vec<&PsnTitle> = titles
        .iter()
        .filter(|t| {
            !mapped.contains(&t.title_id)
                && (!none.has(t.title_id.as_str())
                    || played(t).map_or(0, |p| p.second) > none.opt_long(t.title_id.as_str()))
        })
        .collect();
    if seeded {
        cands.retain(|t| played(t).is_some_and(|p| nanos(now) - nanos(p) <= i128::from(PSN_RECENT_S) * 1_000_000_000));
    }
    cands.sort_by(newest_played);
    let set_list = |sets: &[(String, TrophyTitle)]| sets.iter().map(|(_, t)| t.clone()).collect::<Vec<_>>();
    let all_sets = set_list(&sets);
    let mut left: Vec<&PsnTitle> = Vec::new();
    for t in cands {
        match psn::match_by_name(t.name.as_deref(), &t.platform, &all_sets).cloned() {
            Some(m) => run.map(t, &[m]),
            None => left.push(t),
        }
    }
    let refused = st.has("backoff_until");
    let todo: Vec<&PsnTitle> = if refused { Vec::new() } else { left };
    let mut queue: VecDeque<Vec<&PsnTitle>> = VecDeque::new();
    let plain: Vec<&PsnTitle> = todo.iter().copied().filter(|t| !solo.contains(&t.title_id)).collect();
    for c in plain.chunks(psn::BATCH) {
        queue.push_back(c.to_vec());
    }
    for t in todo.iter().copied().filter(|t| solo.contains(&t.title_id)) {
        queue.push_back(vec![t]);
    }
    let mut stopped_early = false;
    while let Some(batch) = queue.front().cloned() {
        if !limits.allows() {
            stopped_early = true;
            break;
        }
        queue.pop_front();
        let ids: Vec<String> = batch.iter().map(|t| t.title_id.clone()).collect();
        match api.mapping(&ids) {
            PsnReply::Ok(m, bytes) => {
                limits.spent(bytes);
                for t in batch {
                    let mut mine = own_sets(t, lookup(&m, &t.title_id));
                    if mine.is_empty() {
                        mine = psn::match_by_name(t.name.as_deref(), &t.platform, &all_sets)
                            .cloned()
                            .into_iter()
                            .collect();
                    }
                    if mine.is_empty() {
                        none.insert(t.title_id.clone(), json!(now.second));
                    } else {
                        run.map(t, &mine);
                    }
                }
            }
            PsnReply::NotFound => {
                limits.spent(0);
                if batch.len() > 1 {
                    for t in &batch {
                        if !solo.contains(&t.title_id) {
                            solo.push(t.title_id.clone());
                        }
                    }
                    for t in batch {
                        queue.push_back(vec![t]);
                    }
                } else {
                    none.insert(batch[0].title_id.clone(), json!(now.second));
                }
            }
            PsnReply::Stop(why, rejected) => {
                limits.spent(0);
                if error.is_none() {
                    error = Some(why);
                }
                if rejected {
                    st.insert("backoff_until".into(), json!(plus(now, PSN_BACKOFF_S).iso()));
                }
                stopped_early = true;
                break;
            }
        }
    }
    if stopped_early && error.is_none() {
        notes.push(format!("mapping continues next run ({} batches left)", queue.len()));
    }
    if !seeded && complete && error.is_none() && !stopped_early && queue.is_empty() {
        st.insert("seeded".into(), json!(true));
    }

    // 4. the one-time re-check of titles mapped before several sets were kept
    if !rq.is_empty() && error.is_none() && !st.has("backoff_until") {
        let mut order: Vec<&PsnTitle> = rq
            .iter()
            .filter_map(|id| by_id.get(id).copied().filter(|_| run.tm.has(id.as_str())))
            .collect();
        order.sort_by(newest_played);
        rq.retain(|id| run.tm.has(id.as_str()));
        let mut rc: VecDeque<Vec<&PsnTitle>> = order.chunks(psn::BATCH).map(<[_]>::to_vec).collect();
        let mut rc_stopped = false;
        while let Some(batch) = rc.front().cloned() {
            if !limits.allows() {
                rc_stopped = true;
                break;
            }
            rc.pop_front();
            let ids: Vec<String> = batch.iter().map(|t| t.title_id.clone()).collect();
            match api.mapping(&ids) {
                PsnReply::Ok(m, bytes) => {
                    limits.spent(bytes);
                    for t in batch {
                        let old_c = run.tm.opt_object(t.title_id.as_str()).map(|e| e.opt_string("c"));
                        let mine = own_sets(t, lookup(&m, &t.title_id));
                        let first = mine.iter().position(|s| Some(&s.np_communication_id) == old_c.as_ref());
                        if mine.len() > 1
                            && let Some(i) = first
                        {
                            let mut list = vec![mine[i].clone()];
                            list.extend(mine.iter().enumerate().filter(|(j, _)| *j != i).map(|(_, s)| s.clone()));
                            run.map(t, &list);
                        }
                        rq.retain(|id| id != &t.title_id);
                    }
                }
                PsnReply::NotFound => {
                    limits.spent(0);
                    if batch.len() > 1 {
                        for t in batch.into_iter().rev() {
                            rc.push_front(vec![t]);
                        }
                    } else {
                        rq.retain(|id| id != &batch[0].title_id);
                    }
                }
                PsnReply::Stop(why, rejected) => {
                    limits.spent(0);
                    error = Some(why);
                    if rejected {
                        st.insert("backoff_until".into(), json!(plus(now, PSN_BACKOFF_S).iso()));
                    }
                    rc_stopped = true;
                    break;
                }
            }
        }
        if rc_stopped && error.is_none() {
            notes.push(format!("re-check continues next run ({} titles left)", rq.len()));
        }
    }
    st.insert("rq".into(), json!(rq));
    // `solo` is a HashSet: written in its iteration order.
    let keep: Vec<String> = jvm_hash_order(solo)
        .into_iter()
        .filter(|id| !run.tm.has(id.as_str()) && !none.has(id.as_str()))
        .collect();
    st.insert("solo".into(), json!(keep));
    let rows: Vec<AchRow> = std::mem::take(&mut run.rows).into_iter().map(|(_, r)| r).collect();
    st.insert("tm".into(), Value::Object(run.tm));
    st.insert("none".into(), Value::Object(none));
    st.insert("lu".into(), Value::Object(run.lu));
    st.insert("sm".into(), Value::Object(run.sm));
    done(st, rows, error, notes, limits)
}

// ---- PlayStation trophy items ----

enum Got {
    Trophies(Vec<JsonObject>),
    Missing,
    Stop(String),
}

/// `PsnItems.run`: the items of `picks` (PSN keys; `extra` is `np[,np…]|platform`) with the bearer `access` token,
/// two requests per set (more when paged). A 404 for one set is `err`; 401/403, 429 or a network error ends the run.
pub fn psn_items(
    http: &mut dyn Http,
    access: &str,
    picks: &[ItemCand],
    limits: &mut AchLimits,
    now: Instant,
    sleep: &mut dyn FnMut(u64),
) -> ItemsOutcome {
    let (mut out, mut results, mut notes) = (Vec::new(), Vec::new(), Vec::new());
    let mut error = None;
    let mut calls = 0;
    let mut get = |limits: &mut AchLimits, path: &str| -> (Got, Option<i32>) {
        if calls > 0 {
            sleep(items_psn::GAP_MS);
        }
        calls += 1;
        let req = HttpRequest {
            headers: vec![
                ("Authorization".into(), format!("Bearer {access}")),
                ("Content-Type".into(), "application/json".into()),
            ],
            timeout_ms: Some(10_000),
            ..HttpRequest::get(format!("{}{path}", items_psn::BASE))
        };
        match http.request(&req) {
            HttpResult::Ok { body, .. } => {
                limits.spent(len(&body));
                match items_psn::parse_page(&body) {
                    Ok(p) => (Got::Trophies(p.trophies), p.next_offset),
                    Err(_) => (Got::Stop("psn trophy items response not understood".into()), None),
                }
            }
            HttpResult::Failure { status, body, .. } => {
                limits.spent(len(&body));
                match status {
                    404 => (Got::Missing, None),
                    401 | 403 => (Got::Stop(format!("psn trophy items rejected (HTTP {status})")), None),
                    _ => (Got::Stop(format!("psn trophy items HTTP {status}")), None),
                }
            }
            HttpResult::RateLimited { .. } => {
                limits.spent(0);
                (Got::Stop("psn trophy items rate limited (429)".into()), None)
            }
            HttpResult::NetworkError { what } => {
                limits.spent(0);
                (Got::Stop(format!("psn trophy items network error ({what})")), None)
            }
        }
    };
    let mut all = |limits: &mut AchLimits, path: &str| -> Got {
        let mut acc = Vec::new();
        let mut offset = 0;
        for page in 0..items_psn::MAX_PAGES {
            if page > 0 && !limits.allows() {
                break;
            }
            let sep = if path.contains('?') { "&" } else { "?" };
            let p = if offset == 0 {
                path.to_string()
            } else {
                format!("{path}{sep}offset={offset}")
            };
            match get(limits, &p) {
                (Got::Trophies(list), next) => {
                    acc.extend(list);
                    match next {
                        Some(n) if n > offset => offset = n,
                        _ => return Got::Trophies(acc),
                    }
                }
                (g, _) => return g,
            }
        }
        Got::Trophies(acc)
    };
    for c in picks {
        if !limits.allows()
            || limits.requests() + 2 > limits.max_requests
            || (limits.requests() > 0 && limits.requests() + 2 * c.set_count() > limits.max_requests)
        {
            notes.push("budget reached".to_string());
            break;
        }
        let nps = c.np_sets();
        if nps.is_empty() {
            continue;
        }
        let extra = c.extra.as_deref().unwrap_or("");
        let platform = extra.split_once('|').map_or("", |(_, p)| p);
        let q = format!("?npServiceName={}", url_encode(items_psn::service_name(Some(platform))));
        let mut list = Vec::new();
        let (mut missing, mut stopped) = (false, false);
        for (idx, np) in nps.iter().enumerate() {
            let enp = url_encode(np);
            let defs = match all(
                limits,
                &format!("/npCommunicationIds/{enp}/trophyGroups/all/trophies{q}"),
            ) {
                Got::Stop(why) => {
                    error = Some(why);
                    stopped = true;
                    break;
                }
                Got::Missing => {
                    missing = true;
                    break;
                }
                Got::Trophies(t) => t,
            };
            let earned = match all(
                limits,
                &format!("/users/me/npCommunicationIds/{enp}/trophyGroups/all/trophies{q}"),
            ) {
                Got::Stop(why) => {
                    error = Some(why);
                    stopped = true;
                    break;
                }
                Got::Missing => {
                    missing = true;
                    break;
                }
                Got::Trophies(t) => t,
            };
            let prefix = if idx == 0 { String::new() } else { format!("{np}:") };
            list.extend(items_psn::merge(&c.id, &defs, &earned, now, &prefix));
        }
        if stopped {
            break;
        }
        if missing {
            results.push(result(c, "err", false));
            notes.push("trophy set not found".to_string());
            continue;
        }
        if list.is_empty() {
            results.push(result(c, "none", false));
        } else {
            let cand = story::has_candidate(&list);
            out.extend(list);
            results.push(result(c, "ok", cand));
        }
    }
    ItemsOutcome {
        items: out,
        results,
        requests: limits.requests(),
        bytes: limits.bytes(),
        error,
        notes,
    }
}

/// `PsnItemsAuth.STATE`: `{"rej": iso}` when Sony rejected the stored refresh token for this phase.
pub const PSN_AUTH_STATE: &str = "ach:psnauth";

/// `PsnItemsAuth.blockedReason`: why no token may be asked for now, or `None` when it may.
pub fn psn_blocked_reason(
    last_psn_ok: Option<bool>,
    last_psn_error: Option<&str>,
    has_refresh: bool,
    psn_state: Option<&JsonObject>,
    auth_state: Option<&JsonObject>,
    now: Instant,
) -> Option<&'static str> {
    if last_psn_ok == Some(false) && last_psn_error == Some(psn_source::NEEDS_NPSSO) {
        return Some("psn needs a new NPSSO");
    }
    if !has_refresh {
        return Some("no refresh token");
    }
    let exp = psn_state
        .map(|s| s.opt_string_or("refresh_exp", ""))
        .filter(|s| !s.is_empty())
        .and_then(|s| Instant::parse(&s));
    if psn_source::auth_plan(now, None, exp, true, false).is_empty() {
        return Some("refresh token expired");
    }
    let rej = auth_state.map(|s| s.opt_string_or("rej", "")).filter(|s| !s.is_empty());
    let titles_at = psn_state.map(|s| s.opt_string_or("titles_at", "")).unwrap_or_default();
    if rej.is_some_and(|r| cmp_utf16(&r, &titles_at) == Ordering::Greater) {
        return Some("refresh token rejected");
    }
    None
}

/// `PsnItemsAuth.Token`: never printed with its access token.
#[derive(Clone, PartialEq)]
pub struct PsnItemsToken {
    pub access: Option<String>,
    pub rotated_refresh_exp: Option<String>,
    pub rejected: bool,
    pub error: Option<String>,
}

impl std::fmt::Debug for PsnItemsToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let what = if self.access.is_some() { "access" } else { "none" };
        write!(f, "PsnItemsAuth.Token({what})")
    }
}

/// `PsnItemsAuth.fetch`: one refresh-token request (the PSN source's call), then a gap so the first trophy request is a
/// second later. A rotated refresh token is stored under `psn.refresh`, as the source does.
pub fn psn_items_token(
    http: &mut dyn Http,
    secrets: &mut dyn Secrets,
    refresh: &str,
    now: Instant,
    sleep: &mut dyn FnMut(u64),
) -> PsnItemsToken {
    let token = |access, exp, rejected, error: Option<&str>| PsnItemsToken {
        access,
        rotated_refresh_exp: exp,
        rejected,
        error: error.map(str::to_string),
    };
    let r = http.request(&psn_token::request(&psn_token::refresh_body(refresh)));
    match psn_token::interpret(&r) {
        psn_token::Reply::Tokens(t) => {
            let mut exp = None;
            if let Some(rt) = &t.refresh {
                secrets.put(psn_source::REFRESH_KEY, rt);
                exp = t.refresh_expires_in_seconds.map(|s| plus(now, s).iso());
            }
            sleep(items_psn::GAP_MS);
            token(Some(t.access), exp, false, None)
        }
        psn_token::Reply::Rejected => token(None, None, true, Some("psn token refresh rejected")),
        psn_token::Reply::NotUnderstood => token(None, None, false, Some("psn token response not understood")),
        psn_token::Reply::Failed(f) => {
            let why = match f {
                HttpResult::RateLimited { .. } => "psn token refresh rate limited (429)".to_string(),
                HttpResult::Failure { status, .. } => format!("psn token refresh HTTP {status}"),
                HttpResult::NetworkError { what } => format!("psn token refresh network error ({what})"),
                HttpResult::Ok { .. } => "psn token refresh unexpected response".to_string(),
            };
            token(None, None, false, Some(&why))
        }
    }
}

// ---- Xbox unlock dates and items ----

const XBOX_BASE: &str = "https://xbl.io/api/v2";

/// `XboxDates.Outcome`.
#[derive(Clone, Debug, PartialEq)]
pub struct XboxOutcome {
    pub rows: Vec<DateRow>,
    pub requests: i32,
    pub bytes: i64,
    pub remaining: Option<i32>,
    pub error: Option<String>,
    pub notes: Vec<String>,
    /// Title id to its achievements, for every title whose list was answered.
    pub items: Vec<(String, Vec<XItem>)>,
    /// Title ids whose request failed (not a rate limit).
    pub failed: Vec<String>,
}

enum XGot {
    Times(Vec<Instant>, Vec<XItem>),
    Fail(String),
    Stop(String),
}

/// `XboxDates.run`: asks for `picks` within `limits`; `remaining` is the hourly count left, updated from every response.
/// Titles in `no_dates` are fetched for their items only (no date row).
#[allow(clippy::too_many_arguments)]
pub fn xbox_dates(
    http: &mut dyn Http,
    key: &str,
    xuid: &str,
    picks: &[&XboxTitle],
    limits: &mut AchLimits,
    remaining: Option<i32>,
    now: Instant,
    zone: &Zone,
    no_dates: &HashSet<String>,
    sleep: &mut dyn FnMut(u64),
) -> XboxOutcome {
    let mut rows = Vec::new();
    let mut items_out: Vec<(String, Vec<XItem>)> = Vec::new();
    let mut failed: Vec<String> = Vec::new();
    let mut notes = Vec::new();
    let mut left = remaining;
    let mut error = None;
    let mut get = |limits: &mut AchLimits, left: &mut Option<i32>, url: String| -> HttpResult {
        if limits.requests() > 0 {
            sleep(xbox_dates::GAP_MS);
        }
        let r = http.request(&HttpRequest {
            headers: vec![
                ("X-Authorization".into(), key.to_string()),
                ("Accept".into(), "application/json".into()),
            ],
            timeout_ms: Some(8_000),
            ..HttpRequest::get(url)
        });
        match &r {
            HttpResult::Ok { body, headers, .. } => {
                limits.spent(len(body));
                if let Some(n) = headers
                    .get("x-ratelimit-remaining")
                    .and_then(|v| crate::http::kt_to_int(crate::text::kt_trim(v)))
                {
                    *left = Some(n);
                }
            }
            HttpResult::Failure { body, .. } => limits.spent(len(body)),
            _ => limits.spent(0),
        }
        r
    };
    let mut list = |limits: &mut AchLimits, left: &mut Option<i32>, path: &str, title_id: &str| -> XGot {
        let mut all = Vec::new();
        let mut all_items = Vec::new();
        let mut token: Option<String> = None;
        for page in 0..xbox_dates::MAX_PAGES {
            if page > 0 && !limits.allows() {
                break;
            }
            let q = token
                .as_ref()
                .map(|t| format!("?continuationToken={}", url_encode(t)))
                .unwrap_or_default();
            match get(limits, left, format!("{XBOX_BASE}{path}{q}")) {
                HttpResult::Ok { body, .. } => {
                    let Ok(p) = xbox_dates::parse_page(&body, Some(title_id)) else {
                        return XGot::Fail("response not understood".into());
                    };
                    all.extend(p.unlocks);
                    all_items.extend(p.items);
                    token = p.next;
                    if token.is_none() {
                        return XGot::Times(all, all_items);
                    }
                }
                HttpResult::RateLimited { .. } => return XGot::Stop("xbox achievements rate limited (429)".into()),
                HttpResult::NetworkError { what } => {
                    return XGot::Stop(format!("xbox achievements network error ({what})"));
                }
                HttpResult::Failure { status, .. } => {
                    return if status == 401 || status == 403 {
                        XGot::Stop("OpenXBL key rejected".into())
                    } else {
                        XGot::Fail(format!("HTTP {status}"))
                    };
                }
            }
        }
        XGot::Times(all, all_items)
    };
    for t in picks {
        if !limits.allows() {
            notes.push("budget reached".to_string());
            break;
        }
        if let Some(l) = left
            && l < xbox_dates::MIN_REMAINING
        {
            notes.push(format!("rate budget low ({l} left)"));
            break;
        }
        let earned = t.ach.as_ref().map_or(0, |a| a.current);
        let one = format!("/achievements/player/{xuid}/{}", t.id);
        let x360 = format!("/achievements/x360/{xuid}/title/{}", t.id);
        let first = if t.legacy360 { &x360 } else { &one };
        let mut got = list(limits, &mut left, first, &t.id);
        let empty = match &got {
            XGot::Fail(_) => true,
            XGot::Times(u, i) => u.is_empty() && !i.iter().any(|x| x.earned),
            XGot::Stop(_) => false,
        };
        if t.legacy360 && t.modern_devices && empty {
            if !limits.allows() {
                notes.push("budget reached".to_string());
                break;
            }
            got = list(limits, &mut left, &one, &t.id);
        }
        let at = now.iso();
        match got {
            XGot::Stop(why) => {
                error = Some(why);
                break;
            }
            XGot::Fail(why) => {
                if !failed.contains(&t.id) {
                    failed.push(t.id.clone());
                }
                if !no_dates.contains(&t.id) {
                    rows.push(DateRow {
                        title_id: t.id.clone(),
                        earned,
                        status: "failed".into(),
                        first: None,
                        last: None,
                        days: 0,
                        fetched_at: at,
                    });
                }
                notes.push(format!("{why} for one title"));
            }
            XGot::Times(unlocks, got_items) => {
                put(&mut items_out, t.id.clone(), got_items);
                if !no_dates.contains(&t.id) {
                    rows.push(match xbox_dates::summarize(&unlocks, zone) {
                        None => DateRow {
                            title_id: t.id.clone(),
                            earned,
                            status: "none".into(),
                            first: None,
                            last: None,
                            days: 0,
                            fetched_at: at,
                        },
                        Some((first, last, days)) => DateRow {
                            title_id: t.id.clone(),
                            earned,
                            status: "ok".into(),
                            first: Some(first),
                            last: Some(last),
                            days,
                            fetched_at: at,
                        },
                    });
                }
            }
        }
    }
    XboxOutcome {
        rows,
        requests: limits.requests(),
        bytes: limits.bytes(),
        remaining: left,
        error,
        notes,
        items: items_out,
        failed,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hash_order_is_the_jvms() {
        // "b" (98) is bucket 2, "a" (97) bucket 1, "q" (113) bucket 1 after "a": insertion order breaks the tie.
        let keys = vec!["q".to_string(), "b".into(), "a".into()];
        assert_eq!(jvm_hash_order(keys), ["q", "a", "b"]);
    }
}
