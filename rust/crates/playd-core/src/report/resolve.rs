//! `report/Resolve.kt` (WP16 R4c): the bodies of `POST /v1/resolve` and `POST /v1/art`, and the `alias`, `assign` and
//! `visibility` observations a resolve stores. `KeyRef.catalogueTitle` is not ported here.
//!
//! Bodies are read with serde, which refuses the non-JSON org.json's `JSONObject(text)` and `JSONArray(text)` accept
//! (as R2d's `parse_body`s do); both answer "body is not JSON".

use serde_json::Value;

use crate::art::decision::key_json;
use crate::art::image_choice::ImageChoice;
use crate::art::sgdb::sgdb_id;
use crate::igdb::{IgdbRef, igdb_id};
use crate::json::{JNum, JsonObject, OrgJson, org_json_string, utf16_len};
use crate::model::{InvalidObservation, Kind, MAX_PAYLOAD, Observation};
use crate::report::report_data::KeyRef;
use crate::text::kt_trim;
use crate::zone::Instant;

pub const MAX_ACTIONS: usize = 32;
pub const MAX_KEYS: usize = 64;
pub const MAX_PART: usize = 200;

/// `ResolveAction`: what the user asked for on the page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ResolveAction {
    /// Join the games of keys `a` and `b`.
    Merge {
        a: KeyRef,
        b: KeyRef,
    },
    /// Detach `keys` from their games; with `together` the detached keys are joined to each other.
    Split {
        keys: Vec<KeyRef>,
        together: bool,
    },
    /// The game `a` belongs to takes its name from `a`.
    Primary {
        a: KeyRef,
    },
    /// Forget the user's earlier merges, splits and primary choices of `keys`.
    Reset {
        keys: Vec<KeyRef>,
    },
    Visibility {
        keys: Vec<KeyRef>,
        hidden: bool,
    },
    /// Name the game of the console `device` interval that began at `start`.
    Assign {
        device: String,
        start: String,
        game: KeyRef,
    },
}

impl ResolveAction {
    /// `javaClass.simpleName`, for the log line.
    pub fn name(&self) -> &'static str {
        match self {
            ResolveAction::Merge { .. } => "Merge",
            ResolveAction::Split { .. } => "Split",
            ResolveAction::Primary { .. } => "Primary",
            ResolveAction::Reset { .. } => "Reset",
            ResolveAction::Visibility { .. } => "Visibility",
            ResolveAction::Assign { .. } => "Assign",
        }
    }
}

fn invalid(msg: impl Into<String>) -> InvalidObservation {
    InvalidObservation(msg.into())
}

/// `parse`: one JSON object, or an array of 1 to [`MAX_ACTIONS`].
pub fn parse(text: &str) -> Result<Vec<ResolveAction>, InvalidObservation> {
    let t = kt_trim(text);
    let items = match serde_json::from_str::<Value>(t) {
        Ok(Value::Array(a)) if t.starts_with('[') => a,
        Ok(o @ Value::Object(_)) if !t.starts_with('[') => vec![o],
        _ => return Err(invalid("body is not JSON")),
    };
    if items.is_empty() || items.len() > MAX_ACTIONS {
        return Err(invalid(format!("between 1 and {MAX_ACTIONS} actions")));
    }
    items
        .iter()
        .enumerate()
        .map(|(i, it)| {
            it.as_object()
                .ok_or_else(|| invalid("not an object"))
                .and_then(one)
                .map_err(|e| invalid(format!("action {i}: {}", e.0)))
        })
        .collect()
}

fn one(o: &JsonObject) -> Result<ResolveAction, InvalidObservation> {
    Ok(match o.opt_str("action") {
        Some("merge") => {
            let a = key(o.opt("a"), "a")?;
            let b = key(o.opt("b"), "b")?;
            if a == b {
                return Err(invalid("a and b are the same game key"));
            }
            ResolveAction::Merge { a, b }
        }
        Some("split") => ResolveAction::Split {
            keys: keys(o)?,
            together: o.opt("together") != Some(&Value::Bool(false)),
        },
        Some("primary") => ResolveAction::Primary {
            a: key(o.opt("a"), "a")?,
        },
        Some("reset") => ResolveAction::Reset { keys: keys(o)? },
        Some(action @ ("hide" | "restore")) => ResolveAction::Visibility {
            keys: keys(o)?,
            hidden: action == "hide",
        },
        Some("assign") => {
            let iv = o
                .opt_object("interval")
                .ok_or_else(|| invalid("interval must be an object"))?;
            let device = iv.opt_str("device").map(kt_trim).unwrap_or_default();
            if device.is_empty() || utf16_len(device) > 32 {
                return Err(invalid("interval.device is required"));
            }
            let start = iv
                .opt_str("start")
                .ok_or_else(|| invalid("interval.start is required"))?;
            if Instant::parse(start).is_none() {
                return Err(invalid("interval.start must be an ISO-8601 UTC time"));
            }
            ResolveAction::Assign {
                device: device.to_string(),
                start: start.to_string(),
                game: key(o.opt("game"), "game")?,
            }
        }
        _ => {
            return Err(invalid(
                "action must be merge, split, primary, reset, hide, restore or assign",
            ));
        }
    })
}

