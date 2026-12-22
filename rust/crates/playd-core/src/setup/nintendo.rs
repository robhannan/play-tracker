//! `setup/NintendoSignIn.kt`: the Nintendo Account sign-in for Parental Controls, PKCE with the Parental Controls app's
//! client id. [`start`] makes no request: it answers the authorize address and the caller keeps the verifier and state in
//! memory ([`MAX_AGE`]). The user pastes the Select this account button's link; [`code`] checks its state and
//! [`exchange`] trades the code for the session token (`nintendo.session`). Errors never quote the link, code or token.

use sha2::{Digest, Sha256};

use super::invalid;
use crate::http::{Http, HttpRequest, HttpResult, url_decode, url_encode};
use crate::json::{OrgJson, Value, utf16_len};
use crate::model::InvalidObservation;
use crate::text::kt_trim;
use crate::zone::Instant;

pub const KEY: &str = "nintendo.session";
const CLIENT_ID: &str = "54789befb391a838";
pub const REDIRECT_URI: &str = "npf54789befb391a838://auth";
const NA: &str = "https://accounts.nintendo.com/connect/1.0.0";
/// Seconds.
pub const MAX_AGE: i64 = 15 * 60;
const SCOPE: &str = "openid user user.mii moonUser:administration moonDevice:create moonOwnedDevice:administration \
moonParentalControlSetting moonParentalControlSetting:update moonParentalControlSettingState \
moonPairingState moonSmartDevice:administration moonDailySummary moonMonthlySummary";

/// `Pending`: a started sign-in.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Pending {
    pub verifier: String,
    pub state: String,
    pub url: String,
    pub at: Instant,
}

/// `Base64.getUrlEncoder().withoutPadding()`.
pub fn b64url(bytes: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = chunk
            .iter()
            .enumerate()
            .fold(0_u32, |acc, (i, &b)| acc | (u32::from(b) << (16 - 8 * i)));
        for i in 0..=chunk.len() {
            out.push(A[((n >> (18 - 6 * i)) & 63) as usize] as char);
        }
    }
    out
}

/// The S256 challenge of a verifier.
pub fn challenge(verifier: &str) -> String {
    b64url(&Sha256::digest(verifier.as_bytes()))
}

/// `start`: a verifier and a state of 32 random bytes each (`random` fills a buffer, verifier first), and the authorize
/// address.
pub fn start(random: &mut dyn FnMut(&mut [u8]), now: Instant) -> Pending {
    let mut v = [0_u8; 32];
    random(&mut v);
    let mut s = [0_u8; 32];
    random(&mut s);
    let verifier = b64url(&v);
    let state = b64url(&s);
    let q = [
        ("state", state.as_str()),
        ("redirect_uri", REDIRECT_URI),
        ("client_id", CLIENT_ID),
        ("scope", SCOPE),
        ("response_type", "session_token_code"),
        ("session_token_code_challenge", &challenge(&verifier)),
        ("session_token_code_challenge_method", "S256"),
        ("theme", "login_form"),
    ]
    .iter()
    .map(|(k, v)| format!("{k}={}", url_encode(v)))
    .collect::<Vec<_>>()
    .join("&");
    Pending {
        url: format!("{NA}/authorize?{q}"),
        verifier,
        state,
        at: now,
    }
}

/// `code`: the session_token_code in a pasted Select this account link, after checking it belongs to `p` and `p` is
/// recent.
pub fn code(link: &str, p: &Pending, now: Instant) -> Result<String, InvalidObservation> {
    let nanos = |i: Instant| i128::from(i.second) * 1_000_000_000 + i128::from(i.nano);
    if nanos(now) - nanos(p.at) > i128::from(MAX_AGE) * 1_000_000_000 {
        return Err(invalid("That Nintendo sign-in is too old: start it again"));
    }
    let t = kt_trim(link);
    let u = crate::art::uri::parse(t).map_err(|_| invalid("That is not the Select this account link"))?;
    if !t.starts_with(&format!("{REDIRECT_URI}#")) {
        return Err(invalid(format!(
            "That is not the Select this account link (it starts {REDIRECT_URI}#)"
        )));
    }
    let mut params: Vec<(String, String)> = Vec::new();
    for kv in u.raw_fragment.as_deref().unwrap_or("").split('&') {
        let Some(i) = kv.find('=').filter(|&i| i > 0) else {
            continue;
        };
        let k = url_decode(&kv[..i]).map_err(|_| invalid("That is not the Select this account link"))?;
        let v = url_decode(&kv[i + 1..]).map_err(|_| invalid("That is not the Select this account link"))?;
        params.retain(|(x, _)| *x != k);
        params.push((k, v));
    }
    let get = |k: &str| params.iter().find(|(x, _)| x == k).map(|(_, v)| v.as_str());
    if get("state") != Some(p.state.as_str()) {
        return Err(invalid(
            "That link is from another sign-in: start it again and use the new link",
        ));
    }
    get("session_token_code")
        .filter(|c| !c.is_empty())
        .map(str::to_string)
        .ok_or_else(|| invalid("That link has no sign-in code: copy the button's link, not the page address"))
}

/// The session_token request's form.
pub fn exchange_form(code: &str, verifier: &str) -> String {
    format!(
        "client_id={}&session_token_code={}&session_token_code_verifier={}",
        url_encode(CLIENT_ID),
        url_encode(code),
        url_encode(verifier)
    )
}

/// The session_token request (Nintendo is an unofficial API: at least a second between requests).
pub fn exchange_request(code: &str, verifier: &str) -> HttpRequest {
    HttpRequest {
        url: format!("{NA}/api/session_token"),
        method: "POST".into(),
        headers: vec![
            ("Content-Type".into(), "application/x-www-form-urlencoded".into()),
            ("Accept".into(), "application/json".into()),
            ("User-Agent".into(), "NASDKAPI; Android".into()),
        ],
        body: Some(exchange_form(code, verifier).into_bytes()),
        min_spacing_ms: 1100,
        follow_redirects: false,
        timeout_ms: Some(8000),
    }
}

/// The session token in Nintendo's answer: 16 to 8192 printable ASCII characters without spaces.
pub fn session_token(body: &str) -> Option<String> {
    let o = match serde_json::from_str::<Value>(body) {
        Ok(Value::Object(o)) => o,
        _ => return None,
    };
    o.opt_str("session_token")
        .filter(|t| (16..=8192).contains(&utf16_len(t)) && t.chars().all(|c| ('!'..='~').contains(&c)))
        .map(str::to_string)
}

/// `exchange`: POSTs the code and verifier to Nintendo's session_token endpoint and returns the session token.
pub fn exchange(http: &mut dyn Http, code: &str, verifier: &str) -> Result<String, InvalidObservation> {
    let body = match http.request(&exchange_request(code, verifier)) {
        HttpResult::Ok { body, .. } => body,
        HttpResult::Failure { status, .. } => {
            return Err(invalid(format!(
                "Nintendo did not accept that link (HTTP {status}); it can be used only once, so start again"
            )));
        }
        HttpResult::RateLimited { .. } => return Err(invalid("Nintendo is rate limiting; try again in a minute")),
        HttpResult::NetworkError { what } => return Err(invalid(format!("Playd could not reach Nintendo ({what})"))),
    };
    session_token(&body).ok_or_else(|| invalid("Nintendo's answer had no session token; start again"))
}
