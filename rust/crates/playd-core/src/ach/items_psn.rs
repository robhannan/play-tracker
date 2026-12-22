//! `AchItemsPsn.kt`'s pure part: the trophy list answers ([`parse_page`]), merging the definitions with the earned state
//! ([`merge`]), the service name, and `PsnItemsAuth.plan`. The fetch loop (`PsnItems.run`) and the token refresh
//! (`PsnItemsAuth.fetch`, `blockedReason`) are R5's.

use super::items::{self, AchItem, ItemCand};
use crate::art::urls;
use crate::json::{JsonObject, OrgJson};
use crate::zone::Instant;
use serde_json::Value;

pub const BASE: &str = "https://m.np.playstation.com/api/trophy/v1";
pub const GAP_MS: u64 = 1100;
pub const MAX_PAGES: i32 = 3;

/// `PsnItems.serviceName`: `trophy2` for PS5 sets, `trophy` otherwise.
pub fn service_name(platform: Option<&str>) -> &'static str {
    if platform == Some("ps5") { "trophy2" } else { "trophy" }
}

fn parse_time(s: Option<String>) -> Option<String> {
    s.filter(|s| !s.is_empty())
        .and_then(|s| Instant::parse(&s))
        .map(|i| i.iso())
}

/// `PsnItems.Page`: one answer's trophies (the objects as sent) and the next offset when the answer is paged.
#[derive(Clone, Debug, PartialEq)]
pub struct Page {
    pub trophies: Vec<JsonObject>,
    pub next_offset: Option<i32>,
}

/// `PsnItems.parsePage`; `Err` for a body that is not a trophy list (Kotlin's `IllegalArgumentException`).
pub fn parse_page(body: &str) -> Result<Page, String> {
    let root = super::parse_object(body).ok_or("not JSON")?;
    let arr = root.opt_array("trophies").ok_or("no trophies array")?;
    Ok(Page {
        trophies: arr.iter().filter_map(Value::as_object).cloned().collect(),
        next_offset: root.has("nextOffset").then(|| root.opt_int("nextOffset")),
    })
}

/// `PsnItems.merge`: the items of one trophy set of title key `title_id`. The definitions decide which trophies exist (a
/// trophy only in the earned answer is kept too); `id_prefix` is `"<np>:"` for every set but a title's first.
pub fn merge(
    title_id: &str,
    defs: &[JsonObject],
    earned: &[JsonObject],
    now: Instant,
    id_prefix: &str,
) -> Vec<AchItem> {
    // LinkedHashMap semantics: a repeated id keeps its first place and takes the last value.
    fn put<'a>(m: &mut Vec<(i32, &'a JsonObject)>, id: i32, v: &'a JsonObject) {
        match m.iter_mut().find(|(k, _)| *k == id) {
            Some(e) => e.1 = v,
            None => m.push((id, v)),
        }
    }
    let mut by_id: Vec<(i32, &JsonObject)> = Vec::new();
    for d in defs {
        put(&mut by_id, d.opt_int_or("trophyId", -1), d);
    }
    let mut user_by_id: Vec<(i32, &JsonObject)> = Vec::new();
    for u in earned {
        put(&mut user_by_id, u.opt_int_or("trophyId", -1), u);
    }
    for &(id, u) in &user_by_id {
        if !by_id.iter().any(|(k, _)| *k == id) {
            by_id.push((id, u));
        }
    }
    let at = now.iso();
    let mut out: Vec<AchItem> = by_id
        .into_iter()
        .filter(|(id, _)| *id >= 0)
        .map(|(id, d)| {
            let u = user_by_id.iter().find(|(k, _)| *k == id).map(|(_, u)| *u);
            let u_str = |k: &str| u.map(|u| u.opt_string_or(k, ""));
            let name = items::name(Some(&d.opt_string_or("trophyName", "")))
                .or_else(|| items::name(u_str("trophyName").as_deref()))
                .unwrap_or_else(|| format!("Trophy {id}"));
            let detail = items::desc(Some(&d.opt_string_or("trophyDetail", "")))
                .or_else(|| items::desc(u_str("trophyDetail").as_deref()));
            let done = u.is_some_and(|u| u.opt_boolean_or("earned", false));
            let grp = Some(d.opt_string_or("trophyGroupId", "")).filter(|g| !g.is_empty() && g != "default");
            let rarity = items::percent(u.and_then(|u| u.opt("trophyEarnedRate")))
                .or_else(|| items::percent(d.opt("trophyEarnedRate")));
            let hidden =
                d.opt_boolean_or("trophyHidden", false) || u.is_some_and(|u| u.opt_boolean_or("trophyHidden", false));
            let earned_at = if done {
                parse_time(u_str("earnedDateTime"))
            } else {
                None
            };
            let icon_url = Some(d.opt_string_or("trophyIconUrl", ""))
                .filter(|s| !s.is_empty())
                .or_else(|| u_str("trophyIconUrl"));
            AchItem {
                group: grp,
                fetched_at: at.clone(),
                icon: urls::icon(icon_url.as_deref(), None),
                ..AchItem::new(
                    "psn",
                    title_id,
                    &format!("{id_prefix}{id}"),
                    &name,
                    detail.as_deref(),
                    done,
                    earned_at.as_deref(),
                    rarity,
                    hidden,
                )
            }
        })
        .collect();
    let key = |a: &AchItem| super::to_int(a.ach_id.rsplit(':').next().unwrap_or("")).unwrap_or(0);
    out.sort_by_key(key);
    out
}

