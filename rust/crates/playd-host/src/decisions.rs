//! The report's decision routes (WP16 R4c): `POST /v1/resolve`, `/v1/art`, `/v1/story`, `/v1/goals` and `/v1/prefs`
//! (`ReceiverLogic`'s handlers and `ReportWeb.Decisions`). Same checks as every browser action: the bearer token, or the
//! page's cookie with same origin and `X-CSRF`, then a body of at most 64 KiB. A bad decision is a 400 with its message;
//! any other failure is a 500 that says only "storage failed".
use crate::derive::{lock, run_now, story_for_game};
use crate::{Host, Response, receiver::body};
use playd_core::{
    ach::story_override,
    art::decision,
    goals,
    igdb::pin,
    model::InvalidObservation,
    prefs,
    receiver::{Head, MAX_ACTION},
    report::{
        played_choice::PAGE_SOURCE,
        report_data::KeyRef,
        resolve::{self, ResolveAction, ResolveLookups},
    },
};
use playd_db::{
    art::{after, insert_rows, store_art_choice},
    decisions::{self as db, DecisionError},
    report_queries,
    rusqlite::Connection,
};
use serde_json::json;
use std::{collections::HashSet, io::Read, sync::Mutex};

/// `ReportWeb.resolveLock`: resolve, goal and story decisions are serialised.
static RESOLVE_LOCK: Mutex<()> = Mutex::new(());

enum Failure {
    Invalid(String),
    Storage,
}

impl From<InvalidObservation> for Failure {
    fn from(e: InvalidObservation) -> Self {
        Failure::Invalid(e.0)
    }
}

impl From<playd_db::Error> for Failure {
    fn from(_: playd_db::Error) -> Self {
        Failure::Storage
    }
}

impl From<DecisionError> for Failure {
    fn from(e: DecisionError) -> Self {
        match e {
            DecisionError::Invalid(e) => Failure::Invalid(e.0),
            DecisionError::Db(_) => Failure::Storage,
        }
    }
}

pub fn route(head: &Head, input: &mut impl Read, host: &dyn Host, path: &str) -> Result<Response, Response> {
    head.authorize_action(&host.receiver_token())?;
    let bytes = body(head, input, MAX_ACTION)?;
    let text = String::from_utf8_lossy(&bytes);
    let answer = match path {
        "/v1/resolve" => resolve(host, &text).map(|n| json!({ "stored": n })),
        "/v1/art" => art(host, &text).map(|n| json!({ "changed": n })),
        "/v1/story" => story(host, &text).map(|()| json!({ "stored": 1 })),
        "/v1/goals" => goal(host, &text).map(|()| json!({ "stored": 1 })),
        _ => pref(host, &text).map(|()| json!({ "stored": 1 })),
    };
    match answer {
        Ok(v) => Ok(Response::json(200, v)),
        Err(Failure::Invalid(m)) => Err(Response::error(400, &m)),
        Err(Failure::Storage) => Err(Response::error(500, "storage failed")),
    }
}

fn new_id(host: &dyn Host) -> impl FnMut() -> String + '_ {
    move || host.new_id()
}

/// `Resolve.ArtChoice` through `Db.storeArtChoice`: answers how many keys were handled.
fn art(host: &dyn Host, text: &str) -> Result<usize, Failure> {
    let c = resolve::parse_art(text)?;
    let mut id = new_id(host);
    host.db().write(|tx| {
        store_art_choice(tx, host.now(), |start| {
            if let Some(image) = &c.image_choice {
                image.observations(&c.keys, start, &mut id)
            } else if let Some(igdb) = &c.igdb {
                pin::to_observations(&c.keys, igdb, start, &mut id)
            } else {
                decision::to_observations(&c.keys, c.use_platform, c.sgdb_id, start, &mut id)
            }
        })
    })?;
    Ok(c.keys.len())
}