/// `Resolve.ArtChoice`: the body of `POST /v1/art`.
#[derive(Clone, Debug, PartialEq)]
pub struct ArtChoice {
    pub keys: Vec<KeyRef>,
    pub use_platform: bool,
    pub sgdb_id: Option<i64>,
    pub igdb: Option<IgdbRef>,
    pub image_choice: Option<ImageChoice>,
}

impl ArtChoice {
    fn new(keys: Vec<KeyRef>, use_platform: bool) -> ArtChoice {
        ArtChoice {
            keys,
            use_platform,
            sgdb_id: None,
            igdb: None,
            image_choice: None,
        }
    }
}

/// `Int` or `Long` (`is Int`, `is Long`): org.json's integer forms; anything else is not one.
fn long(v: Option<&Value>) -> Option<i64> {
    match v {
        Some(Value::Number(n)) => match JNum::of(n) {
            JNum::Integer(i) => Some(i64::from(i)),
            JNum::Long(l) => Some(l),
            _ => None,
        },
        _ => None,
    }
}

/// `parseArt`.
pub fn parse_art(text: &str) -> Result<ArtChoice, InvalidObservation> {
    let o = match serde_json::from_str::<Value>(kt_trim(text)) {
        Ok(Value::Object(o)) => o,
        _ => return Err(invalid("body is not JSON")),
    };
    let use_ = o.opt_str("use");
    if matches!(use_, Some("thumbnail" | "image")) {
        let image = ImageChoice::parse(&o).ok_or_else(|| invalid("Invalid artwork selection"))?;
        return Ok(ArtChoice {
            image_choice: Some(image),
            ..ArtChoice::new(keys(&o)?, false)
        });
    }
    if !matches!(use_, Some("platform" | "sgdb" | "igdb")) {
        return Err(invalid("use must be platform, sgdb, igdb or image"));
    }
    if use_ == Some("igdb") {
        if o.has("sgdbId") {
            return Err(invalid("sgdbId needs use sgdb"));
        }
        let ref_ = match o.opt("igdbId") {
            Some(Value::String(s)) => igdb_id::parse(s),
            v => long(v).and_then(igdb_id::from_long).map(IgdbRef::Id),
        }
        .ok_or_else(|| {
            invalid(format!(
                "igdbId must be a positive whole number of at most {} digits or an igdb.com/games/ address",
                igdb_id::MAX_DIGITS
            ))
        })?;
        return Ok(ArtChoice {
            igdb: Some(ref_),
            ..ArtChoice::new(keys(&o)?, false)
        });
    }
    if o.has("igdbId") {
        return Err(invalid("igdbId needs use igdb"));
    }
    let mut id = None;
    if o.has("sgdbId") {
        if use_ != Some("sgdb") {
            return Err(invalid("sgdbId needs use sgdb"));
        }
        id = Some(
            match o.opt("sgdbId") {
                Some(Value::String(s)) => sgdb_id::parse(s),
                v => long(v).and_then(sgdb_id::from_long),
            }
            .ok_or_else(|| {
                invalid(format!(
                    "sgdbId must be a positive whole number of at most {} digits",
                    sgdb_id::MAX_DIGITS
                ))
            })?,
        );
    }
    Ok(ArtChoice {
        sgdb_id: id,
        ..ArtChoice::new(keys(&o)?, use_ == Some("platform"))
    })
}

fn keys(o: &JsonObject) -> Result<Vec<KeyRef>, InvalidObservation> {
    let list = if let Some(arr) = o.opt_array("keys") {
        arr.iter()
            .enumerate()
            .map(|(i, v)| key(Some(v), &format!("keys[{i}]")))
            .collect::<Result<Vec<_>, _>>()?
    } else if o.has("a") {
        vec![key(o.opt("a"), "a")?]
    } else {
        return Err(invalid("keys is required"));
    };
    if list.is_empty() || list.len() > MAX_KEYS {
        return Err(invalid(format!("between 1 and {MAX_KEYS} keys")));
    }
    let mut out: Vec<KeyRef> = Vec::with_capacity(list.len());
    for k in list {
        if !out.contains(&k) {
            out.push(k);
        }
    }
    Ok(out)
}

