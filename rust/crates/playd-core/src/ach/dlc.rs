//! `Dlc.kt`: DLC campaigns of a game: IGDB's add-ons as campaigns, the endings that finish them, the person's choices, and
//! the stored form (the `dlc` array inside `story_result.members`).

use super::items::AchItem;
use super::jregex::Regex;
use super::kt_len;
use super::story_override::StoredStoryOverride;
use crate::igdb::meta::{self as igdb_meta, IgdbInfo, IgdbRelated};
use crate::json::{JsonObject, OrgJson};
use crate::text::{cmp_utf16, kt_trim, lowercase};
use serde_json::{Value, json};
use std::cmp::Ordering;
use std::sync::LazyLock;

/// A campaign can be tracked from its ending(s), marked by hand, hidden, or returned to detection.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum DlcMode {
    Track,
    Finished,
    Open,
    Remove,
    Reset,
}

impl DlcMode {
    pub fn wire(self) -> &'static str {
        match self {
            DlcMode::Track => "track",
            DlcMode::Finished => "finished",
            DlcMode::Open => "not_finished",
            DlcMode::Remove => "remove",
            DlcMode::Reset => "reset",
        }
    }

    pub fn parse(s: &str) -> Option<DlcMode> {
        [
            DlcMode::Track,
            DlcMode::Finished,
            DlcMode::Open,
            DlcMode::Remove,
            DlcMode::Reset,
        ]
        .into_iter()
        .find(|m| m.wire() == s)
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct DlcChoice {
    pub name: String,
    pub mode: DlcMode,
}

/// One campaign's state. `endings`: the names of the achievements that end it (earned first, then by unlock time).
#[derive(Clone, Debug, PartialEq)]
pub struct DlcProgress {
    pub name: String,
    pub finished: bool,
    pub date: Option<String>,
    pub evidence: Option<String>,
    pub manual: bool,
    pub missing: bool,
    pub endings: Vec<String>,
}

impl DlcProgress {
    fn new(name: &str, finished: bool, date: Option<String>, evidence: Option<String>, manual: bool) -> DlcProgress {
        DlcProgress {
            name: name.into(),
            finished,
            date,
            evidence,
            manual,
            missing: false,
            endings: Vec::new(),
        }
    }
}

macro_rules! ci {
    ($name:ident, $p:expr) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::ci($p));
    };
}

ci!(
    CAMPAIGN,
    r"^(?:complete|completed|finish|finished) (?:the )?(.+?) campaign(?: \(.*\))?[.!]?$"
);
ci!(
    EXPANSION,
    r#"^(?:complete|completed|finish|finished) (?:the )?["“]?(.+?)["”]? (?:expansion|dlc pack)[.!]?$"#
);
ci!(
    LAST,
    r"^beat the last mission of the (.+?) expansion and complete the story arc[.!]?$"
);
ci!(
    EXACT,
    r#"^(?:complete|completed|finish|finished|clear) ["“]?(.+?)["”]?[.!]?$"#
);
ci!(EPISODE, r"^episode \d+\s*[:\-–—]\s*\S.*$");
ci!(
    OTHER,
    r"\b(new game|all|every|challenge|scenarios?|multiplayer|difficulty|co-op|tutorial|missions?|main|original|solo|bonus mode|event|goal)\b"
);
ci!(
    NOT_CAMPAIGN,
    r"\b(packs?|bundles?|soundtracks?|ost|skins?|costumes?|outfits?|cosmetics?|season pass|expansion pass|dlc pass|pass|upgrades?|editions?|art ?book|avatars?|themes?|boosters?|starter|pre-?order|currency|coins|points|weapons?|vehicles?|cars?|liveries|emotes?|stickers?|music|wallpapers?)\b"
);
ci!(SEP, r"^\s*[:\-–—]\s*");
static NON_WORD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[^\p{L}\p{N}]+"));

