//! `report/PlayedPlatforms.kt`: the platforms a played game (or a tracked entry's correction) can name, their names,
//! colours, icons and filters, and the "Played on" picker. Manual choices never contribute measured playtime.

use std::collections::BTreeSet;

use super::html::{self, esc};
use super::played_choice::PlayedChoice;
use super::report_data::{GameDetail, ReportGame, fmt};
use super::{library_icons, platform_icons};
use crate::igdb::platforms::NAMES;

// Persisted local ids stay separate from positive IGDB platform ids.
const STEAM: i32 = -1;
const DECK: i32 = -2;
const XBOX_PC: i32 = -3;
const LEGACY_XBOX: i32 = -4;
const EA: i32 = -5;

/// `names`: IGDB's short names with four longer ones, then the local ids, in the Kotlin map's order.
fn names() -> Vec<(i32, &'static str)> {
    let mut out: Vec<(i32, &'static str)> = NAMES
        .iter()
        .map(|&(id, n)| {
            let n = match id {
                7 => "PlayStation",
                11 => "Original Xbox",
                22 => "Game Boy Color",
                24 => "Game Boy Advance",
                _ => n,
            };
            (id, n)
        })
        .collect();
    out.extend([
        (STEAM, "Steam"),
        (DECK, "Steam Deck"),
        (XBOX_PC, "Xbox PC"),
        (LEGACY_XBOX, "Xbox"),
        (EA, "EA app"),
    ]);
    out
}

fn name_of(id: i32) -> Option<&'static str> {
    names().into_iter().find(|(i, _)| *i == id).map(|(_, n)| n)
}

/// `storedIds`: every id a stored played entry may hold.
pub fn stored_ids() -> BTreeSet<i32> {
    names().into_iter().map(|(i, _)| i).collect()
}

/// `ids`: what a new choice may name (no legacy Xbox).
pub fn ids() -> BTreeSet<i32> {
    let mut s = stored_ids();
    s.remove(&LEGACY_XBOX);
    s
}

/// `shared`: ids that are also tracked platforms, and those platforms.
fn shared(id: i32) -> Option<&'static str> {
    match id {
        STEAM => Some("steam"),
        DECK => Some("deck"),
        XBOX_PC => Some("pc"),
        LEGACY_XBOX => Some("xbox"),
        EA => Some("ea"),
        14 => Some("mac"),
        34 => Some("android"),
        37 => Some("nintendo3ds"),
        48 => Some("ps4"),
        130 => Some("switch"),
        167 => Some("ps5"),
        508 => Some("switch2"),
        _ => None,
    }
}

/// `shared` in its map order (the order `trackedIds` is built in).
const SHARED_ORDER: [i32; 12] = [STEAM, DECK, XBOX_PC, LEGACY_XBOX, EA, 14, 34, 37, 48, 130, 167, 508];

// First worldwide launch, including handhelds. IGDB's PC entry means Windows.
const XBOX: [i32; 4] = [11, 12, 49, 169];

/// `groups`, in order.
fn groups() -> Vec<(&'static str, Vec<i32>)> {
    vec![
        (
            "Nintendo",
            vec![18, 33, 19, 4, 22, 24, 21, 20, 5, 37, 41, 137, 130, 508],
        ),
        ("PlayStation", vec![7, 8, 38, 9, 46, 48, 167]),
        ("Sega", vec![29, 35, 23]),
        ("Xbox", XBOX.to_vec()),
        ("Computers", vec![13, 14, 6, 3, STEAM, XBOX_PC, EA, DECK]),
        ("Mobile", vec![39, 34]),
    ]
}

fn ordered_ids() -> Vec<i32> {
    let mut v: Vec<i32> = groups().into_iter().flat_map(|(_, ids)| ids).collect();
    v.push(LEGACY_XBOX);
    v
}

