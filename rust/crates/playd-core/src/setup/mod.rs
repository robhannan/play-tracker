//! `setup/`: Settings, "Accounts and keys" (`Setup.kt`): the integrations' setup values, saved from the report
//! (`POST /v1/setup`) into the secrets store under the keys `tools/push-secret` uses. A plain value is shown in full; a
//! secret only as its last four characters ([`mask`]) and is never sent back whole. Also the home server's sign-in code
//! ([`sign_in_code`]) and the Nintendo Account sign-in ([`nintendo`]).

pub mod nintendo;
pub mod sign_in_code;

use crate::http::Http;
use crate::json::{JsonObject, OrgJson, Value, org_json_string, utf16_len};
use crate::kt;
use crate::model::InvalidObservation;
use crate::text::{kt_trim, lowercase};
use crate::zone::Instant;

fn invalid(m: impl Into<String>) -> InvalidObservation {
    InvalidObservation(m.into())
}

/// `Setup.Field`: one value of an integration.
#[derive(Clone, Copy, Debug)]
pub struct Field {
    pub key: &'static str,
    pub label: &'static str,
    pub secret: bool,
    /// Where the value comes from, shown under the field.
    pub hint: &'static str,
    check: fn(&str) -> Option<String>,
    /// What the error says when the check refuses a value.
    pub shape: &'static str,
}

impl Field {
    /// `normalise`: the value to keep (of the trimmed input), or `None` when it is not this field's shape.
    pub fn normalise(&self, raw: &str) -> Option<String> {
        (self.check)(kt_trim(raw))
    }
}

/// `Setup.Integration`.
#[derive(Clone, Copy, Debug)]
pub struct Integration {
    pub id: &'static str,
    pub name: &'static str,
    /// The `runs` source whose last run tells whether the values work; `None` when nothing runs with them.
    pub source: Option<&'static str>,
    pub fields: &'static [Field],
    pub note: Option<&'static str>,
}

fn class(v: &str, min: usize, max: usize, ok: fn(u8) -> bool) -> Option<String> {
    ((min..=max).contains(&v.len()) && v.bytes().all(ok)).then(|| v.to_string())
}

fn steam_id(v: &str) -> Option<String> {
    (v.len() == 17 && v.starts_with("7656119") && v.bytes().all(|c| c.is_ascii_digit())).then(|| v.to_string())
}

fn hex32(v: &str) -> Option<String> {
    class(v, 32, 32, |c| c.is_ascii_hexdigit())
}

fn alnum64(v: &str) -> Option<String> {
    class(v, 64, 64, |c| c.is_ascii_alphanumeric())
}

/// `TOKEN`: printable ASCII without spaces, 8 to 512 characters.
fn token(v: &str) -> Option<String> {
    class(v, 8, 512, |c| (b'!'..=b'~').contains(&c))
}

fn alnum20_64(v: &str) -> Option<String> {
    class(v, 20, 64, |c| c.is_ascii_alphanumeric())
}

fn alnum16_128(v: &str) -> Option<String> {
    class(v, 16, 128, |c| c.is_ascii_alphanumeric())
}

fn tailscale(v: &str) -> Option<String> {
    tailscale_host(Some(v))
}

/// `[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?`.
fn is_label(s: &str) -> bool {
    let b = s.as_bytes();
    (1..=63).contains(&b.len())
        && b.iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'-')
        && b[0] != b'-'
        && b[b.len() - 1] != b'-'
}

/// `report.ReportLink.tailscaleHost`: only a full MagicDNS machine name (`machine.tailnet.ts.net`), lower-cased, without a
/// final dot.
pub fn tailscale_host(value: Option<&str>) -> Option<String> {
    let t = kt_trim(value?);
    let host = lowercase(t.strip_suffix('.').unwrap_or(t));
    let parts: Vec<&str> = host.split('.').collect();
    (parts.len() == 4 && is_label(parts[0]) && is_label(parts[1]) && host.ends_with(".ts.net")).then_some(host)
}

pub const STEAM_ID: &str = "steam.id";