fn goal(host: &dyn Host, text: &str) -> Result<(), Failure> {
    let d = goals::parse_body(text)?;
    let _serial = lock(&RESOLVE_LOCK);
    let mut id = new_id(host);
    let (game_id, story) = host
        .db()
        .write(|tx| db::store_goal(tx, &d, host.now(), &host.zone(), &mut id))?;
    if story {
        story_for_game(host, game_id);
    }
    Ok(())
}

fn pref(host: &dyn Host, text: &str) -> Result<(), Failure> {
    let d = prefs::parse_body(text)?;
    let mut id = new_id(host);
    host.db().write(|tx| db::store_pref(tx, &d, host.now(), &mut id))?;
    Ok(())
}

fn story(host: &dyn Host, text: &str) -> Result<(), Failure> {
    let o = story_override::parse_body(text)?;
    let _serial = lock(&RESOLVE_LOCK);
    let mut id = new_id(host);
    if o.game.source == PAGE_SOURCE {
        host.db()
            .write(|tx| db::store_played_completion(tx, &o, host.now(), &mut id))?;
    } else {
        let game_id = host
            .db()
            .write(|tx| db::store_story_override(tx, &o, host.now(), &mut id))?;
        if !o.action.is_trophy() {
            story_for_game(host, game_id);
        }
    }
    Ok(())
}

struct Lookups<'a> {
    conn: &'a Connection,
    hidden: Option<HashSet<KeyRef>>,
}

impl ResolveLookups for Lookups<'_> {
    type Error = Failure;
    fn is_known(&mut self, k: &KeyRef) -> Result<bool, Failure> {
        Ok(report_queries::is_known_key(self.conn, k)?)
    }
    fn is_hidden(&mut self, k: &KeyRef) -> Result<bool, Failure> {
        if self.hidden.is_none() {
            let keys = report_queries::hidden_games(self.conn)?
                .into_iter()
                .flat_map(|g| g.keys)
                .collect();
            self.hidden = Some(keys);
        }
        Ok(self.hidden.as_ref().is_some_and(|h| h.contains(k)))
    }
    fn game_name(&mut self, k: &KeyRef) -> Result<Option<String>, Failure> {
        Ok(report_queries::game_name(self.conn, k)?)
    }
}

/// `Decisions.resolve`: merges with a game added by hand are folded in first (`Db.attachPlayed`); the rest become
/// observations stamped after every stored decision, then derive runs before the answer, so the reload shows it.
fn resolve(host: &dyn Host, text: &str) -> Result<usize, Failure> {
    let all = resolve::parse(text)?;
    let _serial = lock(&RESOLVE_LOCK);
    let is_played = |a: &ResolveAction| matches!(a, ResolveAction::Merge { a, b } if a.source == PAGE_SOURCE || b.source == PAGE_SOURCE);
    let mut attached = 0;
    let mut id = new_id(host);
    for m in all.iter().filter(|a| is_played(a)) {
        let ResolveAction::Merge { a, b } = m else { continue };
        let (played, tracked) = if a.source == PAGE_SOURCE { (a, b) } else { (b, a) };
        if tracked.source == PAGE_SOURCE {
            return Err(Failure::Invalid("Pick a tracked game for one side".into()));
        }
        let (game_id, story) = host
            .db()
            .write(|tx| db::attach_played(tx, played, tracked, host.now(), &mut id))?;
        if story {
            story_for_game(host, game_id);
        }
        attached += 1;
    }
    let actions: Vec<ResolveAction> = all.into_iter().filter(|a| !is_played(a)).collect();
    if actions.is_empty() {
        return Ok(attached);
    }
    let db = host.db();
    let last = db.read(report_queries::last_decision_at)?;
    let start = after(last, host.now());
    let obs = db.read(|conn| {
        let mut lookups = Lookups { conn, hidden: None };
        resolve::to_observations(&actions, start, &mut lookups, &mut id)
    })?;
    let stored = db.write(|tx| insert_rows(tx, &obs))?.stored;
    run_now(host);
    Ok(stored + attached)
}
