//! `Ach.kt`: one source key's achievement summary (the `achievements` table), the phase's budgets, and the Xbox rows that
//! come with the title history. `AchSink`, `PsnHandoff` and `XboxHandoff` are the collect run's hand-overs (R5).

use crate::json::{JsonObject, OrgJson};
use crate::zone::Instant;
use serde_json::{Value, json};

/// `AchStatus`.
pub const OK: &str = "ok";
/// The game has no achievements (Steam: "Requested app has no stats"; Xbox: no gamerscore). Not shown.
pub const NONE: &str = "none";

/// `AchRow`: earned and total count achievements (PSN: trophies, platinum included); `total` is `None` when the source does not
/// say. `points_*` are Xbox gamerscore. `detail` is platform specific (PSN `{pct, np, plat, b,s,g,p, db,ds,dg,dp}`, Xbox
/// `{pct, base_done}`, Google Play Games `{xp}`). `first_unlock`/`unlock_days` are read-side only (`ach_dates`).
#[derive(Clone, Debug, PartialEq)]
pub struct AchRow {
    pub source: String,
    pub source_game_id: String,
    pub earned: i32,
    pub total: Option<i32>,
    pub points_earned: Option<i32>,
    pub points_total: Option<i32>,
    pub last_unlock: Option<String>,
    pub detail: Option<JsonObject>,
    pub fetched_at: String,
    pub status: String,
    pub first_unlock: Option<String>,
    pub unlock_days: Option<i32>,
}

impl AchRow {
    /// `AchRow(source, id, earned, total)` with the defaults of the rest.
    pub fn new(source: &str, source_game_id: &str, earned: i32, total: Option<i32>) -> AchRow {
        AchRow {
            source: source.to_string(),
            source_game_id: source_game_id.to_string(),
            earned,
            total,
            points_earned: None,
            points_total: None,
            last_unlock: None,
            detail: None,
            fetched_at: String::new(),
            status: OK.to_string(),
            first_unlock: None,
            unlock_days: None,
        }
    }

    /// Only a complete list earns gold. Xbox sometimes reports only gamerscore.
    pub fn completed(&self) -> bool {
        match self.total {
            Some(t) if t > 0 => self.earned == t,
            _ => {
                self.source == "xbox"
                    && self.points_total.is_some_and(|p| p > 0)
                    && self.points_earned == self.points_total
            }
        }
    }

    pub fn base_only(&self) -> bool {
        !self.completed() && self.detail.as_ref().is_some_and(|d| d.opt_int("base_done") == 1)
    }

    pub fn score_percent(&self) -> Option<i32> {
        match (self.points_total, self.points_earned) {
            (Some(t), Some(e)) if t > 0 => Some((i64::from(e) * 100 / i64::from(t)) as i32).map(|p| p.clamp(0, 100)),
            _ => None,
        }
    }

    /// Achievements counted equally across platforms, even when the provider weights them.
    pub fn percent(&self) -> i32 {
        if self.completed() {
            return 100;
        }
        match self.total {
            Some(t) if t > 0 => ((i64::from(self.earned) * 100 / i64::from(t)) as i32).clamp(0, 99),
            _ => self
                .score_percent()
                .or_else(|| self.detail.as_ref().map(|d| d.opt_int("pct")))
                .unwrap_or(0)
                .clamp(0, 99),
        }
    }

    /// `sameAs`: equal apart from the fetch time (what the database compares to skip a write). Kotlin compares `detail` by its
    /// `toString()`, whose key order is the map's; this compares the parsed objects (WP16 R2a).
    pub fn same_as(&self, o: &AchRow) -> bool {
        self.earned == o.earned
            && self.total == o.total
            && self.points_earned == o.points_earned
            && self.points_total == o.points_total
            && self.completed() == o.completed()
            && self.last_unlock == o.last_unlock
            && self.status == o.status
            && self.detail == o.detail
    }

    /// The `detail_json` column (org.json's text; key order is not part of the contract, 4.2 compares it parsed).
    pub fn detail_json(&self) -> Option<String> {
        self.detail
            .as_ref()
            .map(|d| crate::json::org_json_string(&Value::Object(d.clone())))
    }
}

