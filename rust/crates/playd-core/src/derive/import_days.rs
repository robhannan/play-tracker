//! `core/derive/ImportDays.kt`: dated import days (Sony's GDPR "Gameplay Online" sheet: one game, one day, seconds played)
//! are an approximate, dated slice of the time before tracking, never extra time on top of it:
//!  - a day counts at most [`MAX_DAY_MINUTES`] (24 h);
//!  - days on or after the date PSN's own first snapshot was taken are dropped (PSN's delta days cover that time);
//!  - platform: a game PSN lists on one platform keeps it; a game listed on both PS4 and PS5 splits by date at the PS5
//!    title's first-played date ([`PS5_LAUNCH`] when PSN gave none); a game PSN doesn't list is PS4 when every day is
//!    before the PS5 launch, else PS5;
//!  - each platform's days are capped by that platform's own lifetime (scaled down by one factor, floors, then the leftover
//!    minutes one each to the largest remainders; a day that scales to nothing goes);
//!  - a platform PSN gave no minutes for is capped by the combined lifetime less what the other platform's days kept;
//!  - with no PlayStation lifetime minutes at all, the days are kept and their sum becomes the lifetime.
//!
//! Kotlin `Int` sums wrap; they do here too.

/// One game-day from a dated import, before it is reconciled with the game's own PlayStation lifetime.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ImportDay {
    pub date: String,
    pub minutes: i32,
}

/// A game's PlayStation lifetime on one platform: `minutes` `None` when PSN didn't say, `as_of_date` the local date of its
/// first snapshot, `first_played` the local date of PSN's `firstPlayedDateTime`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PsnLifetime {
    pub platform: String,
    pub minutes: Option<i32>,
    pub as_of_date: Option<String>,
    pub first_played: Option<String>,
}

/// The days reconciled onto one platform; `lifetime_minutes` set only when there was nothing to check against and the
/// days' sum becomes the lifetime.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ImportReconciled {
    pub platform: String,
    pub days: Vec<ImportDay>,
    pub lifetime_minutes: Option<i32>,
}

pub const MAX_DAY_MINUTES: i32 = 24 * 60;
pub const PS5_LAUNCH: &str = "2020-11-12";

/// Days imported on a console's own platform (not `ps`): nothing to check them against, so each day is capped at
/// [`MAX_DAY_MINUTES`], empty days go, and their sum becomes that platform's lifetime. None when no day is left.
pub fn keep(platform: &str, days: &[ImportDay]) -> Option<ImportReconciled> {
    let days: Vec<ImportDay> = days
        .iter()
        .filter(|d| d.minutes > 0)
        .map(|d| ImportDay {
            date: d.date.clone(),
            minutes: d.minutes.min(MAX_DAY_MINUTES),
        })
        .collect();
    if days.is_empty() {
        return None;
    }
    let sum = days.iter().fold(0i32, |a, d| a.wrapping_add(d.minutes));
    Some(ImportReconciled {
        platform: platform.to_string(),
        days,
        lifetime_minutes: Some(sum),
    })
}

