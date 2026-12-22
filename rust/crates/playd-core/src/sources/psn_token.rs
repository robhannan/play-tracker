//! `PsnTokenCall.kt`: the PSN token endpoint call, shared by the PSN source and the trophy phase: the request shape and what
//! counts as "rejected". Tokens are never logged or put in an error.

use super::psn::{PsnTokens, parse_tokens};
use crate::http::{HttpRequest, HttpResult, url_encode};

pub const AUTH_BASE: &str = "https://ca.account.sony.com/api/authz/v3/oauth";
pub const SCOPE: &str = "psn:mobile.v2.core psn:clientapp";

/// Public client credentials of the PlayStation Android app (client_id:secret), the same for every user; not account secrets.
const BASIC: &str = "Basic MDk1MTUxNTktNzIzNy00MzcwLTliNDAtMzgwNmU2N2MwODkxOnVjUGprYTV0bnRCMktxc1A=";

/// `form`: `k=v&…`, both URL-encoded.
pub fn form(kv: &[(&str, &str)]) -> String {
    kv.iter()
        .map(|(k, v)| format!("{}={}", url_encode(k), url_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

/// `refreshBody`.
pub fn refresh_body(refresh: &str) -> String {
    form(&[
        ("refresh_token", refresh),
        ("grant_type", "refresh_token"),
        ("token_format", "jwt"),
        ("scope", SCOPE),
    ])
}

/// `request`: the POST to the token endpoint with a form `body`.
pub fn request(body: &str) -> HttpRequest {
    HttpRequest {
        method: "POST".into(),
        headers: vec![
            ("Content-Type".into(), "application/x-www-form-urlencoded".into()),
            ("Authorization".into(), BASIC.into()),
        ],
        body: Some(body.as_bytes().to_vec()),
        ..HttpRequest::get(format!("{AUTH_BASE}/token"))
    }
}

/// `Reply`.
#[derive(Clone, Debug, PartialEq)]
pub enum Reply {
    Tokens(PsnTokens),
    /// Sony answered 400..403: the grant (refresh token, code) is no longer good.
    Rejected,
    /// 200 with a body that has no access token.
    NotUnderstood,
    /// Anything else (429, 5xx, network): the failure for the caller to word.
    Failed(HttpResult),
}

/// `interpret`.
pub fn interpret(r: &HttpResult) -> Reply {
    match r {
        HttpResult::Ok { body, .. } => parse_tokens(body).map_or(Reply::NotUnderstood, Reply::Tokens),
        HttpResult::Failure { status, .. } if (400..=403).contains(status) => Reply::Rejected,
        _ => Reply::Failed(r.clone()),
    }
}
