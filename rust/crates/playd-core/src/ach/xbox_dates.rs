//! `XboxDates.kt`'s pure part: rough play dates for Xbox titles of unknown minutes from their unlock times (`ach_dates`),
//! the same answers' achievements (`ach_items`), which titles to ask about ([`plan`]) and the summary ([`summarize`]). The
//! fetch loop (`XboxDates.run`) and `XboxHandoff` are R5's.

use super::items::{self, AchItem};
use super::{eq_ignore_case, to_long, value_text};
use crate::art::urls as art;
use crate::json::{JsonObject, OrgJson};
use crate::text::kt_trim;
use crate::zone::{Instant, LocalDate, Zone};
use serde_json::Value;
use std::collections::{BTreeSet, HashMap};

pub const MAX_REQUESTS: usize = 5;
pub const MIN_REMAINING: i32 = 20;
/// A failed title is tried again after this long (earlier when its earned count rises).
pub const RETRY_FAILED_S: i64 = 3 * 24 * 3600;
pub const MAX_PAGES: i32 = 3;
pub const GAP_MS: u64 = 1100;
/// 2001-01-01: the 360's launch was 2005; year 0001 means "not unlocked".
const MIN_VALID_EPOCH: i64 = 978_307_200;

/// What the table holds for one title, as the planner needs it. `status`: `ok`, `none` or `failed`.
#[derive(Clone, Debug, PartialEq)]
pub struct Stored {
    pub earned: i32,
    pub status: String,
    pub fetched_at: i64,
}

/// One `ach_dates` row; `first` and `last` are ISO UTC, both `None` for `none` and `failed`.
#[derive(Clone, Debug, PartialEq)]
pub struct DateRow {
    pub title_id: String,
    pub earned: i32,
    pub status: String,
    pub first: Option<String>,
    pub last: Option<String>,
    pub days: i32,
    pub fetched_at: String,
}

/// What [`plan`] reads of an Xbox title (`XboxTitle`: its id, last played as epoch milliseconds and `ach.current`).
#[derive(Clone, Debug, PartialEq)]
pub struct PlanTitle {
    pub id: String,
    pub last_played: i64,
    pub earned: Option<i32>,
}

/// `XboxDates.plan`: titles of unknown minutes (an entry in the Xbox source's state without `m`) with an earned
/// achievement that were never asked, or whose earned count rose, or that failed and are due. Most recently played first,
/// at most `max`; none when fewer than [`MIN_REMAINING`] requests are left this hour (or the count is unknown).
pub fn plan<'a>(
    titles: &'a [PlanTitle],
    state: Option<&JsonObject>,
    stored: &HashMap<String, Stored>,
    remaining: Option<i32>,
    now: Instant,
    max: usize,
) -> Vec<&'a PlanTitle> {
    if remaining.is_none_or(|r| r < MIN_REMAINING) {
        return Vec::new();
    }
    let Some(t) = state.and_then(|s| s.opt_object("t")) else {
        return Vec::new();
    };
    let mut out: Vec<&PlanTitle> = titles
        .iter()
        .filter(|title| {
            let earned = title.earned.unwrap_or(0);
            let s = stored.get(&title.id);
            t.opt_object(&title.id).is_some_and(|e| !e.has("m"))
                && earned > 0
                && s.is_none_or(|s| {
                    earned > s.earned || (s.status == "failed" && now.second - s.fetched_at >= RETRY_FAILED_S)
                })
        })
        .collect();
    out.sort_by(|a, b| {
        b.last_played
            .cmp(&a.last_played)
            .then_with(|| crate::text::cmp_utf16(&a.id, &b.id))
    });
    out.truncate(max);
    out
}

/// One achievement of the list. `time` is `None` when the unlock time is unknown (Xbox 360 offline unlocks) although
/// `earned` is true.
#[derive(Clone, Debug, PartialEq)]
pub struct XItem {
    pub id: String,
    pub name: String,
    pub description: Option<String>,
    pub earned: bool,
    pub time: Option<Instant>,
    pub rarity: Option<f64>,
    pub hidden: bool,
    pub icon: Option<String>,
}

