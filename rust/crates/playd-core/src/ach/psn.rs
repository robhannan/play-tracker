//! `AchPsn.kt`'s pure part: trophy counts and sets, the list and mapping answers, matching a play-list title to its set by
//! name, and the summary rows. The run over the two requests (`PsnAch.run`, `PsnAch.HttpApi`) is R5's.

use super::row::AchRow;
use crate::derive::games;
use crate::json::{JsonObject, OrgJson};
use crate::text::{kt_trim, uppercase};
use crate::zone::Instant;
use serde_json::{Value, json};

pub const SOURCE: &str = "psn";
pub const STATE: &str = "ach:psn";
pub const BASE: &str = "https://m.np.playstation.com/api/trophy/v1/users/me";
pub const LIMIT: i32 = 100;
pub const MAX_LIST_PAGES: i32 = 6;
pub const BATCH: usize = 5;
pub const GAP_MS: u64 = 1100;

/// Trophy counts by grade; `platinum` is 0 or 1.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TrophyCounts {
    pub bronze: i32,
    pub silver: i32,
    pub gold: i32,
    pub platinum: i32,
}

impl TrophyCounts {
    pub fn sum(&self) -> i32 {
        self.bronze + self.silver + self.gold + self.platinum
    }
}

/// One trophy set of the account (`trophyTitles[]`). `platform` is "ps5", "ps4" or `None` (PS3 and Vita sets).
#[derive(Clone, Debug, PartialEq)]
pub struct TrophyTitle {
    pub np_communication_id: String,
    pub np_service_name: String,
    pub name: Option<String>,
    pub platform: Option<String>,
    pub progress: i32,
    pub earned: TrophyCounts,
    pub defined: TrophyCounts,
    pub last_updated: Option<String>,
}

fn null_or(s: &Option<String>) -> Value {
    s.as_ref().map_or(Value::Null, |s| json!(s))
}

impl TrophyTitle {
    /// What identifies this version of the data: unchanged means nothing to write.
    pub fn signature(&self) -> String {
        format!(
            "{}|{}|{}",
            self.last_updated.as_deref().unwrap_or("null"),
            self.earned.sum(),
            self.defined.sum()
        )
    }

    /// The compact stored form of a set of a multi-set title (state `sm`).
    pub fn to_json(&self) -> JsonObject {
        let c = |t: &TrophyCounts| json!([t.bronze, t.silver, t.gold, t.platinum]);
        let mut o = JsonObject::new();
        o.insert("pl".into(), null_or(&self.platform));
        o.insert("pr".into(), json!(self.progress));
        o.insert("n".into(), null_or(&self.name));
        o.insert("lu".into(), null_or(&self.last_updated));
        o.insert("e".into(), c(&self.earned));
        o.insert("d".into(), c(&self.defined));
        o
    }

