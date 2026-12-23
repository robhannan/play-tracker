//! `art/`: game artwork (`Art.kt`): what is wanted and where its address comes from. Nothing is downloaded: the table
//! `art` (4.2) holds image URLs and the report's browser loads them from the image hosts ([`urls::IMG_HOSTS`], the same
//! list the pages' CSP allows). Also the user's choices ([`decision`], [`image_choice`]) and SteamGridDB ([`sgdb`]).
//!
//! The hint types ([`ArtRole`], [`ArtShape`], [`ArtCand`], [`ArtSet`], [`ArtHint`]) were first written by R2b in
//! `sources::art_hint` for the parsers; they live here now and that module re-exports them.

pub mod decision;
pub mod image_choice;
pub mod sgdb;
pub mod sgdb_run;
pub mod uri;
pub mod urls;

use std::collections::HashMap;

/// `ArtRole`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum ArtRole {
    /// A poster / box art / tile.
    Poster,
    /// A wide image, shown dimmed behind the detail header.
    Backdrop,
    /// A transparent title logo.
    Logo,
    /// A small square icon (SteamGridDB only).
    Icon,
    /// Horizontal SteamGridDB library art for Continue Playing.
    Landscape,
}

impl ArtRole {
    /// `ArtRole.entries`, in order (the order is the planner's last tie-break).
    pub const ALL: [ArtRole; 5] = [
        ArtRole::Poster,
        ArtRole::Backdrop,
        ArtRole::Logo,
        ArtRole::Icon,
        ArtRole::Landscape,
    ];

    pub fn wire(self) -> &'static str {
        match self {
            ArtRole::Poster => "poster",
            ArtRole::Backdrop => "backdrop",
            ArtRole::Logo => "logo",
            ArtRole::Icon => "icon",
            ArtRole::Landscape => "landscape",
        }
    }

    /// The Kotlin constant's name (`POSTER`), as the golden corpus writes it.
    pub fn constant(self) -> &'static str {
        match self {
            ArtRole::Poster => "POSTER",
            ArtRole::Backdrop => "BACKDROP",
            ArtRole::Logo => "LOGO",
            ArtRole::Icon => "ICON",
            ArtRole::Landscape => "LANDSCAPE",
        }
    }

    pub fn max_width(self) -> i32 {
        match self {
            ArtRole::Poster => 300,
            ArtRole::Backdrop => 640,
            ArtRole::Logo => 400,
            ArtRole::Icon => 64,
            ArtRole::Landscape => 460,
        }
    }

    pub fn ordinal(self) -> usize {
        self as usize
    }

    pub fn parse(s: &str) -> Option<ArtRole> {
        ArtRole::ALL.into_iter().find(|r| r.wire() == s)
    }
}

/// `ArtShape`: from an image's stated size or from what the platform says it is.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum ArtShape {
    Portrait,
    Square,
    Landscape,
}

impl ArtShape {
    pub fn wire(self) -> &'static str {
        match self {
            ArtShape::Portrait => "portrait",
            ArtShape::Square => "square",
            ArtShape::Landscape => "landscape",
        }
    }

    /// The Kotlin constant's name (`PORTRAIT`).
    pub fn constant(self) -> &'static str {
        match self {
            ArtShape::Portrait => "PORTRAIT",
            ArtShape::Square => "SQUARE",
            ArtShape::Landscape => "LANDSCAPE",
        }
    }

    pub fn parse(s: Option<&str>) -> Option<ArtShape> {
        [ArtShape::Portrait, ArtShape::Square, ArtShape::Landscape]
            .into_iter()
            .find(|x| Some(x.wire()) == s)
    }

    /// `ArtShape.of`: taller than 5:4 is a portrait, wider than 5:4 a landscape, in between a square. Kotlin's `Int`
    /// products wrap; so do these.
    pub fn of(w: i32, h: i32) -> ArtShape {
        if w <= 0 || h <= 0 {
            ArtShape::Square
        } else if h.wrapping_mul(4) >= w.wrapping_mul(5) {
            ArtShape::Portrait
        } else if w.wrapping_mul(4) >= h.wrapping_mul(5) {
            ArtShape::Landscape
        } else {
            ArtShape::Square
        }
    }

    /// `defaultSize`: width and height for the page when the real size is not known.
    pub fn default_size(self, role: ArtRole) -> (i32, i32) {
        match (role, self) {
            (ArtRole::Logo, _) => (300, 100),
            (ArtRole::Icon, _) => (64, 64),
            (_, ArtShape::Portrait) => (300, 450),
            (_, ArtShape::Square) => (300, 300),
            _ => (640, 360),
        }
    }
}

