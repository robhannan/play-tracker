//! `core/derive/Games.kt`: canonical games. Rules, in this order of authority:
//!  1. user decisions (`alias` observations, see [`parse_decision`]) override everything;
//!  2. exact links (same key, which covers Steam deck/mac/steam; `exact_group`, which covers PS4/PS5 and regional PSN ids);
//!  3. equal normalised names ([`normalise`]), merged automatically and tagged `name`. Nothing fuzzy.
//!
//! Game ids: groups are numbered 1.. in the order of their earliest-seen member (first observation time, then source, then
//! id), so a rebuild over the same observations gives the same ids and new games append.

use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use crate::json::{JsonObject, OrgJson, Value, cmp_canonical};
pub use crate::model::GameKey;
use crate::model::Observation;
use crate::text::pat::{Pat, alt, ci, lit, opt, seq};
use crate::text::{cmp_utf16, fold_nfkd, is_letter_or_digit, kt_is_blank, kt_trim, kt_trim_end, lowercase, words};

pub const EXACT: &str = "exact";
pub const NAME: &str = "name";
pub const USER: &str = "user";

/// What derive knows about one [`GameKey`]. `exact_group` links keys the source itself says are one game (PSN
/// `concept.id`, as `psn:concept:<id>`); keys with the same value merge with how = `exact`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GameInfo {
    pub key: GameKey,
    pub name: Option<String>,
    pub first_seen: String,
    pub exact_group: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GameRow {
    pub id: i32,
    pub name: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AliasRow {
    pub source: String,
    pub source_game_id: String,
    pub game_id: i32,
    pub how: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Resolution {
    pub games: Vec<GameRow>,
    pub aliases: Vec<AliasRow>,
    pub game_of: HashMap<GameKey, i32>,
}

// ---- name normalisation ----

const DIGITS: &[char] = &['0', '1', '2', '3', '4', '5', '6', '7', '8', '9'];

/// `PC|Windows(?: PC)?|Win(?:dows)? ?(?:10|11)`
fn pc() -> Pat {
    alt(vec![
        ci("PC"),
        seq(vec![ci("Windows"), opt(ci(" PC"))]),
        seq(vec![
            ci("Win"),
            opt(ci("dows")),
            opt(lit(" ")),
            alt(vec![lit("10"), lit("11")]),
        ]),
    ])
}

/// `PS4\s*(?:and|&|/)\s*PS5|PS[45]|PlayStation [45]`
fn ps() -> Pat {
    alt(vec![
        seq(vec![
            ci("PS4"),
            Pat::Ws0,
            alt(vec![ci("and"), lit("&"), lit("/")]),
            Pat::Ws0,
            ci("PS5"),
        ]),
        seq(vec![ci("PS"), Pat::Class(&['4', '5'])]),
        seq(vec![ci("PlayStation "), Pat::Class(&['4', '5'])]),
    ])
}

/// `Xbox(?: 360| One| Series X[|/]S)?|PS|PS3|PlayStation 3|Nintendo Switch(?: 2)?`
fn console() -> Pat {
    alt(vec![
        seq(vec![
            ci("Xbox"),
            opt(alt(vec![
                ci(" 360"),
                ci(" One"),
                seq(vec![ci(" Series X"), Pat::Class(&['|', '/']), ci("S")]),
            ])),
        ]),
        ps(),
        ci("PS3"),
        ci("PlayStation 3"),
        seq(vec![ci("Nintendo Switch"), opt(ci(" 2"))]),
    ])
}

/// `(?:PC|CONSOLE|Switch(?: 2)?|Mac|macOS|Linux|Android|iOS)`
fn tag() -> Pat {
    alt(vec![
        pc(),
        console(),
        seq(vec![ci("Switch"), opt(ci(" 2"))]),
        ci("Mac"),
        ci("macOS"),
        ci("Linux"),
        ci("Android"),
        ci("iOS"),
    ])
}

/// `platformSuffix` without its `$`, case-insensitive (ASCII):
/// `\s*(?:\(TAG\)|\[TAG\])|\s+(?:[-–—:]\s*|for )TAG|\s+(?:PC|PS|Xbox 360|Xbox One|Xbox Series X[|/]S)`
static PLATFORM_SUFFIX: LazyLock<Pat> = LazyLock::new(|| {
    alt(vec![
        seq(vec![
            Pat::Ws0,
            alt(vec![
                seq(vec![lit("("), tag(), lit(")")]),
                seq(vec![lit("["), tag(), lit("]")]),
            ]),
        ]),
        seq(vec![
            Pat::Ws1,
            alt(vec![seq(vec![Pat::Class(&['-', '–', '—', ':']), Pat::Ws0]), ci("for ")]),
            tag(),
        ]),
        seq(vec![
            Pat::Ws1,
            alt(vec![
                ci("PC"),
                ps(),
                ci("Xbox 360"),
                ci("Xbox One"),
                seq(vec![ci("Xbox Series X"), Pat::Class(&['|', '/']), ci("S")]),
            ]),
        ]),
    ])
});

/// `pcSuffix` without its `$`: `(?:PC)[)\]]?`.
static PC_SUFFIX: LazyLock<Pat> = LazyLock::new(|| seq(vec![pc(), opt(Pat::Class(&[')', ']']))]));

/// `EA_YEAR` without its `$`: `\s*\((?:19|20)\d\d\)\s*`.
static EA_YEAR: LazyLock<Pat> = LazyLock::new(|| {
    seq(vec![
        Pat::Ws0,
        lit("("),
        alt(vec![lit("19"), lit("20")]),
        Pat::Class(DIGITS),
        Pat::Class(DIGITS),
        lit(")"),
        Pat::Ws0,
    ])
});

/// `pattern.replace(s, "")` for a pattern ending in `$`: at most one match, at the end.
fn remove_at_end(p: &Pat, s: &str) -> String {
    let chars: Vec<char> = s.chars().collect();
    match p.find_at_end(&chars) {
        Some((from, to)) => chars[..from].iter().chain(&chars[to..]).collect(),
        None => s.to_string(),
    }
}

/// `genericTitle`: `title` without a recognised trailing platform tag, the name a merged game shows.
pub fn generic_title(title: &str) -> String {
    let base = remove_at_end(&PLATFORM_SUFFIX, title);
    let base = kt_trim_end(&base);
    if base.chars().any(is_letter_or_digit) {
        base.to_string()
    } else {
        title.to_string()
    }
}

/// `pcTitle`: the title ends with a PC platform tag.
pub fn pc_title(title: Option<&str>) -> bool {
    let Some(t) = title else { return false };
    let chars: Vec<char> = kt_trim_end(t).chars().collect();
    let Some((from, to)) = PLATFORM_SUFFIX.find_at_end(&chars) else {
        return false;
    };
    let value = &chars[from..to];
    // containsMatchIn: some suffix of the match is the PC pattern (then `$`).
    PC_SUFFIX.find_at_end(value).is_some()
}

/// The key two names must share to merge by name; `None` when nothing is left to compare. Steps: drop ™ ® © ℠, fold
/// accents and width variants, lower-case, `&` becomes `and`, apostrophes vanish, every other non-letter/digit is a space;
/// then trailing platform and edition phrases ([`SUFFIXES`]) are stripped repeatedly.
pub fn normalise(name: Option<&str>) -> Option<String> {
    let name = name?;
    let s: String = generic_title(kt_trim(name))
        .chars()
        .filter(|c| !matches!(c, '\u{2122}' | '\u{ae}' | '\u{a9}' | '\u{2120}'))
        .collect();
    let s = fold_nfkd(&s);
    let s: String = lowercase(&s)
        .replace('&', " and ")
        .chars()
        .filter(|c| !matches!(c, '\'' | '\u{2018}' | '\u{2019}' | '\u{2bc}' | '`'))
        .collect();
    let mut tokens: Vec<&str> = words(&s);
    let mut changed = true;
    while changed {
        changed = false;
        for suffix in SUFFIXES.iter() {
            if tokens.len() > suffix.len() && tokens[tokens.len() - suffix.len()..] == suffix[..] {
                tokens.truncate(tokens.len() - suffix.len());
                if tokens.len() > 1 && tokens.last() == Some(&"for") {
                    tokens.pop();
                }
                changed = true;
                break;
            }
        }
    }
    let out = tokens.join(" ");
    (!out.is_empty()).then_some(out)
}

/// Trailing platform and edition phrases, longest first (a stable sort, as Kotlin's `sortedByDescending`).
static SUFFIXES: LazyLock<Vec<Vec<&'static str>>> = LazyLock::new(|| {
    let mut v: Vec<Vec<&str>> = [
        "ps4 and ps5 edition",
        "ps4 and ps5 version",
        "ps4 and ps5",
        "ps4 ps5 edition",
        "ps4 ps5",
        "digital deluxe edition",
        "nintendo switch 2 edition",
        "nintendo switch edition",
        "switch 2 edition",
        "switch edition",
        "deluxe edition",
        "standard edition",
        "digital edition",
        "premium edition",
        "ultimate edition",
        "ps5 edition",
        "ps4 edition",
        "ps5 version",
        "ps4 version",
        "playstation 5",
        "playstation 4",
        "ps5",
        "ps4",
    ]
    .iter()
    .map(|s| s.split(' ').collect())
    .collect();
    v.sort_by_key(|s| std::cmp::Reverse(s.len()));
    v
});