impl XItem {
    pub fn to_ach_item(&self, title_id: &str, fetched_at: &str) -> AchItem {
        let t = self.time.map(|t| t.iso());
        AchItem {
            fetched_at: fetched_at.to_string(),
            icon: self.icon.clone(),
            ..AchItem::new(
                "xbox",
                title_id,
                &self.id,
                &self.name,
                self.description.as_deref(),
                self.earned,
                t.as_deref(),
                self.rarity,
                self.hidden,
            )
        }
    }
}

/// One page of an answer: its unlock times, the continuation token (`None` on the last page) and its achievements.
#[derive(Clone, Debug, PartialEq)]
pub struct Page {
    pub unlocks: Vec<Instant>,
    pub next: Option<String>,
    pub items: Vec<XItem>,
}

/// `XboxDates.parsePage`: either shape, leniently (see the Kotlin). `Err` for a body that is not JSON or holds no
/// achievements array (Kotlin's `IllegalArgumentException`).
pub fn parse_page(body: &str, title_id: Option<&str>) -> Result<Page, String> {
    let root = super::parse_object(body).ok_or("not an OpenXBL response")?;
    let content = root.opt("content");
    let holder = content.and_then(Value::as_object).unwrap_or(&root);
    let arr = content
        .and_then(Value::as_array)
        .or_else(|| holder.opt_array("achievements"))
        .or_else(|| root.opt_array("achievements"))
        .ok_or("no achievements array")?;
    let mut unlocks = Vec::new();
    let mut out = Vec::new();
    for a in arr.iter().filter_map(Value::as_object) {
        let locked = explicitly_locked(a);
        let t = if locked {
            None
        } else {
            time(a.opt_object("progression").and_then(|p| p.opt("timeUnlocked")))
                .or_else(|| time(a.opt("timeUnlocked")))
                .or_else(|| time(a.opt("timeUnlockedOffline")))
        };
        if let Some(t) = t {
            unlocks.push(t);
        }
        let Some(name) = items::name(Some(&a.opt_string_or("name", ""))) else {
            continue;
        };
        let earned = !locked && earned_flag(a).unwrap_or(t.is_some());
        let desc = items::desc(Some(&a.opt_string_or("description", "")))
            .or_else(|| items::desc(Some(&a.opt_string_or("lockedDescription", ""))));
        let id = a
            .opt("id")
            .map(value_text)
            .filter(|s| !s.is_empty() && s != "null")
            .unwrap_or_else(|| name.clone());
        let rarity = items::percent(a.opt_object("rarity").and_then(|r| r.opt("currentPercentage")));
        out.push(XItem {
            id,
            name,
            description: desc,
            earned,
            time: if earned { t } else { None },
            rarity,
            hidden: a.opt_boolean_or("isSecret", false),
            icon: icon(a, title_id),
        });
    }
    let paging = holder
        .opt_object("pagingInfo")
        .or_else(|| root.opt_object("pagingInfo"));
    let next = [
        paging.and_then(|p| p.opt("continuationToken")),
        holder.opt("continuationToken"),
        root.opt("continuationToken"),
    ]
    .into_iter()
    .find_map(|v| {
        v.and_then(Value::as_str)
            .map(kt_trim)
            .filter(|s| !s.is_empty() && *s != "null")
    })
    .map(str::to_string);
    Ok(Page {
        unlocks,
        next,
        items: out,
    })
}

/// `XboxDates.icon`: the `Icon` entry of `mediaAssets`, else for a 360 achievement (`imageId`) the address Microsoft's
/// image server still answers; `None` when neither is there.
pub fn icon(a: &JsonObject, title_id: Option<&str>) -> Option<String> {
    if let Some(assets) = a.opt_array("mediaAssets") {
        for m in assets.iter().filter_map(Value::as_object) {
            if eq_ignore_case(&m.opt_string_or("type", ""), "Icon")
                && let Some(u) = art::icon(Some(&m.opt_string_or("url", "")), None)
            {
                return Some(u);
            }
        }
    }
    let img = a
        .opt("imageId")
        .map(value_text)
        .and_then(|s| to_long(kt_trim(&s)))
        .filter(|&n| n > 0)?;
    let t = title_id.and_then(|s| to_long(kt_trim(s))).filter(|&n| n > 0)?;
    art::icon(
        Some(&format!(
            "https://image-ssl.xboxlive.com/global/t.{t:08x}/ach/0/{img:x}"
        )),
        None,
    )
}