/// IGDB platforms only (no Steam, EA or other local ids): what a platform's catalogue can be browsed by.
pub fn browse_groups() -> Vec<(&'static str, Vec<i32>)> {
    groups()
        .into_iter()
        .map(|(b, ids)| (b, ids.into_iter().filter(|&i| i > 0).collect::<Vec<_>>()))
        .filter(|(_, ids)| !ids.is_empty())
        .collect()
}

/// Related tracking choices, without adding them to IGDB release metadata: the releases, then for Windows Steam, Xbox
/// PC and the Deck, for Linux or Mac Steam; space-separated, each once, first place kept.
pub fn suggestions(releases: &[i32]) -> String {
    let mut out: Vec<i32> = Vec::new();
    let mut add = |id: i32| {
        if !out.contains(&id) {
            out.push(id);
        }
    };
    releases.iter().for_each(|&r| add(r));
    if releases.contains(&6) {
        [STEAM, XBOX_PC, DECK].into_iter().for_each(&mut add);
    }
    if releases.contains(&3) || releases.contains(&14) {
        add(STEAM);
    }
    out.iter().map(i32::to_string).collect::<Vec<_>>().join(" ")
}

/// The Library filter keys of `ids`, each once in first-seen order.
pub fn filters(ids: &[i32]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut add = |s: String| {
        if !out.contains(&s) {
            out.push(s);
        }
    };
    for &id in ids {
        add(shared(id).map_or_else(|| format!("igdb-{id}"), str::to_string));
        if XBOX.contains(&id) {
            add("xbox".into());
        }
    }
    out
}

pub fn filter_name(key: &str, both: bool) -> String {
    if key == "igdb-6" {
        return "PC (manual)".into();
    }
    if let Some(rest) = key.strip_prefix("igdb-") {
        return crate::kt::to_long_or_null(rest)
            .and_then(|n| i32::try_from(n).ok())
            .and_then(name_of)
            .map_or_else(|| key.to_string(), str::to_string);
    }
    fmt::platform(key, both)
}

/// Ids drawn from the platform sprite rather than a logo file.
fn sprite(id: i32) -> Option<&'static str> {
    match id {
        XBOX_PC | LEGACY_XBOX => Some("xbox"),
        _ => None,
    }
}

const SHADED: [i32; 5] = [4, 13, 18, 24, 29];

fn logo_path(id: i32) -> String {
    match id {
        STEAM => "/platforms/steam.svg".into(),
        DECK => "/platforms/deck.svg".into(),
        EA => "/platforms/ea.svg".into(),
        7 | 169 => format!("/platforms/{id}.png"),
        _ => format!("/platforms/{id}.svg"),
    }
}

/// `logoPaths`: the served paths of the logo files (every named id the sprite does not draw).
pub fn logo_paths() -> BTreeSet<String> {
    names()
        .into_iter()
        .filter(|(i, _)| sprite(*i).is_none())
        .map(|(i, _)| logo_path(i))
        .collect()
}

pub fn icon(id: i32) -> String {
    if let Some(s) = sprite(id) {
        return platform_icons::use_icon(s);
    }
    let shape = match id {
        7 => "wordmark ps-wordmark",
        3 => "mark",
        _ => "wordmark",
    };
    let tone = if SHADED.contains(&id) {
        " shaded"
    } else if matches!(id, 3 | 11 | 12) {
        " silver"
    } else {
        " mono"
    };
    let version = if matches!(id, 4 | 13 | 23 | 35) { "?v=2" } else { "" };
    let symbol = if id == 7 {
        platform_icons::use_icon("ps4")
    } else {
        String::new()
    };
    format!(
        "{symbol}<img class=\"system-logo {shape}{tone}\" alt=\"\" src=\"{}{version}\"{}>",
        logo_path(id),
        html::img_attrs(html::ON_ERROR_DROP)
    )
}