/// `matchName`: the name a game merges by. For EA games a trailing release year (`Mass Effect 2 (2010)`) is dropped, so they
/// meet the same game from other platforms; elsewhere a year tag tells a remake from the original, so it stays.
pub fn match_name(g: &GameInfo) -> Option<String> {
    let name = g.name.as_deref()?;
    if g.key.source != "ea" {
        return Some(name.to_string());
    }
    let stripped = remove_at_end(&EA_YEAR, name);
    Some(if kt_is_blank(&stripped) {
        name.to_string()
    } else {
        stripped
    })
}

// ---- user decisions ----

/// An `alias` observation's payload: `merge` needs a and b (join their games); `split` needs a only (detach a from every
/// automatic and earlier user link); `reset` needs a only (forget every earlier user decision about a); `primary` needs a
/// only (the game a belongs to takes its name from a; no regrouping).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Decision {
    pub merge: bool,
    pub a: GameKey,
    pub b: Option<GameKey>,
    pub reset: bool,
    pub primary: bool,
}

/// `parseDecision`: `None` when the payload isn't one of the decisions above.
pub fn parse_decision(p: &JsonObject) -> Option<Decision> {
    fn key(o: Option<&Value>) -> Option<GameKey> {
        let j = o?.as_object()?;
        let s = j.opt_str("source").filter(|s| !s.is_empty())?;
        let id = j.opt_str("source_game_id").filter(|s| !s.is_empty())?;
        Some(GameKey::new(s, id))
    }
    let a = key(p.opt("a"))?;
    let d = |merge, b, reset, primary| Decision {
        merge,
        a: a.clone(),
        b,
        reset,
        primary,
    };
    match p.opt_str("action")? {
        "merge" => key(p.opt("b"))
            .filter(|b| *b != a)
            .map(|b| d(true, Some(b), false, false)),
        "split" => Some(d(false, None, false, false)),
        "reset" => Some(d(false, None, true, false)),
        "primary" => Some(d(false, None, false, true)),
        _ => None,
    }
}

