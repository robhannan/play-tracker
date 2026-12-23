//! `core/derive/`: observations in, derived rows out (`games`, `game_aliases`, `play_days`, `lifetime_totals` and the
//! `exact` rows of `sessions`). Pure and deterministic. Frozen in Kotlin since R2a (decision 11): a fix lands in both, with
//! a corpus update.
//!
//! - [`run`] is `Derive.run`, [`hidden_games`] `Derive.hiddenGames`.
//! - [`totals`], [`games`], [`import_days`], [`debounce`], [`session_sql`] are the Kotlin files of the same names.
//!
//! `Synthetic` (the benchmark data) is not ported: the corpus has its observations written out.

pub mod debounce;
pub mod games;
pub mod import_days;
pub mod session_sql;
pub mod totals;

use std::collections::{BTreeMap, HashMap};

use crate::json::OrgJson;
use crate::model::{GameKey, Kind, Observation};
use crate::text::{cmp_utf16, kt_trim};
use crate::zone::Zone;
pub use games::{AliasRow, GameInfo, GameRow, Resolution};
pub use totals::{Basis, SeriesKey};

use import_days::{ImportDay, ImportReconciled, PsnLifetime};
use totals::NONE;

/// A `play_days` row.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlayDayRow {
    pub game_id: i32,
    pub platform: String,
    pub date: String,
    pub minutes: i32,
    pub minutes_known: bool,
    pub basis: String,
}

/// A `lifetime_totals` row. `at_least`: the minutes are a lower bound (an import such as the Switch's Play Activity); with
/// no minutes it means "played, how long unknown".
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LifetimeRow {
    pub game_id: i32,
    pub platform: String,
    pub minutes: Option<i32>,
    pub first_played: Option<String>,
    pub as_of: String,
    pub at_least: bool,
}

/// A `sessions` row of basis `exact`: a closed session from a `session` observation, times as whole-second UTC ISO.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct SessionRow {
    pub game_id: i32,
    pub platform: String,
    pub start: String,
    pub end: String,
    pub basis: String,
}

pub const EXACT: &str = "exact";

/// Everything derive writes, in a fixed order.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct DeriveResult {
    pub games: Vec<GameRow>,
    pub aliases: Vec<AliasRow>,
    pub play_days: Vec<PlayDayRow>,
    pub lifetime: Vec<LifetimeRow>,
    pub sessions: Vec<SessionRow>,
}

/// The kinds derive reads (`Derive.KINDS`).
pub const KINDS: [Kind; 5] = [Kind::Total, Kind::Daily, Kind::Session, Kind::Alias, Kind::Visibility];

/// `hiddenGames`: the winning hide decision per key, so the report can offer one restore button per hidden game. Manual
/// `visibility` decisions in `observed_at` order (ties by payload: PLAN.md section 8, "WP16 · R2a"); the latest per key wins.
pub fn hidden_games(observations: &[Observation]) -> BTreeMap<GameKey, Observation> {
    hidden_games_in_order(observations).into_iter().collect()
}

/// [`hidden_games`] in the Kotlin map's order (a `LinkedHashMap`: first hidden first, a key shown and hidden again goes
/// last), which the report's restore list keeps.
pub fn hidden_games_in_order(observations: &[Observation]) -> Vec<(GameKey, Observation)> {
    let mut hidden = BTreeMap::new();
    let mut next = 0usize;
    let mut decisions: Vec<&Observation> = observations
        .iter()
        .filter(|o| o.kind == Kind::Visibility && o.source == "manual")
        .collect();
    decisions.sort_by(|a, b| games::sort_decisions(a, b));
    for o in decisions {
        let Some(hide) = o.payload.opt_bool("hidden") else {
            continue;
        };
        let Some(keys) = o.payload.opt_array("keys") else {
            continue;
        };
        for i in 0..keys.len() {
            let Some(k) = keys.opt_object(i) else { continue };
            let (Some(s), Some(id)) = (k.opt_str("source"), k.opt_str("source_game_id")) else {
                continue;
            };
            let key = GameKey::new(s, id);
            if hide {
                // Keep the original slot on updates. Restoring a key drops its slot.
                hidden.entry(key).or_insert((next, o)).1 = o;
                next += 1;
            } else {
                hidden.remove(&key);
            }
        }
    }
    let mut rows: Vec<_> = hidden.into_iter().collect();
    rows.sort_unstable_by_key(|(_, (slot, _))| *slot);
    rows.into_iter().map(|(key, (_, o))| (key, o.clone())).collect()
}