/// The IGDB platform a tracked entry shows as when nothing else is known (Steam as PC, PS5 as PS5), or `None`.
pub fn tracked_id(platform: &str) -> Option<i32> {
    // `trackedIds` maps each tracked platform to the last id that names it ("xbox" is the legacy Xbox).
    SHARED_ORDER
        .iter()
        .rev()
        .copied()
        .find(|&id| shared(id) == Some(platform))
}

fn mark(sb: &mut String, colour: &str, name: &str, content: &str) {
    let label = esc(name);
    sb.push_str(&format!(
        "<span class=\"{colour}\" aria-label=\"{label}\" role=\"img\" title=\"{label}\">{content}</span>"
    ));
}

/// `name`: "Windows" for IGDB's PC, else the platform's name. Panics for an id with no name, as `getValue` throws.
pub fn name(id: i32) -> String {
    if id == 6 {
        return "Windows".into();
    }
    name_of(id)
        .unwrap_or_else(|| panic!("no platform named {id}"))
        .to_string()
}

pub fn colour(id: i32) -> &'static str {
    if let Some(s) = shared(id) {
        return s;
    }
    let in_group = |g: &str| groups().into_iter().any(|(b, ids)| b == g && ids.contains(&id));
    if id == 6 {
        "pc"
    } else if XBOX.contains(&id) {
        "xbox"
    } else if id == 137 {
        "nintendo3ds"
    } else if in_group("Nintendo") {
        "switch"
    } else if in_group("PlayStation") {
        "ps4"
    } else if in_group("Sega") {
        "mac"
    } else {
        "px"
    }
}

pub fn compact(id: i32) -> String {
    if id == 6 {
        platform_icons::use_icon("pc")
    } else if let Some(s) = shared(id) {
        platform_icons::use_icon(s)
    } else {
        library_icons::use_icon(id)
    }
}

pub fn card_mark(sb: &mut String, platform: &str, label: &str, edition: Option<i32>) {
    match edition {
        Some(e) => mark(sb, colour(e), &name(e), &compact(e)),
        None => {
            let icon = platform_icons::use_icon(platform);
            let content = if icon.is_empty() { esc(label) } else { icon };
            mark(sb, html::pcls(platform), label, &content)
        }
    }
}

pub fn card_marks(sb: &mut String, ids: &[i32]) {
    sb.push_str("<div class=\"gm manual-platforms\">");
    for id in ordered_ids() {
        if ids.contains(&id) {
            mark(sb, colour(id), name_of(id).expect("a named platform"), &compact(id));
        }
    }
    sb.push_str("</div>");
}

fn logo(sb: &mut String, id: Option<i32>, fallback: &str) {
    let name = esc(&id.map_or_else(|| fallback.to_string(), self::name));
    let icon = id.map(icon).unwrap_or_default();
    sb.push_str(&format!(
        "<span title=\"{name}\">{icon}<span class=\"platform-name\">{name}</span></span>"
    ));
}

/// The platforms a card or header shows: each tracked platform once, or its editions (each id once).
pub fn display_platforms(game: Option<&ReportGame>, platforms: &[String]) -> Vec<(String, Option<i32>)> {
    let mut seen: Vec<i32> = Vec::new();
    let mut out = Vec::new();
    let mut distinct: Vec<&String> = Vec::new();
    for p in platforms {
        if !distinct.contains(&p) {
            distinct.push(p);
        }
    }
    for platform in distinct {
        let editions = game.map(|g| g.editions(platform)).unwrap_or_default();
        if editions.is_empty() {
            match tracked_id(platform) {
                Some(id) if seen.contains(&id) => {}
                Some(id) => {
                    seen.push(id);
                    out.push((platform.clone(), None));
                }
                None => out.push((platform.clone(), None)),
            }
        } else {
            for id in editions {
                if !seen.contains(&id) {
                    seen.push(id);
                    out.push((platform.clone(), Some(id)));
                }
            }
        }
    }
    out
}

