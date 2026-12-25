//! `report/Html.kt`: the report page (one self-contained HTML document from query results, inline CSS and script) and
//! the helpers every page shares ([`esc`], tiles, chips, the utility pages). Every piece of text that came from outside
//! (game names, errors, ids) goes through [`esc`]. No I/O: the host supplies [`ReportData`] and a CSRF value.
//!
//! The visual design follows the open-source Trakt web client's tones (see the Kotlin file for the sources); the CSS
//! is the Kotlin file's, byte for byte.

use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::sync::LazyLock;

use super::art_view::{ArtRef, SgdbAttention, igdb_cover};
use super::continue_playing::Entry;
use super::jvm_json::J;
use super::played_choice::PlayedChoice;
use super::report_data::{KeyRef, ReportData, ReportDay, ReportGame, ReportKey, ReportTotal, fixes, fmt, weeks};
use super::server_panel::ServerStatus;
use super::want_to_play::{self, WantToPlay};
use super::{
    ach_view, brand, bulk_played_view, continue_playing, discover_view, favicon, game_filter, game_header, game_key,
    heatmap, hero, igdb_view, library_icons, library_spotlight, motion, overview, platform_charts, platform_icons,
    play_shelves, played_platforms, rating_prompt, replay, replay_page, server_panel, story_view, web_scripts,
};
use crate::art::ArtRole;
use crate::igdb::IgdbCandidate;
use crate::setup::{self, Integration, nintendo};
use crate::sources::ea;
use crate::text::{cmp_utf16, lowercase};
use crate::zone::{Instant, LocalDate, Zone};

/// `StringBuilder.append` for the page builders: `sb.a(x).a(y)`.
pub trait Push {
    fn a(&mut self, s: impl AsRef<str>) -> &mut Self;
}

impl Push for String {
    fn a(&mut self, s: impl AsRef<str>) -> &mut String {
        self.push_str(s.as_ref());
        self
    }
}

/// `esc`: `&`, `<`, `>`, `"` and `'` as entities.
pub fn esc(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 16);
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(c),
        }
    }
    out
}

/// `esc(null)`.
pub fn esc_opt(s: Option<&str>) -> String {
    s.map(esc).unwrap_or_default()
}

/// Ids of the games that have both a `steam` and a `pc` platform (from totals and days alike); their PC labels name
/// the source.
fn pc_both_games(data: &ReportData) -> BTreeSet<i32> {
    let mut plats: HashMap<i32, HashSet<&str>> = HashMap::new();
    for t in &data.totals {
        plats.entry(t.game_id).or_default().insert(&t.platform);
    }
    for d in &data.days {
        plats.entry(d.game_id).or_default().insert(&d.platform);
    }
    plats
        .into_iter()
        .filter(|(_, p)| fmt::pc_both(p.iter().copied()))
        .map(|(id, _)| id)
        .collect()
}

/// `setup`: what Settings may show for each `Setup.SHOWN_KEYS` key (plain values in full, secrets masked, None when
/// unset); None leaves the setup cards out.
pub type SetupShown = BTreeMap<String, Option<String>>;

