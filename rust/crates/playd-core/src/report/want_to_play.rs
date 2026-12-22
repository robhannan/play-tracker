//! `report/WantToPlay.kt`: Start Playing picks. A title can be saved before any platform has supplied an id; it never
//! creates a play record.

use std::collections::HashMap;

use serde_json::Value;

use super::art_view::{ArtRef, igdb_cover};
use super::report_data::KeyRef;
use crate::art::ArtRole;
use crate::art::sgdb::{Scope, SgdbGameIn, SgdbMatchRow, SgdbRoleRow};
use crate::igdb::IgdbCandidate;
use crate::igdb::meta::is_image_id;
use crate::igdb::{api, igdb_id};
use crate::json::{JNum, JsonObject, OrgJson, org_json_string};
use crate::kt;
use crate::model::{InvalidObservation, Kind, MAX_FIELD, Observation};
use crate::text;
use crate::zone::{Instant, LocalDate};

pub const PAGE_SOURCE: &str = "start";
pub const MAX_TITLE: usize = MAX_FIELD;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WantToPlay {
    pub title: String,
    pub add: bool,
    pub igdb_id: Option<i64>,
    pub cover_id: Option<String>,
    pub year: Option<i32>,
}

impl WantToPlay {
    pub fn detail(
        &self,
        now: Instant,
        igdb: Option<super::igdb_view::IgdbDetail>,
        mut art: super::art_view::GameArt,
    ) -> super::report_data::GameDetail {
        use super::report_data::{GameDetail, ReportGame};
        art.poster = art.poster.or_else(|| self.cover());
        art.backdrop = art.backdrop.or_else(|| art.poster.clone());
        art.igdb_id = self.igdb_id;
        art.attention = None;
        GameDetail {
            now,
            game: ReportGame::new(0, &self.title, vec![]),
            art: Some(art),
            igdb,
            wanted: Some(self.clone()),
            ..Default::default()
        }
    }

    pub fn new(title: &str) -> WantToPlay {
        WantToPlay {
            title: title.into(),
            add: true,
            igdb_id: None,
            cover_id: None,
            year: None,
        }
    }

    /// `payload()`: `put` of a null value leaves the key out.
    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("title".into(), self.title.clone().into());
        o.insert("add".into(), self.add.into());
        if let Some(id) = self.igdb_id {
            o.insert("igdbId".into(), id.into());
        }
        if let Some(c) = &self.cover_id {
            o.insert("coverId".into(), c.clone().into());
        }
        if let Some(y) = self.year {
            o.insert("year".into(), y.into());
        }
        o
    }

    /// `payload().toString()` as the JVM writes it (the page's `data-choice`).
    pub fn payload_text(&self) -> String {
        let mut o = super::jvm_json::Obj::new();
        o.put("title", self.title.as_str()).put("add", self.add);
        o.put_opt("igdbId", self.igdb_id)
            .put_opt("coverId", self.cover_id.clone())
            .put_opt("year", self.year);
        o.to_string()
    }

    /// `observation(at)`; `new_id` is a fresh UUID (the caller makes it).
    pub fn observation(&self, at: Instant, new_id: &str) -> Observation {
        manual(at, self.payload(), new_id)
    }

    /// A report address and artwork cache key only. Never add this key to `game_aliases` or the play history.
    pub fn page_key(&self) -> KeyRef {
        KeyRef::new(
            PAGE_SOURCE,
            self.igdb_id.map_or_else(|| plain_id(&self.title), |i| i.to_string()),
        )
    }

    pub fn artwork_input(
        &self,
        steam_url: Option<&str>,
        match_: Option<SgdbMatchRow>,
        roles: HashMap<ArtRole, SgdbRoleRow>,
    ) -> SgdbGameIn {
        SgdbGameIn {
            key: self.page_key(),
            name: self.title.clone(),
            steam_app_id: steam_url.and_then(steam_app),
            last_played: None,
            match_,
            roles,
            scope: Scope::Saved,
            release_year: self.year,
        }
    }

    pub fn cover(&self) -> Option<ArtRef> {
        self.cover_id
            .as_deref()
            .filter(|c| is_image_id(c))
            .map(igdb_cover::art_ref)
    }
}

fn manual(at: Instant, payload: JsonObject, new_id: &str) -> Observation {
    Observation {
        source: "manual".into(),
        kind: Kind::Want,
        observed_at: at.iso(),
        source_game_id: None,
        title: None,
        platform: None,
        payload,
        dedupe_key: Some(format!("want:{new_id}")),
    }
}

