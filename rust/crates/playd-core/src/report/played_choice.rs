//! `report/PlayedChoice.kt`: a game marked played by hand, from its IGDB search hit.

use std::collections::BTreeSet;

use serde_json::Value;

use super::art_view::{GameArt, igdb_cover};
use super::played_platforms;
use super::report_data::KeyRef;
use super::want_to_play::{WantToPlay, java_text};
use crate::ach::story_override::{self, StoredStoryOverride, StoryAction};
use crate::ach::story_results::{self, StoryResult};
use crate::art::ArtRole;
use crate::igdb::meta::is_image_id;
use crate::json::{JNum, JsonObject, OrgJson};
use crate::kt;
use crate::model::{InvalidObservation, Kind, Observation};
use crate::zone::Instant;

/// `PlayedChoice.PAGE_SOURCE`: the page key's source (its id is the IGDB id).
pub const PAGE_SOURCE: &str = "played";

/// A historical play with optional platform choices, independent of measured play time. `platforms` keeps the order
/// it was chosen in (a `LinkedHashSet`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlayedChoice {
    pub igdb_id: i64,
    pub title: String,
    pub played: bool,
    pub cover_id: Option<String>,
    pub platforms: Vec<i32>,
}

impl PlayedChoice {
    pub fn detail(
        &self,
        now: Instant,
        igdb: Option<super::igdb_view::IgdbDetail>,
        prefs: crate::prefs::GamePrefs,
        completion: Option<StoryResult>,
        images: GameArt,
    ) -> super::report_data::GameDetail {
        use super::report_data::{GameDetail, ReportGame};
        let mut shown = art(self.cover_id.as_deref(), Some(&images)).unwrap_or_default();
        shown.backdrop = shown.backdrop.or_else(|| shown.poster.clone());
        shown.igdb_id = Some(self.igdb_id);
        GameDetail {
            now,
            game: ReportGame::new(0, &self.title, vec![]).with_overrides(Some(&prefs)),
            art: Some(shown),
            igdb,
            historical: Some(self.clone()),
            prefs,
            story: completion.map(|r| super::story_view::StoryDetail::new(r, &[])),
            ..Default::default()
        }
    }

    pub fn page_key(&self) -> KeyRef {
        KeyRef::new(PAGE_SOURCE, self.igdb_id.to_string())
    }

    /// Shares the IGDB-based artwork cache with Start Playing without adding a saved game.
    pub fn artwork_entry(&self) -> WantToPlay {
        WantToPlay {
            igdb_id: Some(self.igdb_id),
            cover_id: self.cover_id.clone(),
            ..WantToPlay::new(&self.title)
        }
    }

    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("igdbId".into(), Value::from(self.igdb_id));
        o.insert("title".into(), Value::from(self.title.clone()));
        o.insert("played".into(), Value::from(self.played));
        if let Some(c) = &self.cover_id {
            o.insert("coverId".into(), Value::from(c.clone()));
        }
        o.insert(
            "platforms".into(),
            Value::Array(self.platforms.iter().map(|p| Value::from(*p)).collect()),
        );
        o
    }

    /// `observation(at)`; `new_id` is a fresh UUID (the caller makes it).
    pub fn observation(&self, at: Instant, new_id: &str) -> Observation {
        Observation {
            source: "manual".into(),
            kind: Kind::Played,
            observed_at: at.iso(),
            source_game_id: None,
            title: None,
            platform: None,
            payload: self.payload(),
            dedupe_key: Some(format!("played:{new_id}")),
        }
    }
}

/// `PlayedChoice.art`: a played game's pictures, its SteamGridDB art (`sgdb`, with the user's choices applied) and the
/// IGDB cover as the poster unless the user chose a poster. None when there is no picture at all.
pub fn art(cover_id: Option<&str>, sgdb: Option<&GameArt>) -> Option<GameArt> {
    let cover = cover_id.filter(|c| is_image_id(c)).map(igdb_cover::art_ref);
    let a = sgdb.cloned().unwrap_or_default();
    let poster = a
        .poster
        .clone()
        .filter(|_| a.custom_roles.contains(&ArtRole::Poster))
        .or(cover)
        .or(a.poster.clone());
    let keep = poster.is_some() || a.backdrop.is_some() || a.logo.is_some();
    keep.then_some(GameArt { poster, ..a })
}

/// `platforms(request)`: the chosen platforms of a request, each one the page offers.
pub fn platforms(request: &JsonObject) -> Result<Vec<i32>, InvalidObservation> {
    platforms_in(request, &played_platforms::ids())
}

fn platforms_in(request: &JsonObject, allowed: &BTreeSet<i32>) -> Result<Vec<i32>, InvalidObservation> {
    let Some(Value::Array(ids)) = request.opt("platforms") else {
        return Err(InvalidObservation("Expected a list of platforms".into()));
    };
    if ids.len() > allowed.len() {
        return Err(InvalidObservation("Too many platforms".into()));
    }
    let mut out: Vec<i32> = Vec::new();
    for v in ids {
        // `opt(index) as? Int`: only a number org.json reads as an `Integer`.
        let id = match v {
            Value::Number(n) => match JNum::of(n) {
                JNum::Integer(i) => Some(i),
                _ => None,
            },
            _ => None,
        };
        match id {
            Some(id) if allowed.contains(&id) => {
                if !out.contains(&id) {
                    out.push(id);
                }
            }
            _ => return Err(InvalidObservation("Unknown platform".into())),
        }
    }
    Ok(out)
}

