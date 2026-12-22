//! `EaSource.kt` and `EaSignIn.kt`: the EA app's PC library through its own unofficial GraphQL API (read-only queries).
//!
//! The secret `ea.session` is a JSON object of accounts.ea.com cookies (`sid`, `remid`, `_nx_mpcid`). Each run swaps them for a
//! short-lived access token (kept only in memory) and saves any cookie EA rotates in the reply. The owned-games list is
//! fetched once a day (and on the first run); every run then asks `recentGames` for the lifetime playtime and last session of
//! those games, at most 40 slugs a request. A slug also owned through Steam is left out (Steam already reports that time).
//!
//! The parsing lives in the run, so the whole run is here, behind [`Http`] and [`Secrets`]: the host (R5) gives it its HTTP
//! client, secrets store, clock and cancellation flag. URLs and headers carry the token or cookies: errors say only a status or
//! an exception class.

use super::{Diff, Secrets, non_empty, obj, parse_object, str_or_null};
use crate::http::{Http, HttpRequest, HttpResult, kt_to_long, parse_rfc1123, url_encode};
use crate::json::{JsonObject, OrgJson, Value, org_json_string};
use crate::model::{InvalidObservation, Kind, MAX_FIELD, Observation, SourceException};
use crate::text::{kt_is_blank, kt_trim, lowercase};
use crate::zone::Instant;

pub const SOURCE: &str = "ea";
pub const PLATFORM: &str = "ea";
pub const KEY: &str = "ea.session";
pub const LOGIN: &str = "EA needs a new sign-in";
/// `FULL_EVERY`: the library once a day.
pub const FULL_EVERY_SECONDS: i64 = 24 * 3600;
const BATCH: usize = 40;
const SPACING_MS: i64 = 1000;
const COOKIES: [&str; 3] = ["sid", "remid", "_nx_mpcid"];
/// EA reports a placeholder date for some games never played; anything before 2000-01-01 is unknown.
const NEVER_PLAYED_BEFORE: i64 = 946_684_800;
pub const AUTH_URL: &str = "https://accounts.ea.com/connect/auth?client_id=ORIGIN_JS_SDK&response_type=token&redirect_uri=nucleus:rest&prompt=none";
pub const GRAPH_URL: &str = "https://service-aggregation-layer.juno.ea.com/graphql?query=";
const USER_AGENT: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15";

fn owned(store: &str, methods: &str) -> String {
    format!(
        "ownedGameProducts(storefronts:[{store}] locale:\"DEFAULT\" paging:{{limit:9999}} productFound:true ownershipMethod:[{methods}] type:[DIGITAL_FULL_GAME,PACKAGED_FULL_GAME] downloadableOnly:false platforms:[PC])"
    )
}

/// `LIBRARY`: the EA-store library, and the slugs owned through Steam (to leave out). Aliases keep the two lists apart.
pub fn library_query() -> String {
    format!(
        "query{{me{{ea:{}{{items{{product{{gameSlug name baseItem{{gameType title}}}}}}}} steam:{}{{items{{product{{gameSlug}}}}}}}}}}",
        owned("EA", "PURCHASE,REDEMPTION,ENTITLEMENT_GRANT,UNKNOWN"),
        owned("STEAM", "STEAM,STEAM_VAULT,STEAM_SUBSCRIPTION"),
    )
}

/// `recentQuery`.
pub fn recent_query(slugs: &[String]) -> String {
    let arr = Value::Array(slugs.iter().map(|s| Value::String(s.clone())).collect());
    format!(
        "query{{me{{recentGames(gameSlugs:{}){{items{{gameSlug totalPlayTimeSeconds lastSessionEndDate}}}}}}}}",
        org_json_string(&arr)
    )
}

/// A `JSONException` inside the run: the response did not have the shape the code reads.
struct Shape;

type Parsed<T> = Result<T, Shape>;

/// `getJSONObject`.
fn get_object<'a>(o: &'a JsonObject, k: &str) -> Parsed<&'a JsonObject> {
    o.opt_object(k).ok_or(Shape)
}

/// `getJSONArray(k)` then `objects()`: the elements that are objects.
fn objects<'a>(o: &'a JsonObject, k: &str) -> Parsed<impl Iterator<Item = &'a JsonObject>> {
    Ok(o.opt_array(k).ok_or(Shape)?.iter().filter_map(Value::as_object))
}