fn opt_str<'a>(a: &'a JsonObject, k: &str) -> Option<&'a str> {
    a.opt(k).and_then(Value::as_str)
}

const FLAGS: [&str; 3] = ["unlocked", "isUnlocked", "unlockedOnline"];

fn earned_flag(a: &JsonObject) -> Option<bool> {
    if let Some(state) = opt_str(a, "progressState") {
        return Some(eq_ignore_case(state, "Achieved"));
    }
    if explicitly_locked(a) {
        return Some(false);
    }
    FLAGS
        .iter()
        .any(|k| a.opt(k) == Some(&Value::Bool(true)))
        .then_some(true)
}

fn explicitly_locked(a: &JsonObject) -> bool {
    if let Some(state) = opt_str(a, "progressState") {
        return !eq_ignore_case(state, "Achieved");
    }
    for k in FLAGS {
        if a.opt(k) == Some(&Value::Bool(false)) {
            return !(k == "unlockedOnline" && a.opt("unlocked") == Some(&Value::Bool(true)));
        }
    }
    false
}

/// `LocalDateTime.parse` (ISO_LOCAL_DATE_TIME: `T` either case, `HH:mm[:ss[.f…]]`, 0 to 9 fraction digits) read as UTC.
fn local_date_time(s: &str) -> Option<Instant> {
    let i = s.find(['T', 't'])?;
    let date = LocalDate::parse(&s[..i])?;
    let t = &s[i + 1..];
    let num = |x: &str| -> Option<i64> {
        (x.len() == 2 && x.bytes().all(|c| c.is_ascii_digit()))
            .then(|| x.parse().ok())
            .flatten()
    };
    let (hm, rest) = if t.len() > 5 { t.split_at(5) } else { (t, "") };
    let (h, m) = hm.split_once(':').filter(|(h, _)| h.len() == 2)?;
    let (h, m) = (num(h)?, num(m)?);
    let mut sec = 0;
    if !rest.is_empty() {
        let r = rest.strip_prefix(':')?;
        let (ss, frac) = if r.len() > 2 { r.split_at(2) } else { (r, "") };
        sec = num(ss)?;
        if !frac.is_empty() {
            let f = frac.strip_prefix('.')?;
            if f.len() > 9 || !f.bytes().all(|c| c.is_ascii_digit()) {
                return None;
            }
        }
    }
    if h > 23 || m > 59 || sec > 59 {
        return None;
    }
    Some(Instant::of_epoch_second(
        date.epoch_day() * 86_400 + h * 3600 + m * 60 + sec,
    ))
}

fn time(v: Option<&Value>) -> Option<Instant> {
    let s = kt_trim(v?.as_str()?);
    if s.is_empty() {
        return None;
    }
    let i = Instant::parse(s).or_else(|| local_date_time(s))?;
    (i.second >= MIN_VALID_EPOCH).then_some(Instant::of_epoch_second(i.second))
}