/// `AchBudget`: the achievements phase's network budget.
#[derive(Clone, Debug, PartialEq)]
pub struct AchBudget {
    pub run_cap_bytes: i64,
    pub steam_requests: i32,
    pub steam_bytes: i64,
    pub steam_ms: i64,
    pub psn_requests: i32,
    pub psn_bytes: i64,
    pub psn_ms: i64,
    pub psn_item_requests: i32,
    pub psn_item_bytes: i64,
    pub psn_item_ms: i64,
    pub xbox_item_requests: i32,
    pub xbox_item_bytes: i64,
    pub xbox_item_ms: i64,
}

impl Default for AchBudget {
    fn default() -> Self {
        AchBudget {
            run_cap_bytes: 950_000,
            steam_requests: 10,
            steam_bytes: 220_000,
            steam_ms: 14_000,
            psn_requests: 12,
            psn_bytes: 250_000,
            psn_ms: 22_000,
            psn_item_requests: 12,
            psn_item_bytes: 250_000,
            psn_item_ms: 18_000,
            xbox_item_requests: 8,
            xbox_item_bytes: 300_000,
            xbox_item_ms: 20_000,
        }
    }
}

impl AchBudget {
    /// Bytes the whole phase may still use after `rx_so_far` bytes received by the job.
    pub fn left(&self, rx_so_far: i64) -> i64 {
        0.max(self.run_cap_bytes - rx_so_far.max(0))
    }
}

/// `AchLimits`: one provider's limits for one run.
pub struct AchLimits {
    pub max_requests: i32,
    pub max_bytes: i64,
    pub max_ms: i64,
    clock: Box<dyn Fn() -> i64 + Send>,
    started: i64,
    requests: i32,
    bytes: i64,
}

impl AchLimits {
    pub fn new(max_requests: i32, max_bytes: i64, max_ms: i64, clock: Box<dyn Fn() -> i64 + Send>) -> AchLimits {
        let started = clock();
        AchLimits {
            max_requests,
            max_bytes,
            max_ms,
            clock,
            started,
            requests: 0,
            bytes: 0,
        }
    }

    pub fn requests(&self) -> i32 {
        self.requests
    }

    pub fn bytes(&self) -> i64 {
        self.bytes
    }

    pub fn allows(&self) -> bool {
        self.requests < self.max_requests && self.bytes < self.max_bytes && (self.clock)() - self.started < self.max_ms
    }

    pub fn spent(&mut self, response_bytes: i32) {
        self.requests += 1;
        self.bytes += i64::from(response_bytes);
    }
}

pub use crate::sources::xbox::XboxAchievement;
use crate::sources::xbox::XboxTitle;

pub const XBOX_SOURCE: &str = "xbox";

/// `XboxAch.rows`: a row for each parsed title that has an `achievement` object.
pub fn xbox_rows(titles: &[XboxTitle], now: Instant) -> Vec<AchRow> {
    titles
        .iter()
        .filter_map(|t| t.ach.as_ref().and_then(|a| xbox_row(&t.id, a, now)))
        .collect()
}

