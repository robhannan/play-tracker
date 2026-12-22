//! `report/IgdbView.kt`, the part the report needs (R3a): [`IgdbMatchInfo`], [`igdb_pick`] (which stored IGDB match is in
//! use, and when it needs the user) and [`slug`] (a genre as a filter token). `IgdbDetail` and the game page's "About"
//! section and IGDB box are R3b's.

use crate::art::ArtStatus;

/// A stored IGDB match (`igdb_game`) of one of a game's keys. A user row with no `igdb_id` and a `name` is a slug pin
/// still to be looked up.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbMatchInfo {
    pub source: String,
    pub source_game_id: String,
    pub status: ArtStatus,
    pub igdb_id: Option<i64>,
    pub name: Option<String>,
    pub how: Option<String>,
    pub cover_id: Option<String>,
}

/// `IgdbPick`: choosing among a game's stored IGDB matches.
pub mod igdb_pick {
    use super::IgdbMatchInfo;
    use crate::art::ArtStatus;
    use crate::report::art_view::SgdbAttention;
    use crate::report::art_view::art_pick::source_rank;

    fn rank(m: &IgdbMatchInfo) -> i32 {
        let ok = m.status == ArtStatus::Ok && m.igdb_id.is_some();
        let user = m.how.as_deref() == Some("user");
        match (ok, user) {
            (true, true) => 0,
            (true, false) => 1,
            (false, true) => 2,
            (false, false) => 3,
        }
    }

    /// The match in use: the user's pin first, then any matched, then a pin that has not worked, then whatever else.
    pub fn select(matches: &[IgdbMatchInfo]) -> Option<&IgdbMatchInfo> {
        let key = |m: &IgdbMatchInfo| (rank(m), source_rank(&m.source));
        let mut best: Option<&IgdbMatchInfo> = None;
        for m in matches {
            let better = match best {
                None => true,
                Some(b) => key(m)
                    .cmp(&key(b))
                    .then_with(|| m.source.cmp(&b.source))
                    .then_with(|| m.source_game_id.cmp(&b.source_game_id))
                    .is_lt(),
            };
            if better {
                best = Some(m);
            }
        }
        best
    }

    /// The badge reason: nothing while a match is in use, else a failed pin, else an ambiguous name.
    pub fn attention(matches: &[IgdbMatchInfo]) -> Option<SgdbAttention> {
        if matches.iter().any(|m| m.status == ArtStatus::Ok && m.igdb_id.is_some()) {
            None
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("user") && m.status == ArtStatus::Failed)
        {
            Some(SgdbAttention::IgdbFailedPin)
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("ambiguous") && m.status != ArtStatus::Ok)
        {
            Some(SgdbAttention::IgdbAmbiguous)
        } else {
            None
        }
    }
}

/// `IgdbView.slug`: a genre as a short token for the card attribute and the filter (lower case letters and digits, one
/// hyphen between words).
pub fn slug(name: &str) -> String {
    let lower = crate::text::lowercase(name);
    let mut out = String::with_capacity(lower.len());
    let mut gap = false;
    for c in lower.chars() {
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            if gap && !out.is_empty() {
                out.push('-');
            }
            gap = false;
            out.push(c);
        } else {
            gap = true;
        }
    }
    // No hyphen at either end: the Kotlin's `trim('-')`.
    out
}

#[cfg(test)]
mod tests {
    use super::slug;

    #[test]
    fn slugs() {
        assert_eq!(slug("Role-playing (RPG)"), "role-playing-rpg");
        assert_eq!(slug("  Hack and slash/Beat 'em up "), "hack-and-slash-beat-em-up");
        assert_eq!(slug("!!!"), "");
        assert_eq!(slug("Ünïcode"), "n-code");
    }
}
