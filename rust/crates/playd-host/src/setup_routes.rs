//! Setup and scheduling routes (WP16 R4e): `POST /v1/setup`, `/v1/setup/nintendo`, `/v1/ea-session`, `/v1/sign-in`,
//! `/v1/server` and `/v1/refresh`. ReceiverHttp.kt's routes, ReceiverServer's EA and sign-in writes, ReportWeb's
//! `SetupActions` and ServerActions.handle. Never log, echo or put in an error a code, token, cookie or secret.
use crate::{Host, Response, SecretStore, receiver::body};
use playd_core::{
    ach::story_results,
    derive,
    json::{JsonObject, OrgJson, Value, org_json_string},
    model::InvalidObservation,
    receiver::*,
    refresh,
    report::{qr, server_panel},
    setup::{SetupActions, SetupStore, nintendo, pair_3ds, sign_in_code},
    sources::ea,
    text::kt_trim,
    zone::{self, Zone},
};
use playd_db::{derive as tables, receiver::record_run, story::DbStoryStore};
use serde_json::json;
use std::{io::Read, sync::Mutex};

pub const SIGN_IN_PATH: &str = "/v1/sign-in";
pub const SIGN_IN_MAX_BODY: usize = 1024;

/// `SetupActions.pending`: one waiting Nintendo sign-in per process, as Kotlin keeps one `SetupActions` per receiver.
static PENDING: Mutex<Option<nintendo::Pending>> = Mutex::new(None);
/// `SignInCode`'s `@Synchronized`: issuing and redeeming never interleave.
static CODES: Mutex<()> = Mutex::new(());

/// The secrets store as `SetupStore` and `SignInCode.Store`.
struct Store<'a>(&'a dyn SecretStore);
impl SetupStore for Store<'_> {
    fn get(&self, key: &str) -> Option<String> {
        self.0.get(key)
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.put(key, value)
    }
    fn remove(&mut self, key: &str) {
        self.0.remove(key)
    }
}

/// None for every other route, so the shared dispatch needs one line.
pub fn route(head: &Head, input: &mut impl Read, host: &dyn Host) -> Option<Result<Response, Response>> {
    if head.method != "POST" {
        return None;
    }
    Some(match head.path() {
        SIGN_IN_PATH if host.sign_in_by_code() => sign_in(head, input, host),
        "/v1/setup" => report_action(head, input, host, |text| setup_actions(host, |a| a.save(text))),
        "/v1/setup/nintendo" => report_action(head, input, host, |text| setup_actions(host, |a| a.nintendo(text))),
        server_panel::PATH => {
            let status = host.server_status()?;
            report_action(head, input, host, |text| server_action(host, &status, text))
        }
        ea::SIGN_IN_PATH => ea_session(head, input, host),
        playd_core::setup::pair_3ds::PATH => crate::pair_3ds::route(head, input, host),
        "/v1/refresh" => refresh_route(head, input, host),
        _ => return None,
    })
}

enum Failed {
    Invalid(InvalidObservation),
}
impl From<InvalidObservation> for Failed {
    fn from(e: InvalidObservation) -> Self {
        Failed::Invalid(e)
    }
}
fn invalid(msg: &str) -> Failed {
    Failed::Invalid(InvalidObservation(msg.into()))
}

/// `reportAction`: the bearer token, or the page's cookie with same origin and CSRF; a 64 KiB body; the action's JSON.
fn report_action(
    head: &Head,
    input: &mut impl Read,
    host: &dyn Host,
    action: impl FnOnce(&str) -> Result<String, Failed>,
) -> Result<Response, Response> {
    head.authorize_action(&host.receiver_token())?;
    let bytes = body(head, input, MAX_ACTION)?;
    match action(&String::from_utf8_lossy(&bytes)) {
        Ok(json) => Ok(Response::new(200, "application/json", json)),
        Err(Failed::Invalid(e)) => Err(Response::error(400, &e.0)),
    }
}