/// `finishes`: per played-page key, its latest decision when that is a "finished". Only current finishes carry over
/// to a platform match; undo must not reset a platform's own choice.
pub fn finishes(rows: &[StoredStoryOverride]) -> Vec<(KeyRef, StoredStoryOverride)> {
    let mut keys: Vec<&KeyRef> = Vec::new();
    for r in rows.iter().filter(|r| r.decision.game.source == PAGE_SOURCE) {
        if !keys.contains(&&r.decision.game) {
            keys.push(&r.decision.game);
        }
    }
    keys.into_iter()
        .filter_map(|k| {
            let mine: Vec<StoredStoryOverride> = rows.iter().filter(|r| &r.decision.game == k).cloned().collect();
            let last = story_override::latest_stored_for(&mine, std::slice::from_ref(k))?;
            (last.decision.action == StoryAction::Finished).then(|| (k.clone(), last.clone()))
        })
        .collect()
}

/// `completions`: the story result each current played-page finish makes.
pub fn completions(rows: &[StoredStoryOverride]) -> Vec<(KeyRef, StoryResult)> {
    finishes(rows)
        .into_iter()
        .map(|(key, row)| {
            let outcome = story_results::outcome_for("", std::slice::from_ref(&key), &Default::default(), None, &[row]);
            (key, story_results::from_outcome(&outcome))
        })
        .collect()
}

/// `entries`: the games marked played, by IGDB id, in the order they were first marked (a `LinkedHashMap`).
pub fn entries(rows: &[Observation]) -> Vec<(i64, PlayedChoice)> {
    let mut sorted: Vec<&Observation> = rows.iter().collect();
    sorted.sort_by(|a, b| a.observed_at.cmp(&b.observed_at));
    let mut result: Vec<(i64, PlayedChoice)> = Vec::new();
    for row in sorted {
        if row.source != "manual" || row.kind != Kind::Played {
            continue;
        }
        let raw = row.payload.opt("igdbId").map_or_else(|| "null".to_string(), java_text);
        let Some(id) = kt::to_long_or_null(&raw).filter(|i| *i > 0) else {
            continue;
        };
        let Some(Value::String(title)) = row.payload.opt("title") else {
            continue;
        };
        if crate::text::kt_is_blank(title) {
            continue;
        }
        match row.payload.opt("played") {
            Some(Value::Bool(true)) => {
                let selected = if !row.payload.has("platforms") {
                    Vec::new()
                } else {
                    match platforms_in(&row.payload, &played_platforms::stored_ids()) {
                        Ok(p) => p,
                        Err(_) => continue,
                    }
                };
                let cover = match row.payload.opt("coverId") {
                    Some(Value::String(c)) if is_image_id(c) => Some(c.clone()),
                    _ => None,
                };
                let choice = PlayedChoice {
                    igdb_id: id,
                    title: title.clone(),
                    played: true,
                    cover_id: cover,
                    platforms: selected,
                };
                match result.iter_mut().find(|(i, _)| *i == id) {
                    Some(e) => e.1 = choice,
                    None => result.push((id, choice)),
                }
            }
            Some(Value::Bool(false)) => result.retain(|(i, _)| *i != id),
            _ => continue,
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(at: &str, payload: &str) -> Observation {
        Observation {
            source: "manual".into(),
            kind: Kind::Played,
            observed_at: at.into(),
            source_game_id: None,
            title: None,
            platform: None,
            payload: serde_json::from_str(payload).unwrap(),
            dedupe_key: None,
        }
    }

    #[test]
    fn entries_keep_first_place_and_drop_unmarked() {
        let rows = vec![
            row("2026-01-01T00:00:00Z", r#"{"igdbId":5,"title":"A","played":true}"#),
            row(
                "2026-01-02T00:00:00Z",
                r#"{"igdbId":6,"title":"B","played":true,"platforms":[6,6]}"#,
            ),
            row("2026-01-03T00:00:00Z", r#"{"igdbId":5,"title":"A2","played":true}"#),
            row(
                "2026-01-04T00:00:00Z",
                r#"{"igdbId":7,"title":"C","played":true,"platforms":[1.5]}"#,
            ),
            row("2026-01-05T00:00:00Z", r#"{"igdbId":"8","title":" ","played":true}"#),
        ];
        let e = entries(&rows);
        assert_eq!(
            e.iter().map(|(i, c)| (*i, c.title.as_str())).collect::<Vec<_>>(),
            vec![(5, "A2"), (6, "B")]
        );
        assert_eq!(e[1].1.platforms, vec![6]);
        let rows = [
            rows,
            vec![row(
                "2026-01-06T00:00:00Z",
                r#"{"igdbId":5,"title":"A","played":false}"#,
            )],
        ]
        .concat();
        assert_eq!(entries(&rows).len(), 1);
    }
}
