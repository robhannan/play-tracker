//! `goals/GoalText.kt`: the goal list as a person types it on the game page, one goal per line:
//!
//! ```text
//! Story: Defeat Ganon and save Hyrule
//! Lift the Curse of the Gold Skulltula / 100
//! [chest] Open all treasure chests
//! ```
//!
//! `Story:` puts a goal in the story group; `/ N` says how many there are; `[icon]` picks an icon, otherwise one is
//! guessed from the words. Blank lines and lines starting with `#` or `//` are skipped. Ids are slugs of the names.
//! Also `GoalTemplates`, the ready-made lists.

use std::collections::HashSet;

use super::{GoalDef, GoalGroup, MAX_COUNT, MAX_GOALS, MAX_NAME, icons};
use crate::json::utf16_len;
use crate::kt;
use crate::model::InvalidObservation;
use crate::text::{fold_nfd, kt_trim, lowercase, pat::input_end};

fn invalid(m: String) -> InvalidObservation {
    InvalidObservation(m)
}

fn is_ascii_space(c: char) -> bool {
    crate::text::pat::is_java_space(c)
}

/// `slug`: lower-cased, accents folded (NFD), runs of anything but `[a-z0-9]` to `-`, trimmed of `-`, at most 40
/// characters, `goal` when nothing is left.
pub fn slug(name: &str) -> String {
    let folded = fold_nfd(&lowercase(name));
    let mut out = String::new();
    let mut run = false;
    for c in folded.chars() {
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            out.push(c);
            run = false;
        } else if !run {
            out.push('-');
            run = true;
        }
    }
    let t = out.trim_matches('-');
    let t = &t[..t.len().min(40)];
    let t = t.trim_matches('-');
    if t.is_empty() { "goal".into() } else { t.into() }
}

/// `STORY.find(line)`: `^story\s*:\s*` ignoring ASCII case; the end of the match.
fn story_prefix(line: &str) -> Option<usize> {
    let b = line.as_bytes();
    if b.len() < 5 || !line[..5].eq_ignore_ascii_case("story") {
        return None;
    }
    let mut i = 5;
    while i < b.len() && is_ascii_space(b[i] as char) {
        i += 1;
    }
    if b.get(i) != Some(&b':') {
        return None;
    }
    i += 1;
    while i < b.len() && is_ascii_space(b[i] as char) {
        i += 1;
    }
    Some(i)
}

/// `ICON.find(line)`: `^\[([a-z]{1,16})]\s*`; the name and the end of the match.
fn icon_prefix(line: &str) -> Option<(&str, usize)> {
    let rest = line.strip_prefix('[')?;
    let n = rest.bytes().take_while(u8::is_ascii_lowercase).count();
    if !(1..=16).contains(&n) || rest.as_bytes().get(n) != Some(&b']') {
        return None;
    }
    let mut i = 1 + n + 1;
    let b = line.as_bytes();
    while i < b.len() && is_ascii_space(b[i] as char) {
        i += 1;
    }
    Some((&line[1..1 + n], i))
}

/// `TOTAL.find(line)`: `\s*/\s*(\d{1,6})\s*$`; the digits and where the match starts. The suffix holds one `/`, so it
/// is the last one; the match starts at the whitespace before it.
fn total_suffix(line: &str) -> Option<(&str, usize)> {
    let chars: Vec<char> = line.chars().collect();
    let slash = chars.iter().rposition(|&c| c == '/')?;
    let mut i = slash + 1;
    while i < chars.len() && is_ascii_space(chars[i]) {
        i += 1;
    }
    let d0 = i;
    while i < chars.len() && chars[i].is_ascii_digit() {
        i += 1;
    }
    let digits = i - d0;
    while i < chars.len() && is_ascii_space(chars[i]) {
        i += 1;
    }
    // `$`: the end, or before a final line terminator (`\s*` has already taken `\n` and `\r`)
    if !(1..=6).contains(&digits) || (i != chars.len() && i != input_end(&chars)) {
        return None;
    }
    let mut start = slash;
    while start > 0 && is_ascii_space(chars[start - 1]) {
        start -= 1;
    }
    let byte = |k: usize| chars[..k].iter().map(|c| c.len_utf8()).sum::<usize>();
    Some((&line[byte(d0)..byte(d0 + digits)], byte(start)))
}