// ---- grouping ----

struct UnionFind(Vec<usize>);

impl UnionFind {
    fn new(n: usize) -> UnionFind {
        UnionFind((0..n).collect())
    }

    fn find(&mut self, x: usize) -> usize {
        let mut r = x;
        while self.0[r] != r {
            r = self.0[r];
        }
        let mut c = x;
        while self.0[c] != r {
            let nx = self.0[c];
            self.0[c] = r;
            c = nx;
        }
        r
    }

    /// The smaller index becomes the root, so the result never depends on the order of unions.
    fn union(&mut self, a: usize, b: usize) {
        let (ra, rb) = (self.find(a), self.find(b));
        if ra != rb {
            if ra < rb {
                self.0[rb] = ra;
            } else {
                self.0[ra] = rb;
            }
        }
    }
}

/// `resolve`: `alias_observations` in any order; they are applied by `observed_at` (ties by payload, PLAN.md section 8,
/// "WP16 · R2a"), so the latest word wins.
pub fn resolve(infos: &[GameInfo], alias_observations: &[Observation], log: &mut dyn FnMut(&str)) -> Resolution {
    let mut sorted: Vec<&GameInfo> = infos.iter().collect();
    sorted.sort_by(|a, b| {
        cmp_utf16(&a.first_seen, &b.first_seen)
            .then_with(|| cmp_utf16(&a.key.source, &b.key.source))
            .then_with(|| cmp_utf16(&a.key.source_game_id, &b.key.source_game_id))
    });
    let index: HashMap<&GameKey, usize> = sorted.iter().enumerate().map(|(i, g)| (&g.key, i)).collect();

    // User decisions in time order (ties by payload text so the result never depends on input order).
    let mut edges: Vec<(usize, usize)> = Vec::new();
    let mut detached: HashSet<usize> = HashSet::new();
    let mut primary_at: HashMap<usize, usize> = HashMap::new(); // key index -> position of its latest primary decision
    let mut decisions: Vec<&Observation> = alias_observations.iter().collect();
    decisions.sort_by(|a, b| sort_decisions(a, b));
    for (n, o) in decisions.iter().enumerate() {
        let Some(d) = parse_decision(&o.payload) else {
            log("alias ignored: unrecognised payload");
            continue;
        };
        let a = index.get(&d.a).copied();
        let b = d.b.as_ref().and_then(|b| index.get(b).copied());
        let Some(a) = a else {
            log("alias ignored: unknown game");
            continue;
        };
        if d.merge {
            let Some(b) = b else {
                log("alias ignored: unknown game");
                continue;
            };
            let e = (a.min(b), a.max(b));
            if !edges.contains(&e) {
                edges.push(e);
            }
        } else if d.primary {
            primary_at.insert(a, n);
        } else if d.reset {
            edges.retain(|e| e.0 != a && e.1 != a);
            detached.remove(&a);
            primary_at.remove(&a);
        } else {
            edges.retain(|e| e.0 != a && e.1 != a);
            detached.insert(a);
        }
    }
    let mut user_keys: HashSet<usize> = detached.clone();
    for &(a, b) in &edges {
        user_keys.insert(a);
        user_keys.insert(b);
    }

    let mut exact = UnionFind::new(sorted.len());
    let mut all = UnionFind::new(sorted.len());
    let mut by_group: HashMap<&str, usize> = HashMap::new();
    let mut by_name: HashMap<String, usize> = HashMap::new();
    for (i, g) in sorted.iter().enumerate() {
        if detached.contains(&i) {
            continue;
        }
        if let Some(gr) = &g.exact_group {
            match by_group.get(gr.as_str()) {
                Some(&j) => {
                    exact.union(j, i);
                    all.union(j, i);
                }
                None => {
                    by_group.insert(gr, i);
                }
            }
        }
        if let Some(n) = normalise(match_name(g).as_deref()) {
            match by_name.get(&n) {
                Some(&j) => all.union(j, i),
                None => {
                    by_name.insert(n, i);
                }
            }
        }
    }
    for &(a, b) in &edges {
        all.union(a, b);
    }

    // Number the groups by their smallest member index (the earliest seen).
    let mut game_id_of_root: HashMap<usize, i32> = HashMap::new();
    let mut first_of_group: Vec<usize> = Vec::new();
    let mut game_ids = vec![0i32; sorted.len()];
    for (i, gid) in game_ids.iter_mut().enumerate() {
        let r = all.find(i);
        *gid = *game_id_of_root.entry(r).or_insert_with(|| {
            first_of_group.push(i);
            first_of_group.len() as i32
        });
    }
    let name_of = |i: usize| -> Option<String> {
        let t = kt_trim(sorted[i].name.as_deref()?);
        let n = if detached.contains(&i) {
            t.to_string()
        } else {
            generic_title(t)
        };
        (!n.is_empty()).then_some(n)
    };
    let mut names: Vec<Option<String>> = vec![None; first_of_group.len() + 1];
    for (i, &gid) in game_ids.iter().enumerate() {
        if names[gid as usize].is_none() {
            names[gid as usize] = name_of(i);
        }
    }
    // A primary decision names its game: the latest one among the game's keys whose key has a name.
    let mut primary_of: HashMap<i32, (usize, String)> = HashMap::new();
    for (&i, &at) in &primary_at {
        let Some(n) = name_of(i) else { continue };
        let g = game_ids[i];
        if primary_of.get(&g).is_none_or(|p| p.0 < at) {
            primary_of.insert(g, (at, n));
        }
    }
    for (g, (_, n)) in primary_of {
        names[g as usize] = Some(n);
    }
    let games = first_of_group
        .iter()
        .enumerate()
        .map(|(n, &first)| GameRow {
            id: n as i32 + 1,
            name: names[n + 1]
                .clone()
                .unwrap_or_else(|| sorted[first].key.source_game_id.clone()),
        })
        .collect();
    let mut aliases: Vec<AliasRow> = sorted
        .iter()
        .enumerate()
        .map(|(i, g)| {
            let first = first_of_group[game_ids[i] as usize - 1];
            let how = if user_keys.contains(&i) {
                USER
            } else if exact.find(i) == exact.find(first) {
                EXACT
            } else {
                NAME
            };
            AliasRow {
                source: g.key.source.clone(),
                source_game_id: g.key.source_game_id.clone(),
                game_id: game_ids[i],
                how: how.to_string(),
            }
        })
        .collect();
    aliases
        .sort_by(|a, b| cmp_utf16(&a.source, &b.source).then_with(|| cmp_utf16(&a.source_game_id, &b.source_game_id)));
    let game_of = sorted
        .iter()
        .enumerate()
        .map(|(i, g)| (g.key.clone(), game_ids[i]))
        .collect();
    Resolution {
        games,
        aliases,
        game_of,
    }
}