/// Kotlin's `take(n)` over UTF-16 units (a pair it would split is dropped whole: Rust strings hold no lone surrogate).
fn take_utf16(s: &str, n: usize) -> String {
    let mut used = 0;
    s.chars()
        .take_while(|c| {
            used += c.len_utf16();
            used <= n
        })
        .collect()
}

/// `parseLibrary`: slug to title for the EA-store base games not also owned on Steam, in reply order.
/// `None` where Kotlin throws a `JSONException` (no `ea` or `steam` list).
pub fn parse_library(me: &JsonObject) -> Option<Vec<(String, String)>> {
    parse_library_inner(me).ok()
}

fn parse_library_inner(me: &JsonObject) -> Parsed<Vec<(String, String)>> {
    let steam: Vec<&str> = objects(get_object(me, "steam")?, "items")?
        .filter_map(|it| it.opt_object("product").and_then(|p| p.opt_str("gameSlug")))
        .collect();
    let mut games: Vec<(String, String)> = Vec::new();
    for item in objects(get_object(me, "ea")?, "items")? {
        let Some(product) = item.opt_object("product") else {
            continue;
        };
        let Some(slug) = product.opt_str("gameSlug").map(kt_trim) else {
            continue;
        };
        let Some(base) = product.opt_object("baseItem") else {
            continue;
        };
        if slug.is_empty()
            || slug.encode_utf16().count() > 180
            || steam.contains(&slug)
            || base.opt("gameType") != Some(&Value::String("BASE_GAME".into()))
        {
            continue;
        }
        let title = [base.opt_str("title"), product.opt_str("name")]
            .into_iter()
            .flatten()
            .find(|t| !kt_is_blank(t))
            .unwrap_or(slug);
        let title = take_utf16(kt_trim(&title.replace(['™', '®'], "")), MAX_FIELD);
        match games.iter_mut().find(|(s, _)| s == slug) {
            Some(g) => g.1 = title,
            None => games.push((slug.to_string(), title)),
        }
    }
    Ok(games)
}

/// `Recent`: one useful row of a recentGames reply.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Recent {
    pub slug: String,
    pub minutes: i64,
    pub last_played: Option<String>,
}

/// `parseRecent`: the rows of a recentGames reply for the asked `slugs` that say something: playtime, or a real last session.
/// `None` where Kotlin throws a `JSONException` (no `recentGames.items`, a row without a string `gameSlug`).
pub fn parse_recent(me: &JsonObject, slugs: &[String]) -> Option<Vec<Recent>> {
    parse_recent_inner(me, slugs).ok()
}

fn parse_recent_inner(me: &JsonObject, slugs: &[String]) -> Parsed<Vec<Recent>> {
    let mut out = Vec::new();
    for row in objects(get_object(me, "recentGames")?, "items")? {
        // getString: a string or the run fails.
        let slug = row.opt_str("gameSlug").ok_or(Shape)?;
        let Some(seconds) = row.opt_number("totalPlayTimeSeconds").map(|n| n.long_value()) else {
            continue;
        };
        if !slugs.iter().any(|s| s == slug) || seconds < 0 {
            continue;
        }
        let minutes = seconds / 60;
        let last = row
            .opt_str("lastSessionEndDate")
            .and_then(Instant::parse)
            .filter(|i| i.second >= NEVER_PLAYED_BEFORE)
            .map(|i| i.iso());
        if minutes == 0 && last.is_none() {
            continue;
        }
        out.push(Recent {
            slug: slug.to_string(),
            minutes,
            last_played: last,
        });
    }
    Ok(out)
}

/// `cookieHeader`: needs `sid` or `remid`; values must be plain cookie characters, or there is no header at all.
pub fn cookie_header(jar: &JsonObject) -> Option<String> {
    let mut pairs = Vec::new();
    for k in COOKIES {
        let Some(v) = jar.opt_str(k).filter(|v| !v.is_empty()) else {
            continue;
        };
        if v.chars()
            .any(|c| !('!'..='~').contains(&c) || matches!(c, ';' | ',' | '"' | '\\'))
        {
            return None;
        }
        pairs.push(format!("{k}={v}"));
    }
    if !pairs.iter().any(|p| p.starts_with("sid=") || p.starts_with("remid=")) {
        return None;
    }
    Some(pairs.join("; "))
}