/// `Derive.run`: observations (in any order; from the database they come in id order) to the derived rows, local dates in
/// `zone`. `log` gets the Kotlin code's log lines.
pub fn run(observations: &[Observation], log: &mut dyn FnMut(&str), zone: &Zone) -> DeriveResult {
    let hidden = hidden_games(observations);
    let played: Vec<Observation> = observations
        .iter()
        .filter(|o| {
            let Some(id) = &o.source_game_id else { return false };
            matches!(o.kind, Kind::Total | Kind::Daily | Kind::Session)
                && (hidden.is_empty() || !hidden.contains_key(&GameKey::new(o.source.clone(), id.clone())))
        })
        .cloned()
        .collect();
    let aliases: Vec<Observation> = observations.iter().filter(|o| o.kind == Kind::Alias).cloned().collect();
    let res = games::resolve(&game_infos(&played), &aliases, log);
    let totals = totals::compute(&played, log, zone);
    let game_id = |k: &SeriesKey| -> i32 { res.game_of[&GameKey::new(k.source.clone(), k.source_game_id.clone())] };

    // One row per (game, platform, date): the highest basis present wins, and its entries add up.
    struct Acc {
        basis: Basis,
        minutes: i32,
        known: bool,
    }
    let mut acc: BTreeMap<(i32, String, String), Acc> = BTreeMap::new();
    for d in &totals.days {
        let k = (game_id(&d.key), d.key.platform.clone(), d.date.clone());
        match acc.get_mut(&k) {
            None => {
                acc.insert(
                    k,
                    Acc {
                        basis: d.basis,
                        minutes: d.minutes,
                        known: d.known,
                    },
                );
            }
            Some(a) if d.basis > a.basis => {
                *a = Acc {
                    basis: d.basis,
                    minutes: d.minutes,
                    known: d.known,
                };
            }
            Some(a) if d.basis == a.basis => {
                a.minutes = a.minutes.wrapping_add(d.minutes);
                a.known = a.known || d.known;
            }
            Some(_) => {}
        }
    }
    let mut import_days: BTreeMap<i32, Vec<ImportDay>> = BTreeMap::new();
    let mut own_import_days: BTreeMap<(i32, String), Vec<ImportDay>> = BTreeMap::new();
    let mut rows = Vec::new();
    for ((game, platform, date), a) in acc {
        if a.basis == Basis::Import {
            if a.known {
                let day = ImportDay {
                    date,
                    minutes: a.minutes,
                };
                // `ps` (an unknown PlayStation) is reconciled with PSN; any other platform is the console's own.
                if platform == "ps" {
                    import_days.entry(game).or_default().push(day);
                } else {
                    own_import_days.entry((game, platform)).or_default().push(day);
                }
            }
        } else {
            rows.push(PlayDayRow {
                game_id: game,
                platform,
                date,
                minutes: a.minutes,
                minutes_known: a.known,
                basis: a.basis.wire().into(),
            });
        }
    }

    // A game's lifetime on a platform: the first totals of every series of it, added (None if no series said).
    let mut life: BTreeMap<(i32, String), LifetimeRow> = BTreeMap::new();
    for l in &totals.lifetime {
        let k = (game_id(&l.key), l.key.platform.clone());
        match life.get_mut(&k) {
            None => {
                life.insert(
                    k.clone(),
                    LifetimeRow {
                        game_id: k.0,
                        platform: k.1,
                        minutes: l.minutes,
                        first_played: l.first_played.clone(),
                        as_of: l.as_of.clone(),
                        at_least: l.at_least,
                    },
                );
            }
            Some(x) => {
                if let Some(m) = l.minutes {
                    x.minutes = Some(x.minutes.unwrap_or(0).wrapping_add(m));
                }
                if let Some(fp) = &l.first_played
                    && x.first_played.as_ref().is_none_or(|x| cmp_utf16(fp, x).is_lt())
                {
                    x.first_played = Some(fp.clone());
                }
                if cmp_utf16(&l.as_of, &x.as_of).is_lt() {
                    x.as_of = l.as_of.clone();
                }
                if l.at_least {
                    x.at_least = true;
                }
            }
        }
    }
    let mut lifetime: Vec<LifetimeRow> = life.into_values().collect();

    // Dated imports: approximate days inside the game's time before tracking. A PlayStation import is never above its
    // PlayStation lifetime; an import on its own console's platform (the 3DS's history) is that platform's lifetime.
    let mut reconciled: Vec<(i32, ImportReconciled)> = Vec::new();
    if !import_days.is_empty() {
        let mut psn: HashMap<i32, Vec<PsnLifetime>> = HashMap::new();
        for l in totals.lifetime.iter().filter(|l| l.key.source == "psn") {
            let at = totals::parse(Some(&l.as_of));
            let first = totals::parse(l.first_played.as_deref());
            psn.entry(game_id(&l.key)).or_default().push(PsnLifetime {
                platform: l.key.platform.clone(),
                minutes: l.minutes,
                as_of_date: (at != NONE).then(|| totals::date(at, zone)),
                first_played: (first != NONE).then(|| totals::date(first, zone)),
            });
        }
        for (game, list) in import_days {
            for r in import_days::reconcile(&list, psn.get(&game).map_or(&[][..], Vec::as_slice), log) {
                reconciled.push((game, r));
            }
        }
    }
    for ((game, platform), list) in own_import_days {
        reconciled.extend(import_days::keep(&platform, &list).map(|r| (game, r)));
    }
    for (game, r) in reconciled {
        for d in &r.days {
            rows.push(PlayDayRow {
                game_id: game,
                platform: r.platform.clone(),
                date: d.date.clone(),
                minutes: d.minutes,
                minutes_known: true,
                basis: Basis::Import.wire().into(),
            });
        }
        let Some(sum) = r.lifetime_minutes else { continue };
        let first = format!("{}T00:00:00Z", r.days.iter().map(|d| &d.date).min().expect("days"));
        let last = r.days.iter().map(|d| &d.date).max().expect("days");
        match lifetime
            .iter_mut()
            .find(|l| l.game_id == game && l.platform == r.platform)
        {
            None => lifetime.push(LifetimeRow {
                game_id: game,
                platform: r.platform.clone(),
                minutes: Some(sum),
                first_played: Some(first),
                as_of: format!("{last}T12:00:00Z"),
                at_least: false,
            }),
            Some(l) if l.minutes.is_none() => {
                l.minutes = Some(sum);
                l.first_played = l.first_played.take().or(Some(first));
                l.at_least = false;
            }
            Some(_) => {}
        }
    }
    lifetime.sort_by(|a, b| {
        a.game_id
            .cmp(&b.game_id)
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
    });
    rows.sort_by(|a, b| {
        a.game_id
            .cmp(&b.game_id)
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
            .then_with(|| cmp_utf16(&a.date, &b.date))
    });
    // Exact sessions, one row each; two keys of one game reporting the very same session are listed once.
    let mut sessions: Vec<SessionRow> = totals
        .sessions
        .iter()
        .map(|s| SessionRow {
            game_id: game_id(&s.key),
            platform: s.key.platform.clone(),
            start: s.start.clone(),
            end: s.end.clone(),
            basis: EXACT.into(),
        })
        .collect();
    sessions.sort_by(|a, b| {
        a.game_id
            .cmp(&b.game_id)
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
            .then_with(|| cmp_utf16(&a.start, &b.start))
            .then_with(|| cmp_utf16(&a.end, &b.end))
    });
    sessions.dedup();
    DeriveResult {
        games: res.games,
        aliases: res.aliases,
        play_days: rows,
        lifetime,
        sessions,
    }
}