/// `parse`: the list from its text. Errors name the line.
pub fn parse(text: &str) -> Result<Vec<GoalDef>, InvalidObservation> {
    let mut out: Vec<GoalDef> = Vec::new();
    let mut ids: HashSet<String> = HashSet::new();
    for (n, raw) in kt::lines(text).into_iter().enumerate() {
        let mut line = kt_trim(raw);
        if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
            continue;
        }
        if out.len() >= MAX_GOALS {
            return Err(invalid(format!("at most {MAX_GOALS} goals")));
        }
        let mut group = GoalGroup::Full;
        if let Some(end) = story_prefix(line) {
            group = GoalGroup::Story;
            line = &line[end..];
        }
        let mut icon: Option<String> = None;
        if let Some((name, end)) = icon_prefix(line) {
            if !icons::is_name(name) {
                return Err(invalid(format!("line {}: unknown icon", n + 1)));
            }
            icon = Some(name.to_string());
            line = &line[end..];
        }
        let mut total: Option<i32> = None;
        if let Some((digits, start)) = total_suffix(line) {
            let t: i32 = digits.parse().expect("1 to 6 ASCII digits");
            if !(1..=MAX_COUNT).contains(&t) {
                return Err(invalid(format!("line {}: the total is out of range", n + 1)));
            }
            total = Some(t);
            line = &line[..start];
        }
        let name = kt_trim(line);
        if name.is_empty() {
            return Err(invalid(format!("line {} has no name", n + 1)));
        }
        if utf16_len(name) > MAX_NAME {
            return Err(invalid(format!("line {} is longer than {MAX_NAME} characters", n + 1)));
        }
        let base = slug(name);
        let mut id = base.clone();
        let mut i = 2;
        while !ids.insert(id.clone()) {
            id = format!("{base}-{i}");
            i += 1;
        }
        let icon = icon.unwrap_or_else(|| icons::guess(name, group).to_string());
        out.push(GoalDef {
            id,
            name: name.to_string(),
            group,
            icon,
            total,
        });
    }
    Ok(out)
}

/// `format`: the list back as text (what the editor shows); an icon is written only when it is not the guessed one.
pub fn format(goals: &[GoalDef]) -> String {
    goals
        .iter()
        .map(|g| {
            let mut s = String::new();
            if g.group == GoalGroup::Story {
                s.push_str("Story: ");
            }
            if g.icon != icons::guess(&g.name, g.group) {
                s.push_str(&format!("[{}] ", g.icon));
            }
            s.push_str(&g.name);
            if let Some(t) = g.total {
                s.push_str(&format!(" / {t}"));
            }
            s
        })
        .collect::<Vec<_>>()
        .join("\n")
}

/// `GoalTemplates.Template`: a ready-made list, offered on the game page of a matching game.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Template {
    pub id: &'static str,
    pub title: &'static str,
    pub text: &'static str,
    names: &'static [&'static str],
}

impl Template {
    /// `matches`: the game's name, slugged with spaces, contains one of the template's names.
    pub fn matches(&self, game_name: &str) -> bool {
        let n = slug(game_name).replace('-', " ");
        self.names.iter().any(|x| n.contains(x))
    }
}

/// `GoalTemplates.ALL`.
pub const TEMPLATES: &[Template] = &[Template {
    id: "zelda-oot",
    title: "The Legend of Zelda: Ocarina of Time (100%)",
    text: "Story: Defeat Ganon and save Hyrule\n\
           Find all Pieces of Heart\n\
           Lift the Curse of the Gold Skulltula\n\
           Plant every Magic Bean\n\
           Find all item upgrades\n\
           Find all Great Fairy boons\n\
           Find all hidden grottos\n\
           Find all scarecrow spots\n\
           Find all business scrubs\n\
           Open all treasure chests\n\
           Sell every Big Poe soul\n\
           Catch the Hylian Loach",
    names: &["ocarina of time"],
}];

/// `GoalTemplates.suggest`.
pub fn suggest(game_name: &str) -> Option<&'static Template> {
    TEMPLATES.iter().find(|t| t.matches(game_name))
}