/// The comparison key of a campaign name.
fn key(name: &str) -> String {
    let l = lowercase(kt_trim(name));
    let l = l.strip_prefix("the ").unwrap_or(&l);
    kt_trim(&NON_WORD.replace_all(l, " ")).to_string()
}

fn detect(i: &AchItem, titles: &[(String, String)]) -> Option<String> {
    let text = kt_trim(i.description.as_deref()?);
    if !(8..=200).contains(&kt_len(text)) {
        return None;
    }
    let pack = LAST.match_entire(text).or_else(|| EXPANSION.match_entire(text));
    let named = pack.clone().or_else(|| CAMPAIGN.match_entire(text));
    let m = named.clone().or_else(|| EXACT.match_entire(text))?;
    let title = kt_trim(m.group(1)).to_string();
    if !(3..=120).contains(&kt_len(&title)) || OTHER.is_match(&title) {
        return None;
    }
    let tk = key(&title);
    let known = titles
        .iter()
        .find(|(k, _)| *k == tk)
        .map(|(_, v)| v.clone())
        .or_else(|| {
            if named.is_none() {
                // "Clear KINGDOM HEARTS Ⅲ Re Mind": the add-on's name after the game's (6+ characters).
                titles
                    .iter()
                    .find(|(k, _)| kt_len(k) >= 6 && tk.ends_with(&format!(" {k}")))
                    .map(|(_, v)| v.clone())
            } else {
                None
            }
        });
    if known.is_some() {
        return known;
    }
    if named.is_none() && i.group.is_some() && EPISODE.matches(&title) {
        return Some(title);
    }
    if named.is_none() || (pack.is_none() && i.group.is_none()) {
        return None;
    }
    Some(title)
}

/// The add-ons of the game (oldest release first, undated ones after in their order) by the name [`names`] gives them.
fn named(info: Option<&IgdbInfo>) -> Vec<(String, &IgdbRelated)> {
    let Some(info) = info else { return Vec::new() };
    let mut addons: Vec<&IgdbRelated> = info.addons.iter().collect();
    addons.sort_by_key(|a| a.released.unwrap_or(i64::MAX));
    addons
        .into_iter()
        .map(|a| {
            let n = kt_trim(&a.name);
            let rest = (kt_len(n) > kt_len(&info.name) && starts_with_ignore_case(n, &info.name))
                .then(|| utf16_from(n, kt_len(&info.name)));
            let name = match rest.filter(|r| SEP.is_match(r)) {
                Some(r) => SEP.replace_all(&r, ""),
                None => n.split_once(": ").map_or(n, |(_, after)| after).to_string(),
            };
            (kt_trim(&name).to_string(), a)
        })
        .filter(|(n, _)| (3..=120).contains(&kt_len(n)))
        .collect()
}

/// `startsWith(prefix, ignoreCase = true)`, unit by unit.
fn starts_with_ignore_case(s: &str, prefix: &str) -> bool {
    let mut a = s.chars();
    prefix
        .chars()
        .all(|p| a.next().is_some_and(|c| super::char_eq_ignore_case(c, p)))
}

/// `substring(n)` in UTF-16 units.
fn utf16_from(s: &str, n: usize) -> String {
    let mut used = 0;
    for (i, c) in s.char_indices() {
        if used >= n {
            return s[i..].to_string();
        }
        used += c.len_utf16();
    }
    String::new()
}

/// `Dlc.names`: IGDB's add-on names without the game's.
pub fn names(igdb_json: Option<&str>) -> Vec<String> {
    let info = igdb_meta::parse(igdb_json);
    names_for(info.as_ref())
}

pub fn names_for(info: Option<&IgdbInfo>) -> Vec<String> {
    named(info).into_iter().map(|(n, _)| n).collect()
}

/// `Dlc.covers`: each add-on's cover (an IGDB image id) by its name; add-ons without one are left out.
pub fn covers(igdb_json: Option<&str>) -> Vec<(String, String)> {
    let info = igdb_meta::parse(igdb_json);
    covers_for(info.as_ref())
}