fn key(v: Option<&Value>, what: &str) -> Result<KeyRef, InvalidObservation> {
    let j = v
        .and_then(Value::as_object)
        .ok_or_else(|| invalid(format!("{what} must be a game key object")))?;
    let s = j.opt_str("source").unwrap_or_default();
    let id = j.opt_str("source_game_id").unwrap_or_default();
    if s.is_empty() || id.is_empty() || utf16_len(s) > MAX_PART || utf16_len(id) > MAX_PART {
        return Err(invalid(format!("{what} needs source and source_game_id")));
    }
    Ok(KeyRef::new(s, id))
}

/// The lookups [`to_observations`] makes (`isKnown`, `isHidden`, `gameName`), any of which may fail with a storage error.
pub trait ResolveLookups {
    type Error: From<InvalidObservation>;
    fn is_known(&mut self, k: &KeyRef) -> Result<bool, Self::Error>;
    fn is_hidden(&mut self, k: &KeyRef) -> Result<bool, Self::Error>;
    fn game_name(&mut self, k: &KeyRef) -> Result<Option<String>, Self::Error>;
}

/// `toObservations`: each a second after the one before, from `start_at`; dedupe keys `resolve:<new_id()>`. Unknown
/// keys are refused (derive would ignore them silently).
pub fn to_observations<L: ResolveLookups>(
    actions: &[ResolveAction],
    start_at: Instant,
    lookups: &mut L,
    new_id: &mut dyn FnMut() -> String,
) -> Result<Vec<Observation>, L::Error> {
    let mut out: Vec<Observation> = Vec::new();
    let mut add = |out: &mut Vec<Observation>, kind: Kind, payload: JsonObject, title: Option<String>| {
        let at = Instant {
            second: start_at.second + out.len() as i64,
            nano: start_at.nano,
        };
        out.push(Observation {
            source: "manual".into(),
            kind,
            observed_at: at.iso(),
            source_game_id: None,
            title,
            platform: None,
            payload,
            dedupe_key: Some(format!("resolve:{}", new_id())),
        });
    };
    let known = |lookups: &mut L, k: &KeyRef| -> Result<(), L::Error> {
        if lookups.is_known(k)? {
            Ok(())
        } else {
            Err(invalid("unknown game key").into())
        }
    };
    let alias = |action: &str, a: &KeyRef, b: Option<&KeyRef>| {
        let mut p = JsonObject::new();
        p.insert("action".into(), action.into());
        p.insert("a".into(), key_json(a));
        if let Some(b) = b {
            p.insert("b".into(), key_json(b));
        }
        p
    };
    for a in actions {
        match a {
            ResolveAction::Merge { a, b } => {
                known(lookups, a)?;
                known(lookups, b)?;
                add(&mut out, Kind::Alias, alias("merge", a, Some(b)), None);
            }
            ResolveAction::Split { keys, together } => {
                for k in keys {
                    known(lookups, k)?;
                }
                for k in keys {
                    add(&mut out, Kind::Alias, alias("split", k, None), None);
                }
                if *together {
                    for k in &keys[1..] {
                        add(&mut out, Kind::Alias, alias("merge", &keys[0], Some(k)), None);
                    }
                }
            }
            ResolveAction::Primary { a } => {
                known(lookups, a)?;
                add(&mut out, Kind::Alias, alias("primary", a, None), None);
            }
            ResolveAction::Reset { keys } => {
                for k in keys {
                    known(lookups, k)?;
                }
                for k in keys {
                    add(&mut out, Kind::Alias, alias("reset", k, None), None);
                }
            }
            ResolveAction::Visibility { keys, hidden } => {
                if *hidden {
                    for k in keys {
                        known(lookups, k)?;
                    }
                } else {
                    for k in keys {
                        if !lookups.is_hidden(k)? {
                            return Err(invalid("game is not hidden").into());
                        }
                    }
                }
                let mut payload = JsonObject::new();
                payload.insert("hidden".into(), (*hidden).into());
                payload.insert("keys".into(), Value::Array(keys.iter().map(key_json).collect()));
                if utf16_len(&org_json_string(&Value::Object(payload.clone()))) > MAX_PAYLOAD {
                    return Err(invalid("too many game keys").into());
                }
                let title = if *hidden { lookups.game_name(&keys[0])? } else { None };
                add(&mut out, Kind::Visibility, payload, title);
            }
            ResolveAction::Assign { device, start, game } => {
                known(lookups, game)?;
                let mut interval = JsonObject::new();
                interval.insert("device".into(), device.clone().into());
                interval.insert("start".into(), start.clone().into());
                let mut payload = JsonObject::new();
                payload.insert("interval".into(), Value::Object(interval));
                payload.insert("game".into(), key_json(game));
                add(&mut out, Kind::Assign, payload, None);
            }
        }
    }
    Ok(out)
}