/// ReportWeb's `SetupActions`, with its `changed` hook: book a catch-up run for any key but the Tailscale name.
fn setup_actions(
    host: &dyn Host,
    run: impl FnOnce(&mut SetupActions<'_>) -> Result<String, InvalidObservation>,
) -> Result<String, Failed> {
    let mut pending = PENDING.lock().unwrap_or_else(|e| e.into_inner());
    let mut store = Store(host.secrets());
    let mut http = host.http();
    let now = || host.now();
    let mut random = |buf: &mut [u8]| host.random(buf);
    let mut changed = |key: &str| {
        if key != "tailscale.host" {
            host.book_soon(&format!("settings: {key} saved"));
        }
    };
    let mut actions = SetupActions {
        store: &mut store,
        http: http.as_mut(),
        now: &now,
        random: &mut random,
        changed: &mut changed,
        pending: &mut pending,
    };
    Ok(run(&mut actions)?)
}

/// `SecureRandom.nextInt(bound)` over [`Host::random`]: `next(31)` reads four bytes big-endian, then Java's rejection loop.
pub(crate) fn next_int(host: &dyn Host, bound: u32) -> u32 {
    secure_next_int(&mut |b| host.random(b), bound)
}

/// `SecureRandom.nextInt(bound)` over any byte source (the CLI's `setup-code` uses the OS generator).
pub fn secure_next_int(random: &mut dyn FnMut(&mut [u8]), bound: u32) -> u32 {
    let mut next31 = || {
        let mut b = [0; 4];
        random(&mut b);
        (u32::from_be_bytes(b) >> 1) as i32
    };
    let bound = bound as i32;
    let m = bound - 1;
    let mut r = next31();
    if bound & m == 0 {
        return ((i64::from(bound) * i64::from(r)) >> 31) as u32;
    }
    let mut u = r;
    loop {
        r = u % bound;
        if u.wrapping_sub(r).wrapping_add(m) >= 0 {
            return r as u32;
        }
        u = next31();
    }
}

fn object(text: &str) -> Option<JsonObject> {
    match serde_json::from_str::<Value>(text) {
        Ok(Value::Object(o)) => Some(o),
        _ => None,
    }
}

/// `ServerActions.handle`: `sign-in`, `pair`, `pair-3ds` (WP17) and `time-zone`.
fn server_action(host: &dyn Host, info: &server_panel::ServerStatus, text: &str) -> Result<String, Failed> {
    let o = object(text).ok_or_else(|| invalid("bad request"))?;
    let origin = Some(o.opt_string("origin"))
        .filter(|s| !s.is_empty())
        .and_then(|s| server_panel::base_url(Some(&s)));
    let secrets = host.secrets();
    let answer = match o.opt_string("action").as_str() {
        "sign-in" => {
            let base = info
                .urls
                .first()
                .cloned()
                .or(origin)
                .ok_or_else(|| invalid("This page's address can't be used in a link. Set PLAYD_URL."))?;
            let code = {
                let _lock = CODES.lock().unwrap_or_else(|e| e.into_inner());
                sign_in_code::issue(&mut Store(secrets), host.now(), &mut |n| next_int(host, n))
            };
            let link = server_panel::sign_in_link(&base, &code);
            let svg = (link.len() <= qr::capacity(qr::MAX_VERSION))
                .then(|| qr::encode(&link))
                .flatten()
                .map(|c| server_panel::svg(&c));
            json!({"code": code, "link": link, "svg": svg, "minutes": sign_in_code::VALID / 60})
        }
        "pair" => {
            let token = secrets
                .get("phone.token")
                .ok_or_else(|| invalid("The phone token is not made yet. Try again in a moment."))?;
            let tailscale = secrets.get("tailscale.host");
            let (base, code) = info
                .urls
                .iter()
                .cloned()
                .chain(origin)
                .find_map(|b| server_panel::pair_qr(&b, &token, tailscale.as_deref()).map(|c| (b, c)))
                .ok_or_else(|| {
                    invalid(
                        "The phone app connects by this machine's home network address, like http://192.168.1.20:8473. \
                         Open Settings at that address, or add it to PLAYD_URL.",
                    )
                })?;
            json!({"svg": server_panel::svg(&code), "address": server_panel::host_port(&base)})
        }
        "pair-3ds" => {
            // The 3DS types the address, so it must be one it can reach without a name: a private IPv4 one over http.
            let address = info
                .urls
                .iter()
                .cloned()
                .chain(origin)
                .find_map(|b| server_panel::lan_address(&b).map(str::to_string))
                .ok_or_else(|| {
                    invalid(
                        "The 3DS connects by this machine's home network address, like http://192.168.1.20:8473. \
                         Open Settings at that address, or add it to PLAYD_URL.",
                    )
                })?;
            let code = crate::pair_3ds::issue(secrets, host.now(), &mut |b| host.random(b));
            json!({"code": code, "address": address, "minutes": pair_3ds::VALID / 60})
        }
        "time-zone" => {
            let given = o.opt_string("zone");
            let given = kt_trim(&given);
            let zone = if given.is_empty() {
                info.default_zone.clone()
            } else {
                Zone::parse(Some(given))
                    .ok_or_else(|| invalid("Not a time zone name. Use one like Europe/Paris or America/New_York."))?
            };
            if given.is_empty() {
                secrets.remove(zone::KEY)
            } else {
                secrets.put(zone::KEY, zone.id())
            }
            let changed = zone != host.zone();
            let id = zone.id().to_string();
            host.set_zone(zone);
            // The derive signature carries the zone, so this rebuilds the play days in it.
            let rebuilt = changed && derive_now(host);
            json!({"zone": id, "rebuilt": rebuilt})
        }
        _ => return Err(invalid("unknown action")),
    };
    Ok(answer.to_string())
}

/// `DeriveRunner.runNow`: derive when its inputs or the zone changed, then the story results either way. True when it
/// rebuilt; a failed rebuild records a failed run, as Kotlin does with the exception's class name.
fn derive_now(host: &dyn Host) -> bool {
    let db = host.db();
    let zone = host.zone();
    let started = host.now().iso();
    let rebuild = || -> playd_db::Result<Option<usize>> {
        let sig = zone::signature(&db.read(tables::signature)?, &zone);
        if db.read(tables::derived_signature)?.as_ref() == Some(&sig) {
            return Ok(None);
        }
        let rows = db.read(tables::read_derive_input)?;
        let result = derive::run(&rows, &mut |_| {}, &zone);
        db.write(|tx| tables::replace_derived(tx, &result, &sig))?;
        Ok(Some(result.play_days.len()))
    };
    let rebuilt = match rebuild() {
        Ok(Some(days)) => {
            let _ = db.write(|tx| record_run(tx, "derive", &started, &host.now().iso(), None, Some(days), Some(0)));
            true
        }
        Ok(None) => false,
        Err(_) => {
            let error = Some("SQLiteException");
            let _ = db.write(|tx| record_run(tx, "derive", &started, &host.now().iso(), error, None, Some(0)));
            false
        }
    };
    let _ = db.write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || 0, None, None));
    rebuilt
}

