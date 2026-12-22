//! Ported from `SetupTest.kt` and `SignInCodeTest.kt` (WP16 R2d): the setup fields, their checks and masks, saving, the
//! Nintendo sign-in, and the sign-in code. The receiver routes and the Settings page are R4's and R3's. No real API is
//! called.

use std::collections::HashMap;

use playd_core::http::{Http, HttpRequest, HttpResult, url_decode};
use playd_core::json::{JsonObject, OrgJson, Value};
use playd_core::setup::nintendo::{self, Pending, REDIRECT_URI, b64url, challenge};
use playd_core::setup::sign_in_code::{self, ALPHABET, KEY, MAX_TRIES, Redeemed, VALID};
use playd_core::setup::{self, SetupActions, SetupStore, mask, parse, shown, shown_keys};
use playd_core::zone::Instant;

fn t0() -> Instant {
    Instant::parse("2026-12-21T12:00:00Z").unwrap()
}

const STEAM_KEY: &str = "0123456789ABCDEF0123456789abcdef";

fn npsso() -> String {
    "a".repeat(60) + "Z9y8"
}

#[derive(Default)]
struct MapStore(HashMap<String, String>);

impl SetupStore for MapStore {
    fn get(&self, key: &str) -> Option<String> {
        self.0.get(key).cloned()
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.insert(key.into(), value.into());
    }
    fn remove(&mut self, key: &str) {
        self.0.remove(key);
    }
}

struct Script {
    results: Vec<HttpResult>,
    reqs: Vec<HttpRequest>,
}

impl Script {
    fn new(results: Vec<HttpResult>) -> Script {
        Script {
            results,
            reqs: Vec::new(),
        }
    }
}

impl Http for Script {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.reqs.push(req.clone());
        self.results[self.reqs.len() - 1].clone()
    }
}

/// Not secure: a counter, so the test is repeatable.
fn counter() -> impl FnMut(&mut [u8]) {
    let mut n = 0_u8;
    move |b: &mut [u8]| {
        for x in b {
            n = n.wrapping_add(37);
            *x = n;
        }
    }
}

fn body(key: &str, value: &str) -> String {
    serde_json::json!({"key": key, "value": value}).to_string()
}

fn refused<T>(r: Result<T, playd_core::model::InvalidObservation>) -> String {
    match r {
        Ok(_) => "accepted".into(),
        Err(e) => e.0,
    }
}

fn obj(s: &str) -> JsonObject {
    serde_json::from_str::<Value>(s).unwrap().as_object().unwrap().clone()
}

fn query_map(q: &str) -> HashMap<String, String> {
    q.split('&')
        .map(|kv| {
            let (k, v) = kv.split_once('=').unwrap_or((kv, ""));
            (k.to_string(), url_decode(v).unwrap())
        })
        .collect()
}

#[test]
fn secrets_are_masked_to_their_last_four_and_plain_values_shown_whole() {
    assert_eq!(shown("steam.apikey", Some(STEAM_KEY)).as_deref(), Some("••••cdef"));
    assert_eq!(mask("short-secret"), "••••");
    assert_eq!(
        shown(setup::STEAM_ID, Some("76561198000000000")).as_deref(),
        Some("76561198000000000")
    );
    assert_eq!(
        shown("tailscale.host", Some("shield.tail1234.ts.net")).as_deref(),
        Some("shield.tail1234.ts.net")
    );
    assert_eq!(
        shown("igdb.clientid", Some("abcdefghij0123456789abcdefghij")).as_deref(),
        Some("abcdefghij0123456789abcdefghij")
    );
    assert_eq!(shown("psn.npsso", Some(&npsso())).as_deref(), Some("••••Z9y8"));
    assert_eq!(shown(nintendo::KEY, Some(&"x".repeat(10))).as_deref(), Some("••••"));
    assert_eq!(shown("steam.apikey", None), None);
    assert_eq!(shown("steam.apikey", Some("")), None);
    let mut keys = shown_keys();
    keys.sort_unstable();
    let mut want = vec![
        "steam.id",
        "steam.apikey",
        "psn.npsso",
        "xbox.openxbl",
        "igdb.clientid",
        "igdb.secret",
        "steamgriddb.apikey",
        "tailscale.host",
        "nintendo.session",
    ];
    want.sort_unstable();
    assert_eq!(keys, want);
    // UTF-16 length and last four units, as Kotlin.
    assert_eq!(mask(&("é".repeat(12) + "😀😀")), "••••😀😀");
}