/// `INTEGRATIONS`, in Settings' order.
pub const INTEGRATIONS: [Integration; 7] = [
    Integration {
        id: "steam",
        name: "Steam",
        source: Some("steam"),
        fields: &[
            Field {
                key: STEAM_ID,
                label: "SteamID64",
                secret: false,
                hint: "17 digits starting 7656119: your profile's number (steamid.io finds it). The profile's Game details must be Public.",
                check: steam_id,
                shape: "17 digits starting 7656119",
            },
            Field {
                key: "steam.apikey",
                label: "Web API key",
                secret: true,
                hint: "steamcommunity.com/dev/apikey",
                check: hex32,
                shape: "32 hexadecimal characters",
            },
        ],
        note: None,
    },
    Integration {
        id: "psn",
        name: "PlayStation",
        source: Some("psn"),
        fields: &[Field {
            key: "psn.npsso",
            label: "NPSSO",
            secret: true,
            hint: "Sign in at playstation.com, then copy the npsso value shown at ca.account.sony.com/api/v1/ssocookie. Saving it replaces the stored refresh token.",
            check: alnum64,
            shape: "64 letters and digits",
        }],
        note: None,
    },
    Integration {
        id: "xbox",
        name: "Xbox",
        source: Some("xbox"),
        fields: &[Field {
            key: "xbox.openxbl",
            label: "OpenXBL API key",
            secret: true,
            hint: "Sign in at xbl.io with your Xbox account and create an API key.",
            check: token,
            shape: "8 to 512 characters without spaces",
        }],
        note: None,
    },
    Integration {
        id: "nintendo",
        name: "Nintendo",
        source: Some("nintendo"),
        fields: &[],
        note: Some(
            "Sign in with your Nintendo Account (the Parental Controls app's sign-in). Nintendo's page ends on a Select this account button: copy that button's link and paste it here.",
        ),
    },
    Integration {
        id: "igdb",
        name: "IGDB game details",
        source: Some("igdb"),
        fields: &[
            Field {
                key: "igdb.clientid",
                label: "Twitch client ID",
                secret: false,
                hint: "An application at dev.twitch.tv/console (category: Application Integration).",
                check: alnum20_64,
                shape: "20 to 64 letters and digits",
            },
            Field {
                key: "igdb.secret",
                label: "Twitch client secret",
                secret: true,
                hint: "The same application's secret. Saving either value makes the app fetch a new IGDB token.",
                check: alnum20_64,
                shape: "20 to 64 letters and digits",
            },
        ],
        note: None,
    },
    Integration {
        id: "sgdb",
        name: "SteamGridDB artwork",
        source: Some("sgdb"),
        fields: &[Field {
            key: "steamgriddb.apikey",
            label: "API key",
            secret: true,
            hint: "steamgriddb.com/profile/preferences/api. Without it artwork comes from the platforms only.",
            check: alnum16_128,
            shape: "16 to 128 letters and digits",
        }],
        note: None,
    },
    Integration {
        id: "tailscale",
        name: "Tailscale",
        source: None,
        fields: &[Field {
            key: "tailscale.host",
            label: "Tailscale name",
            secret: false,
            hint: "The full MagicDNS name of the machine Playd runs on, from the Tailscale admin console, like playd.tail1234.ts.net. Used for the Tailscale link and phone pairing.",
            check: tailscale,
            shape: "a name like playd.tail1234.ts.net",
        }],
        note: None,
    },
];

/// `field`.
pub fn field(key: &str) -> Option<&'static Field> {
    INTEGRATIONS.iter().flat_map(|i| i.fields.iter()).find(|f| f.key == key)
}

/// `SHOWN_KEYS`: every key Settings shows, including the Nintendo session set by a sign-in rather than a field.
pub fn shown_keys() -> Vec<&'static str> {
    INTEGRATIONS
        .iter()
        .flat_map(|i| i.fields.iter().map(|f| f.key))
        .chain([nintendo::KEY])
        .collect()
}

/// `mask`: a secret as Settings shows it: the last four characters, or only dots when it is too short for that to be safe.
pub fn mask(value: &str) -> String {
    if utf16_len(value) >= 16 {
        format!("••••{}", kt::take_last_utf16(value, 4))
    } else {
        "••••".into()
    }
}

/// `shown`: a plain value in full, a secret masked, `None` when nothing is stored.
pub fn shown(key: &str, stored: Option<&str>) -> Option<String> {
    let v = stored.filter(|v| !v.is_empty())?;
    Some(if field(key).is_some_and(|f| !f.secret) {
        v.to_string()
    } else {
        mask(v)
    })
}

/// `clears`: stored keys that a new value for `key` makes stale.
pub fn clears(key: &str) -> &'static [&'static str] {
    match key {
        "psn.npsso" => &["psn.refresh"],
        "igdb.clientid" | "igdb.secret" => &["igdb.token", "igdb.token.expires"],
        _ => &[],
    }
}