pub fn covers_for(info: Option<&IgdbInfo>) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    for (n, a) in named(info) {
        if let Some(c) = &a.cover
            && !out.iter().any(|(k, _)| *k == n)
        {
            out.push((n, c.clone()));
        }
    }
    out
}

/// `Dlc.canon`: the add-ons as campaigns, store items left out, in IGDB's order.
pub fn canon(igdb_json: Option<&str>) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for n in names(igdb_json).into_iter().filter(|n| !NOT_CAMPAIGN.is_match(n)) {
        if !out.iter().any(|o| key(o) == key(&n)) {
            out.push(n);
        }
    }
    out
}

fn by_earned_then_time(a: &&AchItem, b: &&AchItem) -> Ordering {
    (!a.earned).cmp(&!b.earned).then_with(|| {
        cmp_utf16(
            a.earned_at.as_deref().unwrap_or("9999"),
            b.earned_at.as_deref().unwrap_or("9999"),
        )
    })
}

fn order(endings: &[&AchItem]) -> Vec<String> {
    let mut v = endings.to_vec();
    v.sort_by(by_earned_then_time);
    let mut out: Vec<String> = Vec::new();
    for i in v {
        if !out.contains(&i.name) {
            out.push(i.name.clone());
        }
    }
    out
}

/// `minByOrNull { it.earnedAt ?: "9999" }`: the first of the earliest.
pub(crate) fn earliest<'a>(v: impl IntoIterator<Item = &'a AchItem>) -> Option<&'a AchItem> {
    v.into_iter().fold(None, |best: Option<&AchItem>, x| match best {
        Some(b)
            if cmp_utf16(
                x.earned_at.as_deref().unwrap_or("9999"),
                b.earned_at.as_deref().unwrap_or("9999"),
            ) != Ordering::Less =>
        {
            Some(b)
        }
        _ => Some(x),
    })
}

fn max_str<'a>(v: impl Iterator<Item = &'a str>) -> Option<String> {
    v.max_by(|a, b| cmp_utf16(a, b)).map(str::to_string)
}

fn min_str<'a>(v: impl Iterator<Item = &'a str>) -> Option<String> {
    v.min_by(|a, b| cmp_utf16(a, b)).map(str::to_string)
}

fn done(name: &str, endings: &[&AchItem], need_all: bool) -> DlcProgress {
    let earned: Vec<&AchItem> = endings.iter().copied().filter(|i| i.earned).collect();
    if need_all {
        let finished = earned.len() == endings.len();
        let date = if finished && earned.iter().all(|i| i.earned_at.is_some()) {
            max_str(earned.iter().filter_map(|i| i.earned_at.as_deref()))
        } else {
            None
        };
        let mut p = DlcProgress::new(
            name,
            finished,
            date,
            Some(format!("{}/{} episodes", earned.len(), endings.len())),
            false,
        );
        p.endings = order(endings);
        return p;
    }
    let first = earliest(earned.iter().copied());
    let shown = first.or_else(|| endings.first().copied());
    let mut p = DlcProgress::new(
        name,
        first.is_some(),
        first.and_then(|f| f.earned_at.clone()),
        shown.map(|s| s.name.clone()),
        false,
    );
    p.endings = shown.map(|s| s.name.clone()).into_iter().collect();
    p
}

/// An insertion-ordered map (Kotlin's `LinkedHashMap`): a replaced key keeps its place, a removed one loses it.
struct Linked<V> {
    entries: Vec<(String, V)>,
}

impl<V> Linked<V> {
    fn new() -> Linked<V> {
        Linked { entries: Vec::new() }
    }
    fn get(&self, k: &str) -> Option<&V> {
        self.entries.iter().find(|(x, _)| x == k).map(|(_, v)| v)
    }
    fn contains(&self, k: &str) -> bool {
        self.get(k).is_some()
    }
    fn put(&mut self, k: String, v: V) {
        match self.entries.iter_mut().find(|(x, _)| *x == k) {
            Some(e) => e.1 = v,
            None => self.entries.push((k, v)),
        }
    }
    fn remove(&mut self, k: &str) {
        self.entries.retain(|(x, _)| x != k);
    }
}

