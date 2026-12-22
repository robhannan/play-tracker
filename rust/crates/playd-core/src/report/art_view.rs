//! `report/ArtView.kt`: the artwork a page shows for a game ([`GameArt`]), how it is chosen from the stored rows
//! ([`art_pick::choose`]), IGDB covers ([`igdb_cover::art_ref`]), and `ImageChoices.applyTo` ([`apply_choices`], from
//! `art/ImageChoice.kt`, which builds a `GameArt`).

use std::cmp::Ordering;
use std::collections::BTreeSet;

pub use crate::art::ArtRef;
use crate::art::image_choice::ImageChoices;
use crate::art::{ArtOrigin, ArtRole, ArtShape, ArtStatus, urls};
use crate::model::GameKey;

use super::igdb_view::{IgdbMatchInfo, igdb_pick};

/// `ReceiverLogic.ICON_PATH`: where the receiver serves a phone game's cached icon.
pub const ICON_PATH: &str = "/v1/android-icon/";

impl ArtRef {
    pub fn new(src: impl Into<String>, width: i32, height: i32, large: Option<String>) -> ArtRef {
        ArtRef {
            src: src.into(),
            width,
            height,
            large,
        }
    }
}

/// Where a game's SteamGridDB art stands, for the detail page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbInfo {
    pub id: Option<i64>,
    pub name: Option<String>,
    pub cleared: bool,
}

/// Why a game needs the user, as the one warning badge says it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SgdbAttention {
    Ambiguous,
    FailedPin,
    IgdbAmbiguous,
    IgdbFailedPin,
    Both,
}

impl SgdbAttention {
    pub fn label(self) -> &'static str {
        match self {
            SgdbAttention::Ambiguous => "SteamGridDB has more than one match: pick one on the game page",
            SgdbAttention::FailedPin => "SteamGridDB doesn't know that ID",
            SgdbAttention::IgdbAmbiguous => "IGDB has more than one match: pick one on the game page",
            SgdbAttention::IgdbFailedPin => "IGDB doesn't know that ID",
            SgdbAttention::Both => "SteamGridDB and IGDB both need a pick: see the game page",
        }
    }

    /// One badge for a game: the SteamGridDB reason, the IGDB reason, or [`SgdbAttention::Both`].
    pub fn combine(sgdb: Option<SgdbAttention>, igdb: Option<SgdbAttention>) -> Option<SgdbAttention> {
        if sgdb.is_some() && igdb.is_some() {
            Some(SgdbAttention::Both)
        } else {
            sgdb.or(igdb)
        }
    }
}

/// The artwork chosen for one game. Any part may be missing; the page falls back to the coloured monogram.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GameArt {
    pub poster: Option<ArtRef>,
    pub backdrop: Option<ArtRef>,
    pub logo: Option<ArtRef>,
    pub sgdb: Option<SgdbInfo>,
    pub match_: Option<SgdbMatchInfo>,
    pub attention: Option<SgdbAttention>,
    pub icon: Option<ArtRef>,
    /// True when one of the game's keys has an IGDB match in use.
    pub igdb: bool,
    pub igdb_id: Option<i64>,
    pub landscape: Option<ArtRef>,
    pub platform_backdrop: Option<ArtRef>,
    pub thumbnail: String,
    pub custom_roles: BTreeSet<ArtRole>,
}

impl Default for GameArt {
    fn default() -> GameArt {
        GameArt {
            poster: None,
            backdrop: None,
            logo: None,
            sgdb: None,
            match_: None,
            attention: None,
            icon: None,
            igdb: false,
            igdb_id: None,
            landscape: None,
            platform_backdrop: None,
            thumbnail: "auto".into(),
            custom_roles: BTreeSet::new(),
        }
    }
}

impl GameArt {
    /// `wideImages`: the user's thumbnail choice first, then the landscape, backdrop and platform backdrop that are wider
    /// than tall, without repeats.
    pub fn wide_images(&self) -> Vec<String> {
        let first = match self.thumbnail.as_str() {
            "auto" => None,
            "backdrop" => self
                .backdrop
                .as_ref()
                .filter(|b| b.width > b.height)
                .map(|b| b.src.clone()),
            other => Some(other.to_string()),
        };
        let normal = [&self.landscape, &self.backdrop, &self.platform_backdrop]
            .into_iter()
            .flatten()
            .filter(|r| r.width > r.height)
            .map(|r| r.src.clone());
        let mut out: Vec<String> = Vec::new();
        for s in first.into_iter().chain(normal) {
            if !out.contains(&s) {
                out.push(s);
            }
        }
        out
    }

    /// What a small tile shows: the poster, else the wide image cropped.
    pub fn tile(&self) -> Option<&ArtRef> {
        self.poster.as_ref().or(self.backdrop.as_ref())
    }