    pub fn from_json(np: &str, o: &JsonObject) -> Option<TrophyTitle> {
        let c = |a: Option<&Vec<Value>>| {
            let a = a.filter(|a| a.len() == 4)?;
            let n = |i: usize| a.opt_int(i);
            Some(TrophyCounts {
                bronze: n(0),
                silver: n(1),
                gold: n(2),
                platinum: n(3),
            })
        };
        let e = c(o.opt_array("e"))?;
        let d = c(o.opt_array("d"))?;
        let some = |k: &str| Some(o.opt_string_or(k, "")).filter(|s| !s.is_empty());
        let pl = some("pl");
        Some(TrophyTitle {
            np_communication_id: np.to_string(),
            np_service_name: if pl.as_deref() == Some("ps5") {
                "trophy2"
            } else {
                "trophy"
            }
            .to_string(),
            name: some("n"),
            platform: pl,
            progress: o.opt_int_or("pr", 0),
            earned: e,
            defined: d,
            last_updated: some("lu"),
        })
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct TrophyPage {
    pub titles: Vec<TrophyTitle>,
    pub next_offset: Option<i32>,
    pub total: Option<i32>,
}

/// `PsnAch.platformOf`.
pub fn platform_of(s: Option<&str>) -> Option<&'static str> {
    let u = uppercase(s.unwrap_or(""));
    if u.contains("PS5") {
        Some("ps5")
    } else if u.contains("PS4") {
        Some("ps4")
    } else {
        None
    }
}

fn counts(o: Option<&JsonObject>) -> TrophyCounts {
    let n = |k: &str| o.map_or(0, |o| o.opt_int_or(k, 0));
    TrophyCounts {
        bronze: n("bronze").max(0),
        silver: n("silver").max(0),
        gold: n("gold").max(0),
        platinum: n("platinum").clamp(0, 1),
    }
}

fn parse_title(o: &JsonObject) -> Option<TrophyTitle> {
    let np = o.opt_string_or("npCommunicationId", "");
    if np.is_empty() {
        return None;
    }
    let defined = counts(o.opt_object("definedTrophies"));
    if defined.sum() == 0 {
        return None;
    }
    let lu = Some(o.opt_string_or("lastUpdatedDateTime", ""))
        .filter(|s| !s.is_empty())
        .and_then(|s| Instant::parse(&s))
        .map(|i| i.iso());
    let service = o.opt_string_or("npServiceName", "");
    let name = o.opt_string_or("trophyTitleName", "");
    Some(TrophyTitle {
        np_communication_id: np,
        np_service_name: if service.is_empty() { "trophy".into() } else { service },
        name: (!name.is_empty()).then_some(name),
        platform: platform_of(Some(&o.opt_string_or("trophyTitlePlatform", ""))).map(str::to_string),
        progress: o.opt_int_or("progress", 0).clamp(0, 100),
        earned: counts(o.opt_object("earnedTrophies")),
        defined,
        last_updated: lu,
    })
}

fn objects(a: &[Value]) -> impl Iterator<Item = &JsonObject> {
    a.iter().filter_map(Value::as_object)
}

/// `PsnAch.parsePage`: `trophyTitles` of the list; sets with no defined trophies are skipped. `Err` is Kotlin's
/// `IllegalArgumentException`.
pub fn parse_page(body: &str) -> Result<TrophyPage, String> {
    let root = super::parse_object(body).ok_or("not JSON")?;
    let arr = root.opt_array("trophyTitles").ok_or("no trophyTitles array")?;
    Ok(TrophyPage {
        titles: objects(arr).filter_map(parse_title).collect(),
        next_offset: root.has("nextOffset").then(|| root.opt_int("nextOffset")),
        total: root.has("totalItemCount").then(|| root.opt_int("totalItemCount")),
    })
}

/// `PsnAch.parseMapping`: npTitleId to its trophy sets (empty when none), in the answer's order (a repeated id keeps its
/// first place and its last value, as a `LinkedHashMap`).
pub fn parse_mapping(body: &str) -> Result<Vec<(String, Vec<TrophyTitle>)>, String> {
    let root = super::parse_object(body).ok_or("not JSON")?;
    let arr = root.opt_array("titles").ok_or("no titles array")?;
    let mut out: Vec<(String, Vec<TrophyTitle>)> = Vec::new();
    for t in objects(arr) {
        let id = t.opt_string_or("npTitleId", "");
        if id.is_empty() {
            continue;
        }
        let sets = t
            .opt_array("trophyTitles")
            .map_or_else(Vec::new, |s| objects(s).filter_map(parse_title).collect());
        match out.iter_mut().find(|(k, _)| *k == id) {
            Some(e) => e.1 = sets,
            None => out.push((id, sets)),
        }
    }
    Ok(out)
}

/// `PsnAch.nameKey`: `Games.normalise` with a trailing "trophies" or "trophy set" dropped.
pub fn name_key(name: Option<&str>) -> Option<String> {
    let n = games::normalise(name)?;
    let n = n.strip_suffix(" trophy set").unwrap_or(&n);
    let n = n.strip_suffix(" trophies").unwrap_or(n);
    let t = kt_trim(n);
    (!t.is_empty()).then(|| t.to_string())
}

/// `PsnAch.matchByName`: the one set of the play-list title's platform with the same name key; `None` when there is none or
/// more than one (never guess). `name` and `platform` are the `PsnTitle`'s.
pub fn match_by_name<'a>(
    name: Option<&str>,
    platform: &str,
    sets: impl IntoIterator<Item = &'a TrophyTitle>,
) -> Option<&'a TrophyTitle> {
    let k = name_key(name)?;
    let mut found = sets
        .into_iter()
        .filter(|s| s.platform.as_deref() == Some(platform) && name_key(s.name.as_deref()).as_deref() == Some(&k));
    let one = found.next()?;
    found.next().is_none().then_some(one)
}

