//! `art/ImageChoice.kt`: a hand-picked SteamGridDB image for one role (`POST /v1/art` with `use: "image"`), and
//! `ImageChoices`, the picks replayed in observation order. `ImageChoices.applyTo` (it builds R3's `GameArt`) is R3's: here
//! [`ImageChoices::roles`] and [`ImageChoices::thumbnail`] give it what it reads.

use std::collections::HashMap;

use super::decision::key_json;
use super::{ArtRef, ArtRole};
use crate::json::{JsonObject, OrgJson};
use crate::model::{GameKey, Kind, Observation};
use crate::zone::Instant;

/// `ImageChoice`: an empty selection (`ref_` `None`, not `use_backdrop`) resets one role; a landscape may also follow the
/// current backdrop.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ImageChoice {
    pub game_id: i64,
    pub role: ArtRole,
    pub ref_: Option<ArtRef>,
    pub use_backdrop: bool,
}

impl ImageChoice {
    pub fn new(game_id: i64, role: ArtRole) -> ImageChoice {
        ImageChoice {
            game_id,
            role,
            ref_: None,
            use_backdrop: false,
        }
    }

    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("use".into(), "image".into());
        o.insert("sgdbId".into(), self.game_id.into());
        o.insert("role".into(), self.role.wire().into());
        let image = match &self.ref_ {
            Some(r) => r.src.clone(),
            None if self.use_backdrop => "backdrop".into(),
            None => "auto".into(),
        };
        o.insert("image".into(), image.into());
        if let Some(r) = &self.ref_ {
            o.insert("width".into(), r.width.into());
            o.insert("height".into(), r.height.into());
            // JSONObject.put(name, null) removes the key
            if let Some(l) = &r.large {
                o.insert("full".into(), l.clone().into());
            }
        }
        o
    }

    /// `observations`: one per key, a second apart from `start`, each dedupe key `art:<new_id()>`.
    pub fn observations(
        &self,
        keys: &[GameKey],
        start: Instant,
        mut new_id: impl FnMut() -> String,
    ) -> Vec<Observation> {
        keys.iter()
            .enumerate()
            .map(|(i, key)| {
                let mut payload = self.payload();
                payload.insert("key".into(), key_json(key));
                Observation {
                    source: "manual".into(),
                    kind: Kind::Art,
                    observed_at: Instant::of_epoch_second(start.second + i as i64).iso(),
                    source_game_id: None,
                    title: None,
                    platform: None,
                    payload,
                    dedupe_key: Some(format!("art:{}", new_id())),
                }
            })
            .collect()
    }

    /// `parse`.
    pub fn parse(o: &JsonObject) -> Option<ImageChoice> {
        let use_ = o.opt_str("use");
        let legacy = use_ == Some("thumbnail");
        if (!legacy && use_ != Some("image")) || o.has("igdbId") {
            return None;
        }
        let id = super::sgdb::sgdb_id::parse(&o.opt_string("sgdbId"))?;
        let role = if legacy {
            ArtRole::Landscape
        } else {
            ArtRole::parse(&o.opt_string("role"))?
        };
        let image = o.opt_str("image")?;
        if image == "auto" {
            return Some(ImageChoice::new(id, role));
        }
        if role == ArtRole::Landscape && image == "backdrop" {
            return Some(ImageChoice {
                use_backdrop: true,
                ..ImageChoice::new(id, role)
            });
        }
        let width = if legacy { 920 } else { o.opt_int("width") };
        let height = if legacy { 430 } else { o.opt_int("height") };
        ImageChoice::for_image(
            id,
            role,
            ArtRef {
                src: image.into(),
                width,
                height,
                large: o.opt_str("full").map(str::to_string),
            },
        )
    }

    /// `forImage`.
    pub fn for_image(id: i64, role: ArtRole, r: ArtRef) -> Option<ImageChoice> {
        if !valid(role, &r.src) || !(1..=16384).contains(&r.width) || !(1..=16384).contains(&r.height) {
            return None;
        }
        if let Some(full) = &r.large
            && (role != ArtRole::Poster || !valid(role, full) || !full.contains("/grid/"))
        {
            return None;
        }
        Some(ImageChoice {
            ref_: Some(r),
            ..ImageChoice::new(id, role)
        })
    }
}