#[test]
fn each_field_checks_its_shape_and_errors_never_quote_the_value() {
    let c = parse(&body("steam.apikey", &format!("  {STEAM_KEY}\n"))).unwrap();
    assert_eq!(c.field.key, "steam.apikey");
    assert_eq!(c.value, STEAM_KEY);
    assert_eq!(
        parse(&body("tailscale.host", "Shield.Tail1234.ts.net.")).unwrap().value,
        "shield.tail1234.ts.net"
    );
    let bad = [
        body("steam.apikey", "nothex-nothex-nothex-nothex-xxxx"),
        body("steam.id", "12345"),
        body("psn.npsso", "short"),
        body("tailscale.host", "evil.example.com"),
        body("xbox.openxbl", "has space inside"),
        body("receiver.token", &"f".repeat(64)),
        body("psn.refresh", &"x".repeat(40)),
        body("igdb.token", &"x".repeat(30)),
        r#"{"key":"steam.apikey"}"#.into(),
        r#"{"key":"steam.apikey","value":1}"#.into(),
        format!(r#"{{"key":"steam.apikey","value":"{STEAM_KEY}","x":1}}"#),
        "not json".into(),
    ];
    for b in &bad {
        let msg = refused(parse(b));
        assert_ne!(msg, "accepted", "{b}");
        assert!(
            !(msg.contains("nothex") || msg.contains("evil") || msg.contains("has space")),
            "{msg}"
        );
    }
    assert_eq!(
        refused(parse(&body("receiver.token", &"f".repeat(64)))),
        "unknown setting"
    );
    assert_eq!(
        refused(parse(r#"{"key":"steam.apikey","value":1}"#)),
        "value must be a string"
    );
    assert_eq!(refused(parse("[]")), "body must be a JSON object");
    assert_eq!(
        refused(parse(&body("steam.apikey", "nope"))),
        "Web API key must be 32 hexadecimal characters"
    );
    // The shapes, edge by edge.
    let ok = |k: &str, v: &str| parse(&body(k, v)).is_ok();
    assert!(ok("steam.id", "76561190000000000"));
    assert!(!ok("steam.id", "765611900000000001"));
    assert!(!ok("steam.id", "7656119000000000٣"), "\\d is ASCII");
    assert!(ok("xbox.openxbl", &"!".repeat(8)));
    assert!(!ok("xbox.openxbl", &"!".repeat(7)));
    assert!(!ok("xbox.openxbl", &"x".repeat(513)));
    assert!(ok("igdb.clientid", &"a".repeat(20)));
    assert!(!ok("igdb.clientid", &"a".repeat(19)));
    assert!(ok("steamgriddb.apikey", &"a".repeat(128)));
    assert!(!ok("steamgriddb.apikey", &"a".repeat(129)));
    assert!(!ok("tailscale.host", "-a.tail1.ts.net"));
    assert!(!ok("tailscale.host", "a.b.tail1.ts.net"));
    assert!(ok("tailscale.host", "a.b.ts.net"));
}

#[test]
fn saving_keeps_the_value_clears_stale_tokens_and_answers_only_the_mask() {
    let mut store = MapStore::default();
    for (k, v) in [
        ("psn.refresh", "OLD"),
        ("igdb.token", "T"),
        ("igdb.token.expires", "1"),
        ("phone.token", "P"),
    ] {
        store.put(k, v);
    }
    let mut heard = Vec::new();
    let mut http = Script::new(vec![]);
    let mut random = counter();
    let mut changed = |k: &str| heard.push(k.to_string());
    let mut pending = None;
    let now = t0;
    let mut a = SetupActions {
        store: &mut store,
        http: &mut http,
        now: &now,
        random: &mut random,
        changed: &mut changed,
        pending: &mut pending,
    };
    let r = a.save(&body("psn.npsso", &npsso())).unwrap();
    let o = obj(&r);
    assert_eq!(o.opt_int_or("stored", 0), 1);
    assert_eq!(o.opt_str("shown"), Some("••••Z9y8"));
    assert!(!r.contains(&npsso()));
    a.save(&body("igdb.secret", &"s".repeat(30))).unwrap();
    assert_eq!(store.get("psn.npsso"), Some(npsso()));
    assert_eq!(store.get("psn.refresh"), None);
    assert_eq!(store.get("igdb.token"), None);
    assert_eq!(store.get("igdb.token.expires"), None);
    assert_eq!(store.get("phone.token").as_deref(), Some("P"));
    assert_eq!(heard, ["psn.npsso", "igdb.secret"]);
}

fn finish(link: &str) -> String {
    serde_json::json!({"action": "finish", "link": link}).to_string()
}

#[test]
fn nintendo_sign_in_starts_with_pkce_and_finishes_with_the_select_this_account_link() {
    let mut store = MapStore::default();
    let token = "eyJhbGciOiJIUzI1NiJ9.".to_string() + &"x".repeat(40) + ".sig";
    let answer = serde_json::json!({"session_token": token, "code": "SESSION"}).to_string();
    let mut http = Script::new(vec![HttpResult::ok(answer.clone())]);
    let mut random = counter();
    let mut changed = |_: &str| {};
    let mut pending: Option<Pending> = None;
    let clock = std::cell::Cell::new(t0());
    let now = || clock.get();
    let mut a = SetupActions {
        store: &mut store,
        http: &mut http,
        now: &now,
        random: &mut random,
        changed: &mut changed,
        pending: &mut pending,
    };
    assert_eq!(
        refused(a.nintendo(r#"{"action":"finish","link":"x"}"#)),
        "No Nintendo sign-in is waiting: start it again"
    );
    let url = obj(&a.nintendo(r#"{"action":"start"}"#).unwrap()).opt_string("url");
    let rest = url
        .strip_prefix("https://accounts.nintendo.com/connect/1.0.0/authorize?")
        .expect(&url);
    let q = query_map(rest);
    assert_eq!(q["client_id"], "54789befb391a838");
    assert_eq!(q["session_token_code_challenge_method"], "S256");
    assert_eq!(q["redirect_uri"], REDIRECT_URI);
    assert!(q["scope"].contains("moonDailySummary"));
    let state = q["state"].clone();
    let order: Vec<&str> = rest.split('&').map(|kv| kv.split('=').next().unwrap()).collect();
    assert_eq!(
        order,
        [
            "state",
            "redirect_uri",
            "client_id",
            "scope",
            "response_type",
            "session_token_code_challenge",
            "session_token_code_challenge_method",
            "theme"
        ]
    );

    assert!(
        refused(a.nintendo(&finish(&format!(
            "https://example.com/#state={state}&session_token_code=C"
        ))))
        .starts_with("That is not")
    );
    assert!(
        refused(a.nintendo(&finish(&format!("{REDIRECT_URI}#state=other&session_token_code=C"))))
            .contains("another sign-in")
    );
    assert!(refused(a.nintendo(&finish(&format!("{REDIRECT_URI}#state={state}")))).contains("no sign-in code"));

    clock.set(Instant {
        second: t0().second + 60,
        nano: 0,
    });
    let done = a
        .nintendo(&finish(&format!(
            "{REDIRECT_URI}#session_state=s&session_token_code=THECODE&state={state}"
        )))
        .unwrap();
    assert_eq!(obj(&done).opt_int_or("stored", 0), 1);
    assert!(!done.contains(&token));
    // Used once: a second finish needs a new start.
    assert!(
        refused(a.nintendo(&finish(&format!("{REDIRECT_URI}#session_token_code=C&state={state}"))))
            .starts_with("No Nintendo sign-in")
    );
    assert_eq!(store.get(nintendo::KEY), Some(token));
    assert_eq!(http.reqs.len(), 1);
    let req = &http.reqs[0];
    assert_eq!(req.method, "POST");
    assert_eq!(req.url, "https://accounts.nintendo.com/connect/1.0.0/api/session_token");
    let form = query_map(&String::from_utf8(req.body.clone().unwrap()).unwrap());
    assert_eq!(form["session_token_code"], "THECODE");
    // The verifier sent is the one whose S256 hash went in the authorize address.
    assert_eq!(
        q["session_token_code_challenge"],
        challenge(&form["session_token_code_verifier"])
    );
    assert!(req.min_spacing_ms >= 1000);
    assert!(!req.follow_redirects);
}

#[test]
fn nintendo_refusals_and_old_sign_ins_say_what_to_do() {
    let mut store = MapStore::default();
    let refusal = HttpResult::failure(400, r#"{"error":"invalid_grant","session_token_code":"C"}"#);
    let mut http = Script::new(vec![refusal.clone(), refusal]);
    let mut random = counter();
    let mut changed = |_: &str| {};
    let mut pending = None;
    let clock = std::cell::Cell::new(t0());
    let now = || clock.get();
    let mut a = SetupActions {
        store: &mut store,
        http: &mut http,
        now: &now,
        random: &mut random,
        changed: &mut changed,
        pending: &mut pending,
    };
    let url = obj(&a.nintendo(r#"{"action":"start"}"#).unwrap()).opt_string("url");
    let state = query_map(url.split_once('?').unwrap().1)["state"].clone();
    let link = finish(&format!("{REDIRECT_URI}#session_token_code=C&state={state}"));
    let msg = refused(a.nintendo(&link));
    assert!(msg.contains("HTTP 400") && !msg.contains("invalid_grant"), "{msg}");
    clock.set(Instant {
        second: t0().second + 15 * 60,
        nano: 0,
    });
    assert!(
        !refused(a.nintendo(&link)).contains("too old"),
        "exactly fifteen minutes is not too old"
    );
    clock.set(Instant {
        second: t0().second + 16 * 60,
        nano: 0,
    });
    assert!(refused(a.nintendo(&link)).contains("too old"));
    assert!(store.0.is_empty());
}

#[test]
fn nintendo_answers_and_links_are_checked() {
    assert_eq!(nintendo::session_token(r#"{"session_token":"short"}"#), None);
    assert_eq!(
        nintendo::session_token(&format!(r#"{{"session_token":"{}"}}"#, "a b".repeat(8))),
        None
    );
    assert_eq!(nintendo::session_token("nope"), None);
    let rate = |r: HttpResult| refused(nintendo::exchange(&mut Script::new(vec![r]), "C", "V"));
    assert_eq!(
        rate(HttpResult::RateLimited {
            retry_after_seconds: None
        }),
        "Nintendo is rate limiting; try again in a minute"
    );
    assert_eq!(
        rate(HttpResult::NetworkError { what: "timeout".into() }),
        "Playd could not reach Nintendo (timeout)"
    );
    assert_eq!(
        rate(HttpResult::ok("{}")),
        "Nintendo's answer had no session token; start again"
    );
    // Base64url without padding, as java.util.Base64.
    assert_eq!(b64url(b""), "");
    assert_eq!(b64url(b"f"), "Zg");
    assert_eq!(b64url(b"fo"), "Zm8");
    assert_eq!(b64url(b"foo"), "Zm9v");
    assert_eq!(b64url(&[0xfb, 0xff]), "-_8");
    // RFC 7636's example verifier and challenge.
    assert_eq!(
        challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    );
    let p = Pending {
        verifier: "v".into(),
        state: "S".into(),
        url: String::new(),
        at: t0(),
    };
    // A later parameter of the same name wins; values are form-decoded.
    assert_eq!(
        nintendo::code(
            &format!("  {REDIRECT_URI}#state=x&session_token_code=a%2Bb+c&state=S \n"),
            &p,
            t0()
        )
        .unwrap(),
        "a+b c"
    );
    assert!(
        nintendo::code("not a uri at all", &p, t0())
            .unwrap_err()
            .0
            .starts_with("That is not")
    );
}

// ---- the sign-in code ----

fn now() -> Instant {
    Instant::parse("2026-12-22T14:00:00Z").unwrap()
}

fn plus(i: Instant, s: i64) -> Instant {
    Instant {
        second: i.second + s,
        nano: i.nano,
    }
}

/// Not secure: a counter, so the test is repeatable.
fn picks() -> impl FnMut(u32) -> u32 {
    let mut n = 0_u32;
    move |bound| {
        n = n.wrapping_mul(1_103_515_245).wrapping_add(12_345);
        (n >> 8) % bound
    }
}

#[test]
fn a_code_is_two_groups_of_four_from_the_unambiguous_alphabet_and_only_its_hash_is_kept() {
    let mut store = MapStore::default();
    let code = sign_in_code::issue(&mut store, now(), &mut picks());
    let (a, b) = code.split_once('-').unwrap();
    for part in [a, b] {
        assert_eq!(part.chars().count(), 4);
        assert!(part.chars().all(|c| ALPHABET.contains(c)), "{code}");
    }
    for c in "ILO01".chars() {
        assert!(!ALPHABET.contains(c));
    }
    let kept = store.get(KEY).unwrap();
    assert!(!kept.contains(&code.replace('-', "")));
    assert_eq!(obj(&kept).opt_long_or("expires", 0), (now().second + VALID) * 1000);
}

#[test]
fn the_right_code_works_once_forgiving_case_spaces_and_dashes() {
    let mut store = MapStore::default();
    let mut r = picks();
    let code = sign_in_code::issue(&mut store, now(), &mut r);
    let typed = format!(" {} ", code.to_lowercase().replace('-', " "));
    assert_eq!(
        sign_in_code::redeem(&mut store, &typed, plus(now(), 60)),
        Redeemed::Ok { first: true }
    );
    assert_eq!(store.get(KEY), None, "a used code is gone");
    assert_eq!(
        sign_in_code::redeem(&mut store, &code, plus(now(), 61)),
        Redeemed::Refused
    );
    let again = sign_in_code::issue(&mut store, now(), &mut r);
    assert_eq!(
        sign_in_code::redeem(&mut store, &again, now()),
        Redeemed::Ok { first: false },
        "the token is shown only after the first sign-in ever"
    );
    assert_eq!(store.get(sign_in_code::OWNER).as_deref(), Some("2026-12-22T14:01:00Z"));
}

#[test]
fn five_wrong_tries_use_the_code_up() {
    let mut store = MapStore::default();
    let code = sign_in_code::issue(&mut store, now(), &mut picks());
    for _ in 0..MAX_TRIES {
        assert_eq!(sign_in_code::redeem(&mut store, "AAAA-AAAA", now()), Redeemed::Refused);
    }
    assert_eq!(store.get(KEY), None);
    assert_eq!(sign_in_code::redeem(&mut store, &code, now()), Redeemed::Refused);
}

#[test]
fn an_expired_code_is_refused_and_removed_and_a_new_one_replaces_the_old() {
    let mut store = MapStore::default();
    let mut r = picks();
    let old = sign_in_code::issue(&mut store, now(), &mut r);
    let code = sign_in_code::issue(&mut store, now(), &mut r);
    if old != code {
        assert_eq!(sign_in_code::redeem(&mut store, &old, now()), Redeemed::Refused);
    }
    assert_eq!(
        sign_in_code::redeem(&mut store, &code, plus(now(), VALID)),
        Redeemed::Refused
    );
    assert_eq!(store.get(KEY), None);
    assert_eq!(
        sign_in_code::redeem(&mut MapStore::default(), &code, now()),
        Redeemed::Refused
    );
    assert_eq!(VALID, 15 * 60);
}

#[test]
fn input_is_normalised_as_kotlin_does() {
    assert_eq!(sign_in_code::normalise("ab-cd ef_gh"), "ABCDEFGH");
    // Upper-casing first: ß becomes SS, kept; ı (dotless i) becomes I.
    assert_eq!(sign_in_code::normalise("ßı"), "SSI");
}