/// `applySetCookies`: the jar with a reply's Set-Cookie lines applied: only our cookies, and a deletion never removes one.
pub fn apply_set_cookies(jar: &JsonObject, lines: &[String], now: Instant) -> JsonObject {
    let mut next = jar.clone();
    for line in lines {
        let mut parts = line.split(';');
        let pair = parts.next().unwrap_or("");
        let Some((k, v)) = pair.split_once('=') else { continue };
        let (k, v) = (kt_trim(k), kt_trim(v));
        let attrs: Vec<&str> = parts.collect();
        if !COOKIES.contains(&k) || v.is_empty() || v == "deleted" || deletes(&attrs, now) {
            continue;
        }
        next.insert(k.to_string(), v.into());
    }
    next
}

fn deletes(attrs: &[&str], now: Instant) -> bool {
    attrs.iter().any(|a| {
        let k = lowercase(kt_trim(a.split_once('=').map_or(a, |(k, _)| k)));
        let v = kt_trim(a.split_once('=').map_or("", |(_, v)| v));
        match k.as_str() {
            "max-age" => kt_to_long(v).unwrap_or(1) <= 0,
            "expires" => parse_rfc1123(v).is_some_and(|at| at <= now),
            _ => false,
        }
    })
}

/// What a run is given besides its state: `SourceContext`'s client, secrets and clock, and the thread's interrupt flag.
pub struct Io<'a> {
    pub http: &'a mut dyn Http,
    pub secrets: &'a mut dyn Secrets,
    pub now: &'a dyn Fn() -> Instant,
    /// `Thread.currentThread().isInterrupted`: the run was stopped (the 20 s source limit).
    pub cancelled: &'a dyn Fn() -> bool,
}

fn fail(msg: &str) -> SourceException {
    SourceException(msg.to_string())
}

/// One answer the run can use: the body and the Set-Cookie lines.
struct Answer {
    body: String,
    set_cookies: Vec<String>,
}

/// `send`: one request; a failure is worded without the URL or headers.
fn send(
    http: &mut dyn Http,
    cancelled: &dyn Fn() -> bool,
    url: String,
    headers: Vec<(String, String)>,
    auth: bool,
) -> Result<Answer, SourceException> {
    if cancelled() {
        return Err(fail("EA cancelled"));
    }
    let req = HttpRequest {
        headers,
        min_spacing_ms: SPACING_MS,
        follow_redirects: false,
        ..HttpRequest::get(url)
    };
    match http.request(&req) {
        HttpResult::Ok { body, set_cookies, .. } => Ok(Answer { body, set_cookies }),
        HttpResult::RateLimited { .. } => Err(fail("EA rate limited (429)")),
        HttpResult::NetworkError { what } => Err(SourceException(format!("EA network error ({what})"))),
        HttpResult::Failure { status, .. } => Err(if status == 401 || (auth && (300..=499).contains(&status)) {
            fail(LOGIN)
        } else {
            SourceException(format!("EA HTTP {status}"))
        }),
    }
}

/// `exchange`: one token request with `jar`: the access token and the jar with EA's rotations applied. `rotated` gets that
/// jar as soon as the reply is in, before the body is judged, so a rotation is never lost. [`LOGIN`] when EA refuses.
pub fn exchange(
    http: &mut dyn Http,
    now: &dyn Fn() -> Instant,
    cancelled: &dyn Fn() -> bool,
    jar: &JsonObject,
    rotated: &mut dyn FnMut(&JsonObject),
) -> Result<(String, JsonObject), SourceException> {
    let cookie = cookie_header(jar).ok_or_else(|| fail(LOGIN))?;
    let headers = vec![
        ("Cookie".to_string(), cookie),
        ("Accept".to_string(), "application/json".to_string()),
        ("User-Agent".to_string(), USER_AGENT.to_string()),
    ];
    let r = send(http, cancelled, AUTH_URL.to_string(), headers, true)?;
    let next = apply_set_cookies(jar, &r.set_cookies, now());
    rotated(&next);
    let body = parse_object(&r.body).ok_or_else(|| fail(LOGIN))?;
    let token = body
        .opt_str("access_token")
        .filter(|t| !kt_is_blank(t))
        .ok_or_else(|| fail(LOGIN))?;
    Ok((token.to_string(), next))
}