/// `path.matchEntire(url)`: `https://cdn2\.steamgriddb\.com/([a-z_]+)/[a-zA-Z0-9_-]{1,128}(/32/256x256)?\.(jpg|jpeg|png|webp)`;
/// the folder, whether the icon suffix is there, and the extension.
fn path_parts(url: &str) -> Option<(&str, bool, &str)> {
    let rest = url.strip_prefix("https://cdn2.steamgriddb.com/")?;
    let slash = rest.find('/')?;
    let folder = &rest[..slash];
    if folder.is_empty() || !folder.bytes().all(|c| c.is_ascii_lowercase() || c == b'_') {
        return None;
    }
    let rest = &rest[slash + 1..];
    let n = rest
        .bytes()
        .take_while(|c| c.is_ascii_alphanumeric() || *c == b'_' || *c == b'-')
        .count();
    if !(1..=128).contains(&n) {
        return None;
    }
    let rest = &rest[n..];
    let (suffix, rest) = match rest.strip_prefix("/32/256x256") {
        Some(r) => (true, r),
        None => (false, rest),
    };
    let ext = rest.strip_prefix('.')?;
    ["jpg", "jpeg", "png", "webp"]
        .contains(&ext)
        .then_some((folder, suffix, ext))
}

/// `valid`: the image is on SteamGridDB's CDN, in a folder that fits the role.
fn valid(role: ArtRole, url: &str) -> bool {
    let Some((folder, suffix, ext)) = path_parts(url) else {
        return false;
    };
    if suffix && folder != "icon" {
        return false;
    }
    match role {
        ArtRole::Poster | ArtRole::Landscape => folder == "thumb" || folder == "grid",
        ArtRole::Backdrop => folder == "hero" || folder == "hero_thumb",
        ArtRole::Logo => (folder == "logo" || folder == "logo_thumb") && (ext == "png" || ext == "webp"),
        ArtRole::Icon => (folder == "icon" || folder == "icon_thumb") && ext == "png",
    }
}

/// `ImageChoices`: decisions fed in observation order. Changing a game's match hides the previous match's choices.
#[derive(Clone, Debug, Default)]
pub struct ImageChoices {
    picks: HashMap<(GameKey, i64), HashMap<ArtRole, ImageChoice>>,
}

impl ImageChoices {
    pub fn add(&mut self, payload: &JsonObject) {
        let Some(pick) = ImageChoice::parse(payload) else {
            return;
        };
        let Some(key) = payload.opt_object("key") else { return };
        let owner = (
            GameKey::new(key.opt_string("source"), key.opt_string("source_game_id")),
            pick.game_id,
        );
        let roles = self.picks.entry(owner).or_default();
        if pick.ref_.is_none() && !pick.use_backdrop {
            roles.remove(&pick.role);
        } else {
            roles.insert(pick.role, pick);
        }
    }

    pub fn poster(&self, key: &GameKey, id: i64) -> Option<&ArtRef> {
        self.roles(key, id)?.get(&ArtRole::Poster)?.ref_.as_ref()
    }

    /// The picks for a game's match key and SteamGridDB id (what `applyTo` reads).
    pub fn roles(&self, key: &GameKey, id: i64) -> Option<&HashMap<ArtRole, ImageChoice>> {
        self.picks.get(&(key.clone(), id))
    }

    /// `applyTo`'s `thumbnail`: the landscape pick's address, `backdrop`, or `auto`.
    pub fn thumbnail(roles: &HashMap<ArtRole, ImageChoice>) -> String {
        match roles.get(&ArtRole::Landscape) {
            Some(ImageChoice { ref_: Some(r), .. }) => r.src.clone(),
            Some(ImageChoice { use_backdrop: true, .. }) => "backdrop".into(),
            _ => "auto".into(),
        }
    }
}
