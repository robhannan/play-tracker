//! The part of `IgdbMeta.parse` (the stored `igdb_meta` JSON) that the story rules and the DLC campaigns read: the name,
//! modes, genres, the main-story time to beat and the add-ons. R2d ports `IgdbMeta` whole; this should then give way to it.

use crate::json::{JsonObject, OrgJson};
use serde_json::Value;

/// One related game (`[id, name, released?, cover?]`), kept only when the id is positive and the name is not empty.
#[derive(Clone, Debug, PartialEq)]
pub struct Related {
    pub id: i64,
    pub name: String,
    pub released: Option<i64>,
    pub cover: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct IgdbLite {
    pub name: String,
    pub genres: Vec<String>,
    pub modes: Vec<String>,
    /// `ttb.n`, when the stored time to beat has a positive one.
    pub ttb_normally: Option<i32>,
    /// `dlc`: the expansions and DLCs, in the stored order.
    pub addons: Vec<Related>,
}

/// `IgdbMeta.imageId`: `[A-Za-z0-9_-]{1,64}`.
fn is_image_id(s: &str) -> bool {
    (1..=64).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

fn strings(o: &JsonObject, k: &str) -> Vec<String> {
    o.opt_array(k).map_or_else(Vec::new, |a| {
        (0..a.len())
            .map(|i| a.opt_string(i))
            .filter(|s| !s.is_empty())
            .collect()
    })
}

/// `IgdbMeta.parse`'s fields above; `None` when it is not JSON or has no name (a `{}`: IGDB had no such game).
pub fn parse(json: Option<&str>) -> Option<IgdbLite> {
    let o: JsonObject = super::parse_object(json?)?;
    let name = o.opt_string("n");
    if name.is_empty() {
        return None;
    }
    let ttb_normally = o.opt_object("ttb").and_then(|t| {
        if t.has("n") {
            Some(t.opt_int("n")).filter(|&n| n > 0)
        } else {
            None
        }
    });
    let addons = o.opt_array("dlc").map_or_else(Vec::new, |a| {
        a.iter()
            .filter_map(Value::as_array)
            .map(|p| Related {
                id: p.opt_long_or(0, 0),
                name: p.opt_string(1),
                released: Some(p.opt_long_or(2, 0)).filter(|&r| r > 0),
                cover: Some(p.opt_string(3)).filter(|c| is_image_id(c)),
            })
            .filter(|r| r.id > 0 && !r.name.is_empty())
            .collect()
    });
    Some(IgdbLite {
        name,
        genres: strings(&o, "g"),
        modes: strings(&o, "m"),
        ttb_normally,
        addons,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_what_the_story_needs() {
        let i = parse(Some(r#"{"n":"Game","m":["Single player",""],"g":["Adventure"],"ttb":{"n":0,"h":5},"dlc":[[7,"Game: Extra",1600000000,"co1"],[0,"No id"],[8,""],[9,"Plain",0,"bad id!"],null]}"#)).unwrap();
        assert_eq!(
            (i.modes, i.genres, i.ttb_normally),
            (vec!["Single player".to_string()], vec!["Adventure".to_string()], None)
        );
        assert_eq!(i.addons.len(), 2);
        assert_eq!(
            i.addons[0],
            Related {
                id: 7,
                name: "Game: Extra".into(),
                released: Some(1_600_000_000),
                cover: Some("co1".into())
            }
        );
        assert_eq!((i.addons[1].released, i.addons[1].cover.as_deref()), (None, None));
        assert_eq!(parse(Some("{}")), None);
        assert_eq!(parse(Some("nope")), None);
        assert_eq!(parse(None), None);
        assert_eq!(
            parse(Some(r#"{"n":"G","ttb":{"n":40}}"#)).unwrap().ttb_normally,
            Some(40)
        );
    }
}