fn detail(pct: i32, np: &str, nps: Option<Vec<&str>>, platform: &str, e: [i32; 4], d: [i32; 4]) -> JsonObject {
    let mut o = JsonObject::new();
    o.insert("pct".into(), json!(pct));
    o.insert("np".into(), json!(np));
    if let Some(nps) = nps {
        o.insert("nps".into(), json!(nps));
    }
    o.insert("plat".into(), json!(platform));
    for (k, v) in ["b", "s", "g", "p"]
        .iter()
        .zip(e)
        .chain(["db", "ds", "dg", "dp"].iter().zip(d))
    {
        o.insert((*k).into(), json!(v));
    }
    o
}

fn grades(t: &TrophyCounts) -> [i32; 4] {
    [t.bronze, t.silver, t.gold, t.platinum]
}

/// `PsnAch.toRow` for one set.
pub fn to_row(title_id: &str, platform: &str, t: &TrophyTitle, now: Instant) -> AchRow {
    let earned = t.earned.sum();
    AchRow {
        last_unlock: if earned > 0 { t.last_updated.clone() } else { None },
        detail: Some(detail(
            t.progress,
            &t.np_communication_id,
            None,
            platform,
            grades(&t.earned),
            grades(&t.defined),
        )),
        fetched_at: now.iso(),
        ..AchRow::new(SOURCE, title_id, earned, Some(t.defined.sum()))
    }
}