/// One [`GameInfo`] per (source, source_game_id): the latest non-blank title, the earliest observation, the latest
/// `concept_id`.
fn game_infos(played: &[Observation]) -> Vec<GameInfo> {
    struct B {
        name: Option<String>,
        name_at: String,
        first_seen: String,
        group: Option<String>,
        group_at: String,
    }
    let mut order: Vec<GameKey> = Vec::new();
    let mut m: HashMap<GameKey, B> = HashMap::new();
    for o in played {
        let k = GameKey::new(o.source.clone(), o.source_game_id.clone().expect("played has an id"));
        let b = m.entry(k.clone()).or_insert_with(|| {
            order.push(k);
            B {
                name: None,
                name_at: String::new(),
                first_seen: o.observed_at.clone(),
                group: None,
                group_at: String::new(),
            }
        });
        if cmp_utf16(&o.observed_at, &b.first_seen).is_lt() {
            b.first_seen = o.observed_at.clone();
        }
        if let Some(t) = o.title.as_deref().map(kt_trim)
            && !t.is_empty()
            && cmp_utf16(&o.observed_at, &b.name_at).is_ge()
        {
            b.name = Some(t.to_string());
            b.name_at = o.observed_at.clone();
        }
        if o.kind == Kind::Total
            && let Some(c) = o.payload.opt_number("concept_id")
            && cmp_utf16(&o.observed_at, &b.group_at).is_ge()
        {
            b.group = Some(format!("{}:concept:{}", o.source, c.long_value()));
            b.group_at = o.observed_at.clone();
        }
    }
    order
        .into_iter()
        .map(|k| {
            let b = m.remove(&k).expect("seen");
            GameInfo {
                key: k,
                name: b.name,
                first_seen: b.first_seen,
                exact_group: b.group,
            }
        })
        .collect()
}
