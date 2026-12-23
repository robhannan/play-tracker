//! WP17 S1: the 3DS uploader's token and pairing code on both hosts (`playd_core::setup::pair_3ds`). The home
//! server's Settings and the SHIELD's status screen call [`issue`]; the 3DS calls `POST /v1/pair-3ds` ([`route`]).
//! The log says only that a code was made or a 3DS paired, never a code or the token.
use crate::{Host, Response, SecretStore, cli::CodeStore, journal, receiver::body};
use playd_core::{
    json::{OrgJson, Value},
    receiver::*,
    setup::pair_3ds::{self, Redeemed},
    zone::Instant,
};
use serde_json::json;
use std::io::Read;

pub use pair_3ds::TOKEN;

/// The 3DS's token, empty until the first code made it.
pub fn token(host: &dyn Host) -> String {
    host.secrets().get(TOKEN).unwrap_or_default()
}

/// A new pairing code (`ABCD-EFGH`), replacing any other; makes the 3DS's token the first time.
pub fn issue(secrets: &dyn SecretStore, now: Instant, random: &mut dyn FnMut(&mut [u8])) -> String {
    let _lock = pair_3ds::LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let made = !secrets.has(TOKEN);
    let code = pair_3ds::issue(&mut CodeStore(secrets), now, random);
    if made {
        journal::log("3ds token generated");
    }
    journal::log("3DS pairing code made");
    code
}

/// `POST /v1/pair-3ds`, no authorisation: `{"code":"ABCD-EFGH"}` answers `{"token"}`; a wrong, expired, used or
/// unmade code is a bare 401, more than [`pair_3ds::MAX_PER_MINUTE`] tries in a minute a 429.
pub fn route(head: &Head, input: &mut impl Read, host: &dyn Host) -> Result<Response, Response> {
    let bytes = body(head, input, pair_3ds::MAX_BODY)?;
    let code = match serde_json::from_slice::<Value>(&bytes) {
        Ok(Value::Object(o)) => o.opt_str("code").map(str::to_owned),
        _ => None,
    }
    .ok_or_else(|| Response::error(400, "bad request"))?;
    let redeemed = {
        let _lock = pair_3ds::LOCK.lock().unwrap_or_else(|e| e.into_inner());
        pair_3ds::redeem(&mut CodeStore(host.secrets()), &code, host.now())
    };
    match redeemed {
        Redeemed::Token(token) => {
            journal::log("3DS paired");
            Ok(Response::json(200, json!({ "token": token })))
        }
        Redeemed::Refused => Err(UNAUTHORIZED.into()),
        Redeemed::Limited => Err(Response::error(429, "too many tries")),
    }
}