pub fn reconcile(days: &[ImportDay], psn: &[PsnLifetime], log: &mut dyn FnMut(&str)) -> Vec<ImportReconciled> {
    if days.is_empty() {
        return Vec::new();
    }
    let cutoff = psn.iter().filter_map(|l| l.as_of_date.as_deref()).min();
    let mut kept: Vec<ImportDay> = days
        .iter()
        .filter(|d| d.minutes > 0)
        .map(|d| ImportDay {
            date: d.date.clone(),
            minutes: d.minutes.min(MAX_DAY_MINUTES),
        })
        .collect();
    if let Some(cutoff) = cutoff {
        let before = kept.len();
        kept.retain(|d| d.date.as_str() < cutoff);
        if kept.len() < before {
            log(&format!(
                "import days on or after the PSN baseline ignored: {}",
                before - kept.len()
            ));
        }
    }
    if kept.is_empty() {
        return Vec::new();
    }
    // Minutes per listed platform, in first-listed order: None = listed without minutes; a platform's titles add up.
    let mut listed: Vec<(String, Option<i32>)> = Vec::new();
    for l in psn {
        let i = match listed.iter().position(|(p, _)| *p == l.platform) {
            Some(i) => i,
            None => {
                listed.push((l.platform.clone(), None));
                listed.len() - 1
            }
        };
        if let Some(m) = l.minutes {
            listed[i].1 = Some(listed[i].1.unwrap_or(0).wrapping_add(m));
        }
    }
    let get = |p: &str| listed.iter().find(|(q, _)| q == p).and_then(|(_, m)| *m);
    let has = |p: &str| listed.iter().any(|(q, _)| q == p);
    let mut by_platform: Vec<(String, Vec<ImportDay>)> = Vec::new();
    if has("ps4") && has("ps5") {
        let switch = psn
            .iter()
            .filter(|l| l.platform == "ps5")
            .filter_map(|l| l.first_played.as_deref())
            .min()
            .unwrap_or(PS5_LAUNCH);
        by_platform.push((
            "ps4".into(),
            kept.iter().filter(|d| d.date.as_str() < switch).cloned().collect(),
        ));
        by_platform.push((
            "ps5".into(),
            kept.iter().filter(|d| d.date.as_str() >= switch).cloned().collect(),
        ));
    } else {
        let only = match listed.first() {
            Some((p, _)) => p.clone(),
            None if kept.iter().any(|d| d.date.as_str() >= PS5_LAUNCH) => "ps5".into(),
            None => "ps4".into(),
        };
        by_platform.push((only, kept));
    }
    let known: Vec<i32> = listed.iter().filter_map(|(_, m)| *m).collect();
    let combined = i64::from(known.iter().fold(0i32, |a, &m| a.wrapping_add(m)));
    let mut out = Vec::new();
    let mut used: Vec<i64> = Vec::new();
    // Platforms with their own lifetime first, so the ones without can be capped by what is left of the combined figure.
    by_platform.sort_by_key(|(p, _)| get(p).is_none());
    for (p, ds) in by_platform {
        if ds.is_empty() {
            continue;
        }
        let budget = match get(&p) {
            Some(own) => Some(i64::from(own)),
            None if known.is_empty() => None,
            None => Some((combined - used.iter().sum::<i64>()).max(0)),
        };
        let Some(budget) = budget else {
            let sum = ds.iter().fold(0i32, |a, d| a.wrapping_add(d.minutes));
            out.push(ImportReconciled {
                platform: p,
                days: ds,
                lifetime_minutes: Some(sum),
            });
            continue;
        };
        let scaled = scale(&ds, budget, &p, log);
        used.push(scaled.iter().map(|d| i64::from(d.minutes)).sum());
        if !scaled.is_empty() {
            out.push(ImportReconciled {
                platform: p,
                days: scaled,
                lifetime_minutes: None,
            });
        }
    }
    out.sort_by(|a, b| crate::text::cmp_utf16(&a.platform, &b.platform));
    out
}

fn scale(kept: &[ImportDay], budget: i64, platform: &str, log: &mut dyn FnMut(&str)) -> Vec<ImportDay> {
    let sum: i64 = kept.iter().map(|d| i64::from(d.minutes)).sum();
    if sum <= budget {
        return kept.to_vec();
    }
    log(&format!(
        "import days scaled down to the PSN {platform} lifetime: {sum} -> {budget} min"
    ));
    let floors: Vec<i64> = kept.iter().map(|d| i64::from(d.minutes) * budget / sum).collect();
    let mut left = (budget - floors.iter().sum::<i64>()) as i32;
    let mut order: Vec<usize> = (0..kept.len()).collect();
    order.sort_by(|&a, &b| {
        let ra = i64::from(kept[a].minutes) * budget % sum;
        let rb = i64::from(kept[b].minutes) * budget % sum;
        rb.cmp(&ra).then_with(|| kept[a].date.cmp(&kept[b].date))
    });
    let mut extra = vec![0i64; kept.len()];
    for i in order {
        if left > 0 {
            extra[i] = 1;
            left -= 1;
        }
    }
    kept.iter()
        .enumerate()
        .map(|(i, d)| ImportDay {
            date: d.date.clone(),
            minutes: (floors[i] + extra[i]) as i32,
        })
        .filter(|d| d.minutes > 0)
        .collect()
}