/// `Setup.Change`.
#[derive(Clone, Debug)]
pub struct Change {
    pub field: &'static Field,
    pub value: String,
}

/// The body as an object; org.json's `JSONObject(text)` also takes some non-JSON (and refuses repeated keys, where serde
/// keeps the last).
fn object(body: &str) -> Result<JsonObject, InvalidObservation> {
    match serde_json::from_str::<Value>(body) {
        Ok(Value::Object(o)) => Ok(o),
        _ => Err(invalid("body must be a JSON object")),
    }
}

/// `parse`: `{"key":"…","value":"…"}`: a known field and a value of its shape. The value is never quoted in an error.
pub fn parse(body: &str) -> Result<Change, InvalidObservation> {
    let o = object(body)?;
    if o.len() != 2 {
        return Err(invalid("expected key and value"));
    }
    let field = field(o.opt_str("key").unwrap_or("")).ok_or_else(|| invalid("unknown setting"))?;
    let raw = o.opt_str("value").ok_or_else(|| invalid("value must be a string"))?;
    let value = field
        .normalise(raw)
        .ok_or_else(|| invalid(format!("{} must be {}", field.label, field.shape)))?;
    Ok(Change { field, value })
}

/// `SetupStore` (and `SignInCode.Store`): where the setup values live: the secrets store, a map in tests.
pub trait SetupStore {
    fn get(&self, key: &str) -> Option<String>;
    fn put(&mut self, key: &str, value: &str);
    fn remove(&mut self, key: &str);
}

fn answer(key: &str, shown_value: Option<String>) -> String {
    let mut o = JsonObject::new();
    o.insert("stored".into(), 1.into());
    o.insert("key".into(), key.into());
    // JSONObject.put(name, null) removes the key
    if let Some(s) = shown_value {
        o.insert("shown".into(), s.into());
    }
    org_json_string(&Value::Object(o))
}

/// `SetupActions`: the two Settings routes on plain inputs. [`SetupActions::save`] keeps one value (`POST /v1/setup`);
/// [`SetupActions::nintendo`] runs the Nintendo sign-in (`POST /v1/setup/nintendo`). Answers hold only [`shown`] values;
/// `changed` hears the key of each value kept. The caller serialises calls (Kotlin's `@Volatile` pending sign-in).
pub struct SetupActions<'a> {
    pub store: &'a mut dyn SetupStore,
    pub http: &'a mut dyn Http,
    pub now: &'a dyn Fn() -> Instant,
    /// Fills a buffer with secure random bytes (`SecureRandom.nextBytes`).
    pub random: &'a mut dyn FnMut(&mut [u8]),
    pub changed: &'a mut dyn FnMut(&str),
    /// The sign-in waiting for its link (kept by the caller between requests).
    pub pending: &'a mut Option<nintendo::Pending>,
}

impl SetupActions<'_> {
    pub fn save(&mut self, body: &str) -> Result<String, InvalidObservation> {
        let c = parse(body)?;
        self.store.put(c.field.key, &c.value);
        for k in clears(c.field.key) {
            self.store.remove(k);
        }
        (self.changed)(c.field.key);
        Ok(answer(c.field.key, shown(c.field.key, Some(&c.value))))
    }

    pub fn nintendo(&mut self, body: &str) -> Result<String, InvalidObservation> {
        let o = object(body)?;
        match o.opt_str("action") {
            Some("start") => {
                let p = nintendo::start(self.random, (self.now)());
                let url = p.url.clone();
                *self.pending = Some(p);
                let mut a = JsonObject::new();
                a.insert("url".into(), url.into());
                Ok(org_json_string(&Value::Object(a)))
            }
            Some("finish") => {
                let p = self
                    .pending
                    .as_ref()
                    .ok_or_else(|| invalid("No Nintendo sign-in is waiting: start it again"))?;
                let link = o
                    .opt_str("link")
                    .ok_or_else(|| invalid("Paste the Select this account link"))?;
                let code = nintendo::code(link, p, (self.now)())?;
                let token = nintendo::exchange(self.http, &code, &p.verifier)?;
                *self.pending = None;
                self.store.put(nintendo::KEY, &token);
                (self.changed)(nintendo::KEY);
                Ok(answer(nintendo::KEY, shown(nintendo::KEY, Some(&token))))
            }
            _ => Err(invalid("unknown action")),
        }
    }
}