/// `Dlc.resolve`: IGDB's add-ons are the list for a game with a story (`list_all`), each ticked off by a detected ending;
/// a lone PSN group of episode endings belongs to the one add-on no ending names; detected endings IGDB does not list are
/// added once earned; the person's decisions apply last.
pub fn resolve(
    items: &[AchItem],
    igdb_json: Option<&str>,
    decisions: &[StoredStoryOverride],
    list_all: bool,
) -> Vec<DlcProgress> {
    let canon = if list_all { canon(igdb_json) } else { Vec::new() };
    // associateBy: the last name of a key wins.
    let mut titles: Vec<(String, String)> = Vec::new();
    for n in names(igdb_json) {
        let k = key(&n);
        match titles.iter_mut().find(|(x, _)| *x == k) {
            Some(e) => e.1 = n,
            None => titles.push((k, n)),
        }
    }
    let detected: Vec<(String, &AchItem)> = items
        .iter()
        .filter_map(|i| detect(i, &titles).map(|t| (t, i)))
        .collect();
    let mut by_name: Linked<Vec<&AchItem>> = Linked::new();
    for (n, i) in &detected {
        let k = key(n);
        match by_name.entries.iter_mut().find(|(x, _)| *x == k) {
            Some(e) => e.1.push(*i),
            None => by_name.entries.push((k, vec![*i])),
        }
    }
    let mut result: Linked<DlcProgress> = Linked::new();
    for name in &canon {
        let p = by_name.get(&key(name)).map_or_else(
            || DlcProgress::new(name, false, None, None, false),
            |e| done(name, e, false),
        );
        result.put(key(name), p);
    }
    // the episode endings by their trophy group (groupBy: first-seen order)
    type Episode<'e> = (Option<&'e str>, Vec<&'e (String, &'e AchItem)>);
    let mut episodes: Vec<Episode> = Vec::new();
    for d in detected
        .iter()
        .filter(|(n, i)| i.group.is_some() && !result.contains(&key(n)) && EPISODE.matches(n))
    {
        let g = d.1.group.as_deref();
        match episodes.iter_mut().find(|(x, _)| *x == g) {
            Some(e) => e.1.push(d),
            None => episodes.push((g, vec![d])),
        }
    }
    let open: Vec<&String> = canon.iter().filter(|c| by_name.get(&key(c)).is_none()).collect();
    let claimed: Vec<String> = if episodes.len() == 1 && open.len() == 1 {
        episodes[0].1.iter().map(|(n, _)| key(n)).collect()
    } else {
        Vec::new()
    };
    if !claimed.is_empty() {
        let endings: Vec<&AchItem> = episodes[0].1.iter().map(|(_, i)| *i).collect();
        result.put(key(open[0]), done(open[0], &endings, true));
    }
    for (k, endings) in &by_name.entries {
        if result.contains(k) || claimed.contains(k) || !endings.iter().any(|i| i.earned) {
            continue;
        }
        let first_name = detected
            .iter()
            .find(|(n, _)| key(n) == *k)
            .map(|(n, _)| n.clone())
            .unwrap_or_default();
        result.put(k.clone(), done(&first_name, endings, false));
    }
    // sortedWith(observedAt, id).associateBy(key(dlc name)): the latest decision per campaign, at its first-seen place.
    let mut sorted: Vec<&StoredStoryOverride> = decisions.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id)));
    let mut latest: Linked<&StoredStoryOverride> = Linked::new();
    for s in sorted {
        if let Some(d) = &s.decision.dlc {
            latest.put(key(&d.name), s);
        }
    }
    for (id, stored) in &latest.entries {
        let o = &stored.decision;
        let Some(DlcChoice { name, mode }) = &o.dlc else {
            continue;
        };
        match mode {
            DlcMode::Reset => {}
            DlcMode::Remove => result.remove(id),
            DlcMode::Finished | DlcMode::Open => {
                result.put(
                    id.clone(),
                    DlcProgress::new(name, *mode == DlcMode::Finished, o.date.clone(), None, true),
                );
            }
            DlcMode::Track => {
                let refs: Vec<_> = o.ach.iter().chain(o.also.iter()).collect();
                let matches: Vec<&AchItem> = refs
                    .iter()
                    .filter_map(|r| {
                        items.iter().find(|i| {
                            i.source == r.source && i.source_game_id == r.source_game_id && i.ach_id == r.ach_id
                        })
                    })
                    .collect();
                let earned: Vec<&AchItem> = matches.iter().copied().filter(|i| i.earned).collect();
                let is_done = if o.need_all {
                    earned.len() == refs.len()
                } else {
                    !earned.is_empty()
                };
                let date = if !is_done {
                    None
                } else if !o.need_all {
                    min_str(earned.iter().filter_map(|i| i.earned_at.as_deref()))
                } else if earned.iter().any(|i| i.earned_at.is_none()) {
                    None
                } else {
                    max_str(earned.iter().filter_map(|i| i.earned_at.as_deref()))
                };
                let shown: Vec<String> = if o.need_all {
                    order(&matches)
                } else {
                    earliest(earned.iter().copied())
                        .or_else(|| matches.first().copied())
                        .map(|i| i.name.clone())
                        .into_iter()
                        .collect()
                };
                let proof = if o.need_all {
                    Some(format!("{}/{} endings", earned.len(), refs.len()))
                } else {
                    shown.first().cloned()
                };
                result.put(
                    id.clone(),
                    DlcProgress {
                        name: name.clone(),
                        finished: is_done,
                        date,
                        evidence: proof,
                        manual: false,
                        missing: !is_done && matches.len() < refs.len(),
                        endings: shown,
                    },
                );
            }
        }
    }
    result.entries.into_iter().map(|(_, v)| v).collect()
}