/// `^https?://store\.steampowered\.com/app/([0-9]+)(?:[/?#]|$)`: the app id of a Steam store address.
fn steam_app(url: &str) -> Option<String> {
    let rest = url.strip_prefix("https://").or_else(|| url.strip_prefix("http://"))?;
    let rest = rest.strip_prefix("store.steampowered.com/app/")?;
    let n = rest.bytes().take_while(u8::is_ascii_digit).count();
    let after = rest.as_bytes().get(n);
    (n > 0 && matches!(after, None | Some(b'/' | b'?' | b'#'))).then(|| rest[..n].to_string())
}

/// Insert immediately before another saved game, or at the end when `before` is `None`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Move {
    pub move_: String,
    pub before: Option<String>,
}

impl Move {
    pub fn observation(
        &self,
        entries: &[WantToPlay],
        at: Instant,
        new_id: &str,
    ) -> Result<Observation, InvalidObservation> {
        let ids: Vec<String> = entries.iter().map(|e| e.page_key().source_game_id).collect();
        if !ids.contains(&self.move_) || self.before.as_ref().is_some_and(|b| !ids.contains(b)) {
            return Err(InvalidObservation("List changed. Refresh and try again.".into()));
        }
        let mut payload = JsonObject::new();
        payload.insert("move".into(), self.move_.clone().into());
        payload.insert("before".into(), self.before.clone().map_or(Value::Null, Value::String));
        Ok(manual(at, payload, new_id))
    }

    pub fn parse_body(body: &str) -> Result<Move, InvalidObservation> {
        Move::parse(&body_object(body)?).ok_or_else(|| InvalidObservation("Invalid Start Playing move.".into()))
    }

    pub fn parse(json: &JsonObject) -> Option<Move> {
        let move_ = json.opt("move")?.as_str()?.to_string();
        let before = match json.opt("before") {
            Some(Value::Null) => None,
            Some(Value::String(s)) => Some(s.clone()),
            _ => return None,
        };
        if text::kt_is_blank(&move_)
            || before.as_deref().is_some_and(text::kt_is_blank)
            || Some(&move_) == before.as_ref()
        {
            return None;
        }
        Some(Move { move_, before })
    }
}

/// `key(title)`: trimmed, runs of (ASCII) whitespace as one space, lower case.
pub fn key(title: &str) -> String {
    text::lowercase(&kt::collapse_ascii_space(text::kt_trim(title)))
}

/// `UUID.nameUUIDFromBytes(key(title).toByteArray())`: a version 3 (MD5) name UUID.
fn plain_id(title: &str) -> String {
    let mut d = md5(key(title).as_bytes());
    d[6] = (d[6] & 0x0f) | 0x30;
    d[8] = (d[8] & 0x3f) | 0x80;
    let h: String = d.iter().map(|b| format!("{b:02x}")).collect();
    format!(
        "{}-{}-{}-{}-{}",
        &h[0..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..32]
    )
}

/// MD5 (RFC 1321), only for [`plain_id`]'s name UUIDs.
fn md5(input: &[u8]) -> [u8; 16] {
    const S: [u32; 64] = [
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14,
        20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6,
        10, 15, 21,
    ];
    let k: Vec<u32> = (0..64)
        .map(|i: i32| ((f64::from(i + 1)).sin().abs() * 4_294_967_296.0) as u32)
        .collect();
    let mut msg = input.to_vec();
    let bits = (input.len() as u64).wrapping_mul(8);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bits.to_le_bytes());
    let (mut a0, mut b0, mut c0, mut d0) = (0x6745_2301u32, 0xefcd_ab89u32, 0x98ba_dcfeu32, 0x1032_5476u32);
    for chunk in msg.chunks(64) {
        let m: Vec<u32> = chunk
            .chunks(4)
            .map(|w| u32::from_le_bytes([w[0], w[1], w[2], w[3]]))
            .collect();
        let (mut a, mut b, mut c, mut d) = (a0, b0, c0, d0);
        for i in 0..64 {
            let (f, g) = match i / 16 {
                0 => ((b & c) | (!b & d), i),
                1 => ((d & b) | (!d & c), (5 * i + 1) % 16),
                2 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | !d), (7 * i) % 16),
            };
            let f = f.wrapping_add(a).wrapping_add(k[i]).wrapping_add(m[g]);
            a = d;
            d = c;
            c = b;
            b = b.wrapping_add(f.rotate_left(S[i]));
        }
        a0 = a0.wrapping_add(a);
        b0 = b0.wrapping_add(b);
        c0 = c0.wrapping_add(c);
        d0 = d0.wrapping_add(d);
    }
    let mut out = [0u8; 16];
    for (i, w) in [a0, b0, c0, d0].iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&w.to_le_bytes());
    }
    out
}

