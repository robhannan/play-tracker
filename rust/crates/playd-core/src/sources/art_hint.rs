//! The artwork hints a source reports (`ArtRole`, `ArtShape`, `ArtCand`, `ArtSet`, `ArtHint` from `core/art/Art.kt`), only as far
//! as the parsers need them. The rest of `Art.kt` (`ArtSink`, `ArtUrls`, sizes, origins, statuses) is R2d's `art` module; when
//! it lands, these types move there and this module re-exports them.

/// `ArtRole`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum ArtRole {
    Poster,
    Backdrop,
    Logo,
    Icon,
    Landscape,
}

impl ArtRole {
    /// The stored name (`wire`).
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
}

/// `ArtShape`: what the source says the image is.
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
}

/// `ArtCand`: one candidate URL and its expected shape.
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
    /// `hints(source, id)`: poster, backdrop, logo (a logo is always landscape).
    pub fn hints(&self, source: &str, id: &str) -> Vec<ArtHint> {
        let hint = |role, url: &str, shape| ArtHint {
            source: source.to_string(),
            source_game_id: id.to_string(),
            role,
            url: url.to_string(),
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

/// `ArtHint`: one artwork URL a source reported for one of its game keys.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArtHint {
    pub source: String,
    pub source_game_id: String,
    pub role: ArtRole,
    pub url: String,
    pub shape: ArtShape,
}