/// `XboxAch.row`: a row from the title history (no extra request); `None` for a title with neither achievements nor
/// gamerscore.
pub fn xbox_row(title_id: &str, a: &XboxAchievement, now: Instant) -> Option<AchRow> {
    if a.current <= 0 && a.current_score <= 0 && a.total <= 0 && a.total_score <= 0 {
        return None;
    }
    let total = (a.total > 0 && a.total >= a.current).then_some(a.total);
    let score_total = (a.total_score > 0).then_some(a.total_score);
    let detail = json!({"pct": a.percent.clamp(0, 100), "base_done": i32::from(a.base_completed)});
    Some(AchRow {
        points_earned: (score_total.is_some() || a.current_score > 0).then_some(a.current_score),
        points_total: score_total,
        detail: detail.as_object().cloned(),
        fetched_at: now.iso(),
        ..AchRow::new(XBOX_SOURCE, title_id, a.current, total)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn now() -> Instant {
        Instant::parse("2026-12-15T12:00:00Z").unwrap()
    }

    // AchTest.countsTakePriorityOverProviderProgress
    #[test]
    fn counts_take_priority_over_provider_progress() {
        let r = AchRow {
            points_earned: Some(90),
            points_total: Some(100),
            detail: json!({"pct": 100}).as_object().cloned(),
            ..AchRow::new("xbox", "1", 9, Some(10))
        };
        assert_eq!(r.percent(), 90);
        assert_eq!(AchRow { earned: 10, ..r }.percent(), 100);
    }

    // AchTest.baseGameAndFullListAreIndependent (the row part; the page is R3's)
    #[test]
    fn base_game_and_full_list_are_independent() {
        let a = XboxAchievement {
            current: 56,
            total: 69,
            current_score: 1278,
            total_score: 1700,
            percent: 75,
            base_completed: true,
        };
        let xbox = xbox_row("1", &a, now()).unwrap();
        assert!(!xbox.completed());
        assert!(xbox.base_only());
        assert_eq!(xbox.percent(), 81);
        assert_eq!(xbox.score_percent(), Some(75));
        assert!(
            !AchRow {
                points_earned: Some(1700),
                ..xbox.clone()
            }
            .completed()
        );
        assert!(
            AchRow {
                total: None,
                points_earned: Some(1700),
                ..xbox.clone()
            }
            .completed()
        );
        assert!(
            !AchRow {
                total: None,
                ..xbox.clone()
            }
            .completed()
        );
        assert!(
            !AchRow {
                earned: 69,
                ..xbox.clone()
            }
            .base_only()
        );
        for source in ["steam", "android", "psn", "xbox"] {
            assert!(!AchRow::new(source, "1", 0, Some(0)).completed());
            assert!(AchRow::new(source, "1", 20, Some(20)).completed());
        }
    }

    // AchTest.xboxRowsFromTheTitleHistory (the rows; parsing the history is R2b's)
    #[test]
    fn xbox_rows_from_the_title_history() {
        let x = |c, t, cs, ts, p, b| XboxAchievement {
            current: c,
            total: t,
            current_score: cs,
            total_score: ts,
            percent: p,
            base_completed: b,
        };
        let a = xbox_row("1000", &x(24, 40, 430, 1250, 34, false), now()).unwrap();
        assert_eq!(
            (a.earned, a.total, a.points_earned, a.points_total),
            (24, Some(40), Some(430), Some(1250))
        );
        assert!(!a.completed());
        assert_eq!(a.percent(), 60);
        assert_eq!(a.last_unlock, None);
        assert_eq!(
            (a.source.as_str(), a.status.as_str(), a.fetched_at.as_str()),
            ("xbox", OK, "2026-12-15T12:00:00Z")
        );
        let q = xbox_row("1001", &x(11, 0, 160, 2345, 6, false), now()).unwrap();
        assert_eq!((q.earned, q.total, q.percent()), (11, None, 6));
        assert!(!q.completed());
        assert!(xbox_row("1002", &x(0, 0, 0, 0, 0, false), now()).is_none());
        let done = xbox_row("1003", &x(50, 50, 1000, 1000, 100, true), now()).unwrap();
        assert!(done.completed());
        assert_eq!(done.percent(), 100);
        let none = xbox_row("1005", &x(0, 138, 0, 1540, 0, false), now()).unwrap();
        assert_eq!((none.earned, none.total), (0, Some(138)));
    }

    #[test]
    fn same_as_compares_detail_parsed() {
        let a = AchRow {
            detail: serde_json::from_str(r#"{"pct":3,"base_done":0}"#).ok(),
            ..AchRow::new("xbox", "1", 1, Some(2))
        };
        let b = AchRow {
            detail: serde_json::from_str(r#"{"base_done":0,"pct":3}"#).ok(),
            fetched_at: "later".into(),
            ..a.clone()
        };
        assert!(a.same_as(&b));
        assert!(!a.same_as(&AchRow {
            detail: None,
            ..a.clone()
        }));
    }

    #[test]
    fn limits_and_budget() {
        let mut l = AchLimits::new(2, 100, 1000, Box::new(|| 0));
        assert!(l.allows());
        l.spent(60);
        l.spent(10);
        assert!(!l.allows());
        assert_eq!((l.requests(), l.bytes()), (2, 70));
        assert_eq!(AchBudget::default().left(1_000_000), 0);
        assert_eq!(AchBudget::default().left(-5), 950_000);
    }
}