/// `POST /v1/sign-in`: same origin only, at most 1 KB; a right code sets the report cookie.
fn sign_in(head: &Head, input: &mut impl Read, host: &dyn Host) -> Result<Response, Response> {
    let token = host.receiver_token();
    if token.is_empty() {
        return Err(Response::error(503, "not ready"));
    }
    if !head.same_origin() {
        return Err(Failure(403, "forbidden").into());
    }
    let bytes = body(head, input, SIGN_IN_MAX_BODY)?;
    let code = object(&String::from_utf8_lossy(&bytes))
        .and_then(|o| o.opt_str("code").map(str::to_owned))
        .ok_or_else(|| Response::error(400, "Enter the code"))?;
    let redeemed = {
        let _lock = CODES.lock().unwrap_or_else(|e| e.into_inner());
        sign_in_code::redeem(&mut Store(host.secrets()), &code, host.now())
    };
    match redeemed {
        sign_in_code::Redeemed::Ok { first } => {
            let answer = if first {
                json!({"first": true, "token": token})
            } else {
                json!({"first": false})
            };
            Ok(Response::json(200, answer).header(
                "Set-Cookie",
                format!(
                    "{COOKIE}={}; Path=/; HttpOnly; SameSite=Lax; Max-Age={MAX_AGE}",
                    session_value(&token)
                ),
            ))
        }
        sign_in_code::Redeemed::Refused => Err(Response::error(
            403,
            "That code is wrong or has expired. Run playd setup-code for a new one.",
        )),
    }
}