/// `ArtOrigin`: where a stored image address came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum ArtOrigin {
    Sgdb,
    Platform,
}

impl ArtOrigin {
    pub fn wire(self) -> &'static str {
        match self {
            ArtOrigin::Sgdb => "sgdb",
            ArtOrigin::Platform => "platform",
        }
    }

    /// Unknown or null is `platform`.
    pub fn parse(s: Option<&str>) -> ArtOrigin {
        if s == Some("sgdb") {
            ArtOrigin::Sgdb
        } else {
            ArtOrigin::Platform
        }
    }
}

/// `ArtStatus`: where an `art` or `sgdb_game` row stands.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum ArtStatus {
    /// Platform hints, and SteamGridDB images found.
    Ok,
    /// A transient failure; retried with backoff.
    Failed,
    /// SteamGridDB has nothing; checked again after `NONE_RETRY`.
    None,
    /// The user chose the platform art for this game.
    Cleared,
}

impl ArtStatus {
    pub fn wire(self) -> &'static str {
        match self {
            ArtStatus::Ok => "ok",
            ArtStatus::Failed => "failed",
            ArtStatus::None => "none",
            ArtStatus::Cleared => "cleared",
        }
    }

    /// Unknown or null is `ok`.
    pub fn parse(s: Option<&str>) -> ArtStatus {
        match s {
            Some("failed") => ArtStatus::Failed,
            Some("none") => ArtStatus::None,
            Some("cleared") => ArtStatus::Cleared,
            _ => ArtStatus::Ok,
        }
    }
}

/// `ArtHint`: one artwork URL a source reported for one of its game keys.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtHint {
    pub source: String,
    pub source_game_id: String,
    pub role: ArtRole,
    pub url: String,
    pub shape: ArtShape,
}

/// `ArtSink`: collects hints while a source runs; a later hint for the same key and role replaces the earlier one in its
/// place (`LinkedHashMap`).
#[derive(Clone, Debug, Default)]
pub struct ArtSink {
    order: Vec<ArtHint>,
    index: HashMap<(String, String, ArtRole), usize>,
}

impl ArtSink {
    pub fn size(&self) -> usize {
        self.order.len()
    }

    /// Keeps the hint when its URL passes [`urls::normalize`], with the normalised URL.
    pub fn add(&mut self, h: ArtHint) {
        let Some(url) = urls::normalize(Some(&h.url)) else {
            return;
        };
        let key = (h.source.clone(), h.source_game_id.clone(), h.role);
        let h = ArtHint { url, ..h };
        match self.index.get(&key) {
            Some(&i) => self.order[i] = h,
            None => {
                self.index.insert(key, self.order.len());
                self.order.push(h);
            }
        }
    }

    pub fn drain(&mut self) -> Vec<ArtHint> {
        self.index.clear();
        std::mem::take(&mut self.order)
    }
}

/// `ArtCand`: a URL and the shape it is expected to have.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtCand {
    pub url: String,
    pub shape: ArtShape,
}

impl ArtCand {
    pub fn new(url: impl Into<String>, shape: ArtShape) -> ArtCand {
        ArtCand { url: url.into(), shape }
    }
}

/// `ArtSet`: a source's artwork for one game, by role.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ArtSet {
    pub poster: Option<ArtCand>,
    pub backdrop: Option<ArtCand>,
    pub logo: Option<String>,
}

impl ArtSet {
    pub fn hints(&self, source: &str, id: &str) -> Vec<ArtHint> {
        let hint = |role, url: &str, shape| ArtHint {
            source: source.into(),
            source_game_id: id.into(),
            role,
            url: url.into(),
            shape,
        };
        let mut out = Vec::new();
        if let Some(p) = &self.poster {
            out.push(hint(ArtRole::Poster, &p.url, p.shape));
        }
        if let Some(b) = &self.backdrop {
            out.push(hint(ArtRole::Backdrop, &b.url, b.shape));
        }
        if let Some(l) = &self.logo {
            out.push(hint(ArtRole::Logo, l, ArtShape::Landscape));
        }
        out
    }
}

/// `report.ArtRef` (R3's view type, defined here because image choices carry one): an image address, its size, and for a
/// poster the full-size address.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtRef {
    pub src: String,
    pub width: i32,
    pub height: i32,
    pub large: Option<String>,
}