pub fn tracked_logos(sb: &mut String, platforms: &[String], game: Option<&ReportGame>) {
    sb.push_str("<a class=\"devices\" href=\"#platforms\"><span class=\"played-labels\">");
    for (platform, edition) in display_platforms(game, platforms) {
        logo(
            sb,
            edition.or_else(|| tracked_id(&platform)),
            &fmt::platform(&platform, false),
        );
    }
    sb.push_str("</span></a>");
}

pub fn labels(sb: &mut String, ids: &[i32]) {
    sb.push_str("<span class=\"played-labels\">");
    for id in ordered_ids() {
        if ids.contains(&id) {
            logo(sb, Some(id), name_of(id).expect("a named platform"));
        }
    }
    sb.push_str("</span>");
}

pub fn edit_button(sb: &mut String, entry: &PlayedChoice, releases: &[i32]) {
    let selected: Vec<String> = entry.platforms.iter().map(i32::to_string).collect();
    let label = if entry.platforms.is_empty() {
        String::new()
    } else {
        let names: Vec<&str> = entry
            .platforms
            .iter()
            .map(|&i| name_of(i).expect("a named platform"))
            .collect();
        format!(": {}", esc(&names.join(", ")))
    };
    sb.push_str(&format!(
        "<div class=\"edit played-edit\"><button type=\"button\" id=\"edit-played\" data-id=\"{}\"\n            data-releases=\"{}\" data-selected=\"{}\" aria-haspopup=\"dialog\" aria-label=\"Edit played platforms{label}\">",
        entry.igdb_id,
        suggestions(releases),
        selected.join(" ")
    ));
    if entry.platforms.is_empty() {
        sb.push_str("Set platform");
    } else {
        labels(sb, &entry.platforms);
    }
    sb.push_str(PENCIL);
    sb.push_str("</button>\n            <span class=\"msg\" role=\"status\"></span></div>");
}

pub const PENCIL: &str = r#"<svg class="pencil" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 16 17 3l4 4-13 13-5 1zM14 6l4 4"/></svg>"#;