/// Decisions by `observed_at`, then by payload (Kotlin: `payload.toString()`; here its canonical text: PLAN.md section 8,
/// "WP16 · R2a").
pub(crate) fn sort_decisions(a: &Observation, b: &Observation) -> std::cmp::Ordering {
    cmp_utf16(&a.observed_at, &b.observed_at)
        .then_with(|| cmp_canonical(&Value::Object(a.payload.clone()), &Value::Object(b.payload.clone())))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Kind;

    #[test]
    fn the_ea_year_goes_with_a_final_line_break_as_java_greedy_space_takes_it() {
        // JDK: Regex("\\s*\\((?:19|20)\\d\\d\\)\\s*$").replace(s, "")
        assert_eq!(remove_at_end(&EA_YEAR, "Mass Effect 2 (2010)"), "Mass Effect 2");
        assert_eq!(remove_at_end(&EA_YEAR, "Mass Effect 2 (2010)\n"), "Mass Effect 2");
        assert_eq!(remove_at_end(&EA_YEAR, "Mass Effect 2 (2010) \r\n"), "Mass Effect 2");
        assert_eq!(
            remove_at_end(&EA_YEAR, "Mass Effect 2 (2010)x"),
            "Mass Effect 2 (2010)x"
        );
        assert_eq!(remove_at_end(&PC_SUFFIX, "Foo PC\n"), "Foo \n");
    }

    fn n(s: &str) -> Option<String> {
        normalise(Some(s))
    }

    #[test]
    fn names_that_must_merge() {
        let same = [
            ("Horizon Zero Dawn™", "Horizon Zero Dawn"),
            ("Rocket League®", "rocket league"),
            ("STAR WARS™ Battlefront™", "Star Wars Battlefront"),
            ("Marvel's Spider-Man", "Marvels Spider Man"),
            ("Marvel’s Spider-Man", "Marvel's Spider-Man"),
            ("Pokémon Legends: Arceus", "Pokemon Legends Arceus"),
            ("FINAL FANTASY VII REMAKE", "Final Fantasy VII Remake"),
            ("Tom & Jerry", "Tom and Jerry"),
            ("Foo   Bar", "Foo Bar"),
            ("Foo: Bar", "Foo - Bar"),
            ("Halo 2 (PC)", "Halo 2"),
            ("Halo 2 PC", "Halo 2"),
            ("Halo 2 [Windows]", "Halo 2 (Xbox)"),
            ("Foo - Xbox 360", "Foo (Win 10)"),
            ("Foo (Xbox Series X|S)", "Foo for PC"),
            ("Hades II (PS5)", "Hades II"),
            ("Hades II [PS4]", "Hades II"),
            ("Foo PS4 & PS5", "Foo"),
            ("Foo PS4 and PS5", "Foo"),
            ("Foo (PS4/PS5)", "Foo"),
            ("Foo PS5™ Edition", "Foo"),
            ("Foo for PS4", "Foo"),
            ("Foo PlayStation 5", "Foo"),
            ("Foo - Deluxe Edition", "Foo"),
            ("Foo Digital Deluxe Edition", "Foo"),
            ("Foo Digital Deluxe Edition PS5", "Foo"),
            ("Foo PS5 Deluxe Edition", "Foo"),
            ("Foo Standard Edition", "Foo"),
            ("Control Ultimate Edition", "Control"),
            ("Foo Nintendo Switch 2 Edition", "Foo"),
            ("Foo – Nintendo Switch™ 2 Edition", "Foo"),
            ("Foo Switch 2 Edition", "Foo"),
            ("Foo Nintendo Switch Edition", "Foo"),
            ("Foo Remastered", "foo: remastered"),
            ("Foo Remastered Deluxe Edition", "Foo Remastered"),
            ("Foo Remastered (PS4)", "Foo Remastered PS5"),
            ("ファイナルファンタジー", "ファイナルファンタジー"),
            ("Destiny 2", "DESTINY 2®"),
            ("Foo Ⅱ", "Foo II"),
        ];
        for (a, b) in same {
            assert_eq!(n(a), n(b), "{a} ~ {b}");
            assert!(n(a).is_some(), "{a} is not empty");
        }
    }

    #[test]
    fn names_that_must_not_merge() {
        let different = [
            ("Foo", "Foo Remastered"),
            ("Foo", "Foo Remake"),
            ("Foo Remastered PS5", "Foo"),
            ("Foo", "Foo 2"),
            ("Foo 2", "Foo II"),
            ("Destiny", "Destiny 2"),
            ("Foo", "Foo: Origins"),
            ("Foo", "Foo Origins"),
            ("Foo", "Fooo"),
            ("Foo", "The Foo"),
            ("Foo Definitive Edition", "Foo"),
            ("Foo Game of the Year Edition", "Foo"),
            ("Foo Remastered", "Foo Remastered 2"),
            ("Mario Kart 8 Deluxe", "Mario Kart 8"),
            ("Final Fantasy VII Rebirth", "Final Fantasy VII Remake"),
            ("Foo Bar", "FooBar"),
            ("Foo", "Foo Demo"),
            ("Foo", "Foo Trial"),
            ("Foo", "Foo Switch"),
            ("PC Building Simulator", "Building Simulator"),
            ("Halo 2 (PC)", "Halo 2: Anniversary"),
            ("Halo 2 (PC)", "Halo 2 Remastered (PC)"),
            ("Halo 2 (PC)", "Halo 2 (Beta)"),
            ("FIFA 23", "FIFA 24"),
        ];
        for (a, b) in different {
            assert_ne!(n(a), n(b), "{a} !~ {b}");
        }
    }

    #[test]
    fn nintendo_names_merge_across_dashes_and_accents() {
        assert_eq!(
            n("Nintendo 64 – Nintendo Classics"),
            n("Nintendo 64 - Nintendo Classics")
        );
        assert_eq!(
            n("Nintendo 64 – Nintendo Classics"),
            n("Nintendo 64 — Nintendo Classics")
        );
        assert_eq!(
            n("Nintendo 64 – Nintendo Classics").as_deref(),
            Some("nintendo 64 nintendo classics")
        );
        assert_eq!(n("Pokémon Pokopia"), n("Pokemon Pokopia"));
        assert_eq!(n("Pokémon Pokopia"), n("POKEMON POKOPIA™"));
        assert_eq!(n("Stardew Valley"), n("Stardew Valley"));
        assert_eq!(
            n("The Legend of Zelda: Ocarina of Time"),
            n("The Legend of Zelda - Ocarina of Time")
        );
        assert_ne!(
            n("Nintendo 64 – Nintendo Classics"),
            n("Nintendo 64 – Nintendo Classics: Mature")
        );
        assert_ne!(n("The Jackbox Party Pack 3"), n("The Jackbox Party Pack 5"));
    }

    #[test]
    fn normalised_form_and_edges() {
        assert_eq!(n("Horizon Zero Dawn™").as_deref(), Some("horizon zero dawn"));
        assert_eq!(n("Tom & Jerry").as_deref(), Some("tom and jerry"));
        assert_eq!(n("Foo (PS5) Deluxe Edition").as_deref(), Some("foo"));
        assert_eq!(normalise(None), None);
        assert_eq!(n(""), None);
        assert_eq!(n("™®"), None);
        assert_eq!(n("   "), None);
        assert_eq!(n("PS5").as_deref(), Some("ps5"));
        assert_eq!(n("Deluxe Edition").as_deref(), Some("deluxe edition"));
        assert_eq!(n("Foo for PS5").as_deref(), Some("foo"));
    }

    #[test]
    fn generic_and_pc_titles() {
        assert_eq!(generic_title("Halo 2 (PC)"), "Halo 2");
        assert_eq!(generic_title("Foo  [Windows 10] "), "Foo  [Windows 10]");
        assert_eq!(generic_title("Foo  [Windows 10]"), "Foo");
        assert_eq!(generic_title("Foo - xbox series x/s"), "Foo");
        assert_eq!(generic_title("(PC)"), "(PC)");
        assert_eq!(generic_title("Foo (PC)\n"), "Foo");
        assert!(pc_title(Some("Halo 2 (PC)")));
        assert!(pc_title(Some("Halo 2 for Windows 10 ")));
        assert!(pc_title(Some("Halo 2 - Win11")));
        assert!(!pc_title(Some("Halo 2 (PS5)")));
        assert!(!pc_title(Some("PC Building Simulator")));
        assert!(!pc_title(None));
    }

    fn decision(s: &str) -> Option<Decision> {
        parse_decision(serde_json::from_str::<Value>(s).unwrap().as_object().unwrap())
    }

    #[test]
    fn decision_payload_parsing() {
        let m = decision(r#"{"action":"merge","a":{"source":"psn","source_game_id":"A"},"b":{"source":"steam","source_game_id":"1"}}"#).unwrap();
        assert_eq!(m.a, GameKey::new("psn", "A"));
        assert_eq!(m.b, Some(GameKey::new("steam", "1")));
        assert!(m.merge);
        let s = decision(r#"{"action":"split","a":{"source":"psn","source_game_id":"A"}}"#).unwrap();
        assert!(!s.merge && s.b.is_none());
        assert_eq!(
            decision(r#"{"action":"merge","a":{"source":"psn","source_game_id":"A"}}"#),
            None
        );
        assert_eq!(
            decision(
                r#"{"action":"merge","a":{"source":"psn","source_game_id":"A"},"b":{"source":"psn","source_game_id":"A"}}"#
            ),
            None
        );
        assert_eq!(
            decision(r#"{"action":"explode","a":{"source":"psn","source_game_id":"A"}}"#),
            None
        );
        assert_eq!(decision(r#"{"action":"split","a":{"source":"psn"}}"#), None);
        assert_eq!(decision("{}"), None);
    }

    fn g(src: &str, id: &str, name: Option<&str>, seen: &str, grp: Option<&str>) -> GameInfo {
        GameInfo {
            key: GameKey::new(src, id),
            name: name.map(Into::into),
            first_seen: seen.into(),
            exact_group: grp.map(Into::into),
        }
    }

    fn quiet() -> impl FnMut(&str) {
        |_| {}
    }

    #[test]
    fn resolve_numbers_groups_by_earliest_member_and_names_them() {
        let r = resolve(
            &[
                g("steam", "2", Some("Zed"), "2026-01-02T00:00:00Z", None),
                g(
                    "psn",
                    "P5",
                    Some("Alpha PS5"),
                    "2026-01-03T00:00:00Z",
                    Some("psn:concept:1"),
                ),
                g(
                    "psn",
                    "P4",
                    Some("Alpha"),
                    "2026-01-01T00:00:00Z",
                    Some("psn:concept:1"),
                ),
                g("nintendo", "N", Some("Alpha"), "2026-01-04T00:00:00Z", None),
            ],
            &[],
            &mut quiet(),
        );
        assert_eq!(
            r.games.iter().map(|g| g.name.as_str()).collect::<Vec<_>>(),
            ["Alpha", "Zed"]
        );
        assert_eq!(r.games.iter().map(|g| g.id).collect::<Vec<_>>(), [1, 2]);
        let how: HashMap<String, &str> = r
            .aliases
            .iter()
            .map(|a| (format!("{}/{}", a.source, a.source_game_id), a.how.as_str()))
            .collect();
        assert_eq!(how["nintendo/N"], "name");
        assert_eq!(how["psn/P4"], "exact");
        assert_eq!(how["psn/P5"], "exact");
        assert_eq!(how["steam/2"], "exact");
    }

    #[test]
    fn ea_year_tags_merge_with_the_same_game_elsewhere() {
        let r = resolve(
            &[
                g("xbox", "ME1", Some("Mass Effect"), "2026-01-01T00:00:00Z", None),
                g("xbox", "ME2", Some("Mass Effect 2"), "2026-01-01T00:00:01Z", None),
                g("xbox", "ME3", Some("Mass Effect™ 3"), "2026-01-01T00:00:02Z", None),
                g(
                    "ea",
                    "mass-effect",
                    Some("Mass Effect (2007)"),
                    "2026-12-21T00:00:00Z",
                    None,
                ),
                g(
                    "ea",
                    "mass-effect-2",
                    Some("Mass Effect 2 (2010)"),
                    "2026-12-21T00:00:01Z",
                    None,
                ),
                g(
                    "ea",
                    "mass-effect-3",
                    Some("Mass Effect 3 (2012)"),
                    "2026-12-21T00:00:02Z",
                    None,
                ),
                g(
                    "ea",
                    "mass-effect-legendary-edition",
                    Some("Mass Effect Legendary Edition"),
                    "2026-12-21T00:00:03Z",
                    None,
                ),
                g("ea", "only-ea", Some("Dead Space (2008)"), "2026-12-21T00:00:04Z", None),
                g("steam", "2280", Some("DOOM (1993)"), "2026-01-02T00:00:00Z", None),
                g("steam", "379720", Some("DOOM"), "2026-01-02T00:00:01Z", None),
            ],
            &[],
            &mut quiet(),
        );
        let game: HashMap<&str, i32> = r.game_of.iter().map(|(k, v)| (k.source_game_id.as_str(), *v)).collect();
        assert_eq!(game["ME1"], game["mass-effect"]);
        assert_eq!(game["ME2"], game["mass-effect-2"]);
        assert_eq!(game["ME3"], game["mass-effect-3"]);
        assert_ne!(
            game["ME1"], game["mass-effect-legendary-edition"],
            "the remaster stays apart"
        );
        assert_ne!(
            game["2280"], game["379720"],
            "a year tag outside EA still tells games apart"
        );
        let names: HashMap<i32, &str> = r.games.iter().map(|g| (g.id, g.name.as_str())).collect();
        assert_eq!(names[&game["ME2"]], "Mass Effect 2", "the earlier name is kept");
        assert_eq!(
            names[&game["only-ea"]], "Dead Space (2008)",
            "an EA-only game keeps its tag"
        );
        assert_eq!(
            r.aliases
                .iter()
                .find(|a| a.source_game_id == "mass-effect-2")
                .unwrap()
                .how,
            "name"
        );
    }

    fn alias(at: &str, json: &str) -> Observation {
        Observation {
            source: "manual".into(),
            kind: Kind::Alias,
            observed_at: at.into(),
            source_game_id: None,
            title: None,
            platform: None,
            payload: serde_json::from_str(json).unwrap(),
            dedupe_key: Some(format!("a{at}")),
        }
    }

    fn k(src: &str, id: &str) -> String {
        format!(r#"{{"source":"{src}","source_game_id":"{id}"}}"#)
    }

    #[test]
    fn a_primary_decision_names_the_merged_game_without_regrouping() {
        let infos = vec![
            g("xbox", "X", Some("Halo MCC (PC)"), "2026-01-01T00:00:00Z", None),
            g(
                "steam",
                "1",
                Some("Halo: The Master Chief Collection"),
                "2026-01-02T00:00:00Z",
                None,
            ),
            g("psn", "P", None, "2026-01-03T00:00:00Z", None),
        ];
        let merge = vec![alias(
            "2026-02-01T00:00:00Z",
            &format!(r#"{{"action":"merge","a":{},"b":{}}}"#, k("xbox", "X"), k("steam", "1")),
        )];
        let merged = resolve(&infos, &merge, &mut quiet());
        let x = GameKey::new("xbox", "X");
        let name_of = |r: &Resolution| r.games.iter().find(|g| g.id == r.game_of[&x]).unwrap().name.clone();
        assert_eq!(name_of(&merged), "Halo MCC", "the earliest-seen key names it");

        let mut to_steam = merge.clone();
        to_steam.push(alias(
            "2026-02-02T00:00:00Z",
            &format!(r#"{{"action":"primary","a":{}}}"#, k("steam", "1")),
        ));
        let swapped = resolve(&infos, &to_steam, &mut quiet());
        assert_eq!(merged.game_of, swapped.game_of);
        assert_eq!(merged.aliases, swapped.aliases);
        assert_eq!(name_of(&swapped), "Halo: The Master Chief Collection");
        let rev_infos: Vec<_> = infos.iter().rev().cloned().collect();
        let rev_to: Vec<_> = to_steam.iter().rev().cloned().collect();
        assert_eq!(
            swapped.games,
            resolve(&rev_infos, &rev_to, &mut quiet()).games,
            "order of input does not matter"
        );

        let mut back = to_steam.clone();
        back.push(alias(
            "2026-02-03T00:00:00Z",
            &format!(r#"{{"action":"primary","a":{}}}"#, k("xbox", "X")),
        ));
        assert_eq!(
            merged.games,
            resolve(&infos, &back, &mut quiet()).games,
            "the latest primary wins"
        );
        let mut reset = to_steam.clone();
        reset.push(alias(
            "2026-02-03T00:00:00Z",
            &format!(r#"{{"action":"reset","a":{}}}"#, k("steam", "1")),
        ));
        let mut plain: Vec<String> = resolve(&infos, &[], &mut quiet())
            .games
            .into_iter()
            .map(|g| g.name)
            .collect();
        let mut after: Vec<String> = resolve(&infos, &reset, &mut quiet())
            .games
            .into_iter()
            .map(|g| g.name)
            .collect();
        plain.sort();
        after.sort();
        assert_eq!(plain, after, "reset forgets it (and the merge)");
        let mut nameless = merge.clone();
        nameless.push(alias(
            "2026-02-02T00:00:00Z",
            &format!(r#"{{"action":"primary","a":{}}}"#, k("psn", "P")),
        ));
        assert_eq!(
            resolve(&infos, &merge, &mut quiet()).games,
            resolve(&infos, &nameless, &mut quiet()).games,
            "a key with no name changes nothing"
        );
        assert!(
            decision(&format!(r#"{{"action":"primary","a":{}}}"#, k("psn", "P")))
                .unwrap()
                .primary
        );
    }

    #[test]
    fn decisions_at_the_same_time_apply_in_payload_order_whatever_the_input_order() {
        // Kotlin breaks the tie on payload.toString(), whose key order differs between the JVM and Android; Rust on the
        // canonical (sorted-key) text. A merge and a split of the same key at one instant: the split's text,
        // {"a":{"source":"psn"…}, sorts before the merge's, {"a":{"source":"steam"…}, so the merge is the latest word.
        let infos = vec![
            g("steam", "1", Some("Foo"), "2026-01-01T00:00:00Z", None),
            g("psn", "A", Some("Bar"), "2026-01-01T00:00:00Z", None),
        ];
        let m = alias(
            "2026-02-01T00:00:00Z",
            &format!(r#"{{"b":{},"action":"merge","a":{}}}"#, k("psn", "A"), k("steam", "1")),
        );
        let s = alias(
            "2026-02-01T00:00:00Z",
            &format!(r#"{{"action":"split","a":{}}}"#, k("psn", "A")),
        );
        let one = resolve(&infos, &[m.clone(), s.clone()], &mut quiet());
        let two = resolve(&infos, &[s, m], &mut quiet());
        assert_eq!(one, two);
        assert_eq!(one.games.len(), 1, "the merge came last");
    }
}