/// `XboxDates.summarize`: first, last and the number of distinct local days in `zone`; `None` when there are none.
pub fn summarize(unlocks: &[Instant], zone: &Zone) -> Option<(String, String, i32)> {
    let first = unlocks.iter().min()?;
    let last = unlocks.iter().max()?;
    let days: BTreeSet<LocalDate> = unlocks.iter().map(|u| u.date(zone)).collect();
    Some((first.iso(), last.iso(), days.len() as i32))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn res(f: &str) -> String {
        playd_golden::read_fixture(&format!("ach/{f}"))
    }

    #[test]
    fn both_shapes_and_the_lenient_times() {
        let one = parse_page(&res("xbox_one.json"), None).unwrap();
        assert_eq!(
            one.unlocks.iter().map(Instant::iso).collect::<Vec<_>>(),
            ["2023-05-01T10:00:00Z"]
        );
        assert_eq!(one.items.len(), 3);
        let x360 = parse_page(&res("xbox_360.json"), None).unwrap();
        assert!(
            x360.items[1].earned && x360.items[1].time.is_none(),
            "an offline unlock: earned, time unknown"
        );
        assert!(parse_page("[]", None).is_err());
        assert!(parse_page(r#"{"content":{}}"#, None).is_err());
        let bare = parse_page(r#"{"achievements":[{"name":"A","timeUnlocked":"2010-03-03T20:12"},{"name":"B","timeUnlocked":"0001-01-01T00:00:00"}],"continuationToken":" t1 "}"#, None).unwrap();
        assert_eq!(
            bare.unlocks.iter().map(Instant::iso).collect::<Vec<_>>(),
            ["2010-03-03T20:12:00Z"]
        );
        assert_eq!(bare.next.as_deref(), Some("t1"));
        assert!(bare.items[0].earned && !bare.items[1].earned);
        assert_eq!(bare.items[0].id, "A");
    }

    // AchIconsTest.xboxIconsComeFromMediaAssetsOr360ImageIds
    #[test]
    fn xbox_icons_come_from_media_assets_or_360_image_ids() {
        let one = parse_page(&res("xbox_one.json"), None).unwrap().items;
        let get = |v: &[XItem], id: &str| v.iter().find(|i| i.id == id).unwrap().icon.clone();
        assert_eq!(
            get(&one, "1").as_deref(),
            Some("https://images-eds-ssl.xboxlive.com/image?url=SYNTHETICHASH&format=png")
        );
        assert_eq!(get(&one, "2"), None);
        let x360 = parse_page(&res("xbox_360.json"), Some("1112737760")).unwrap().items;
        assert_eq!(
            get(&x360, "1").as_deref(),
            Some("https://image-ssl.xboxlive.com/global/t.425307e0/ach/0/1a")
        );
        assert_eq!(get(&x360, "2"), None, "imageId 0 is none");
        assert_eq!(
            parse_page(&res("xbox_360.json"), None).unwrap().items[0].icon,
            None,
            "no title id, no address"
        );
    }

    #[test]
    fn summary_counts_local_days() {
        let t = |s: &str| Instant::parse(s).unwrap();
        // 23:30 and 00:30 UTC in summer are one London day apart... and the same UTC day twice.
        let u = [
            t("2026-07-01T22:30:00Z"),
            t("2026-07-01T23:30:00Z"),
            t("2026-07-01T10:00:00Z"),
        ];
        assert_eq!(
            summarize(&u, &Zone::london()),
            Some(("2026-07-01T10:00:00Z".into(), "2026-07-01T23:30:00Z".into(), 2))
        );
        assert_eq!(summarize(&u, &Zone::utc()).map(|s| s.2), Some(1));
        assert_eq!(summarize(&[], &Zone::utc()), None);
    }

    #[test]
    fn plan_asks_unknown_minute_titles_with_unlocks() {
        let state: JsonObject = serde_json::from_str(r#"{"t":{"1":{},"2":{"m":10},"3":{},"4":{},"5":{}}}"#).unwrap();
        let title = |id: &str, lp: i64, e: Option<i32>| PlanTitle {
            id: id.into(),
            last_played: lp,
            earned: e,
        };
        let titles = [
            title("1", 10, Some(3)),
            title("2", 50, Some(3)),
            title("3", 30, Some(0)),
            title("4", 40, Some(5)),
            title("5", 20, Some(2)),
        ];
        let now = Instant::of_epoch_second(10_000_000);
        let mut stored = HashMap::new();
        stored.insert(
            "4".to_string(),
            Stored {
                earned: 5,
                status: "ok".into(),
                fetched_at: 0,
            },
        );
        stored.insert(
            "5".to_string(),
            Stored {
                earned: 2,
                status: "failed".into(),
                fetched_at: now.second - RETRY_FAILED_S,
            },
        );
        let ids = |v: Vec<&PlanTitle>| v.iter().map(|t| t.id.clone()).collect::<Vec<_>>();
        assert_eq!(
            ids(plan(&titles, Some(&state), &stored, Some(100), now, MAX_REQUESTS)),
            ["5", "1"]
        );
        assert!(plan(&titles, Some(&state), &stored, Some(19), now, MAX_REQUESTS).is_empty());
        assert!(plan(&titles, Some(&state), &stored, None, now, MAX_REQUESTS).is_empty());
    }
}