/// `PsnAch.toRow` for a title with several sets: counts summed, `np` the first set and `nps` all of them; one set gives
/// exactly the one-set row.
pub fn to_rows(title_id: &str, platform: &str, sets: &[TrophyTitle], now: Instant) -> AchRow {
    if sets.len() == 1 {
        return to_row(title_id, platform, &sets[0], now);
    }
    let sum = |f: fn(&TrophyTitle) -> [i32; 4]| {
        sets.iter()
            .map(f)
            .fold([0; 4], |a, b| [a[0] + b[0], a[1] + b[1], a[2] + b[2], a[3] + b[3]])
    };
    let e = sum(|s| grades(&s.earned));
    let d = sum(|s| grades(&s.defined));
    let earned: i32 = e.iter().sum();
    let total: i32 = d.iter().sum();
    let pct = if total > 0 {
        ((i64::from(earned) * 100 / i64::from(total)) as i32).clamp(0, 100)
    } else {
        0
    };
    // maxOrNull over the ISO texts: String's compareTo (all ASCII, so byte order is UTF-16 order).
    let last = if earned > 0 {
        sets.iter().filter_map(|s| s.last_updated.clone()).max()
    } else {
        None
    };
    let nps = sets.iter().map(|s| s.np_communication_id.as_str()).collect();
    AchRow {
        last_unlock: last,
        detail: Some(detail(pct, &sets[0].np_communication_id, Some(nps), platform, e, d)),
        fetched_at: now.iso(),
        ..AchRow::new(SOURCE, title_id, earned, Some(total))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tc(b: i32, s: i32, g: i32, p: i32) -> TrophyCounts {
        TrophyCounts {
            bronze: b,
            silver: s,
            gold: g,
            platinum: p,
        }
    }

    const C0: TrophyCounts = TrophyCounts {
        bronze: 0,
        silver: 0,
        gold: 0,
        platinum: 0,
    };

    fn tt(
        np: &str,
        name: &str,
        plat: &str,
        progress: i32,
        e: TrophyCounts,
        d: TrophyCounts,
        lu: Option<&str>,
    ) -> TrophyTitle {
        TrophyTitle {
            np_communication_id: np.into(),
            np_service_name: if plat == "ps5" { "trophy2" } else { "trophy" }.into(),
            name: Some(name.into()),
            platform: Some(plat.into()),
            progress,
            earned: e,
            defined: d,
            last_updated: lu.map(str::to_string),
        }
    }

    fn now() -> Instant {
        Instant::parse("2026-12-15T12:00:00Z").unwrap()
    }

    fn astro() -> TrophyTitle {
        tt(
            "NPWR1_00",
            "Astro Bot",
            "ps5",
            40,
            tc(10, 4, 2, 0),
            tc(20, 10, 5, 1),
            Some("2026-12-10T10:00:00Z"),
        )
    }
    fn hades() -> TrophyTitle {
        tt(
            "NPWR2_00",
            "Hades II Trophies",
            "ps5",
            100,
            tc(20, 8, 3, 1),
            tc(20, 8, 3, 1),
            Some("2026-12-14T10:00:00Z"),
        )
    }
    fn unplayed() -> TrophyTitle {
        tt(
            "NPWR9_00",
            "Not In The Play List",
            "ps4",
            0,
            C0,
            tc(5, 0, 0, 0),
            Some("2025-01-01T10:00:00Z"),
        )
    }
    fn spy1() -> TrophyTitle {
        tt(
            "NPWR10_00",
            "Spyro the Dragon",
            "ps4",
            100,
            tc(20, 10, 5, 1),
            tc(20, 10, 5, 1),
            Some("2026-12-01T10:00:00Z"),
        )
    }
    fn spy2() -> TrophyTitle {
        tt(
            "NPWR11_00",
            "Spyro 2: Ripto's Rage",
            "ps4",
            50,
            tc(10, 5, 2, 0),
            tc(20, 10, 5, 1),
            Some("2026-12-05T10:00:00Z"),
        )
    }
    fn spy3() -> TrophyTitle {
        tt(
            "NPWR12_00",
            "Spyro: Year of the Dragon",
            "ps4",
            0,
            C0,
            tc(20, 10, 5, 1),
            None,
        )
    }

    fn d(r: &AchRow) -> &JsonObject {
        r.detail.as_ref().unwrap()
    }

    // AchTest.psnParsesTheListAndTheMapping
    #[test]
    fn psn_parses_the_list_and_the_mapping() {
        let page = parse_page(
            r#"{"trophyTitles":[{"npServiceName":"trophy2","npCommunicationId":"NPWR1_00","trophySetVersion":"01.00","trophyTitleName":"Astro Bot","trophyTitleIconUrl":"https://x","trophyTitlePlatform":"PS5","hasTrophyGroups":true,
              "definedTrophies":{"bronze":20,"silver":10,"gold":5,"platinum":1},"progress":40,"earnedTrophies":{"bronze":10,"silver":4,"gold":2,"platinum":0},"hiddenFlag":false,"lastUpdatedDateTime":"2026-12-10T10:00:00Z"},
              {"npServiceName":"trophy","npCommunicationId":"NPWR4_00","trophyTitleName":"Old","trophyTitlePlatform":"PS3,PSVITA","definedTrophies":{"bronze":1,"silver":0,"gold":0,"platinum":0},"progress":0,"earnedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}},
              {"npCommunicationId":"NPWR5_00","definedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}}],"totalItemCount":3,"nextOffset":100}"#,
        )
        .unwrap();
        assert_eq!(page.titles.len(), 2);
        let a = &page.titles[0];
        assert_eq!(a.np_service_name, "trophy2");
        assert_eq!(a.platform.as_deref(), Some("ps5"));
        assert_eq!((a.earned.sum(), a.defined.sum(), a.progress), (16, 36, 40));
        assert_eq!(page.titles[1].platform, None);
        assert_eq!(page.titles[1].np_service_name, "trophy");
        assert_eq!((page.next_offset, page.total), (Some(100), Some(3)));
        assert_eq!(platform_of(Some("PS4,PSVITA")), Some("ps4"));
        assert_eq!(platform_of(Some("PS5")), Some("ps5"));
        assert_eq!(platform_of(Some("PS3")), None);
        let m = parse_mapping(r#"{"titles":[{"npTitleId":"PPSA01","trophyTitles":[{"npServiceName":"trophy2","npCommunicationId":"NPWR1_00","trophyTitleName":"Astro Bot","trophyTitlePlatform":"PS5","definedTrophies":{"bronze":1,"silver":0,"gold":0,"platinum":0},"progress":0,"earnedTrophies":{"bronze":0,"silver":0,"gold":0,"platinum":0}}]},{"npTitleId":"CUSA04"}]}"#).unwrap();
        assert_eq!(m[0].0, "PPSA01");
        assert_eq!(m[0].1.len(), 1);
        assert_eq!(m[1], ("CUSA04".to_string(), vec![]));
        assert!(parse_page(r#"{"x":1}"#).is_err());
    }

    // AchTest.psnRowFields
    #[test]
    fn psn_row_fields() {
        let r = to_row("PPSA01", "ps5", &astro(), now());
        assert_eq!(
            (r.earned, r.total, r.completed(), r.percent()),
            (16, Some(36), false, 44)
        );
        assert_eq!(r.last_unlock.as_deref(), Some("2026-12-10T10:00:00Z"));
        assert_eq!(
            (d(&r).opt_int("b"), d(&r).opt_int("db"), d(&r).opt_int("dp")),
            (10, 20, 1)
        );
        assert_eq!(d(&r).opt_string("np"), "NPWR1_00");
        assert_eq!(to_row("X", "ps4", &unplayed(), now()).last_unlock, None);
        assert!(to_row("PPSA02", "ps5", &hades(), now()).completed());
    }

    // AchTest.psnNameMatchIsSamePlatformUniqueAndNormalised
    #[test]
    fn psn_name_match_is_same_platform_unique_and_normalised() {
        let (h, a) = (hades(), astro());
        assert_eq!(match_by_name(Some("Hades II"), "ps5", [&h, &a]), Some(&h));
        let h4 = TrophyTitle {
            platform: Some("ps4".into()),
            ..hades()
        };
        assert_eq!(match_by_name(Some("Hades II"), "ps5", [&h4]), None);
        let h7 = TrophyTitle {
            np_communication_id: "NPWR7_00".into(),
            ..hades()
        };
        assert_eq!(match_by_name(Some("Hades II"), "ps5", [&h, &h7]), None);
        assert_eq!(match_by_name(Some("ASTRO BOT™"), "ps5", [&a]), Some(&a));
    }

    // AchTest.psnSummedRowCountsAllSets
    #[test]
    fn psn_summed_row_counts_all_sets() {
        let r = to_rows("CUSA20", "ps4", &[spy1(), spy2(), spy3()], now());
        assert_eq!((r.earned, r.total), (36 + 17, Some(108)));
        assert!(!r.completed());
        assert_eq!(r.last_unlock.as_deref(), Some("2026-12-05T10:00:00Z"));
        let dd = d(&r);
        assert_eq!(dd.opt_string("np"), "NPWR10_00");
        assert_eq!(dd.opt_array("nps").map(Vec::len), Some(3));
        assert_eq!(dd.opt_string("plat"), "ps4");
        assert_eq!(
            [dd.opt_int("b"), dd.opt_int("s"), dd.opt_int("g"), dd.opt_int("p")],
            [30, 15, 7, 1]
        );
        assert_eq!((dd.opt_int("db"), dd.opt_int("dp"), dd.opt_int("pct")), (60, 3, 49));
        let done = TrophyTitle {
            progress: 100,
            earned: spy2().defined,
            ..spy2()
        };
        let done3 = TrophyTitle {
            progress: 100,
            earned: spy3().defined,
            last_updated: Some("2026-12-09T10:00:00Z".into()),
            ..spy3()
        };
        let all = to_rows("CUSA20", "ps4", &[spy1(), done, done3], now());
        assert!(all.completed());
        assert_eq!(all.percent(), 100);
        assert_eq!(all.last_unlock.as_deref(), Some("2026-12-09T10:00:00Z"));
        assert!(to_row("X", "ps4", &spy1(), now()).same_as(&to_rows("X", "ps4", &[spy1()], now())));
        assert!(!d(&to_row("X", "ps4", &spy1(), now())).has("nps"));
    }

    #[test]
    fn a_set_round_trips_through_its_stored_form() {
        for t in [spy1(), spy3(), astro()] {
            assert_eq!(TrophyTitle::from_json(&t.np_communication_id, &t.to_json()), Some(t));
        }
        assert_eq!(spy2().signature(), "2026-12-05T10:00:00Z|17|36");
        assert_eq!(spy3().signature(), "null|0|36");
    }
}