/// `signIn`: cookies to access token. Saves rotated cookies before anything else can fail, and only over the jar this run
/// read (a new sign-in stored meanwhile must not be replaced by this run's older cookies).
fn sign_in(io: &mut Io<'_>) -> Result<String, SourceException> {
    let saved = io
        .secrets
        .get(KEY)
        .ok_or_else(|| SourceException(format!("{KEY} not set")))?;
    let jar = parse_object(&saved).ok_or_else(|| fail(LOGIN))?;
    let secrets = &mut *io.secrets;
    let mut rotated = |next: &JsonObject| {
        if *next != jar && secrets.get(KEY).as_deref() == Some(saved.as_str()) {
            secrets.put(KEY, &org_json_string(&Value::Object(next.clone())));
        }
    };
    let (token, _) = exchange(io.http, io.now, io.cancelled, &jar, &mut rotated)?;
    Ok(token)
}

enum RunError {
    Source(SourceException),
    Shape,
}

impl From<SourceException> for RunError {
    fn from(e: SourceException) -> Self {
        RunError::Source(e)
    }
}

impl From<Shape> for RunError {
    fn from(_: Shape) -> Self {
        RunError::Shape
    }
}

/// `query`: one GraphQL query; `data.me` of the answer. An `errors` answer is [`LOGIN`] when it says unauthenticated.
fn query(io: &mut Io<'_>, token: &str, q: &str) -> Result<JsonObject, RunError> {
    let headers = vec![
        ("Authorization".to_string(), format!("Bearer {token}")),
        ("Accept".to_string(), "application/json".to_string()),
    ];
    let r = send(
        io.http,
        io.cancelled,
        format!("{GRAPH_URL}{}", url_encode(q)),
        headers,
        false,
    )?;
    let json = parse_object(&r.body).ok_or(Shape)?;
    if let Some(errors) = json.opt_array("errors").filter(|e| !e.is_empty()) {
        let code = errors
            .first()
            .and_then(Value::as_object)
            .and_then(|e| e.opt_object("extensions"))
            .and_then(|x| x.opt_str("code"));
        let msg = if matches!(code, Some("UNAUTHENTICATED" | "UNAUTHORIZED")) {
            LOGIN
        } else {
            "EA refused a query"
        };
        return Err(fail(msg).into());
    }
    Ok(get_object(get_object(&json, "data")?, "me")?.clone())
}

/// `collect`: a run. Errors are the messages the report shows; a response of the wrong shape is "EA response not
/// understood".
pub fn collect(io: &mut Io<'_>, state: Option<&JsonObject>) -> Result<Diff, SourceException> {
    match run(io, state) {
        Ok(d) => Ok(d),
        Err(RunError::Source(e)) => Err(e),
        Err(RunError::Shape) => Err(fail("EA response not understood")),
    }
}