/// `render`: the report page.
pub fn render(
    data: &ReportData,
    csrf: &str,
    zone: &Zone,
    setup: Option<&SetupShown>,
    server: Option<&ServerStatus>,
) -> String {
    let games_by_id: HashMap<i32, &ReportGame> = data.games.iter().map(|g| (g.id, g)).collect();
    let today = weeks::today(data.now, zone);
    let this_monday = weeks::monday(today);
    let last_monday = this_monday.plus_days(-7);
    let mut days_by_date: HashMap<String, Vec<&ReportDay>> = HashMap::new();
    for d in &data.days {
        days_by_date.entry(d.date.clone()).or_default().push(d);
    }
    let both = pc_both_games(data);
    let mut sessions_by_day: HashMap<(i32, String, String), Vec<String>> = HashMap::new();
    for s in &data.sessions {
        let Some(gid) = s.game_id else { continue };
        let Some(start) = parse_instant(&s.start) else { continue };
        let end = s.end.as_deref().and_then(parse_instant);
        let range = format!(
            "{}–{}",
            fmt::clock(start, zone),
            end.map(|e| fmt::clock(e, zone)).unwrap_or_default()
        );
        sessions_by_day
            .entry((gid, s.platform.clone(), start.date(zone).to_string()))
            .or_default()
            .push(range);
    }

    let this_total = week_total(&days_by_date, this_monday);
    let last_total = week_total(&days_by_date, last_monday);
    let this_games = week_games(&days_by_date, this_monday);
    let attention = data.sources.iter().filter(|s| s.last_run_ok == Some(false)).count();

    let historical = historical_games(data);
    let mut sb = String::with_capacity(64 * 1024);
    sb.a("<!DOCTYPE html>\n<html lang=\"en-GB\"><head><meta charset=\"utf-8\">");
    sb.a("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">");
    sb.a("<meta name=\"color-scheme\" content=\"light dark\"><meta name=\"referrer\" content=\"no-referrer\">")
        .a(favicon::LINK);
    sb.a("<meta name=\"csrf\" content=\"").a(esc(csrf)).a("\">");
    sb.a("<title>Playd</title><style>")
        .a(&*CSS)
        .a(ach_view::CSS)
        .a(&*story_view::CSS)
        .a(game_filter::CSS)
        .a(platform_charts::CSS);
    sb.a(heatmap::CSS)
        .a(hero::CSS)
        .a(overview::CSS)
        .a(&*rating_prompt::CSS)
        .a(discover_view::CSS)
        .a(bulk_played_view::CSS);
    sb.a(play_shelves::CSS).a(&*motion::CSS).a("</style></head><body>");
    // A `mutableSetOf` (insertion order): the played games' platforms, the Xbox editions, then the overrides.
    let mut icon_ids: Vec<i32> = Vec::new();
    let mut add_icon = |id: i32| {
        if !icon_ids.contains(&id) {
            icon_ids.push(id);
        }
    };
    for h in &historical {
        h.platforms.iter().for_each(|p| add_icon(*p));
    }
    for g in &data.games {
        g.xbox_platforms().into_iter().for_each(&mut add_icon);
    }
    for prefs in data.game_prefs.values() {
        for ids in prefs.platform_overrides.values() {
            ids.iter().for_each(|p| add_icon(*p));
        }
    }
    sb.a(platform_icons::sprite()).a(library_icons::sprite(&icon_ids));
    sb.a(&*overview::MARKS)
        .a(&*overview::RELOAD)
        .a("<main class=\"report\" id=\"overview\">");

    // "Updated" is the data's age: the latest successful run of any source; with no successful run yet there is
    // nothing to date.
    let updated = data
        .sources
        .iter()
        .filter_map(|s| s.last_ok.as_deref().and_then(parse_instant))
        .max();
    let updated_html = match updated {
        None => "No data collected yet".to_string(),
        Some(u) => format!(
            "Updated <time id=\"upd\" datetime=\"{}\" title=\"{}\">{}</time>",
            esc(&u.to_string()),
            esc(&format!("{} ({})", fmt::date_time(u, zone), zone.id())),
            esc(&fmt::ago(u, data.now))
        ),
    };
    let title = format!("<div><h1>{}</h1></div>", brand::PLAYD_LOGO);
    let status = if attention > 0 {
        "warning"
    } else if updated.is_none() {
        "waiting"
    } else {
        "ready"
    };
    let year = replay::default_year(data.now, zone).to_string();
    let nav = [r##"<nav aria-label="Sections"><a href="#overview">Overview</a><a href="#continue">Continue Playing</a><a href="#want">Start Playing</a><a href="#activity">Activity</a><a href=""##, replay_page::PATH, r#"" class="replay">"#, brand::PLAYD_REPLAY, &year, r##" Replay</a>
            <a href="#sources" class="sync "##, status, r#"" aria-label="Sources" title="Sources"><span>"#, &updated_html, r#"</span></a></nav>"#].concat();
    let last_played = hero::last_played(data, zone);
    hero::header(&mut sb, data, last_played.as_ref(), today, &both, &title, &nav);

    // Hero strip.
    sb.a("<div class=\"hero\">");
    let comparison = if this_total == 0 && last_total == 0 {
        if this_games == 1 {
            "1 game".to_string()
        } else {
            format!("{this_games} games")
        }
    } else if this_total == last_total {
        "Same as last week".to_string()
    } else {
        "vs last week".to_string()
    };
    stat(
        &mut sb,
        "This week",
        &fmt::minutes(this_total),
        &comparison,
        true,
        Some(&game_header::CALENDAR_ICON),
        Some("#this-week"),
        this_total - last_total,
    );
    total_tile(&mut sb, &data.totals);
    platform_charts::games_tile(&mut sb, data);
    let completed = overview::completed_count(
        data,
        historical
            .iter()
            .filter(|h| data.played_completions.contains_key(&h.page_key()))
            .count(),
    );
    overview::completion(&mut sb, data, completed);
    sb.a("</div>");
    if attention > 0 {
        sb.a("<p class=\"banner bad\" role=\"alert\">");
        sb.a(if attention == 1 {
            "1 source needs attention".to_string()
        } else {
            format!("{attention} sources need attention")
        });
        sb.a(". <a href=\"#sources\">See sources</a></p>");
    }
    if !data.items.is_empty() {
        let n = data.items.len();
        sb.a("<p class=\"banner\"><a href=\"#resolve\">")
            .a(n.to_string())
            .a(if n == 1 { " item" } else { " items" })
            .a(" to resolve</a></p>");
    }

    let mut totals_by_game: BTreeMap<i32, Vec<ReportTotal>> = BTreeMap::new();
    for t in &data.totals {
        totals_by_game.entry(t.game_id).or_default().push(t.clone());
    }
    let mut rows: Vec<Row> = data
        .games
        .iter()
        .map(|g| {
            let mut totals = totals_by_game.get(&g.id).cloned().unwrap_or_default();
            totals.sort_by(|a, b| cmp_utf16(&a.platform, &b.platform));
            Row::new(
                g.with_overrides(data.game_prefs.get(&g.id)),
                totals,
                ach_view::span(data.ach.get(&g.id).map(Vec::as_slice), zone),
                data.reported_last.get(&g.id).copied(),
            )
        })
        .collect();
    rows.sort_by(|a, b| {
        cmp_utf16(
            b.sort_last().as_deref().unwrap_or(""),
            a.sort_last().as_deref().unwrap_or(""),
        )
        .then_with(|| (b.lifetime() + b.tracked()).cmp(&(a.lifetime() + a.tracked())))
        .then_with(|| cmp_utf16(&lowercase(&a.game.name), &lowercase(&b.game.name)))
    });
    let recent = continue_playing::recent(data, zone);
    continue_section(
        &mut sb,
        data,
        &rows,
        today,
        &continue_playing::active(data, &recent, zone),
    );
    let prompts = rating_prompt::candidates(data, &recent, &historical, zone, &totals_by_game);
    for p in &prompts {
        rating_prompt::render(&mut sb, p);
    }
    sb.a(r#"<details class="breakdown"><summary class="play-week">"#)
        .a(&*game_header::CALENDAR_CHECK);
    play_shelves::week_summary(&mut sb, this_monday, today, &days_by_date);
    play_shelves::week_summary(&mut sb, last_monday, today, &days_by_date);
    sb.a("</summary>").a(overview::WEEK_SWITCH);
    week(
        &mut sb,
        "This week",
        this_monday,
        today,
        true,
        &days_by_date,
        &games_by_id,
        &sessions_by_day,
        &both,
        data,
    );
    week(
        &mut sb,
        "Last week",
        last_monday,
        today,
        false,
        &days_by_date,
        &games_by_id,
        &sessions_by_day,
        &both,
        data,
    );
    sb.a("</details>");
    want_section(&mut sb, data, today);

    sb.a("<section id=\"activity\"><h2>Activity</h2>");
    heatmap::render(&mut sb, data, today, &both);
    sb.a("</section>");
    if !data.items.is_empty() {
        resolve_section(&mut sb, data, zone);
    }
    sb.a([
        r#"<section id="discover"><h2>Discover</h2><div id="discover-content">"#,
        overview::LOADER,
        r#"</div>
            <p id="discover-status" class="msg" role="status"></p></section>"#,
    ]
    .concat());
    let spotlight = library_spotlight::slides(
        data,
        today,
        last_played.as_ref().map(|p| p.game.id),
        &historical,
        &totals_by_game,
    );
    games_section(
        &mut sb,
        data,
        today,
        &both,
        zone,
        &rows,
        &historical,
        completed,
        &spotlight,
    );
    sb.a(r#"<section id="settings"><h2>Settings</h2><h3>Sources</h3>"#);
    source_status(&mut sb, data, zone, attention);
    accounts(&mut sb, data, setup);
    if let Some(server) = server {
        server_panel::render(&mut sb, server, data.now, zone);
    }
    sb.a("</section>");

    sb.a("<footer class=\"muted\">Days are local (").a(esc(zone.id())).a("); weeks run Monday to Sunday. Time comes from each platform's own totals, so a day's minutes are exact only where a session time is shown. Game artwork loads from SteamGridDB, IGDB and the platforms' image servers.</footer>");
    sb.a("</main>").a(overview::toolbar());
    sb.a(r#"<dialog id="pick-dialog" aria-labelledby="pick-name"><form method="dialog"><button aria-label="Close"><svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true"><path d="M5 5 15 15M5 15 15 5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg></button></form><div></div></dialog>"#);
    sb.a(bulk_played_view::dialog());
    sb.a("<script>")
        .a(web_scripts::PLAY_SHELVES)
        .a(web_scripts::WANT_ORDER)
        .a(&*JS)
        .a(heatmap::JS)
        .a(platform_charts::JS)
        .a(overview::JS);
    sb.a(web_scripts::BULK_PLAYED);
    if !prompts.is_empty() {
        sb.a(web_scripts::PREFERENCE_CONTROLS).a(web_scripts::RATING_PROMPT);
    }
    sb.a(motion::JS);
    if setup.is_some() || server.is_some() {
        sb.a(web_scripts::SETTINGS);
    }
    sb.a("</script></body></html>");
    sb
}

/// The way back to the report: an SVG arrow centred with the text.
const BACK_ICON: &str = r#"<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true"><path d="M13 8H3M7.5 3.5 3 8l4.5 4.5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>"#;
pub const BACK: &str = concat!(
    r#"<a class="back" href="/">"#,
    r#"<svg viewBox="0 0 16 16" width="14" height="14" aria-hidden="true"><path d="M13 8H3M7.5 3.5 3 8l4.5 4.5" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>"#,
    "Back to report</a>"
);

/// `secondaryHeader(title, href, label)`.
pub fn secondary_header(title: &str, href: Option<&str>, label: &str) -> String {
    let mut sb = String::from(r#"<header class="secondary">"#);
    if let Some(h) = href {
        sb.a(format!(r#"<a href="{}">{BACK_ICON}{}</a>"#, esc(h), esc(label)));
    }
    sb.a(brand::PLAYD_LOGO).a("</header><h1>").a(esc(title)).a("</h1>");
    sb
}

fn utility_head(title: &str) -> String {
    format!(
        "<!DOCTYPE html><html lang=\"en-GB\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><meta name=\"color-scheme\" content=\"light dark\">{}<title>{title}</title><style>{}</style></head><body><main class=\"utility\">",
        favicon::LINK,
        *CSS
    )
}

/// The page for a game that no longer exists, or an address that is not a game: no data, a way back.
pub fn not_found() -> String {
    format!(
        "{}{}<p class=\"banner\">There is no game at this address. Games can be merged or split, so an old link can stop working.</p><p>{BACK}</p></main></body></html>",
        utility_head("Game not found - Playd"),
        secondary_header("Game not found", None, "Back to report")
    )
}

/// The page for a request without a valid token: no data.
pub fn unauthorized() -> String {
    format!(
        "{}{}<p class=\"banner bad\" role=\"alert\">This page needs an access link.</p><p>Open Playd on the SHIELD and scan the code from <strong>Show phone link</strong> for local access or <strong>Show Tailscale link</strong> with Tailscale connected. On the Mac, run <code>tools/open-report</code>.</p></main></body></html>",
        utility_head("Playd"),
        secondary_header("Access link required", None, "Back to report")
    )
}

/// The home server's page for a browser without the cookie: a code from `playd setup-code` signs it in.
pub fn sign_in() -> String {
    let mut s = utility_head("Sign in - Playd");
    s.a(secondary_header("Sign in", None, "Back to report"));
    s.a("<p>On the computer that runs Playd, get a sign-in code:</p><pre><code>docker exec playd playd setup-code</code></pre>");
    s.a("<p class=\"muted small\">A code works once, for 15 minutes. Without Docker, run <code>playd setup-code</code> where Playd is installed.</p>");
    s.a("<form class=\"setup\" data-sign-in><label class=\"setup-field\"><span>Code</span><input name=\"code\" autocomplete=\"one-time-code\" ");
    s.a("autocapitalize=\"characters\" spellcheck=\"false\" placeholder=\"ABCD-EFGH\" required></label>");
    s.a("<p><button type=\"submit\" class=\"signin-btn\">Sign in</button> <span class=\"setup-msg\" role=\"status\"></span></p></form>");
    s.a("<section data-first-token hidden><p class=\"banner\" role=\"status\">Signed in. This is the first sign-in, so here is the receiver token once.</p>");
    s.a("<p>The Mac agent and the tools send data with it. Keep it private: it opens everything. <code>playd token</code> prints it again.</p>");
    s.a("<pre style=\"white-space:pre-wrap;word-break:break-all\"><code data-token></code></pre><p><a href=\"/#settings\">Continue to Settings</a> to add your accounts and keys.</p></section>");
    s.a("<script>")
        .a(web_scripts::SIGN_IN)
        .a("</script></main></body></html>");
    s
}

/// `GET /ea-signin` in a browser (no data): the EA sign-in needs the phone app.
pub fn ea_sign_in_help() -> String {
    let mut s = utility_head("Sign in to EA - Playd");
    s.a(secondary_header("Sign in to EA", None, "Back to report"));
    s.a("<p>EA's sign-in can't be read by a web page, so it is done in the <strong>Playd app on your phone</strong>: open the report there, go to ");
    s.a("Settings and choose <strong>Sign in to EA</strong>.</p>");
    s.a("<p>On the Mac, run <code>swift tools/auth-ea.swift</code> instead.</p><p>")
        .a(BACK)
        .a("</p></main></body></html>");
    s
}

/// The "Total playtime" tile: every game's time on every platform, in whole hours ("Over …" when any figure is a lower
/// bound); under it the same in days, and how many games have play of unknown length.
pub fn total_tile(sb: &mut String, totals: &[ReportTotal]) {
    let minutes: i32 = totals
        .iter()
        .map(|t| t.lifetime_minutes.unwrap_or(0) + t.tracked_minutes)
        .sum();
    let at_least = totals.iter().any(|t| t.lifetime_at_least);
    let h = minutes / 60;
    let hours = if h == 1 {
        "1 hour".to_string()
    } else {
        format!("{} hours", server_panel::grouped(i64::from(h)))
    };
    let value = if h > 0 {
        if at_least { format!("Over {hours}") } else { hours }
    } else {
        fmt::minutes_at_least(minutes, at_least)
    };
    let days = minutes / (60 * 24);
    let unk: HashSet<i32> = totals.iter().filter(|t| t.unknown()).map(|t| t.game_id).collect();
    let mut sub: Vec<String> = Vec::new();
    if days > 0 {
        sub.push(format!(
            "about {}",
            if days == 1 {
                "1 day".to_string()
            } else {
                format!("{} days", server_panel::grouped(i64::from(days)))
            }
        ));
    }
    if !unk.is_empty() {
        let n = unk.len();
        sub.push(format!(
            "plus {} of unknown length",
            if n == 1 {
                "1 game".to_string()
            } else {
                format!("{n} games")
            }
        ));
    }
    stat(
        sb,
        "Total playtime",
        &value,
        &sub.join(" · "),
        false,
        Some(&game_header::CLOCK),
        Some("#activity"),
        0,
    );
}

#[allow(clippy::too_many_arguments)]
pub fn stat(
    sb: &mut String,
    label: &str,
    value: &str,
    sub: &str,
    lead: bool,
    icon: Option<&str>,
    href: Option<&str>,
    delta: i32,
) {
    sb.a("<div class=\"stat").a(if lead { " lead" } else { "" }).a("\">");
    if let Some(h) = href {
        sb.a("<a href=\"").a(esc(h)).a("\">");
    }
    if let Some(i) = icon {
        sb.a("<span class=\"metric-icon\">").a(i);
    }
    sb.a("<span class=\"muted\">").a(esc(label)).a("</span>");
    if icon.is_some() {
        sb.a("</span>");
    }
    sb.a("<strong>").a(esc(value)).a("</strong>");
    if !sub.is_empty() {
        sb.a(r#"<span class="muted">"#);
        if delta != 0 {
            let up = delta > 0;
            let time = fmt::minutes(delta.abs());
            let direction = if up { "up" } else { "down" };
            let arrow = if up { "↗" } else { "↘" };
            sb.a(format!(r#"<span class="trend {direction}" role="img" aria-label="{direction} {time}">{arrow}&#xfe0e; {time}</span> "#));
        }
        sb.a(esc(sub)).a("</span>");
    }
    if href.is_some() {
        sb.a("</a>");
    }
    sb.a("</div>");
}

fn week_total(by_date: &HashMap<String, Vec<&ReportDay>>, monday: LocalDate) -> i32 {
    weeks::dates(monday)
        .iter()
        .map(|d| by_date.get(d).map_or(0, |l| l.iter().map(|r| r.minutes).sum()))
        .sum()
}

fn week_games(by_date: &HashMap<String, Vec<&ReportDay>>, monday: LocalDate) -> usize {
    let ids: HashSet<i32> = weeks::dates(monday)
        .iter()
        .flat_map(|d| by_date.get(d).into_iter().flatten())
        .map(|r| r.game_id)
        .collect();
    ids.len()
}

/// `Instant.parse`, None when it fails.
pub fn parse_instant(s: &str) -> Option<Instant> {
    Instant::parse(s)
}

// ---- platforms and tiles ----

const PLATFORMS: [&str; 12] = [
    "steam",
    "ea",
    "deck",
    "mac",
    "ps5",
    "ps4",
    "switch2",
    "switch",
    "nintendo3ds",
    "xbox",
    "pc",
    "android",
];

/// A CSS class for a platform id: only known ids; anything else gets the neutral colour.
pub fn pcls(p: &str) -> &str {
    if PLATFORMS.contains(&p) { p } else { "px" }
}

/// `chip(sb, platform, both, editions)`.
pub fn chip(sb: &mut String, platform: &str, both: bool, editions: &[i32]) {
    if editions.len() > 1 {
        sb.a(r#"<span class="platform-chips">"#);
        for id in editions {
            chip(sb, platform, both, &[*id]);
        }
        sb.a("</span>");
        return;
    }
    let edition = editions.first().copied();
    let p: &str = match edition {
        Some(e) => played_platforms::colour(e),
        None => platform,
    };
    sb.a("<span class=\"chip ").a(pcls(p)).a("\">");
    sb.a(edition.map_or_else(|| platform_icons::use_icon(p), played_platforms::compact));
    sb.a(esc(
        &edition.map_or_else(|| fmt::platform(p, both), played_platforms::name)
    ))
    .a("</span>");
}

/// Up to two initials, a stand-in for a poster.
pub fn monogram(name: &str) -> String {
    let mut out = String::new();
    let mut count = 0;
    let mut at_start = true;
    for c in name.chars() {
        if count >= 2 {
            break;
        }
        if crate::text::is_letter_or_digit(c) {
            if at_start {
                // `Character.toUpperCase(int)`: one code point, unchanged when the full mapping is longer.
                let mut up = c.to_uppercase();
                let u = match (up.next(), up.next()) {
                    (Some(u), None) => u,
                    _ => c,
                };
                out.push(u);
                count += 1;
            }
            at_start = false;
        } else {
            at_start = true;
        }
    }
    if out.is_empty() { "?".into() } else { out }
}

/// What a failed tile image does: drop the image and show the monogram under it.
pub const ON_ERROR_TILE: &str = "this.parentNode.classList.add('na');this.remove()";
/// The big poster's: its sharper copy failed, so it falls back once to the tile's own address, then to the monogram.
pub const ON_ERROR_LARGE: &str = "var s=this.dataset.src;if(s){delete this.dataset.src;this.src=s}else{this.parentNode.classList.add('na');this.remove()}";
pub const ON_ERROR_LOGO: &str = "var h=this.parentNode;h.className='';h.textContent=this.alt";
pub const ON_ERROR_DROP: &str = "this.remove()";

/// The attributes every artwork `<img>` has: lazy, async decoded, and no Referer sent to the image host.
pub fn img_attrs(onerror: &str) -> String {
    format!(" loading=\"lazy\" decoding=\"async\" referrerpolicy=\"no-referrer\" onerror=\"{onerror}\"")
}

/// The game's tile: its poster over the platform colour and the monogram, else the plain monogram tile. `big` is the
/// detail page's larger poster.
pub fn tile(
    sb: &mut String,
    name: &str,
    platform: &str,
    big: bool,
    art: Option<&ArtRef>,
    attention: Option<SgdbAttention>,
) {
    let big_cls = if big { "big " } else { "" };
    if let Some(art) = art {
        let (mut w, mut h) = (42, 62);
        if big {
            if art.height * 5 >= art.width * 6 {
                (w, h) = (120, 180);
            } else {
                w = 150;
                h = 60.max(hero::java_round(
                    150.0 * f64::from(art.height) / f64::from(art.width.max(1)),
                ));
            }
        }
        sb.a("<span class=\"tile art ")
            .a(big_cls)
            .a(pcls(platform))
            .a("\" style=\"--w:")
            .a(w.to_string())
            .a("px;--h:")
            .a(h.to_string())
            .a("px\">");
        let large = art.large.as_ref().filter(|l| big && **l != art.src);
        sb.a("<img src=\"").a(esc(large.unwrap_or(&art.src))).a("\"");
        if large.is_some() {
            sb.a(" data-src=\"").a(esc(&art.src)).a("\"");
        }
        sb.a(" width=\"")
            .a(w.to_string())
            .a("\" height=\"")
            .a(h.to_string())
            .a("\"");
        sb.a(img_attrs(if large.is_some() { ON_ERROR_LARGE } else { ON_ERROR_TILE }));
        sb.a(" alt=\"")
            .a(esc(name))
            .a("\"><b aria-hidden=\"true\">")
            .a(esc(&monogram(name)))
            .a("</b>")
            .a(badge(attention))
            .a("</span>");
        return;
    }
    if attention.is_some() {
        sb.a("<span class=\"tile ")
            .a(big_cls)
            .a(pcls(platform))
            .a("\"><span aria-hidden=\"true\">")
            .a(esc(&monogram(name)))
            .a("</span>");
        sb.a(badge(attention)).a("</span>");
        return;
    }
    sb.a("<span class=\"tile ")
        .a(big_cls)
        .a(pcls(platform))
        .a("\" aria-hidden=\"true\">")
        .a(esc(&monogram(name)))
        .a("</span>");
}

/// The small mark in a tile's corner when the game's SteamGridDB or IGDB match needs the user.
pub fn badge(a: Option<SgdbAttention>) -> String {
    match a {
        None => String::new(),
        Some(a) => {
            let l = esc(a.label());
            format!(r#"<i class="warn" role="img" title="{l}" aria-label="{l}">{PICK_ICON}</i>"#)
        }
    }
}

const PICK_ICON: &str = r#"<svg viewBox="0 0 16 16" aria-hidden="true" focusable="false"><path d="M5.3 5.6a2.7 2.7 0 1 1 3.9 2.4c-.8.4-1.2.9-1.2 1.8v.5"/><circle cx="8" cy="13" r="1.05"/></svg>"#;

// ---- weeks ----

#[allow(clippy::too_many_arguments)]
fn week(
    sb: &mut String,
    title: &str,
    monday: LocalDate,
    today: LocalDate,
    current: bool,
    by_date: &HashMap<String, Vec<&ReportDay>>,
    games: &HashMap<i32, &ReportGame>,
    sessions: &HashMap<(i32, String, String), Vec<String>>,
    both: &BTreeSet<i32>,
    data: &ReportData,
) {
    let art = &data.art;
    let id = if current { "this-week" } else { "last-week" };
    let total = week_total(by_date, monday);
    sb.a("<section id=\"")
        .a(id)
        .a("\"><h2>")
        .a(esc(title))
        .a(" <span class=\"sub\">");
    sb.a(esc(&fmt::day_label(monday)))
        .a(" to ")
        .a(esc(&fmt::day_label(monday.plus_days(6))))
        .a("</span>");
    sb.a("<span class=\"total\">")
        .a(esc(&fmt::minutes(total)))
        .a("</span></h2>");
    let all_platforms: HashSet<&str> = by_date.values().flatten().map(|d| d.platform.as_str()).collect();
    platform_charts::day_bars(sb, monday, today, by_date, fmt::pc_both(all_platforms));
    let mut shown = 0;
    let name_of = |id: i32| games.get(&id).map_or_else(String::new, |g| g.name.clone());
    for i in (0..=6).rev() {
        let d = monday.plus_days(i);
        if d > today {
            continue;
        }
        let mut rows: Vec<&ReportDay> = by_date.get(&d.to_string()).cloned().unwrap_or_default();
        rows.sort_by(|a, b| {
            b.minutes
                .cmp(&a.minutes)
                .then_with(|| cmp_utf16(&name_of(a.game_id), &name_of(b.game_id)))
        });
        shown += 1;
        sb.a("<div class=\"day")
            .a(if rows.is_empty() { " idle" } else { "" })
            .a("\"><h3>")
            .a(esc(&fmt::day_label(d)));
        if d == today {
            sb.a(" <span class=\"pill today\">today</span>");
        }
        let day_total = if rows.is_empty() {
            String::new()
        } else {
            esc(&fmt::minutes(rows.iter().map(|r| r.minutes).sum()))
        };
        sb.a("<span class=\"total\">").a(day_total).a("</span></h3>");
        if rows.is_empty() {
            sb.a("<p class=\"muted none\">No play recorded.</p>");
        } else {
            sb.a("<ul class=\"rows\">");
            for r in rows {
                let g = games.get(&r.game_id).copied();
                let name = g.map_or("Unknown game", |g| g.name.as_str());
                sb.a("<li class=\"row\">");
                let a = art.get(&r.game_id);
                tile(
                    sb,
                    name,
                    &r.platform,
                    false,
                    a.and_then(|a| a.tile()),
                    a.and_then(|a| a.attention),
                );
                sb.a("<div class=\"rb\"><div class=\"rn\">");
                name_link(sb, g, name, None);
                sb.a("</div><div class=\"rm\">");
                chip(sb, &r.platform, both.contains(&r.game_id), &[]);
                if let Some(ss) = sessions.get(&(r.game_id, r.platform.clone(), r.date.clone()))
                    && !ss.is_empty()
                {
                    sb.a(" <span class=\"muted\">").a(esc(&ss.join(", "))).a("</span>");
                }
                sb.a("</div></div><div class=\"rt\">");
                if r.known {
                    sb.a(esc(&fmt::minutes(r.minutes)));
                } else {
                    sb.a("<span class=\"muted\">played, time unknown</span>");
                }
                sb.a("</div></li>");
            }
            sb.a("</ul>");
        }
        sb.a("</div>");
    }
    if shown == 0 {
        sb.a("<p class=\"muted\">No days yet.</p>");
    }
    sb.a("</section>");
}

// ---- items to resolve ----

fn resolve_section(sb: &mut String, data: &ReportData, zone: &Zone) {
    sb.a("<section id=\"resolve\"><h2>Items to resolve</h2>");
    if data.items.is_empty() {
        sb.a("<p class=\"muted\">Nothing to resolve. When a console was on but the game can't be worked out, the time shows up here and you can name the game.</p>");
    } else {
        for it in &data.items {
            let start = parse_instant(&it.start);
            let end = it.end.as_deref().and_then(parse_instant);
            let when = match start {
                None => it.start.clone(),
                Some(s) => format!(
                    "{}{}",
                    fmt::date_time(s, zone),
                    end.map(|e| format!("–{}", fmt::clock(e, zone))).unwrap_or_default()
                ),
            };
            sb.a("<div class=\"item\" data-device=\"")
                .a(esc(&it.device))
                .a("\" data-start=\"")
                .a(esc(&it.start))
                .a("\"><div><strong>");
            sb.a(esc(&fmt::platform(&it.device, false)))
                .a("</strong> <span class=\"muted\">")
                .a(esc(&when))
                .a("</span></div>");
            if it.candidates.is_empty() {
                sb.a("<p class=\"muted\">No candidate games for that day.</p>");
            } else {
                sb.a("<div class=\"ctl\"><select aria-label=\"Game for this interval\">");
                for c in &it.candidates {
                    sb.a("<option value=\"")
                        .a(esc(&key_str(&c.key)))
                        .a("\">")
                        .a(esc(&c.game_name))
                        .a("</option>");
                }
                sb.a("</select><button type=\"button\" data-act=\"assign\">Assign</button></div><p class=\"msg\" role=\"status\"></p>");
            }
            sb.a("</div>");
        }
    }
    sb.a("</section>");
}

fn want_section(sb: &mut String, data: &ReportData, today: LocalDate) {
    let n = data.wanted_games.len();
    let empty = n == 0;
    let reorder = if n > 1 {
        r#"<button type="button" id="want-reorder" role="switch" aria-checked="false" hidden><span class="knob" aria-hidden="true"></span>Reorder</button>"#
    } else {
        ""
    };
    let toggle = if empty { "Close" } else { "+ Add" };
    let hidden = if empty { "" } else { " hidden" };
    let max = want_to_play::MAX_TITLE;
    let loader = overview::LOADER;
    sb.a(format!(
        r#"<section id="want"><h2>Start Playing <span class="sub">{n}</span>
            {reorder}
            <button type="button" id="want-toggle" aria-expanded="{empty}" aria-controls="want-search">{toggle}</button></h2>
            <div id="want-search"{hidden}>
            <form class="edit" id="want-form"><input type="text" aria-label="Game title" placeholder="Search IGDB by title" required maxlength="{max}">
            <button type="submit">Search IGDB</button>
            <span class="msg" role="status"></span></form>
            <div id="want-loading" role="status" hidden>{loader}</div>
            <div id="want-results" hidden><div class="want-head"><strong>IGDB results</strong><button type="button" class="quiet" id="want-close">Close</button></div><div id="want-hits"></div></div></div>"#
    ));
    if empty {
        sb.a(
            r#"<p class="muted">Search IGDB and choose a game to add it here. This list won’t affect your stats.</p>"#,
        );
    } else {
        sb.a(r#"<div class="play-strip posters" tabindex="0" role="group" aria-label="Start Playing games">"#);
        let mut names: HashMap<String, Vec<&ReportGame>> = HashMap::new();
        for g in &data.games {
            names.entry(want_to_play::key(&g.name)).or_default().push(g);
        }
        let mut editions: HashMap<String, i32> = HashMap::new();
        for w in &data.wanted_games {
            *editions.entry(want_to_play::key(&w.title)).or_insert(0) += 1;
        }
        let mut ids: HashMap<Option<i64>, Vec<&ReportGame>> = HashMap::new();
        for g in &data.games {
            ids.entry(data.art.get(&g.id).and_then(|a| a.igdb_id))
                .or_default()
                .push(g);
        }
        for entry in &data.wanted_games {
            let by_id = entry.igdb_id.and_then(|i| ids.get(&Some(i)));
            fn single<'g>(l: &[&'g ReportGame]) -> Option<&'g ReportGame> {
                if l.len() == 1 { Some(l[0]) } else { None }
            }
            let game = match by_id {
                Some(l) => single(l),
                None => names
                    .get(&want_to_play::key(&entry.title))
                    .and_then(|l| single(l))
                    .filter(|g| {
                        entry.igdb_id.is_none()
                            || (data.art.get(&g.id).and_then(|a| a.igdb_id).is_none()
                                && editions.get(&want_to_play::key(&entry.title)) == Some(&1))
                    }),
            };
            let art = game.and_then(|g| data.art.get(&g.id));
            let selected = art
                .and_then(|a| a.poster.clone().filter(|_| a.custom_roles.contains(&ArtRole::Poster)))
                .or_else(|| data.saved_posters.get(&entry.page_key()).cloned());
            let shown = selected
                .or_else(|| entry.cover())
                .or_else(|| art.and_then(|a| a.tile()).cloned());
            let dropped = WantToPlay {
                add: false,
                ..entry.clone()
            };
            let upcoming = want_to_play::upcoming(entry, &data.want_releases, today);
            // A game marked played by hand (Play again) opens its played page, not the Start Playing one.
            let played = game
                .is_none()
                .then(|| {
                    entry
                        .igdb_id
                        .and_then(|i| data.played_games.iter().find(|p| p.played && p.igdb_id == i))
                })
                .flatten()
                .map(|p| p.page_key());
            want_row(sb, &dropped, game, played, shown.as_ref(), upcoming.as_deref());
        }
        sb.a(r#"</div><div id="want-status" role="status"></div>"#);
    }
    sb.a("</section>");
}

/// `wantResults`: the IGDB search hits, each with an Add button.
pub fn want_results(hits: &[IgdbCandidate]) -> String {
    let mut sb = String::new();
    for hit in hits {
        let choice = want_to_play::from_hit(hit);
        let cover = choice.cover();
        want_row(&mut sb, &choice, None, None, cover.as_ref(), None);
    }
    sb
}

fn want_row(
    sb: &mut String,
    choice: &WantToPlay,
    game: Option<&ReportGame>,
    played: Option<KeyRef>,
    art: Option<&ArtRef>,
    upcoming: Option<&str>,
) {
    sb.a(format!(
        r#"<div class="gc{}">"#,
        if upcoming.is_some() { " upcoming" } else { "" }
    ));
    tile(sb, &choice.title, "", false, art, None);
    if let Some(u) = upcoming {
        sb.a(format!(r#"<span class="play-time want-soon">{}</span>"#, esc(u)));
    }
    sb.a(r#"<div class="gb"><span class="gname">"#);
    let key = choice.page_key();
    let link = played.as_ref().unwrap_or(&key);
    name_link(sb, game, &choice.title, if choice.add { None } else { Some(link) });
    sb.a("</span>");
    if let Some(y) = choice.year {
        sb.a(format!(r#"<span class="muted small">{y}</span>"#));
    }
    sb.a("</div>");
    if !choice.add {
        sb.a(format!(
            r#"<button type="button" class="want-grip" data-id="{}" aria-label="Move {} with left or right arrow" title="Drag or use left and right arrows"><svg width="16" height="20" viewBox="0 0 16 20" aria-hidden="true"><path d="M5 4h.1M11 4h.1M5 10h.1M11 10h.1M5 16h.1M11 16h.1" stroke="currentColor" stroke-width="3" stroke-linecap="round"/></svg></button>"#,
            key.source_game_id,
            esc(&choice.title)
        ));
        sb.a(play_shelves::menu(&choice.title));
    }
    want_button(sb, choice, true);
    if !choice.add {
        sb.a("</details>");
    }
    sb.a("</div>");
}

pub fn want_button(sb: &mut String, choice: &WantToPlay, compact: bool) {
    let action = if choice.add { "Add" } else { "Drop" };
    let label = if choice.add {
        "Add to Start Playing"
    } else {
        "Drop from Start Playing"
    };
    sb.a(format!(
        r#"<div class="edit"><button type="button" class="quiet" data-act="want" data-choice="{}" aria-label="{label} · {}">{}</button><span class="msg" role="status"></span></div>"#,
        esc(&choice.payload_text()),
        esc(&choice.title),
        if compact { action } else { label }
    ));
}

// ---- games ----

struct Row {
    game: ReportGame,
    totals: Vec<ReportTotal>,
    span: Option<ach_view::Span>,
    /// A `LinkedHashSet` of the card's platform filter keys.
    filters: Vec<String>,
    last: Option<String>,
}

impl Row {
    fn new(
        game: ReportGame,
        totals: Vec<ReportTotal>,
        span: Option<ach_view::Span>,
        reported_last: Option<LocalDate>,
    ) -> Row {
        let mut filters: Vec<String> = Vec::new();
        let mut add = |s: String| {
            if !filters.contains(&s) {
                filters.push(s);
            }
        };
        for t in &totals {
            let editions = game.editions(&t.platform);
            if editions.is_empty() {
                add(t.platform.clone());
            }
            if editions.contains(&6) {
                add("pc".into());
            }
            let rest: Vec<i32> = editions.iter().copied().filter(|e| *e != 6).collect();
            played_platforms::filters(&rest).into_iter().for_each(&mut add);
        }
        let last = totals
            .iter()
            .filter_map(|t| t.last_played.clone())
            .chain(reported_last.map(|d| d.to_string()))
            .max_by(|a, b| cmp_utf16(a, b));
        Row {
            game,
            totals,
            span,
            filters,
            last,
        }
    }

    fn lifetime(&self) -> i32 {
        self.totals.iter().map(|t| t.lifetime_minutes.unwrap_or(0)).sum()
    }

    fn tracked(&self) -> i32 {
        self.totals.iter().map(|t| t.tracked_minutes).sum()
    }

    /// Only for ordering: last play, else the last achievement unlock.
    fn sort_last(&self) -> Option<String> {
        self.last.clone().or_else(|| self.span.map(|s| s.last.to_string()))
    }
}

/// Continue Playing shows only the most recently played games.
const CONTINUE_LIMIT: usize = 10;

fn continue_section(sb: &mut String, data: &ReportData, rows: &[Row], today: LocalDate, active: &[Entry]) {
    let active = &active[..active.len().min(CONTINUE_LIMIT)];
    sb.a(r#"<section id="continue"><h2>Continue Playing</h2>"#);
    if active.is_empty() {
        sb.a(r#"<p class="muted">No unfinished games to continue.</p>"#);
    } else {
        // Reference existing cards by their initial position, before the Games filter changes their order.
        let positions: HashMap<i32, usize> = rows.iter().enumerate().map(|(i, r)| (r.game.id, i)).collect();
        let mut items: Vec<J> = Vec::new();
        for e in active {
            let g = e.game;
            let label = e
                .last
                .map(|d| relative(today.epoch_day() - d.epoch_day()).unwrap_or_else(|| fmt::date_label(d)));
            let mut item: Vec<J> = vec![(positions[&g.id] as i32).into(), label.unwrap_or_default().into()];
            if let Some(art) = data.art.get(&g.id) {
                let wide = art.wide_images();
                if !wide.is_empty() {
                    item.push(J::A(wide.into_iter().map(J::from).collect()));
                }
            }
            if let Some(prefs) = data.game_prefs.get(&g.id)
                && (prefs.favourite || prefs.rating > 0)
            {
                // `put(3, …)` pads a shorter array with nulls.
                while item.len() < 3 {
                    item.push(J::V(serde_json::Value::Null));
                }
                item.truncate(3);
                item.push(prefs.favourite.into());
                item.push(prefs.rating.into());
            }
            items.push(J::A(item));
        }
        sb.a(format!(
            r#"<div class="play-strip landscape" tabindex="0" role="group" aria-label="Continue Playing games" data-plays="{}">{}</div>"#,
            esc(&super::jvm_json::write(&J::A(items))),
            overview::LOADER
        ));
    }
    let heart = &*game_header::HEART;
    let star = &*game_header::STAR;
    let menu = play_shelves::menu("");
    sb.a([r#"<template id="continue-row"><div class="gc"><div class="gb"><span class="muted small"></span></div>
            <span class="play-prefs" hidden role="img"><span class="play-heart">"#, heart, r#"</span><span class="play-rating">"#, star, r#"<b></b></span></span>
            "#, &menu, r#"<div class="edit"><button type="button" class="quiet" data-act="continue">Drop</button><span class="msg" role="status"></span></div></details></div></template>"#].concat());
    sb.a("</section>");
}

/// Prefer platform records. Match by name only when there is no IGDB id and the edition is unambiguous.
fn historical_games(data: &ReportData) -> Vec<PlayedChoice> {
    if data.played_games.is_empty() {
        return Vec::new();
    }
    let ids: HashSet<i64> = data.art.values().filter_map(|a| a.igdb_id).collect();
    let unmatched: HashSet<String> = data
        .games
        .iter()
        .filter(|g| data.art.get(&g.id).and_then(|a| a.igdb_id).is_none())
        .map(|g| want_to_play::key(&g.name))
        .collect();
    let hidden: HashSet<String> = data.hidden_games.iter().map(|g| want_to_play::key(&g.name)).collect();
    let mut editions: HashMap<String, i32> = HashMap::new();
    for p in &data.played_games {
        *editions.entry(want_to_play::key(&p.title)).or_insert(0) += 1;
    }
    let mut out: Vec<PlayedChoice> = data
        .played_games
        .iter()
        .filter(|p| {
            let name = want_to_play::key(&p.title);
            !(ids.contains(&p.igdb_id)
                || hidden.contains(&name)
                || (unmatched.contains(&name) && editions.get(&name) == Some(&1)))
        })
        .cloned()
        .collect();
    out.sort_by(|a, b| cmp_utf16(&lowercase(&a.title), &lowercase(&b.title)));
    out
}

#[allow(clippy::too_many_arguments)]
fn games_section(
    sb: &mut String,
    data: &ReportData,
    today: LocalDate,
    both: &BTreeSet<i32>,
    zone: &Zone,
    rows: &[Row],
    historical: &[PlayedChoice],
    completed: usize,
    spotlight: &[library_spotlight::Pick],
) {
    let count = rows.len() + historical.len();
    sb.a(r#"<section id="games"><h2>Library</h2>"#);
    if count == 0 {
        if data.hidden_games.is_empty() {
            sb.a(r#"<p class="muted">No games yet. They appear after the first collection run.</p>"#);
        } else {
            hidden_games(sb, data);
        }
        sb.a(format!("<p>{}</p>", bulk_played_view::ENTRY_TEXT));
        sb.a("</section>");
        return;
    }
    let minutes: i32 = data
        .totals
        .iter()
        .map(|t| t.lifetime_minutes.unwrap_or(0) + t.tracked_minutes)
        .sum();
    let partial = !historical.is_empty()
        || rows.iter().any(|r| r.totals.is_empty())
        || data.totals.iter().any(|t| t.unknown() || t.lifetime_at_least);
    let time = if minutes == 0 && (data.totals.is_empty() || partial) {
        "Time unknown".to_string()
    } else if minutes < 60 {
        fmt::minutes_at_least(minutes, partial)
    } else {
        format!(
            "{}{}{}",
            server_panel::grouped(i64::from(minutes / 60)),
            if partial { "+" } else { "" },
            if minutes / 60 == 1 { " hour" } else { " hours" }
        )
    };
    let percent = (completed as i64 * 100 / count as i64) as i32;
    sb.a(format!(
        r#"<p class="library-stats muted"><span>{count} {}</span><span>{time}</span>"#,
        if count == 1 { "game" } else { "games" }
    ));
    sb.a(format!(
        r#"<span title="{completed} of {count} games marked complete">{percent}% completed</span></p>"#
    ));
    if !spotlight.is_empty() {
        hero::library(sb, spotlight, data);
    }
    let briefs: Vec<&crate::igdb::meta::IgdbBrief> = data
        .igdb
        .values()
        .chain(historical.iter().filter_map(|h| data.played_igdb.get(&h.igdb_id)))
        .collect();
    let mut grouped: Vec<(String, String)> = Vec::new();
    for g in briefs.iter().flat_map(|b| b.genres.iter()) {
        let slug = igdb_view::slug(g);
        if slug.is_empty() || grouped.iter().any(|(s, _)| *s == slug) {
            continue;
        }
        grouped.push((slug, g.clone()));
    }
    grouped.sort_by(|a, b| cmp_utf16(&lowercase(&a.1), &lowercase(&b.1)));
    let links: HashMap<i32, Vec<String>> = rows
        .iter()
        .map(|r| (r.game.id, game_filter::missing(data.art.get(&r.game.id))))
        .collect();
    // A played game always has its IGDB match; only SteamGridDB can be missing.
    let historical_links: HashMap<KeyRef, Vec<String>> = historical
        .iter()
        .map(|h| {
            let l = if data.page_sgdb_linked.contains(&h.artwork_entry().page_key()) {
                vec![]
            } else {
                vec!["s".to_string()]
            };
            (h.page_key(), l)
        })
        .collect();
    let mut platforms: Vec<String> = Vec::new();
    for p in rows
        .iter()
        .flat_map(|r| r.filters.iter().cloned())
        .chain(historical.iter().flat_map(|h| played_platforms::filters(&h.platforms)))
    {
        if !platforms.contains(&p) {
            platforms.push(p);
        }
    }
    let mut all_links: Vec<String> = Vec::new();
    for l in links.values().chain(historical_links.values()).flatten() {
        if !all_links.contains(l) {
            all_links.push(l.clone());
        }
    }
    game_filter::controls(
        sb,
        &platforms,
        &grouped,
        briefs.iter().any(|b| b.released.is_some()),
        !data.story.is_empty() || !historical.is_empty(),
        &all_links,
    );
    sb.a("<div class=\"glist\" id=\"totals\"");
    game_filter::list_attrs(sb, today);
    sb.a(">");
    for r in rows {
        let g = &r.game;
        let in_both = both.contains(&g.id);
        let per_plat: Vec<(&ReportTotal, i32)> = r
            .totals
            .iter()
            .map(|t| (t, t.lifetime_minutes.unwrap_or(0) + t.tracked_minutes))
            .collect();
        let grand: i32 = per_plat.iter().map(|p| p.1).sum();
        sb.a("<article class=\"gc\" data-n=\"")
            .a(esc(&lowercase(&g.name)))
            .a("\"");
        if data.game_prefs.get(&g.id).is_some_and(|p| p.favourite) {
            sb.a(" data-fav");
        }
        if g.manual_perfect {
            sb.a(r#" data-perfect="1""#);
        }
        game_filter::attrs(
            sb,
            &r.totals,
            r.last.as_deref(),
            data.ach.get(&g.id).map(Vec::as_slice),
            data.igdb.get(&g.id),
            data.story.get(&g.id),
            zone,
            &r.filters,
        );
        if let Some(l) = links.get(&g.id).filter(|l| !l.is_empty()) {
            sb.a(" data-o=\"").a(l.join(" ")).a("\"");
        }
        sb.a(">");
        // `maxByOrNull`: the first of the longest.
        let mut top: Option<&(&ReportTotal, i32)> = None;
        for p in &per_plat {
            if top.is_none_or(|t| p.1 > t.1) {
                top = Some(p);
            }
        }
        let a = data.art.get(&g.id);
        tile(
            sb,
            &g.name,
            top.map_or("", |t| t.0.platform.as_str()),
            false,
            a.and_then(|a| a.tile()),
            a.and_then(|a| a.attention),
        );
        sb.a("<div class=\"gb\"><div class=\"gh\"><span class=\"gname\">");
        name_link(sb, Some(g), &g.name, None);
        sb.a("</span>");
        let all_unk = fmt::all_unknown(&r.totals);
        let some_unk = fmt::some_unknown(&r.totals);
        if all_unk {
            sb.a("<span class=\"gt unk\" title=\"")
                .a(esc(&fmt::unknown_why(&r.totals[0].platform)))
                .a("\">Time unknown</span></div>");
        } else {
            sb.a("<span class=\"gt\">").a(esc(&fmt::total(&r.totals)));
            if some_unk {
                let names: Vec<String> = r
                    .totals
                    .iter()
                    .filter(|t| t.unknown())
                    .map(|t| g.platform_name(&t.platform, in_both))
                    .collect();
                sb.a("<span class=\"unkm\" title=\"Play time on ")
                    .a(esc(&names.join(" and ")))
                    .a(" is unknown, so this is at least that much\"> + ?</span>");
            }
            sb.a("</span></div>");
        }
        // Shared badges sit over grid artwork and beside the title in list view.
        let mut badge = String::new();
        ach_view::mark(&mut badge, data.ach.get(&g.id).map(Vec::as_slice), g.manual_perfect);
        story_view::chip(&mut badge, data.story.get(&g.id), zone);
        if !badge.is_empty() {
            sb.a("<div class=\"gbadge\">").a(&badge).a("</div>");
        }
        sb.a("<details class=\"gm muted\"><summary>");
        let plats: Vec<String> = per_plat.iter().map(|p| p.0.platform.clone()).collect();
        for (platform, edition) in played_platforms::display_platforms(Some(g), &plats) {
            played_platforms::card_mark(sb, &platform, &fmt::platform(&platform, in_both), edition);
        }
        let date = r.last.as_deref().and_then(fmt::parse_date);
        if let Some(date) = date {
            let text = relative(today.epoch_day() - date.epoch_day())
                .map_or_else(|| fmt::date_label(date), |s| upper_first(&s));
            sb.a(esc(&text));
        } else if let Some(span) = r.span {
            sb.a("Played ").a(esc(&span.years())).a(" (approx.)");
        }
        sb.a("</summary>");
        let mut breakdown: Vec<String> = Vec::new();
        if date.is_some() {
            breakdown.push(format!("Last played {}", last_played(r.last.as_deref(), today)));
        } else if r.span.is_some() {
            breakdown.push("Estimated from the dates of earned achievements.".into());
        }
        if !all_unk {
            if r.totals
                .iter()
                .any(|t| t.lifetime_minutes.is_some() || t.lifetime_at_least)
            {
                breakdown.push(format!("Before tracking {}", esc(&fmt::lifetime(&r.totals))));
            }
            breakdown.push(format!("Tracked {}", esc(&fmt::minutes(r.tracked()))));
        }
        sb.a(breakdown.join(" · "));
        sb.a("</details>");
        if !per_plat.is_empty() {
            // The bar: a segment per platform with time, then a small hatched grey one per platform whose time is
            // unknown. Hover, focus or tap a segment for its platform and time (one template per segment, same order).
            let segs: Vec<&(&ReportTotal, i32)> = per_plat
                .iter()
                .filter(|(t, m)| *m > 0 && !t.unknown())
                .chain(per_plat.iter().filter(|(t, m)| *m <= 0 && !t.unknown()))
                .chain(per_plat.iter().filter(|(t, _)| t.unknown()))
                .collect();
            sb.a("<div class=\"bar ptb\" role=\"group\" aria-label=\"Time per platform\">");
            for (i, (t, m)) in segs.iter().enumerate() {
                let label = format!(
                    "{}: {}",
                    g.platform_name(&t.platform, in_both),
                    if t.unknown() {
                        "time unknown".to_string()
                    } else {
                        fmt::total_one(t, *m)
                    }
                );
                let cls = if t.unknown() {
                    "unk".to_string()
                } else {
                    pcls(&g.platform_colour(&t.platform)).to_string()
                };
                let flex = if t.unknown() || *m <= 0 { 1.max(grand / 8) } else { *m };
                sb.a("<i class=\"").a(cls).a("\" style=\"flex:").a(flex.to_string());
                sb.a("\" role=\"img\" tabindex=\"0\" data-pt=\"")
                    .a(i.to_string())
                    .a("\" aria-label=\"")
                    .a(esc(&label))
                    .a("\"></i>");
            }
            sb.a("</div>");
            for (t, m) in &segs {
                sb.a("<template class=\"ptt\">");
                chip(sb, &t.platform, in_both, &g.editions(&t.platform));
                if t.unknown() {
                    sb.a(" <span class=\"muted\" title=\"")
                        .a(esc(&fmt::unknown_why(&t.platform)))
                        .a("\">time unknown</span>");
                } else {
                    sb.a(" <span>").a(esc(&fmt::total_one(t, *m))).a("</span>");
                }
                sb.a("</template>");
            }
        }
        sb.a("</div></article>");
    }
    for entry in historical {
        let key = entry.page_key();
        let story = data.played_completions.get(&key);
        sb.a(format!(
            r#"<article class="gc" data-n="{}" data-u="1""#,
            esc(&lowercase(&entry.title))
        ));
        if data.played_prefs.get(&key).is_some_and(|p| p.favourite) {
            sb.a(" data-fav");
        }
        if !entry.platforms.is_empty() {
            sb.a(format!(
                r#" data-p="{}""#,
                played_platforms::filters(&entry.platforms).join(" ")
            ));
        }
        game_filter::attrs(
            sb,
            &[],
            None,
            None,
            data.played_igdb.get(&entry.igdb_id),
            story,
            zone,
            &[],
        );
        if let Some(l) = historical_links.get(&key).filter(|l| !l.is_empty()) {
            sb.a(" data-o=\"").a(l.join(" ")).a("\"");
        }
        sb.a(">");
        let art = data
            .saved_posters
            .get(&entry.artwork_entry().page_key())
            .cloned()
            .or_else(|| entry.cover_id.as_deref().map(igdb_cover::art_ref));
        tile(sb, &entry.title, "", false, art.as_ref(), None);
        sb.a(r#"<div class="gb"><div class="gh"><span class="gname">"#);
        name_link(sb, None, &entry.title, Some(&key));
        sb.a(r#"</span>
                <span class="gt unk">Time unknown</span></div>"#);
        if story.is_some() {
            sb.a(r#"<div class="gbadge">"#);
            story_view::chip(sb, story, zone);
            sb.a("</div>");
        }
        if !entry.platforms.is_empty() {
            played_platforms::card_marks(sb, &entry.platforms);
        }
        sb.a("</div></article>");
    }
    sb.a("</div>").a(game_filter::EMPTY);
    sb.a("<details class=\"guide\"><summary>How playtime is counted</summary><p class=\"muted small\">Total is time before tracking began plus time tracked since. \"Last played\" is the latest day tracked here or reported by a platform. A \"+\" means at least that much (the Switch's Play Activity only gives \"N hours or more\"). \"Time unknown\" means the platform does not report it (many Xbox 360 era titles), which is not zero; for those, \"Played 2010–2012\" and the sort by first or last played use the dates of earned achievements, which are only a rough guide.</p></details>");

    hidden_games(sb, data);
    sb.a("</section>");
}

/// One row of the game page's "Merge with another game" search: a tracked game by its first key, or a game added by hand.
#[derive(Clone, Debug, PartialEq)]
pub struct MergeChoice {
    pub name: String,
    pub key: KeyRef,
    /// The tile art the report's card shows.
    pub art: Option<ArtRef>,
    pub played: bool,
}

/// The game page's "Merge with another game" search list (`POST /v1/merge-options`), sorted by name: each row is the
/// game's report tile and name. Every row starts hidden; report.ts shows the ones that match what is typed, and the
/// tiles' lazy images load only for rows that show.
pub fn merge_options(choices: &[MergeChoice]) -> String {
    let mut sorted: Vec<&MergeChoice> = choices.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&lowercase(&a.name), &lowercase(&b.name)));
    let mut sb = String::new();
    for c in sorted {
        let name = esc(&c.name);
        sb.a(format!(
            r#"<li hidden><button type="button" class="merge-hit" data-k="{}" data-name="{name}" aria-pressed="false">"#,
            esc(&key_str(&c.key))
        ));
        tile(&mut sb, &c.name, "", false, c.art.as_ref(), None);
        sb.a(format!(r#"<span class="mh-name">{name}"#));
        if c.played {
            sb.a(r#"<small class="muted">Added by hand</small>"#);
        }
        sb.a("</span></button></li>");
    }
    sb
}

/// `replaceFirstChar { it.uppercase() }`.
pub(super) fn upper_first(s: &str) -> String {
    let mut c = s.chars();
    match c.next() {
        Some(f) => crate::text::uppercase(&f.to_string()) + c.as_str(),
        None => String::new(),
    }
}

fn hidden_games(sb: &mut String, data: &ReportData) {
    if data.hidden_games.is_empty() {
        return;
    }
    sb.a(format!(
        r#"<details class="merge" id="hidden-games"><summary>Hidden games ({})</summary>"#,
        data.hidden_games.len()
    ));
    for game in &data.hidden_games {
        let keys = esc(&super::jvm_json::write(&J::A(
            game.keys.iter().map(|k| J::from(key_str(k))).collect(),
        )));
        let mut sources: Vec<&str> = Vec::new();
        for k in &game.keys {
            if !sources.contains(&k.source.as_str()) {
                sources.push(&k.source);
            }
        }
        sb.a(format!(
            r#"<div class="edit"><strong>{}</strong> <span class="muted">{}</span>"#,
            esc(&game.name),
            esc(&sources.join(", "))
        ));
        sb.a(format!(r#"<button type="button" data-act="restore" data-keys="{keys}">Restore</button><span class="msg" role="status"></span></div>"#));
    }
    sb.a("</details>");
}

/// A game's name as a link to its detail page (plain text for a game with no keys).
fn name_link(sb: &mut String, g: Option<&ReportGame>, name: &str, fallback: Option<&KeyRef>) {
    let href = g.and_then(game_key::game_href).or_else(|| fallback.map(game_key::href));
    match href {
        None => sb.a(esc(name)),
        Some(h) => sb
            .a("<a class=\"gl\" href=\"")
            .a(esc(&h))
            .a("\">")
            .a(esc(name))
            .a("</a>"),
    };
}

/// Split, choose keys and Reset (and the status line): the page's edit actions for one game.
pub fn edit_buttons(sb: &mut String, name_keys: &[ReportKey], user_keys: &[ReportKey]) {
    if !name_keys.is_empty() {
        sb.a("<button type=\"button\" data-act=\"split\" data-keys=\"")
            .a(esc(&keys_json(name_keys)))
            .a("\">Split</button>");
        if name_keys.len() > 1 {
            sb.a("<details><summary>choose keys</summary>");
            for k in name_keys {
                sb.a("<label><input type=\"checkbox\" checked data-k=\"")
                    .a(esc(&key_str(&k.key_ref())))
                    .a("\"> ");
                sb.a(esc(&fmt::source(&k.source)))
                    .a(" ")
                    .a(esc(&k.source_game_id))
                    .a("</label>");
            }
            sb.a("<button type=\"button\" data-act=\"splitsel\">Split selected</button></details>");
        }
    }
    if !user_keys.is_empty() {
        sb.a("<button type=\"button\" class=\"quiet\" data-act=\"reset\" data-keys=\"")
            .a(esc(&keys_json(user_keys)))
            .a("\">Reset</button>");
    }
    sb.a("<span class=\"msg\" role=\"status\"></span>");
}

pub fn last_played(last: Option<&str>, today: LocalDate) -> String {
    let Some(d) = last.and_then(fmt::parse_date) else {
        return "<span class=\"muted\">–</span>".into();
    };
    let rel = relative(today.epoch_day() - d.epoch_day());
    esc(&fmt::date_label(d))
        + &rel
            .map(|r| format!(" <span class=\"muted\">({r})</span>"))
            .unwrap_or_default()
}

/// "today", "yesterday", "3 weeks ago" for a date `ago` days back; None for a date in the future.
pub fn relative(ago: i64) -> Option<String> {
    Some(match ago {
        ..0 => return None,
        0 => "today".into(),
        1 => "yesterday".into(),
        2..14 => format!("{ago} days ago"),
        14..60 => format!("{} weeks ago", ago / 7),
        60..730 => format!("{} months ago", ago / 30),
        _ => format!("{} years ago", ago / 365),
    })
}

pub fn key_str(k: &KeyRef) -> String {
    format!("{}|{}", k.source, k.source_game_id)
}

pub fn keys_json(keys: &[ReportKey]) -> String {
    super::jvm_json::write(&J::A(keys.iter().map(|k| J::from(key_str(&k.key_ref()))).collect()))
}

// ---- sources ----

fn source_status(sb: &mut String, data: &ReportData, zone: &Zone, attention: usize) {
    let last = data
        .sources
        .iter()
        .filter_map(|s| s.last_ok.as_deref().and_then(parse_instant))
        .max();
    // Collapsed while every source is fine; open when one needs attention (or none has run).
    sb.a("<details id=\"sources\" class=\"quietsrc\"")
        .a(if attention > 0 || data.sources.is_empty() {
            " open"
        } else {
            ""
        })
        .a("><summary class=\"muted small\">");
    if data.sources.is_empty() {
        sb.a("No source has run yet");
    } else if attention > 0 {
        sb.a("<span class=\"err\">");
        sb.a(if attention == 1 {
            "1 source needs attention".to_string()
        } else {
            format!("{attention} sources need attention")
        });
        sb.a("</span>");
    } else {
        sb.a(if data.sources.len() == 1 {
            "1 source ok".to_string()
        } else {
            format!("All {} sources ok", data.sources.len())
        });
    }
    if let Some(l) = last {
        sb.a(" · last run ").a(esc(&fmt::date_time(l, zone)));
    }
    sb.a("</summary>");
    source_cards(sb, data, zone);
    sb.a("</details>");
}

/// What the Accounts card says about the EA sign-in, from the EA source's last run.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EaState {
    None,
    Expired,
    Ok,
}

pub fn ea_state(data: &ReportData) -> EaState {
    let Some(s) = data.sources.iter().find(|s| s.name == ea::SOURCE) else {
        return EaState::None;
    };
    let e = s.error.as_deref();
    if s.last_run_ok == Some(false) && (e == Some(ea::LOGIN) || e == Some("ea.session not set")) {
        return EaState::Expired;
    }
    if s.last_ok.is_none() && s.last_run_ok != Some(true) {
        EaState::None
    } else {
        EaState::Ok
    }
}

/// Settings, Accounts: sign-ins made from here.
fn accounts(sb: &mut String, data: &ReportData, setup: Option<&SetupShown>) {
    let state = ea_state(data);
    let (pill, cls, text, button) = match state {
        EaState::None => (
            "not signed in",
            "",
            "Sign in to bring in your EA app playtime. Games you also own on Steam are left to Steam.",
            "Sign in to EA",
        ),
        EaState::Expired => (
            "needs a new sign-in",
            "bad",
            "EA no longer accepts the saved sign-in, so EA playtime is not being updated.",
            "Sign in again",
        ),
        EaState::Ok => ("signed in", "ok", "EA playtime is checked every hour.", "Sign in again"),
    };
    sb.a("<h3>Accounts and keys</h3><div class=\"cards\"><div class=\"card")
        .a(if state == EaState::Expired { " bad" } else { "" });
    sb.a("\" id=\"account-ea\"><h3>EA app <span class=\"pill ")
        .a(cls)
        .a("\">")
        .a(pill)
        .a("</span></h3><p>")
        .a(esc(text))
        .a("</p>");
    sb.a("<p><a class=\"signin-btn\" href=\"")
        .a(ea::SIGN_IN_PAGE)
        .a("\">")
        .a(button)
        .a("</a></p>");
    sb.a("<p class=\"muted small\">Sign-in opens in the Playd phone app. On the Mac, <code>swift tools/auth-ea.swift</code> does the same.</p></div>");
    if let Some(setup) = setup {
        for i in &setup::INTEGRATIONS {
            setup_card(sb, data, i, setup);
        }
    }
    sb.a("</div>");
}

/// The pill for an integration: not set, needs attention (its source's last run failed), working, or saved.
pub fn setup_state(
    data: &ReportData,
    i: &Integration,
    setup: &SetupShown,
) -> (&'static str, &'static str, Option<String>) {
    let keys: Vec<&str> = if i.fields.is_empty() {
        vec![nintendo::KEY]
    } else {
        i.fields.iter().map(|f| f.key).collect()
    };
    if keys.iter().any(|k| setup.get(*k).is_none_or(Option::is_none)) {
        return ("not set", "", None);
    }
    let run = i.source.and_then(|s| data.sources.iter().find(|r| r.name == s));
    match run.and_then(|r| r.last_run_ok) {
        Some(false) => (
            "needs attention",
            "bad",
            Some(
                run.and_then(|r| r.error.clone())
                    .unwrap_or_else(|| "unknown error".into()),
            ),
        ),
        Some(true) => ("working", "ok", None),
        None => ("saved", "ok", None),
    }
}

/// One integration's setup card: a form with a field per value. A secret is never put in the page, only its mask.
fn setup_card(sb: &mut String, data: &ReportData, i: &Integration, setup: &SetupShown) {
    let (pill, cls, error) = setup_state(data, i, setup);
    sb.a("<div class=\"card")
        .a(if cls == "bad" { " bad" } else { "" })
        .a("\" id=\"setup-")
        .a(i.id)
        .a("\"><h3>")
        .a(esc(i.name));
    sb.a(" <span class=\"pill ").a(cls).a("\">").a(pill).a("</span></h3>");
    if let Some(e) = error {
        sb.a(format!(
            r#"<details class="diagnostic"><summary>Error details</summary><p class="err">Last run: {}</p></details>"#,
            esc(&e)
        ));
    }
    if let Some(note) = i.note {
        sb.a("<p>").a(esc(note)).a("</p>");
    }
    if i.fields.is_empty() {
        let shown = setup.get(nintendo::KEY).cloned().flatten();
        sb.a("<p class=\"muted small\">Session token: ")
            .a(shown
                .as_deref()
                .map_or_else(|| "not set".to_string(), |s| format!("saved {}", esc(s))))
            .a("</p>");
        sb.a("<p><button type=\"button\" class=\"signin-btn\" data-nintendo-start>")
            .a(if shown.is_none() {
                "Start Nintendo sign-in"
            } else {
                "Sign in again"
            })
            .a("</button></p>");
        sb.a("<form class=\"setup\" data-nintendo-finish hidden><p><a data-nintendo-open target=\"_blank\" rel=\"noopener noreferrer\" referrerpolicy=\"no-referrer\">Open Nintendo's sign-in</a></p>");
        sb.a("<label class=\"setup-field\"><span>Select this account link</span><input name=\"link\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"");
        sb.a(esc(nintendo::REDIRECT_URI)).a("#…\"></label>");
        sb.a("<p><button type=\"submit\" class=\"signin-btn\">Finish sign-in</button> <span class=\"setup-msg\" role=\"status\"></span></p></form>");
        sb.a("<p class=\"setup-msg\" data-nintendo-msg role=\"status\"></p></div>");
        return;
    }
    sb.a("<form class=\"setup\" data-setup>");
    for f in i.fields {
        let shown = setup.get(f.key).cloned().flatten();
        sb.a("<label class=\"setup-field\"><span>")
            .a(esc(f.label))
            .a("</span><input name=\"")
            .a(esc(f.key));
        sb.a("\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" data-secret=\"")
            .a(f.secret.to_string());
        if f.secret {
            sb.a("\" placeholder=\"").a(shown.as_deref().map_or_else(
                || "Not set".to_string(),
                |s| format!("Saved {} (type to replace)", esc(s)),
            ));
        } else {
            sb.a("\" placeholder=\"Not set\" value=\"")
                .a(esc(shown.as_deref().unwrap_or("")));
        }
        sb.a("\"></label><p class=\"muted small\">").a(esc(f.hint)).a("</p>");
    }
    sb.a("<p><button type=\"submit\" class=\"signin-btn\">Save</button> <span class=\"setup-msg\" role=\"status\"></span></p></form></div>");
}

fn source_cards(sb: &mut String, data: &ReportData, zone: &Zone) {
    if data.sources.is_empty() {
        sb.a("<p class=\"muted\">No source has run yet.</p>");
    }
    sb.a("<div class=\"cards\">");
    for s in &data.sources {
        let bad = s.last_run_ok == Some(false);
        let icon = match s.name.as_str() {
            "psn" => "ps5",
            "nintendo" => "switch",
            "gpg" => "android",
            "import:3ds" => "nintendo3ds",
            other => other,
        };
        sb.a("<div class=\"card").a(if bad { " bad" } else { "" }).a("\">");
        if platform_icons::ids().contains(&icon) {
            sb.a(format!(
                r#"<span class="source-icon {icon}">{}</span>"#,
                platform_icons::use_icon(icon)
            ));
        }
        let pill_cls = if bad {
            "bad"
        } else if s.last_run_ok == Some(true) {
            "ok"
        } else {
            ""
        };
        let pill = if bad {
            "needs attention"
        } else if s.last_run_ok == Some(true) {
            "ok"
        } else {
            "not run yet"
        };
        sb.a("<h3>")
            .a(esc(&fmt::source(&s.name)))
            .a(" <span class=\"pill ")
            .a(pill_cls)
            .a("\">")
            .a(pill)
            .a("</span></h3>");
        // A source the receiver is sent to has sends, not runs: each accepted batch is one runs row.
        sb.a(if matches!(s.name.as_str(), "android" | "gpg" | "import:3ds") {
            "<p>Last send: "
        } else {
            "<p>Last good run: "
        });
        match s.last_ok.as_deref().and_then(parse_instant) {
            Some(ok) => sb.a(esc(&fmt::date_time(ok, zone))),
            None => sb.a("<span class=\"muted\">never</span>"),
        };
        if s.last_run_ok == Some(true)
            && let Some(c) = s.last_count
        {
            sb.a(" <span class=\"muted\">(").a(c.to_string()).a(" new)</span>");
        }
        sb.a("</p>");
        if bad {
            sb.a("<details class=\"diagnostic\"><summary>Error details</summary>");
            let at = s.last_run_at.as_deref().and_then(parse_instant);
            sb.a("<p class=\"err\">");
            sb.a(at.map_or_else(
                || "Failed: ".to_string(),
                |a| format!("Failed {}: ", esc(&fmt::date_time(a, zone))),
            ));
            sb.a(esc(s.error.as_deref().unwrap_or("unknown error"))).a("</p>");
            if let Some(fix) = fixes::for_error(&s.name, s.error.as_deref()) {
                sb.a("<p class=\"fix\"><strong>Fix:</strong> ").a(esc(&fix)).a("</p>");
            }
            sb.a("</details>");
        }
        sb.a("</div>");
    }
    sb.a("</div>");
}

// ---- assets ----

/// The page's base CSS: `PlayedPlatforms.CSS`, then the report's own (palette from `brand`'s colours).
pub static CSS: LazyLock<String> = LazyLock::new(|| {
    [
        played_platforms::CSS,
        &[r#"
:root{--bg:"#, brand::LIGHT_BG, r#";--surface:#fcfbfe;--raised:#f6f4f9;--text:"#, brand::LIGHT_TEXT, r#";--muted:#5c5961;--border:#dddbe2;--accent:"#, brand::LIGHT_ACCENT, r#";--accent-bg:#ece9ff;--btn:#6438d0;--btnfg:"#, brand::LIGHT_BTNFG, r#";--ok:#0d6f4a;--ok-bg:#e3faed;--gold:#8a6100;--gold-bg:#fdf3d4;--bad:#8f1f22;--bad-bg:#fee9e6;--shadow:0 1px 2px rgba(32,30,35,.08);--r:12px;--page-title:1.8rem;--control:44px;--panel:20px}
@media (prefers-color-scheme:dark){:root{--bg:"#, brand::DARK_BG, r#";--surface:#0f0e11;--raised:#1b1a1f;--text:"#, brand::DARK_TEXT, r#";--muted:#a3a1a9;--border:#2f2d33;--accent:"#, brand::DARK_ACCENT, r#";--accent-bg:#241a4a;--btn:#a08efe;--btnfg:"#, brand::DARK_BTNFG, r#";--ok:#64c094;--ok-bg:#0f2a1e;--gold:#f2c14e;--gold-bg:#2e2410;--bad:#f0877f;--bad-bg:#2a1213;--shadow:none}}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html{-webkit-text-size-adjust:100%}
body{margin:0;background:var(--bg);color:var(--text);font:15px/1.45 Roboto,system-ui,-apple-system,"Segoe UI","Helvetica Neue",Arial,sans-serif;overflow-wrap:anywhere}
main{max-width:1080px;margin:0 auto;padding:16px 12px 48px}
header{display:flex;flex-wrap:wrap;align-items:flex-end;justify-content:space-between;gap:8px 16px;margin-bottom:12px}
h1{font-size:1.6rem;font-weight:600;margin:0}
header h1 svg{display:block;width:5.6em;max-width:100%;height:auto}
header p{margin:2px 0 0;font-size:.85rem}
nav{display:flex;flex-wrap:wrap;gap:6px}
nav a{text-decoration:none;font-size:.85rem;font-weight:500;padding:5px 12px;border-radius:999px;border:1px solid var(--border);background:var(--surface);color:var(--text)}
@media(hover:hover){nav a:hover{border-color:var(--accent);color:var(--accent)}}
h2{font-size:1.15rem;font-weight:600;margin:0 0 12px;display:flex;align-items:baseline;gap:8px;flex-wrap:wrap}
h3{font-size:.95rem;font-weight:600;margin:0 0 8px;display:flex;align-items:baseline;gap:8px}
.sub{font-weight:400;font-size:.85rem;color:var(--muted)}
.total{margin-left:auto;font-variant-numeric:tabular-nums;font-weight:600}
.muted{color:var(--muted)}.small{font-size:.85rem}
section{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:16px;margin:16px 0;box-shadow:var(--shadow)}
.hero{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin:12px 0}
.stat{background:var(--surface);border:1px solid var(--border);border-radius:var(--r);padding:12px;display:flex;flex-direction:column;gap:2px;min-width:0}
.stat.lead{border-color:var(--accent);background:linear-gradient(160deg,var(--accent-bg),var(--surface) 70%)}
.stat span{font-size:.8rem}
.stat strong{font-size:1.5rem;font-weight:600;line-height:1.2;font-variant-numeric:tabular-nums}
.banner{border:1px solid var(--border);background:var(--accent-bg);border-radius:var(--r);padding:8px 12px;margin:8px 0}
.banner.bad{background:var(--bad-bg);color:var(--bad);border-color:var(--bad)}
a{color:var(--accent)}
.cols{display:block}.quietsrc{margin:16px 0 0}.quietsrc>summary{cursor:pointer;padding:4px 0}.quietsrc[open]>summary{margin-bottom:8px}
.day{position:relative;margin:0 0 12px 12px;padding:0 0 0 16px;border-left:2px solid var(--border)}
.day::before{content:"";position:absolute;left:-6px;top:4px;width:10px;height:10px;border-radius:50%;background:var(--accent)}
.day.idle::before{background:var(--border)}
.day:last-child{margin-bottom:0}
.none{margin:0 0 4px}
ul.rows{list-style:none;margin:0;padding:0;display:grid;gap:6px}
.row{display:flex;align-items:center;gap:12px;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:8px 12px 8px 8px}
.rb{flex:1;min-width:0}
.rn{font-weight:600}
.rm{display:flex;flex-wrap:wrap;align-items:center;gap:2px 8px;font-size:.82rem;margin-top:2px}
.rt{font-variant-numeric:tabular-nums;font-weight:600;text-align:right;max-width:40%}
.rt .muted{font-weight:400;font-size:.8rem}
.tile{position:relative}
.tile i.warn{--wb:16px;position:absolute;z-index:1;right:3px;top:3px;width:var(--wb);height:var(--wb);display:grid;place-items:center;border-radius:50%;background:#161321eb;box-shadow:0 0 0 1px #ff956859,0 1px 3px #0006;color:#ff9568;-webkit-backdrop-filter:blur(6px);backdrop-filter:blur(6px);pointer-events:auto}
.tile i.warn svg{width:62%;height:62%;fill:none;stroke:currentColor;stroke-width:1.7;stroke-linejoin:round;stroke-linecap:round}
.tile i.warn svg circle{fill:currentColor;stroke:none}
.tile.big i.warn{--wb:26px;right:10px;top:10px}
.tile.art{position:relative;overflow:hidden;width:var(--w,42px);height:var(--h,62px)}
.tile.art.big{width:var(--w);height:var(--h)}
.tile.art img{position:absolute;inset:0;display:block;width:100%;height:100%;object-fit:cover}
.tile.art img[src^="/v1/android-icon/"]{object-fit:contain}
.tile.art b{display:none;font-weight:600}.tile.art.na b{display:inline}
.tile{flex:none;width:44px;height:44px;border-radius:10px;display:flex;align-items:center;justify-content:center;font-weight:600;font-size:1rem;letter-spacing:.02em;color:#fff;background:#586069}
.platform-chips{display:inline-flex;flex-wrap:wrap;gap:4px 8px}
.chip{display:inline-block;font-size:.72rem;font-weight:600;line-height:1.55;padding:0 8px;border-radius:999px;color:#fff;background:#586069;white-space:nowrap}
.chip .ci{width:1.1em;height:1.1em;vertical-align:-.2em;margin:0 4px 0 -2px;fill:currentColor}.chip .ci.pw{width:2em}
.play-time .steam,.steam{--pf:#af92ff;--pt:#0f1115}.play-time .deck,.deck{--pf:#ffb879;--pt:#0f1115}.play-time .mac,.mac{--pf:#80baff;--pt:#0f1115}.play-time .ps5,.ps5{--pf:#70deeb;--pt:#0f1115}.play-time .ps4,.ps4{--pf:#919cff;--pt:#0f1115}
.play-time .switch2,.switch2{--pf:#ff8193;--pt:#0f1115}.play-time .switch,.switch{--pf:#ffa183;--pt:#0f1115}.play-time .xbox,.xbox{--pf:#b2dc75;--pt:#0f1115}.play-time .pc,.pc{--pf:#71d6a0;--pt:#0f1115}.play-time .ea,.ea{--pf:#ff86d6;--pt:#0f1115}.play-time .android,.android{--pf:#40e6ba;--pt:#0f1115}.play-time .nintendo3ds,.nintendo3ds{--pf:#f0cf5a;--pt:#0f1115}.play-time .px,.px{--pf:#b3afbe;--pt:#0f1115}
@media(prefers-color-scheme:light){
.steam{--pf:#6843bd;--pt:#fff}.deck{--pf:#a65417;--pt:#fff}.mac{--pf:#206cab;--pt:#fff}.ps5{--pf:#007180;--pt:#fff}.ps4{--pf:#434db0;--pt:#fff}
.switch2{--pf:#bc294b;--pt:#fff}.switch{--pf:#b34120;--pt:#fff}.xbox{--pf:#51751c;--pt:#fff}.pc{--pf:#198045;--pt:#fff}.ea{--pf:#a3237f;--pt:#fff}.android{--pf:#00765b;--pt:#fff}.nintendo3ds{--pf:#7f6400;--pt:#fff}.px{--pf:#586069;--pt:#fff}
}
.tile,.chip,.bar i,i.d{color:var(--pt,#fff);background:var(--pf,#586069)}
.pill{display:inline-block;font-size:.72rem;line-height:1.5;padding:0 8px;border-radius:999px;border:1px solid var(--border);color:var(--muted);vertical-align:middle;white-space:nowrap;font-weight:500}
.pill.name{border-color:var(--accent);color:var(--accent);background:var(--accent-bg)}
.pill.today{border-color:var(--accent);background:var(--accent);color:var(--btnfg)}
.pill.ok{border-color:var(--ok);color:var(--ok);background:var(--ok-bg)}
.pill.gold{border-color:var(--gold);color:var(--gold);background:var(--gold-bg)}
.back{display:inline-flex;align-items:center;gap:6px;text-decoration:none;font-size:.88rem;font-weight:500;line-height:1.3;padding:5px 12px;border-radius:999px;border:1px solid var(--border);background:var(--surface);color:var(--text)}@media(hover:hover){.back:hover{border-color:var(--accent);color:var(--accent)}}.back svg{flex:none;display:block}
.pill.bad{border-color:var(--bad);color:var(--bad);background:var(--bad-bg)}
#want-form{margin-bottom:16px;max-width:650px;gap:10px}
#want-form input{flex:1;min-width:0}
#want-results{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:0 16px;margin-bottom:20px}
.want-head{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 0}
#want-hits .gc .tile{width:52px;height:74px}
#want-hits .gb{display:flex;flex-direction:column;align-items:flex-start;gap:3px;overflow-wrap:anywhere}
#want-hits .edit{margin:0;flex-direction:column;align-items:flex-end;gap:0;max-width:45%}
#want-hits .msg:not(:empty){margin-top:6px;text-align:right}
#want-search:has(#want-results:not([hidden])) + p{display:none}
@media(max-width:540px){#want-form input,#want-form button{flex-basis:100%}#want-form .msg:empty{display:none}}
.glist{display:grid;grid-template-columns:repeat(auto-fill,minmax(320px,1fr));gap:8px}
.gc{display:flex;gap:12px;background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px;min-width:0}
.gb{flex:1;min-width:0;display:flex;flex-direction:column}
.gb>.bar{margin-top:auto}.gb>.gm{margin-bottom:8px}   /* the bar sits at the card's foot, so bars line up across a row */
.gh{display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:baseline;column-gap:10px}
.gbadge{margin-top:4px;line-height:1}
.gname{font-weight:600}
.gl{color:inherit;text-decoration:none}@media(hover:hover){.gl:hover{color:var(--accent);text-decoration:underline}}
.gt{font-weight:600;font-variant-numeric:tabular-nums;white-space:nowrap;text-align:right}
.gm{font-size:.8rem;margin-top:4px}
.bar{display:flex;gap:2px;height:6px;border-radius:3px;overflow:hidden;margin:8px 0 6px}
.bar i{display:block;min-width:3px}
.bar i.unk,i.d.unk{background:repeating-linear-gradient(135deg,var(--border) 0 3px,transparent 3px 6px);color:var(--muted)}
.unkm,.unkt,.gt.unk{color:var(--muted);font-weight:500}.gt.unk{font-size:.8rem}
.plats{display:flex;flex-wrap:wrap;gap:2px 12px;font-size:.78rem;color:var(--muted)}
.lg{display:inline-flex;align-items:center;gap:5px;white-space:nowrap}
.d{display:inline-block;width:8px;height:8px;border-radius:50%}
.ctl{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin:8px 0}
select,input[type=search],input[type=text],input[type=date],input[type=number]{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--border);border-radius:var(--r);height:var(--control);padding:8px 12px;min-width:0;max-width:100%;flex:1 1 200px}
button{font:inherit;font-size:.88rem;font-weight:600;color:var(--btnfg);background:var(--btn);border:1px solid var(--btn);border-radius:24px;padding:8px 16px;cursor:pointer}
.edit>button:not(.link){min-height:var(--control)}
button.quiet{background:transparent;color:var(--accent);border-color:var(--border)}
button:disabled{opacity:.6;cursor:default}
/* The dialog blocks duplicate edits immediately. Fast requests never paint a loading state. */
@keyframes playd-wait{from{opacity:0}to{opacity:1}}
#reload[open],.widget-loader{animation:playd-wait 200ms steps(1,end)}
#reload{position:fixed;inset:0;margin:0;width:100%;height:100%;max-width:none;max-height:none;border:0;padding:0;background:#07060bc2;backdrop-filter:blur(2px);cursor:progress}
#reload[open]{display:grid;place-items:center}
#reload::backdrop{background:transparent}
#reload svg{width:84px;height:84px}
.widget-loader{display:block;width:44px;height:44px;margin:30px auto;pointer-events:none}
@keyframes playd-reserve{from{height:0}to{height:104px}}
#want-loading{overflow:hidden;animation:playd-reserve 200ms steps(1,end)}
button:focus-visible,select:focus-visible,input:focus-visible,summary:focus-visible,a:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
.edit{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:center;margin-top:8px}
.edit details{flex-basis:100%}
.edit label{display:block;font-size:.85rem;padding:2px 0}
.edit.sgform label{display:inline;padding:0}
.edit.sgform input{flex:1 1 220px;padding:6px 10px}
.keys ul{margin:4px 0;padding-left:20px;font-size:.82rem}
summary{cursor:pointer;color:var(--accent);font-size:.85rem}
details.merge{margin-top:14px}
.msg{font-size:.85rem;margin:.2em 0;min-height:0}.msg.bad{color:var(--bad)}.msg.ok{color:var(--ok)}
[hidden]{display:none!important}
.cards{display:grid;gap:8px}
.card{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px 12px}
.signin-btn{display:inline-flex;align-items:center;min-height:44px;padding:0 18px;border-radius:24px;background:var(--btn);color:var(--btnfg);text-decoration:none;font-weight:600;border:0;font:inherit;font-weight:600;cursor:pointer}
.setup-field{display:flex;flex-direction:column;gap:4px;margin:10px 0 2px;font-weight:500}
.setup-field input{font:inherit;font-weight:400;padding:9px 10px;min-height:var(--control);border:1px solid var(--border);border-radius:var(--r);background:var(--surface);color:var(--text);width:100%}
.setup-msg{font-size:.85rem}.setup-msg.bad{color:var(--bad)}.card.bad{border-color:var(--bad)}
.card p{margin:4px 0 0;font-size:.88rem}.err{color:var(--bad)}
.item{background:var(--raised);border:1px solid var(--border);border-radius:var(--r);padding:10px 12px;margin:8px 0}
.secondary{display:grid;grid-template-columns:minmax(0,1fr) auto minmax(0,1fr);align-items:center;gap:8px;margin:0 0 22px;min-height:44px}
.secondary>svg{grid-column:2;width:90px;height:auto}
.secondary a{display:block;line-height:44px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;background:none;border:none;padding:0;color:var(--text);text-decoration:none;font-weight:600}
.secondary a svg{vertical-align:middle;margin-right:6px}
.secondary a:hover{color:var(--accent)}
.secondary+h1{font-size:var(--page-title);letter-spacing:-.5px;font-weight:700;margin-bottom:16px}
main.utility{max-width:560px;padding:clamp(24px,8vw,68px) 20px}
.utility .back:hover{background:var(--btn);color:var(--btnfg);text-decoration:underline}
.utility .back{min-height:var(--control);background:var(--btn);color:var(--btnfg);border:none;padding-inline:18px}
:is(.tracking,.diagnostic,.quietsrc)>summary{display:block;list-style:none;position:relative;min-height:var(--control);padding:12px 28px 12px 0;font-weight:600;color:var(--text)}
:is(.tracking,.diagnostic,.quietsrc)>summary::-webkit-details-marker{display:none}
:is(.tracking,.diagnostic,.quietsrc,.pl,.mon)>summary:after{content:"";display:block;width:7px;height:7px;border:solid var(--muted);border-width:0 2px 2px 0;transform:rotate(45deg);flex:none;margin:0 4px 3px}
:is(.tracking,.diagnostic,.quietsrc)>summary:after{position:absolute;right:4px;top:18px}
:is(.tracking,.diagnostic,.quietsrc,.pl,.mon)[open]>summary:after{transform:rotate(225deg);margin-bottom:-3px}
button.quiet[data-act=hide],.play-actions .edit button:is([data-act=continue],[aria-label^="Drop from"]){color:var(--bad);border-color:var(--bad);background:var(--bad-bg)}
footer{font-size:.82rem;margin-top:20px}
code{font:.9em ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;background:var(--accent-bg);padding:1px 5px;border-radius:5px}
@media (min-width:900px){
 main{padding:24px 20px 56px}
 .cols{display:grid;grid-template-columns:minmax(0,1fr) 340px;gap:16px;align-items:start}.cols.one{display:block}
 .cols section:first-child{margin-top:0}
 .col+.col section:first-child{margin-top:0}
}
@media (max-width:640px){
 main{padding:10px 8px 40px}section{padding:12px 10px;border-radius:14px}
 .hero{grid-template-columns:1fr 1fr}.hero .lead{grid-column:1/-1}.stat strong{font-size:1.25rem}
 .glist{grid-template-columns:1fr}
 .day{margin-left:8px;padding-left:12px}
 .rt{max-width:34%}
}
@media print{button,.ctl,.edit,details.merge,nav{display:none}}
"#].concat(),
    ]
    .concat()
});

/// The report's shared script, in this order: api.ts, sgdb-id.ts, igdb-id.ts, played-platforms.ts, report.ts,
/// game-filter.ts.
pub static JS: LazyLock<String> = LazyLock::new(|| {
    [
        web_scripts::API,
        web_scripts::SGDB_ID,
        web_scripts::IGDB_ID,
        web_scripts::PLAYED_PLATFORMS,
        web_scripts::REPORT,
        web_scripts::GAME_FILTER,
    ]
    .concat()
});