    pub fn with_phone_icon(self, pkg: Option<&str>) -> GameArt {
        let Some(pkg) = pkg else { return self };
        if self.tile().is_some() {
            return self;
        }
        let image = ArtRef::new(format!("{ICON_PATH}{pkg}"), 144, 144, None);
        GameArt {
            icon: self.icon.clone().or_else(|| Some(image.clone())),
            poster: Some(image),
            ..self
        }
    }
}

/// A stored image address of one key, as the page chooser sees it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtRow {
    pub source: String,
    pub source_game_id: String,
    pub role: ArtRole,
    pub origin: ArtOrigin,
    pub url: String,
    pub shape: ArtShape,
    pub width: i32,
    pub height: i32,
    pub full: Option<String>,
}

/// A stored SteamGridDB match (`sgdb_game`) of one of a game's keys.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbMatchInfo {
    pub source: String,
    pub source_game_id: String,
    pub status: ArtStatus,
    pub sgdb_id: Option<i64>,
    pub name: Option<String>,
    pub how: Option<String>,
}

/// `ArtPick`: which of a game's stored images to show.
pub mod art_pick {
    use super::*;

    pub(crate) fn source_rank(s: &str) -> i32 {
        match s {
            "steam" => 0,
            "psn" => 1,
            "xbox" => 2,
            "nintendo" => 3,
            _ => 9,
        }
    }

    fn shape_rank(s: ArtShape) -> i32 {
        match s {
            ArtShape::Portrait => 0,
            ArtShape::Square => 1,
            ArtShape::Landscape => 2,
        }
    }

    fn backdrop_rank(s: ArtShape) -> i32 {
        match s {
            ArtShape::Landscape => 0,
            ArtShape::Square => 1,
            ArtShape::Portrait => 2,
        }
    }

    fn art_ref(r: &ArtRow) -> ArtRef {
        let (dw, dh) = r.shape.default_size(r.role);
        let known = r.width > 0 && r.height > 0;
        let large = if r.origin == ArtOrigin::Sgdb {
            r.full
                .as_deref()
                .and_then(|f| urls::normalize(Some(f)))
                .filter(|_| r.role == ArtRole::Poster)
        } else {
            urls::large_url(&r.url, r.role)
        };
        ArtRef::new(
            urls::display_url(&r.url, r.role),
            if known { r.width } else { dw },
            if known { r.height } else { dh },
            large,
        )
    }

    fn tie(a: &ArtRow, b: &ArtRow) -> Ordering {
        source_rank(&a.source)
            .cmp(&source_rank(&b.source))
            .then_with(|| a.source.cmp(&b.source))
            .then_with(|| a.source_game_id.cmp(&b.source_game_id))
    }