fn run(io: &mut Io<'_>, state: Option<&JsonObject>) -> Result<Diff, RunError> {
    let token = sign_in(io)?;
    let now = (io.now)();
    let owned_at = state
        .and_then(|s| non_empty(s.opt_string_or("owned_at", "")))
        .and_then(|s| Instant::parse(&s));
    let cached = state.and_then(|s| s.opt_object("games"));
    let fetch = match (cached, owned_at) {
        (Some(_), Some(o)) => {
            now >= Instant {
                second: o.second + FULL_EVERY_SECONDS,
                nano: o.nano,
            }
        }
        _ => true,
    };
    let games: Vec<(String, String)> = if fetch {
        parse_library_inner(&query(io, &token, &library_query())?)?
    } else {
        // getString: the cached titles are strings this code wrote.
        let mut g = Vec::new();
        for (k, v) in cached.into_iter().flatten() {
            g.push((k.clone(), v.as_str().ok_or(Shape)?.to_string()));
        }
        g
    };
    let known = state.and_then(|s| s.opt_object("minutes"));
    let mut minutes = JsonObject::new();
    let mut out = Vec::new();
    let at = now.iso();
    let slugs: Vec<String> = games.iter().map(|(s, _)| s.clone()).collect();
    for batch in slugs.chunks(BATCH) {
        let me = query(io, &token, &recent_query(batch))?;
        for row in parse_recent_inner(&me, batch)? {
            let before = known.map_or(-1, |k| k.opt_long_or(&row.slug, -1));
            if row.minutes > before {
                let title = games.iter().find(|(s, _)| *s == row.slug).map(|(_, t)| t.clone());
                out.push(Observation {
                    source: SOURCE.into(),
                    kind: Kind::Total,
                    observed_at: at.clone(),
                    source_game_id: Some(row.slug.clone()),
                    title,
                    platform: Some(PLATFORM.into()),
                    payload: obj([
                        ("minutes", row.minutes.into()),
                        ("last_played", str_or_null(row.last_played.as_deref())),
                        ("first_played", Value::Null),
                    ]),
                    dedupe_key: Some(format!("ea:{}:{}", row.slug, row.minutes)),
                });
            }
            minutes.insert(row.slug.clone(), row.minutes.max(before).into());
        }
    }
    // Keep what was known for games the replies left out, so a short reply never makes old time look new again.
    if let Some(k) = known {
        for (slug, _) in k {
            if !minutes.contains_key(slug) && slugs.contains(slug) {
                minutes.insert(slug.clone(), k.opt_long(slug).into());
            }
        }
    }
    let owned = if fetch {
        at
    } else {
        owned_at.map(|o| o.iso()).unwrap_or_default()
    };
    let games_obj: JsonObject = games.into_iter().map(|(s, t)| (s, Value::String(t))).collect();
    let next = obj([
        ("games", Value::Object(games_obj)),
        ("minutes", Value::Object(minutes)),
        ("owned_at", owned.into()),
    ]);
    Ok((out, next))
}

// ---- EaSignIn ----

/// `POST /v1/ea-session`: the phone app's EA sign-in.
pub const SIGN_IN_PATH: &str = "/v1/ea-session";
/// The help page the report's "Sign in to EA" button opens.
pub const SIGN_IN_PAGE: &str = "/ea-signin";
pub const SIGN_IN_MAX_BODY: usize = 4 * 1024;

/// `EaSignIn.parse`: the jar in `body`, or why it is not exactly the expected shape (never naming a value). Keys are checked
/// in sorted order (Kotlin's in `HashMap` order), which only decides which message a body with two faults gets.
pub fn sign_in_parse(body: &str) -> Result<JsonObject, InvalidObservation> {
    let o = parse_object(body).ok_or_else(|| InvalidObservation("body must be a JSON object".into()))?;
    let mut jar = JsonObject::new();
    for (k, v) in &o {
        if !COOKIES.contains(&k.as_str()) {
            return Err(InvalidObservation("unknown field".into()));
        }
        let v = v
            .as_str()
            .ok_or_else(|| InvalidObservation("cookie values must be strings".into()))?;
        if !v.is_empty() {
            jar.insert(k.clone(), v.into());
        }
    }
    if cookie_header(&jar).is_none() {
        return Err(InvalidObservation(
            "sid or remid is required, as plain cookie values".into(),
        ));
    }
    Ok(jar)
}

/// Why [`sign_in_accept`] failed.
#[derive(Debug)]
pub enum SignInError {
    /// A bad body (400).
    Invalid(InvalidObservation),
    /// EA refused it ([`LOGIN`]) or could not be reached.
    Source(SourceException),
}

/// `EaSignIn.accept`: the jar to store, with any cookie EA rotated, once EA gave a token for it. Stores nothing itself.
pub fn sign_in_accept(
    body: &str,
    http: &mut dyn Http,
    now: &dyn Fn() -> Instant,
    cancelled: &dyn Fn() -> bool,
) -> Result<JsonObject, SignInError> {
    let jar = sign_in_parse(body).map_err(SignInError::Invalid)?;
    exchange(http, now, cancelled, &jar, &mut |_| {})
        .map(|(_, next)| next)
        .map_err(SignInError::Source)
}

/// `EaSignIn.refusal`: status and JSON body for the receiver's answer. Never carries the cookies.
pub fn sign_in_refusal(e: &SourceException) -> (u16, String) {
    if e.0 == LOGIN {
        (422, r#"{"error":"EA did not accept this sign-in"}"#.to_string())
    } else {
        // Kotlin's `e.message ?: "EA could not be reached"`: a SourceException always has a message.
        (
            502,
            org_json_string(&Value::Object(obj([("error", e.0.clone().into())]))),
        )
    }
}