/// `PsnItemsAuth.plan`: pending PSN work without a handoff, only keys with a stored trophy set id.
pub fn auth_plan(cands: &[ItemCand], item_state: Option<&JsonObject>, now: Instant, max_games: usize) -> Vec<ItemCand> {
    let usable: Vec<ItemCand> = cands
        .iter()
        .filter(|c| {
            c.source != "psn"
                || c.extra
                    .as_deref()
                    .is_some_and(|e| !e.split('|').next().unwrap_or("").is_empty())
        })
        .cloned()
        .collect();
    items::plan(&usable, item_state, "psn", now, max_games, items::ICON_REFETCH_MAX)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ach::items::{ItemResult, record};

    fn now() -> Instant {
        Instant::parse("2026-12-16T12:00:00Z").unwrap()
    }

    fn res(f: &str) -> String {
        playd_golden::read_fixture(&format!("ach/{f}"))
    }

    // AchItemsTest.psnDefinitionsAndEarnedMerge
    #[test]
    fn psn_definitions_and_earned_merge() {
        let defs = parse_page(&res("psn_defs.json")).unwrap().trophies;
        let earned = parse_page(&res("psn_earned.json")).unwrap().trophies;
        let items = merge("PPSA1", &defs, &earned, now(), "");
        let get = |id: &str| items.iter().find(|i| i.ach_id == id).unwrap();
        assert_eq!(items.len(), 4);
        assert_eq!(get("1").name, "Roll Credits");
        assert!(get("1").earned);
        assert_eq!(get("1").earned_at.as_deref(), Some("2024-03-02T18:20:00Z"));
        assert_eq!((get("1").rarity, get("2").rarity), (Some(37.8), Some(12.0)));
        assert!(get("2").hidden);
        assert!(!get("0").earned);
        assert_eq!(get("0").earned_at, None);
        assert_eq!(
            (get("1").group.as_deref(), get("3").group.as_deref()),
            (None, Some("001"))
        );
        assert_eq!(
            (get("1").source.as_str(), get("1").source_game_id.as_str()),
            ("psn", "PPSA1")
        );
        assert!(parse_page(r#"{"x":1}"#).is_err());
    }

    // AchIconsTest.psnTrophyIconsAreParsed
    #[test]
    fn psn_trophy_icons_are_parsed() {
        let items = merge(
            "PPSA1",
            &parse_page(&res("psn_defs.json")).unwrap().trophies,
            &parse_page(&res("psn_earned.json")).unwrap().trophies,
            now(),
            "",
        );
        let icon = |id: &str| items.iter().find(|i| i.ach_id == id).unwrap().icon.clone();
        assert_eq!(
            icon("0").as_deref(),
            Some("https://psnobj.prod.dl.playstation.net/psnobj/NPWR00000_00/0000aaaa.png")
        );
        assert!(
            icon("1")
                .unwrap()
                .starts_with("https://image.api.playstation.com/trophy/")
        );
        assert_eq!(icon("2"), None);
    }

    #[test]
    fn later_sets_prefix_their_ids_and_sort_by_the_number() {
        let defs = parse_page(r#"{"trophies":[{"trophyId":10,"trophyName":"B"},{"trophyId":2,"trophyName":"A"}]}"#)
            .unwrap()
            .trophies;
        let items = merge("CUSA20", &defs, &[], now(), "NPWR11_00:");
        assert_eq!(
            items.iter().map(|i| i.ach_id.as_str()).collect::<Vec<_>>(),
            ["NPWR11_00:2", "NPWR11_00:10"]
        );
        assert_eq!(
            (service_name(Some("ps5")), service_name(Some("ps4")), service_name(None)),
            ("trophy2", "trophy", "trophy")
        );
    }

    fn psn_cand(id: &str, np: Option<&str>, last: Option<&str>) -> ItemCand {
        ItemCand {
            source: "psn".into(),
            id: id.into(),
            last_played: last.map(str::to_string),
            earned: 3,
            total: Some(10),
            extra: Some(np.map_or("|".to_string(), |np| format!("{np}|ps5"))),
        }
    }

    // AchItemsTest.psnPlanWithoutHandoffUsesStoredSetIdsAndSkipsKeysWithoutOne
    #[test]
    fn psn_plan_without_handoff_uses_stored_set_ids_and_skips_keys_without_one() {
        let d = Some("2026-12-01");
        let cands = vec![
            psn_cand("A", Some("NPWR1_00"), d),
            psn_cand("B", None, d),
            psn_cand("C", Some("NPWR3_00"), Some("2026-12-10")),
            ItemCand {
                source: "steam".into(),
                id: "1".into(),
                last_played: None,
                earned: 1,
                total: Some(2),
                extra: None,
            },
        ];
        let picks = auth_plan(&cands, None, now(), 6);
        assert_eq!(picks.iter().map(|c| c.id.as_str()).collect::<Vec<_>>(), ["C", "A"]);
        assert_eq!(picks[0].extra.as_deref(), Some("NPWR3_00|ps5"));
        assert_eq!(auth_plan(&cands, None, now(), 1).len(), 1);
        let mut st = None;
        for c in &cands[..3] {
            st = Some(record(
                st.as_ref(),
                &ItemResult {
                    cand: c.clone(),
                    status: "ok".into(),
                    story_candidate: false,
                },
                now(),
            ));
        }
        assert!(auth_plan(&cands, st.as_ref(), now(), 6).is_empty());
    }
}