pub fn tracked_header(sb: &mut String, d: &GameDetail, platforms: &[String]) {
    if d.game.keys.is_empty() || !platforms.iter().any(|p| platform_icons::ids().contains(&p.as_str())) {
        return tracked_logos(sb, platforms, Some(&d.game));
    }
    let releases = suggestions(
        &d.info()
            .into_iter()
            .flat_map(|i| i.releases.iter().map(|r| r.0))
            .collect::<Vec<_>>(),
    );
    sb.push_str(r#"<div class="edit tracked-platforms">"#);
    tracked_logos(sb, platforms, Some(&d.game));
    sb.push_str(&format!(r#"<button type="button" id="edit-tracked" data-releases="{releases}" aria-haspopup="dialog" aria-label="Change platforms" title="Change platforms">{PENCIL}</button>
            <span class="msg" role="status"></span></div>"#));
}

pub fn tracked_options(d: &GameDetail, platforms: &[String]) -> String {
    let editable: Vec<_> = platforms
        .iter()
        .map(String::as_str)
        .filter(|p| platform_icons::ids().contains(p))
        .collect();
    let mut out = format!(
        r#"<select id="tracked-platform" aria-label="Tracked entry"{}>"#,
        if editable.len() == 1 { " hidden" } else { "" }
    );
    let both = fmt::pc_both(editable.iter().copied());
    let join = |ids: &[i32]| ids.iter().map(i32::to_string).collect::<Vec<_>>().join(" ");
    for p in editable {
        let key = d
            .facts
            .iter()
            .find(|f| f.platform == p)
            .map(|f| crate::model::GameKey::new(&f.source, &f.source_game_id))
            .or_else(|| super::game_key::link_key(&d.game))
            .expect("tracked game has a key");
        let mut auto = d.game.automatic(p);
        if auto.is_empty() {
            auto.extend(tracked_id(p))
        }
        let label = if auto.is_empty() {
            fmt::platform(p, true)
        } else {
            auto.iter().copied().map(name).collect::<Vec<_>>().join(" + ")
        };
        let selected = d
            .game
            .platform_overrides
            .get(p)
            .map(|ids| join(ids))
            .unwrap_or_default();
        let entry = fmt::platform(p, both);
        let current = d.game.platform_name(p, both);
        let description = if entry == current {
            entry
        } else {
            format!("{entry} → {current}")
        };
        out.push_str(&format!(
            r#"<option value="{p}" data-key="{}" data-selected="{selected}" data-auto="{}" data-id="{}">{}</option>"#,
            esc(&html::key_str(&key)),
            esc(&label),
            join(&auto),
            esc(&description)
        ));
    }
    out.push_str(r#"</select><button type="button" class="auto-platform" aria-pressed="false">Automatic</button>"#);
    out
}

/// The "Played on" picker; with `tracked` (the game page's `trackedOptions` HTML, R3b) it is "Change platforms".
pub fn dialog(tracked: Option<&str>) -> String {
    let mut s = String::new();
    s.push_str(&format!(
        "<dialog id=\"played-picker\" aria-labelledby=\"played-title\"><form>\n            <div class=\"played-head\"><h2 id=\"played-title\">{}</h2><p></p></div>\n            <div class=\"played-scroll\">",
        if tracked.is_none() { "Played on" } else { "Change platforms" }
    ));
    if let Some(options) = tracked {
        s.push_str("<p class=\"muted\">Select all platforms you played on. Playtime stays combined.</p>");
        s.push_str(options);
    }
    s.push_str("<div id=\"platform-groups\">");
    for (brand, ids) in groups() {
        s.push_str(&format!(
            "<fieldset class=\"played-brand\"><legend>{brand}</legend><div class=\"played-options\">"
        ));
        for id in ids {
            let name = esc(name_of(id).expect("a named platform"));
            s.push_str(&format!(
                "<button type=\"button\" value=\"{id}\" aria-pressed=\"false\" aria-label=\"{name}\" title=\"{name}\">{}<span class=\"platform-name\">{name}</span></button>",
                icon(id)
            ));
        }
        s.push_str("</div></fieldset>");
    }
    s.push_str("</div>\n            <button type=\"button\" class=\"show-platforms quiet\" aria-controls=\"platform-groups\">Show all platforms</button></div>\n            <div class=\"played-footer\"><button type=\"button\" class=\"quiet\">Cancel</button><button type=\"submit\">Save</button></div>\n            </form></dialog>");
    s
}

pub const CSS: &str = r#"
.played-labels,.played-labels>span{display:flex;align-items:center;justify-content:center;gap:6px}
.played-labels{flex-wrap:wrap;gap:12px 18px;color:white;font-weight:600}
.played-labels svg,.played-options svg{width:18px;height:18px;fill:currentColor;flex:none}
.played-labels svg,.played-labels .system-logo.mark{width:28px;height:28px}
.played-labels .system-logo.wordmark{width:auto;max-width:136px;height:30px}
.played-labels .system-logo.wordmark.ps-wordmark{width:100px;height:auto}
.pencil{fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round}
#edit-played{color:var(--accent);min-height:44px;font-size:.88rem;max-width:100%}
.pencil{width:16px;height:16px;flex:none}
.played-edit .msg:empty,.tracked-platforms .msg:empty{display:none}
.band .tracked-platforms{flex-wrap:nowrap;gap:0;margin-top:0}
#edit-tracked{color:var(--accent);width:44px;min-height:44px;flex:none}
@media(max-width:700px){.band .tracked-platforms{justify-content:center}}
#tracked-platform,.auto-platform{width:100%;min-height:44px;margin-bottom:12px}
.auto-platform{background:var(--raised);border:1px solid var(--border);border-radius:12px;color:var(--text)}
.auto-platform[aria-pressed=true]{color:var(--accent);border-color:currentColor}
#played-picker{padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(94%,480px);max-height:90vh;max-height:90dvh;overflow:hidden;box-shadow:0 20px 64px #0006}
#played-picker::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#played-picker form{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.played-head{padding:20px 20px 14px}
.played-head h2{margin:0;font-size:1.35rem}
.played-head p{color:var(--muted);margin:4px 0 0;font-size:.92rem;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.played-scroll{overflow:auto;overscroll-behavior:contain;padding:0 16px 12px}
.played-options,#platform-groups.compact{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.played-options button{display:flex;align-items:center;justify-content:center;gap:8px;padding:8px 12px;min-height:48px;font-size:.86rem;border-radius:999px;background:var(--raised);border:1px solid var(--border);color:var(--text)}
.played-options button[aria-pressed=true]{background:var(--btn);border-color:var(--btn);color:var(--btnfg)}
.played-options button:focus-visible{outline-offset:1px}
.system-logo{display:block;object-fit:contain;width:22px;height:22px;flex:none}
.system-logo.wordmark{width:72px;height:20px}
.played-options .system-logo.wordmark{width:min(96px,100%);height:28px}
.played-options button:is([value="4"],[value="508"],[value="130"],[value="23"],[value="34"],[value="-5"]) .system-logo{width:min(112px,100%)}
/* The original PlayStation lettering occupies rows 340–440 of the 512px square. */
.system-logo.wordmark.ps-wordmark{object-fit:cover;object-position:center 82.8%;width:68px;height:auto;aspect-ratio:4.94;flex-shrink:1;min-width:0}
.played-options .system-logo.ps-wordmark{width:80px}
.played-options button[value="14"] .system-logo{height:23px}
.played-options .system-logo.mark{height:26px;width:26px}
.wordmark+.platform-name{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
.system-logo.mono{filter:brightness(0)}
.system-logo.shaded{filter:grayscale(1) contrast(1.25)}
.system-logo.silver{filter:grayscale(1) invert(1) contrast(1.6)}
.played-labels .system-logo.mono,.played-options button[aria-pressed=true] .mono{filter:brightness(0) invert(1)}
.played-labels .system-logo.silver,.played-options button[aria-pressed=true] .silver{filter:grayscale(1) brightness(1.35)}
.played-labels .system-logo.shaded,.played-options button[aria-pressed=true] .shaded{filter:grayscale(1) invert(1) contrast(1.6)}
@media(prefers-color-scheme:dark){
 .system-logo.mono{filter:brightness(0) invert(1)}
 .system-logo.silver{filter:grayscale(1) brightness(1.35)}
 .played-options button[aria-pressed=true] .silver{filter:grayscale(1) invert(1) contrast(1.6)}
 .system-logo.shaded{filter:grayscale(1) invert(1) contrast(1.6)}
 .played-options button[aria-pressed=true] .mono{filter:brightness(0)}
 .played-options button[aria-pressed=true] .shaded{filter:grayscale(1) contrast(1.6)}
}

.played-brand{border:0;min-width:0;padding:0;margin:0 0 16px}
.played-brand:last-child{margin-bottom:4px}
.played-brand legend{font-size:.9rem;font-weight:600;color:var(--muted);padding:0 4px 7px}
.played-options button[hidden],.played-scroll [hidden]{display:none}
.compact .played-brand,.compact .played-options{display:contents}
.compact legend{display:none}
.played-scroll .show-platforms{min-height:44px;width:100%;margin-top:12px;color:var(--accent)}
.played-footer{display:flex;gap:10px;border-top:1px solid var(--border);padding:14px 16px}
.played-footer button{flex:1;border-radius:24px;min-height:44px}
.played-footer button[type=submit]{flex:2}
@media(max-width:370px){.played-options button{padding:6px;gap:4px;font-size:.8rem}}
@media(max-width:700px){.played-edit{justify-content:center}}
"#;