fn null_or(s: &Option<String>) -> Value {
    s.as_ref().map_or(Value::Null, |s| json!(s))
}

/// `Dlc.encode`. org.json's `put(k, null)` removes the key, so an absent date or evidence is not written.
pub fn encode(rows: &[DlcProgress]) -> Value {
    Value::Array(
        rows.iter()
            .map(|r| {
                let mut o = JsonObject::new();
                o.insert("name".into(), json!(r.name));
                o.insert("finished".into(), json!(r.finished));
                if r.date.is_some() {
                    o.insert("date".into(), null_or(&r.date));
                }
                if r.evidence.is_some() {
                    o.insert("evidence".into(), null_or(&r.evidence));
                }
                o.insert("manual".into(), json!(r.manual));
                o.insert("missing".into(), json!(r.missing));
                if !r.endings.is_empty() {
                    o.insert("en".into(), json!(r.endings));
                }
                Value::Object(o)
            })
            .collect(),
    )
}

/// `Dlc.decode`: the `dlc` rows of a stored `members` column; anything unreadable is none.
pub fn decode(json: Option<&str>) -> Vec<DlcProgress> {
    let Some(json) = json.filter(|j| j.contains("\"dlc\"")) else {
        return Vec::new();
    };
    let Some(o) = super::parse_object(json) else {
        return Vec::new();
    };
    let Some(rows) = o.opt_array("dlc") else {
        return Vec::new();
    };
    rows.iter()
        .filter_map(Value::as_object)
        .map(|r| DlcProgress {
            name: r.opt_string("name"),
            finished: r.opt_boolean("finished"),
            date: Some(r.opt_string_or("date", "")).filter(|s| !s.is_empty()),
            evidence: Some(r.opt_string_or("evidence", "")).filter(|s| !s.is_empty()),
            manual: r.opt_boolean("manual"),
            missing: r.opt_boolean("missing"),
            endings: r.opt_array("en").map_or_else(Vec::new, |a| {
                (0..a.len())
                    .map(|i| a.opt_string(i))
                    .filter(|s| !s.is_empty())
                    .collect()
            }),
        })
        .collect()
}