/// `POST /v1/ea-session`: the phone token only, at most 4 KiB, checked once with EA before anything is stored.
fn ea_session(head: &Head, input: &mut impl Read, host: &dyn Host) -> Result<Response, Response> {
    if !matches_token(&host.phone_token(), head.bearer()) {
        return Err(UNAUTHORIZED.into());
    }
    let bytes = body(head, input, ea::SIGN_IN_MAX_BODY)?;
    let mut http = host.http();
    let now = || host.now();
    let jar =
        ea::sign_in_accept(&String::from_utf8_lossy(&bytes), http.as_mut(), &now, &|| false).map_err(|e| match e {
            ea::SignInError::Invalid(e) => Response::error(400, &e.0),
            ea::SignInError::Source(e) => {
                let (status, json) = ea::sign_in_refusal(&e);
                Response::new(status, "application/json", json)
            }
        })?;
    host.secrets().put(ea::KEY, &org_json_string(&Value::Object(jar)));
    let at = host.now().iso();
    let _ = host
        .db()
        .write(|tx| record_run(tx, ea::SOURCE, &at, &at, None, None, None));
    host.book_soon("ea sign-in");
    Ok(Response::new(200, "application/json", r#"{"stored":1}"#))
}

/// `POST /v1/refresh`: no token; at most 1 KB; books the early run.
fn refresh_route(head: &Head, input: &mut impl Read, host: &dyn Host) -> Result<Response, Response> {
    let bytes = body(head, input, refresh::MAX_BODY)?;
    let console = refresh::parse_body(&String::from_utf8_lossy(&bytes)).map_err(|e| Response::error(400, &e.0))?;
    let at = host
        .book_refresh(console)
        .ok_or_else(|| Response::error(500, "not booked"))?;
    Ok(Response::json(
        200,
        json!({"console": console.wire(), "run_at": at.iso()}),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use playd_core::{
        http::{Http, HttpRequest, HttpResult},
        refresh::Console,
        report::{html::SetupShown, server_panel::ServerStatus},
        zone::Instant,
    };
    use playd_db::Db;
    use std::{collections::BTreeMap, sync::Mutex};

    struct Fake {
        db: Db,
        secrets: Mutex<BTreeMap<String, String>>,
        bytes: Mutex<Vec<u8>>,
    }
    impl SecretStore for Fake {
        fn get(&self, key: &str) -> Option<String> {
            self.secrets.lock().unwrap().get(key).cloned()
        }
        fn put(&self, key: &str, value: &str) {
            self.secrets.lock().unwrap().insert(key.into(), value.into());
        }
        fn remove(&self, key: &str) {
            self.secrets.lock().unwrap().remove(key);
        }
    }
    struct NoHttp;
    impl Http for NoHttp {
        fn request(&mut self, _: &HttpRequest) -> HttpResult {
            HttpResult::NetworkError { what: "none".into() }
        }
    }
    impl Host for Fake {
        fn db(&self) -> &Db {
            &self.db
        }
        fn now(&self) -> Instant {
            Instant::parse("2026-12-18T21:00:00Z").unwrap()
        }
        fn zone(&self) -> Zone {
            Zone::london()
        }
        fn receiver_token(&self) -> String {
            "test-token".into()
        }
        fn phone_token(&self) -> String {
            String::new()
        }
        fn sign_in_by_code(&self) -> bool {
            true
        }
        fn expected_sources(&self) -> Vec<String> {
            vec![]
        }
        fn setup_shown(&self) -> SetupShown {
            Default::default()
        }
        fn server_status(&self) -> Option<ServerStatus> {
            None
        }
        fn catalogue(&self) -> &dyn crate::Catalogue {
            unreachable!("the setup routes use no catalogue")
        }
        fn request_derive(&self) {}
        fn secrets(&self) -> &dyn SecretStore {
            self
        }
        fn book_soon(&self, _: &str) {}
        fn book_refresh(&self, _: Console) -> Option<Instant> {
            None
        }
        fn http(&self) -> Box<dyn Http + '_> {
            Box::new(NoHttp)
        }
        fn random(&self, buf: &mut [u8]) {
            let mut bytes = self.bytes.lock().unwrap();
            for b in buf {
                *b = bytes.remove(0);
            }
        }
        fn set_zone(&self, _: Zone) {}
        fn new_id(&self) -> String {
            unreachable!("the setup routes make no decisions")
        }
    }

    fn fake(name: &str, bytes: Vec<u8>) -> Fake {
        let dir = std::env::temp_dir().join(format!("playd-r4e-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        Fake {
            db: Db::open(dir.join("play.db")).unwrap(),
            secrets: Mutex::new(BTreeMap::new()),
            bytes: Mutex::new(bytes),
        }
    }
    fn status(urls: &[&str]) -> ServerStatus {
        ServerStatus {
            urls: urls.iter().map(|u| u.to_string()).collect(),
            last_run: None,
            next_run: None,
            observations: 0,
            db_bytes: 0,
            log: vec![],
            zone: Zone::london(),
            zone_from_settings: false,
            default_zone: Zone::london(),
        }
    }
    fn message(r: Result<String, Failed>) -> String {
        match r {
            Ok(json) => panic!("answered {json}"),
            Err(Failed::Invalid(e)) => e.0,
        }
    }

    #[test]
    fn next_int_is_java_secure_random_next_int() {
        // next(31) of 00 01 02 03 is 0x8101; 33025 % 31 = 10.
        let host = fake("next", vec![0, 1, 2, 3, 0xff, 0xff, 0xff, 0xff, 0, 0, 0, 7]);
        assert_eq!(next_int(&host, 31), 10);
        // A power of two takes the top bits: 0x7fffffff * 32 >> 31 = 31.
        assert_eq!(next_int(&host, 32), 31);
        assert_eq!(next_int(&host, 31), 3);
    }

    #[test]
    fn next_int_rejects_the_uneven_top_of_the_range() {
        // u = 0x7fffffff gives u - u % bound + (bound - 1) past i32::MAX for bound 1_000_000_000; the next draw is used.
        let host = fake("reject", vec![0xff, 0xff, 0xff, 0xff, 0, 0, 0, 10]);
        assert_eq!(next_int(&host, 1_000_000_000), 5);
    }

    #[test]
    fn sign_in_uses_the_browsers_address_without_playd_url_and_never_a_bad_one() {
        let host = fake("origin", (0..=255).collect());
        let body = r#"{"action":"sign-in","origin":"http://192.168.1.9:8473"}"#;
        let answer: Value = serde_json::from_str(&server_action(&host, &status(&[]), body).ok().unwrap()).unwrap();
        let code = answer["code"].as_str().unwrap().replace('-', "");
        assert_eq!(answer["link"], format!("http://192.168.1.9:8473/?code={code}"));
        assert!(host.get(sign_in_code::KEY).unwrap().contains("\"tries\":0"));
        for origin in ["", "http://evil.test/path", "ftp://192.168.1.9"] {
            let body = format!(r#"{{"action":"sign-in","origin":"{origin}"}}"#);
            assert_eq!(
                message(server_action(&host, &status(&[]), &body)),
                "This page's address can't be used in a link. Set PLAYD_URL."
            );
        }
    }

    #[test]
    fn pairing_needs_the_phone_token_and_a_private_http_address() {
        let host = fake("pair", vec![]);
        let body = r#"{"action":"pair","origin":"http://192.168.1.9:8473"}"#;
        assert_eq!(
            message(server_action(&host, &status(&[]), body)),
            "The phone token is not made yet. Try again in a moment."
        );
        host.put("phone.token", &"0".repeat(64));
        let https = status(&["https://playd.example.test"]);
        let answer: Value = serde_json::from_str(&server_action(&host, &https, body).ok().unwrap()).unwrap();
        assert_eq!(answer["address"], "192.168.1.9:8473");
        assert!(message(server_action(&host, &https, r#"{"action":"pair"}"#)).starts_with("The phone app connects"));
    }

    #[test]
    fn a_3ds_code_needs_a_private_http_address_and_makes_the_token_once() {
        let host = fake("pair-3ds", (0..=255).cycle().take(4096).collect());
        let https = status(&["https://playd.example.test"]);
        assert!(message(server_action(&host, &https, r#"{"action":"pair-3ds"}"#)).starts_with("The 3DS connects"));
        assert!(host.get(pair_3ds::TOKEN).is_none(), "nothing made without an address");
        let body = r#"{"action":"pair-3ds","origin":"http://10.0.0.7:8473"}"#;
        let answer: Value = serde_json::from_str(&server_action(&host, &https, body).ok().unwrap()).unwrap();
        assert_eq!(answer["address"], "10.0.0.7:8473");
        assert_eq!(answer["minutes"], 10);
        let token = host.get(pair_3ds::TOKEN).unwrap();
        assert!(host.get(pair_3ds::CODE_KEY).unwrap().contains("\"tries\":0"));
        server_action(&host, &https, body).ok().unwrap();
        assert_eq!(host.get(pair_3ds::TOKEN).unwrap(), token);
    }
}