    /// `minWithOrNull`: the first of the smallest.
    fn min_by<'a, T>(items: impl IntoIterator<Item = &'a T>, mut cmp: impl FnMut(&T, &T) -> Ordering) -> Option<&'a T> {
        let mut best: Option<&T> = None;
        for x in items {
            if best.is_none_or(|b| cmp(x, b) == Ordering::Less) {
                best = Some(x);
            }
        }
        best
    }

    fn match_order(user_first: impl Fn(&SgdbMatchInfo) -> bool) -> impl Fn(&SgdbMatchInfo, &SgdbMatchInfo) -> Ordering {
        move |a, b| {
            let r = |m: &SgdbMatchInfo| if user_first(m) { 0 } else { 1 };
            r(a).cmp(&r(b))
                .then_with(|| source_rank(&a.source).cmp(&source_rank(&b.source)))
                .then_with(|| a.source.cmp(&b.source))
                .then_with(|| a.source_game_id.cmp(&b.source_game_id))
        }
    }

    /// `rows` are the stored images of all of one game's keys; `matches` its keys' SteamGridDB matches.
    pub fn choose(rows: &[ArtRow], matches: &[SgdbMatchInfo], igdb: &[IgdbMatchInfo]) -> GameArt {
        let cleared = matches.iter().any(|m| m.status == ArtStatus::Cleared);
        let sel = if cleared {
            None
        } else {
            min_by(
                matches
                    .iter()
                    .filter(|m| m.status == ArtStatus::Ok && m.sgdb_id.is_some()),
                match_order(|m| m.how.as_deref() == Some("user")),
            )
        };
        let sg: Vec<&ArtRow> = match sel {
            None => Vec::new(),
            Some(sel) => rows
                .iter()
                .filter(|r| {
                    r.origin == ArtOrigin::Sgdb && r.source == sel.source && r.source_game_id == sel.source_game_id
                })
                .collect(),
        };
        let plat: Vec<&ArtRow> = rows
            .iter()
            .filter(|r| r.origin == ArtOrigin::Platform && urls::normalize(Some(&r.url)).is_some())
            .collect();
        let best = |role: ArtRole, order: &dyn Fn(&ArtRow, &ArtRow) -> Ordering| -> Option<ArtRef> {
            sg.iter()
                .copied()
                .find(|r| r.role == role)
                .or_else(|| min_by(plat.iter().copied().filter(|r| r.role == role), order))
                .map(art_ref)
        };
        let poster = best(ArtRole::Poster, &|a, b| {
            shape_rank(a.shape).cmp(&shape_rank(b.shape)).then_with(|| tie(a, b))
        });
        let selected = igdb_pick::select(igdb).filter(|m| m.status == ArtStatus::Ok);
        let cover = selected
            .filter(|m| m.source == "android" && m.igdb_id.is_some())
            .and_then(|m| m.cover_id.clone());
        let sg_role = |role: ArtRole| sg.iter().find(|r| r.role == role).map(|r| art_ref(r));
        let sgdb_attention = if sel.is_some() || cleared {
            None
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("user") && m.status == ArtStatus::Failed)
        {
            Some(SgdbAttention::FailedPin)
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("ambiguous") && m.status != ArtStatus::Ok)
        {
            Some(SgdbAttention::Ambiguous)
        } else {
            None
        };
        GameArt {
            poster: poster.or_else(|| cover.as_deref().map(igdb_cover::art_ref)),
            landscape: sg_role(ArtRole::Landscape),
            platform_backdrop: min_by(
                plat.iter()
                    .copied()
                    .filter(|r| r.role == ArtRole::Backdrop && r.shape == ArtShape::Landscape),
                tie,
            )
            .map(art_ref),
            backdrop: best(ArtRole::Backdrop, &|a, b| {
                backdrop_rank(a.shape)
                    .cmp(&backdrop_rank(b.shape))
                    .then_with(|| tie(a, b))
            }),
            logo: best(ArtRole::Logo, &tie),
            icon: sg_role(ArtRole::Icon),
            attention: SgdbAttention::combine(sgdb_attention, igdb_pick::attention(igdb)),
            igdb: selected.and_then(|m| m.igdb_id).is_some(),
            igdb_id: selected.and_then(|m| m.igdb_id),
            match_: sel
                .or_else(|| {
                    min_by(
                        matches.iter(),
                        match_order(|m| m.how.as_deref() == Some("user") && m.sgdb_id.is_some()),
                    )
                })
                .cloned(),
            sgdb: if cleared {
                Some(SgdbInfo {
                    id: matches
                        .iter()
                        .find(|m| m.status == ArtStatus::Cleared && m.sgdb_id.is_some())
                        .and_then(|m| m.sgdb_id),
                    name: matches
                        .iter()
                        .find(|m| m.status == ArtStatus::Cleared && m.name.is_some())
                        .and_then(|m| m.name.clone()),
                    cleared: true,
                })
            } else {
                sel.map(|s| SgdbInfo {
                    id: s.sgdb_id,
                    name: s.name.clone(),
                    cleared: false,
                })
            },
            ..GameArt::default()
        }
    }
}

/// `IgdbCover`: an IGDB cover by image id, `t_cover_big` (264x374) for tiles, `t_cover_big_2x` for the big poster.
pub mod igdb_cover {
    use super::*;

    pub fn art_ref(image_id: &str) -> ArtRef {
        let url = format!("https://images.igdb.com/igdb/image/upload/t_cover_big/{image_id}.jpg");
        let large = urls::igdb_large(&url);
        ArtRef::new(url, 264, 374, large)
    }
}

/// `ImageChoices.applyTo`: the user's hand-picked SteamGridDB images over the chosen art of the match in use.
pub fn apply_choices(choices: &ImageChoices, art: GameArt) -> GameArt {
    let Some(m) = &art.match_ else { return art };
    let Some(id) = art.sgdb.as_ref().filter(|s| !s.cleared).and_then(|s| s.id) else {
        return art;
    };
    let Some(roles) = choices.roles(&GameKey::new(m.source.clone(), m.source_game_id.clone()), id) else {
        return art;
    };
    let pick = |role: ArtRole| roles.get(&role).and_then(|c| c.ref_.clone());
    GameArt {
        poster: pick(ArtRole::Poster).or(art.poster.clone()),
        backdrop: pick(ArtRole::Backdrop).or(art.backdrop.clone()),
        logo: pick(ArtRole::Logo).or(art.logo.clone()),
        icon: pick(ArtRole::Icon).or(art.icon.clone()),
        thumbnail: ImageChoices::thumbnail(roles),
        custom_roles: roles.keys().copied().collect(),
        ..art
    }
}