/// "Coming 2027", "Coming Mar" or "Date TBA" while a saved pick is unreleased; `None` once out or when unknown.
/// `releases` maps each IGDB id with stored details to its first release (UTC epoch seconds, `None` when IGDB has no date).
pub fn upcoming(entry: &WantToPlay, releases: &HashMap<i64, Option<i64>>, today: LocalDate) -> Option<String> {
    let id = entry.igdb_id?;
    let Some(release) = releases.get(&id) else {
        return match entry.year {
            None => Some("Date TBA".into()),
            Some(y) if (today.year + 1..=9999).contains(&y) => Some(format!("Coming {y}")),
            Some(_) => None,
        };
    };
    let Some(seconds) = release else {
        return Some("Date TBA".into());
    };
    let date = LocalDate::of_epoch_day(seconds.div_euclid(86_400));
    if date <= today {
        None
    } else if date.year > today.year {
        Some(format!("Coming {}", date.year))
    } else {
        // `Month.getDisplayName(SHORT, Locale.UK)`: CLDR's British abbreviations ("Sept").
        const UK: [&str; 12] = [
            "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sept", "Oct", "Nov", "Dec",
        ];
        Some(format!("Coming {}", UK[date.month as usize - 1]))
    }
}

fn body_object(body: &str) -> Result<JsonObject, InvalidObservation> {
    serde_json::from_str::<JsonObject>(body).map_err(|_| InvalidObservation("expected a JSON object".into()))
}

/// `searchTerm`: the title to search IGDB for.
pub fn search_term(body: &str) -> Result<String, InvalidObservation> {
    let o = body_object(body)?;
    let title = o
        .opt("title")
        .and_then(Value::as_str)
        .ok_or_else(|| InvalidObservation("Enter a game title.".into()))?;
    if crate::json::utf16_len(title) > MAX_TITLE || title.chars().any(kt::is_iso_control) {
        return Err(InvalidObservation("Invalid game title.".into()));
    }
    let term = api::clean_term(title);
    if term.is_empty() {
        Err(InvalidObservation("Enter a game title.".into()))
    } else {
        Ok(term)
    }
}

pub fn from_hit(hit: &IgdbCandidate) -> WantToPlay {
    WantToPlay {
        title: hit.name.clone(),
        add: true,
        igdb_id: Some(hit.id),
        cover_id: hit.cover_id.clone(),
        year: hit.year,
    }
}

pub fn parse_body(body: &str) -> Result<WantToPlay, InvalidObservation> {
    parse(&body_object(body)?).ok_or_else(|| InvalidObservation("Invalid game title or IGDB selection.".into()))
}

/// `opt(key).toString()`: a value's Java text.
pub(crate) fn java_text(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Number(n) => JNum::of(n).to_java_string(),
        other => org_json_string(other),
    }
}

fn parse(json: &JsonObject) -> Option<WantToPlay> {
    let raw = json.opt("title")?.as_str()?;
    let title = kt::collapse_ascii_space(text::kt_trim(raw));
    if !(1..=MAX_TITLE).contains(&crate::json::utf16_len(&title)) || title.chars().any(kt::is_iso_control) {
        return None;
    }
    let id = if json.has("igdbId") {
        Some(kt::to_long_or_null(&java_text(json.opt("igdbId")?)).and_then(igdb_id::from_long)?)
    } else {
        None
    };
    if id.is_none() && (json.has("coverId") || json.has("year")) {
        return None;
    }
    let cover = if json.has("coverId") {
        Some(json.opt("coverId")?.as_str().filter(|c| is_image_id(c))?.to_string())
    } else {
        None
    };
    let year = if json.has("year") {
        let y = kt::to_long_or_null(&java_text(json.opt("year")?)).and_then(|n| i32::try_from(n).ok())?;
        Some(y).filter(|y| (1000..=9999).contains(y))?;
        Some(y)
    } else {
        None
    };
    let add = json.opt("add")?.as_bool()?;
    Some(WantToPlay {
        title,
        add,
        igdb_id: id,
        cover_id: cover,
        year,
    })
}

/// An ordered map with `LinkedHashMap`'s meanings: a put of an existing key keeps its place.
#[derive(Default)]
struct Linked(Vec<(String, WantToPlay)>);

impl Linked {
    fn get(&self, k: &str) -> Option<&WantToPlay> {
        self.0.iter().find(|(id, _)| id == k).map(|(_, w)| w)
    }
    fn contains(&self, k: &str) -> bool {
        self.get(k).is_some()
    }
    fn put(&mut self, k: String, v: WantToPlay) {
        match self.0.iter_mut().find(|(id, _)| *id == k) {
            Some(e) => e.1 = v,
            None => self.0.push((k, v)),
        }
    }
    fn remove(&mut self, k: &str) {
        self.0.retain(|(id, _)| id != k);
    }
}

/// `entries`: the saved picks, newest first. A search pick upgrades a plain title; different IGDB editions coexist.
pub fn entries(rows: &[Observation]) -> Vec<WantToPlay> {
    let mut sorted: Vec<&Observation> = rows.iter().collect();
    sorted.sort_by(|a, b| a.observed_at.cmp(&b.observed_at));
    let mut saved = Linked::default();
    let mut picked_titles: HashMap<String, i32> = HashMap::new();
    for row in sorted {
        if row.kind != Kind::Want || row.source != "manual" {
            continue;
        }
        if row.payload.has("move") {
            let Some(m) = Move::parse(&row.payload) else { continue };
            let Some(game) = saved.get(&m.move_).cloned() else {
                continue;
            };
            if m.before.as_ref().is_some_and(|b| !saved.contains(b)) {
                continue;
            }
            // The shelf displays the insertion map in reverse, so insert after the anchor.
            let mut ordered = Linked::default();
            if m.before.is_none() {
                ordered.put(m.move_.clone(), game.clone());
            }
            for (id, entry) in &saved.0 {
                if *id != m.move_ {
                    ordered.put(id.clone(), entry.clone());
                }
                if Some(id) == m.before.as_ref() {
                    ordered.put(m.move_.clone(), game.clone());
                }
            }
            saved = ordered;
            continue;
        }
        let Some(choice) = parse(&row.payload) else { continue };
        let plain = plain_id(&choice.title);
        let id = choice.igdb_id.map_or_else(|| plain.clone(), |i| i.to_string());
        if choice.igdb_id.is_some() {
            if let Some(old) = saved.get(&id) {
                let old = key(&old.title);
                // `getValue` throws when the title was never counted; every saved IGDB pick was.
                let n = picked_titles.get(&old).copied().expect("a counted title");
                picked_titles.insert(old, n - 1);
            }
            if choice.add {
                saved.remove(&plain);
                let name = key(&choice.title);
                saved.put(id, choice);
                *picked_titles.entry(name).or_insert(0) += 1;
            } else {
                saved.remove(&id);
            }
        } else if !choice.add {
            saved.remove(&plain);
        } else if picked_titles.get(&key(&choice.title)).copied().unwrap_or(0) == 0 && !saved.contains(&plain) {
            saved.put(plain, choice);
        }
    }
    saved.0.into_iter().rev().map(|(_, w)| w).collect()
}

/// `match`: the pick for a game, by IGDB id, else by name when unambiguous.
pub fn match_<'a>(entries: &'a [WantToPlay], name: &str, id: Option<i64>) -> Option<&'a WantToPlay> {
    if let Some(id) = id
        && let Some(e) = entries.iter().find(|e| e.igdb_id == Some(id))
    {
        return Some(e);
    }
    let title = key(name);
    let mut found = entries
        .iter()
        .filter(|e| (id.is_none() || e.igdb_id.is_none()) && key(&e.title) == title);
    let first = found.next()?;
    found.next().is_none().then_some(first)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_ids_are_javas_name_uuids() {
        // UUID.nameUUIDFromBytes("outer wilds".getBytes()) on JDK 27.
        assert_eq!(plain_id("  Outer   Wilds "), "6f9972d7-b13e-3bd9-8c69-b15fda4b8fb1");
        assert_eq!(hex(&md5(b"")), "d41d8cd98f00b204e9800998ecf8427e");
        assert_eq!(hex(&md5(&[b'a'; 200])), "887f30b43b2867f4a9accceee7d16e6c");
        assert_eq!(hex(&md5(&[b'0'; 56])), "ce992c2ad906967c63c3f9ab0c2294a9");
    }

    fn hex(d: &[u8]) -> String {
        d.iter().map(|b| format!("{b:02x}")).collect()
    }

    #[test]
    fn steam_store_addresses() {
        assert_eq!(
            steam_app("https://store.steampowered.com/app/620/Portal_2/").as_deref(),
            Some("620")
        );
        assert_eq!(
            steam_app("http://store.steampowered.com/app/620").as_deref(),
            Some("620")
        );
        assert_eq!(steam_app("https://store.steampowered.com/app/620x"), None);
        assert_eq!(steam_app("https://store.steampowered.com/app/"), None);
    }
}
