//! ReplayPage.kt. Text from games, unlocks and artwork is escaped before it enters slide markup.
use super::html::{Push, esc};
use super::replay::{self, MONTHS, ReplayGame, ReplayInput, ReplayPlatform, ReplayStats, TOP, WEEKDAYS};
use super::report_data::fmt;
use super::{brand, favicon, game_key, html, platform_icons, replay_art as art, share_card, web_scripts};
use crate::zone::{Instant, LocalDate, Zone};

pub const PATH: &str = "/replay";
pub const COVER: &str = "/replay/cover/";
pub const CSS: &str = include_str!("replay.css");
pub fn href(year: i32) -> String {
    format!("{PATH}?y={year}")
}

pub fn year_param(target: &str, now: Instant, zone: &Zone) -> Option<i32> {
    let y = target
        .split_once('?')?
        .1
        .split('&')
        .find_map(|v| v.strip_prefix("y="))?;
    if y.encode_utf16().count() != 4 || !y.chars().all(crate::text::is_digit) {
        return None;
    }
    let n = i32::try_from(crate::kt::to_long_or_null(y)?).ok()?;
    (1990..=now.date(zone).year + 1).contains(&n).then_some(n)
}

pub(crate) fn colour(p: &str) -> &'static str {
    match p {
        "steam" => "#af92ff",
        "deck" => "#ffb879",
        "mac" => "#80baff",
        "ps5" => "#70deeb",
        "ps4" => "#919cff",
        "switch2" => "#ff8193",
        "switch" => "#ffa183",
        "xbox" => "#b2dc75",
        "pc" => "#71d6a0",
        "ea" => "#ff86d6",
        "android" => "#40e6ba",
        "nintendo3ds" => "#f0cf5a",
        _ => "#b3afbe",
    }
}

fn open(b: &mut String, theme: &str, label: &str) {
    b.a(format!(
        r#"<section class="s {theme}" aria-label="{}"><div class="in">"#,
        esc(label)
    ));
}

fn close(b: &mut String) {
    b.a("</div></section>");
}

fn rv(d: usize) -> String {
    format!(r#" rv" style="--d:{d}"#)
}

fn line(b: &mut String, text: impl AsRef<str>, d: usize, class: &str) {
    b.a(format!(r#"<p class="{class}{}">"#, rv(d))).a(text).a("</p>");
}

fn kicker(b: &mut String, text: &str) {
    line(b, esc(text), 0, "k")
}

fn big(b: &mut String, n: impl ToString, unit: &str, d: usize) {
    let n = n.to_string();
    let count = if (1..=6).contains(&n.len()) && n.bytes().all(|v| v.is_ascii_digit()) {
        format!(r#" data-n="{n}""#)
    } else {
        String::new()
    };
    line(
        b,
        format!("<b{count}>{}</b> <span>{}</span>", esc(&n), esc(unit)),
        d,
        "big",
    )
}

fn plural(n: usize, one: &str) -> String {
    format!("{n} {one}{}", if n == 1 { "" } else { "s" })
}

fn time(g: &ReplayGame) -> String {
    if g.minutes == 0 && g.unknown {
        return "time unknown".into();
    }
    fmt::minutes(g.minutes) + if g.unknown && g.minutes > 0 { " + ?" } else { "" }
}

fn name(g: &ReplayGame) -> String {
    let text = esc(&g.game.name);
    match game_key::game_href(g.game) {
        Some(url) => format!(r#"<a href="{}">{text}</a>"#, esc(&url)),
        None => text,
    }
}

fn poster(b: &mut String, input: &ReplayInput, g: &ReplayGame, class: &str) {
    let c = colour(g.platforms.first().map_or("", String::as_str));
    let id = g.game.id;
    b.a(format!(
        r#"<span data-cover="{COVER}{id}" class="po {class}" style="--c:{c}"><b aria-hidden="true">{}</b>"#,
        esc(&html::monogram(&g.game.name))
    ));
    if let Some(a) = input
        .art
        .get(&id)
        .and_then(|a| a.poster.as_ref().or(a.backdrop.as_ref()))
    {
        b.a(format!(
            r#"<img src="{}" width="{}" height="{}" alt=""{}>"#,
            esc(&a.src),
            a.width,
            a.height,
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    b.a("</span>");
}

fn emblem(b: &mut String, mark: &str, accent: &str) {
    if !mark.is_empty() {
        b.a(format!(
            r#"<div class="emblem{};--ink:{accent}" aria-hidden="true">"#,
            rv(0)
        ))
        .a(art::ORBIT)
        .a(mark)
        .a("</div>");
    }
}

fn illustration(b: &mut String, svg: &str) {
    b.a(format!(r#"<div class="art{}" aria-hidden="true">"#, rv(0)))
        .a(art::STARS)
        .a(svg)
        .a("</div>");
}

fn heading(b: &mut String, text: &str) {
    b.a(format!(r#"<h2 class="gt{}">{}</h2>"#, rv(1), esc(text)));
}

fn short(d: LocalDate) -> String {
    let label = fmt::date_label(d);
    label.rsplit_once(' ').map_or(label.as_str(), |p| p.0).into()
}

fn ratio(n: i32, max: i32) -> String {
    // Formatter's %.3f rounds halves up.
    let v = (i64::from(n) * 2000 + i64::from(max)) / (2 * i64::from(max));
    format!("{}.{:03}", v / 1000, v % 1000)
}

fn plus(s: &ReplayStats) -> &'static str {
    if s.has_unknown || s.approximate { "+" } else { "" }
}

fn years(b: &mut String, input: &ReplayInput) {
    let mut others: Vec<_> = input.years.iter().copied().filter(|&y| y != input.year).collect();
    if others.is_empty() {
        return;
    }
    others.sort_unstable_by(|a, b| b.cmp(a));
    b.a(format!(
        r#"<nav class="yrs{}" aria-label="Other years"><span>Replay another year</span>"#,
        rv(1)
    ));
    for y in others {
        b.a(format!(r#"<a href="{}">{y}</a>"#, href(y)));
    }
    b.a("</nav>");
}

fn back(b: &mut String) {
    line(b, r#"<a class="btn ghost" href="/">Back to report</a>"#, 3, "");
}

/// Render the supplied year, with the same compiled navigation and PNG export scripts as Kotlin.
pub fn render(s: &ReplayStats, input: &ReplayInput, zone: &Zone) -> String {
    let mut b = String::with_capacity(48 * 1024);
    b.a(r##"<!DOCTYPE html>
<html lang="en-GB"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover"><meta name="color-scheme" content="dark"><meta name="theme-color" content="#0b0a10"><meta name="referrer" content="no-referrer">"##);
    b.a(favicon::LINK)
        .a(format!("<title>{} Replay - Playd</title><style>", s.year))
        .a(CSS)
        .a(share_card::ACTIONS_CSS)
        .a("</style></head><body>")
        .a(platform_icons::sprite());
    b.a(r#"<div class="bar" id="bar" aria-hidden="true"></div><a class="x" href="/" aria-label="Close Replay, back to report" title="Back to report"><svg viewBox="0 0 16 16" width="18" height="18" aria-hidden="true"><path d="M3.5 3.5l9 9m0-9-9 9" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg></a><main class="deck" id="deck">"#);
    let empty = s.games.is_empty();
    open(&mut b, "t0", if empty { "Nothing yet" } else { "Introduction" });
    emblem(&mut b, brand::PLAYD_REPLAY, "#c4abff");
    b.a(format!(
        r#"<div class="logo{}">{}</div><h1 class="yr{}">{}</h1>"#,
        rv(0),
        brand::PLAYD_LOGO,
        rv(1),
        s.year
    ));
    if empty {
        line(
            &mut b,
            format!(
                "Nothing recorded for {}{}.",
                s.year,
                if s.partial { " yet" } else { "" }
            ),
            2,
            "t",
        );
        years(&mut b, input);
        back(&mut b);
        close(&mut b);
    } else {
        line(&mut b, "Replay", 2, "rp");
        line(
            &mut b,
            if s.partial {
                "Your year in games, so far."
            } else {
                "Your year in games."
            },
            3,
            "t",
        );
        line(
            &mut b,
            r#"<span class="js-only">Tap to continue</span><span class="no-js">Scroll to continue</span>"#,
            4,
            "hint",
        );
        close(&mut b);
        overview(&mut b, s, input);
        top_game(&mut b, s, input);
        ranking(&mut b, s, input);
        platforms(&mut b, s);
        rhythm(&mut b, s, input);
        clock(&mut b, s, zone);
        milestones(&mut b, s, input);
        summary(&mut b, s, input, zone);
    }
    b.a("</main><script>")
        .a(web_scripts::REPLAY)
        .a(web_scripts::CARD_SHARE)
        .a(web_scripts::REPLAY_DOWNLOAD)
        .a("</script></body></html>");
    b
}

fn overview(b: &mut String, s: &ReplayStats, input: &ReplayInput) {
    open(b, "t1", "Time played");
    illustration(b, &art::dial(s.active_days, s.days_in_year));
    if s.minutes > 0 {
        kicker(b, "This year you played for");
        let (n, u) = replay::big(s.minutes);
        big(b, n, &format!("{u}{}", plus(s)), 1);
        let pct = (s.active_days as f64 * 100. / s.days_in_year.max(1) as f64).round();
        line(
            b,
            format!(
                "across <b>{}</b>, {pct}% of the year{}.",
                plural(s.active_days, "day"),
                if s.partial { " so far" } else { "" }
            ),
            2,
            "t",
        );
        let per = s.minutes / s.active_days.max(1) as i32;
        if per > 0 {
            line(
                b,
                format!("That's about <b>{}</b> on a day you played.", fmt::minutes(per)),
                3,
                "t dim",
            )
        }
    } else {
        kicker(b, "This year you played on");
        big(b, s.active_days, if s.active_days == 1 { "day" } else { "days" }, 1);
        line(
            b,
            "The platforms didn't say for how long, but the achievements and last-played dates did say when.",
            2,
            "t dim",
        );
    }
    close(b);
    open(b, "t2", "Games played");
    illustration(b, brand::PLAYD_COLLECTION);
    kicker(b, "You picked up");
    big(b, s.games.len(), if s.games.len() == 1 { "game" } else { "games" }, 1);
    if s.platforms.len() > 1 {
        line(
            b,
            format!("on <b>{}</b>.", plural(s.platforms.len(), "platform")),
            2,
            "t",
        )
    }
    b.a(format!(
        r#"<div class="wall{}{}" aria-hidden="true">"#,
        if s.games.len() <= 4 { " fan" } else { "" },
        rv(3)
    ));
    for g in s.games.iter().take(15) {
        poster(b, input, g, "w")
    }
    b.a("</div>");
    close(b)
}

fn top_game(b: &mut String, s: &ReplayStats, input: &ReplayInput) {
    let g = &s.games[0];
    let a = input.art.get(&g.game.id);
    b.a(r#"<section class="s t3 hero" aria-label="Game of the year">"#);
    if let Some(a) = a
        && let Some(bg) = a.backdrop.as_ref().or(a.poster.as_ref())
    {
        b.a(format!(
            r#"<img class="bg{}" src="{}" width="{}" height="{}" alt="" aria-hidden="true"{}>"#,
            if a.backdrop.is_none() { " blur" } else { "" },
            esc(&bg.src),
            bg.width,
            bg.height,
            html::img_attrs(html::ON_ERROR_DROP)
        ));
    }
    b.a(r#"<div class="in">"#);
    illustration(b, art::CROWN);
    kicker(b, "Your game of the year");
    if let Some(l) = a.and_then(|a| a.logo.as_ref()) {
        let w = (160. * l.width as f64 / l.height.max(1) as f64).round().max(1.);
        b.a(format!(
            r#"<h2 class="gt{}"><img class="lg" src="{}" width="{w}" height="160"{} alt="{}"></h2>"#,
            rv(1),
            esc(&l.src),
            html::img_attrs(html::ON_ERROR_LOGO),
            esc(&g.game.name)
        ));
    } else {
        heading(b, &g.game.name)
    }
    let mut facts = vec![];
    if g.minutes > 0 {
        facts.push(format!("<b>{}</b>", time(g)))
    }
    facts.push(format!("<b>{}</b>", plural(g.days, "day")));
    if g.months > 1 {
        facts.push(format!("in <b>{}</b>", plural(g.months, "month")))
    }
    line(b, facts.join(" · "), 2, "t");
    if s.minutes > 0 && g.minutes > 0 {
        line(
            b,
            format!(
                "{}% of everything you played.",
                (g.minutes as f64 * 100. / s.minutes as f64).round()
            ),
            3,
            "t dim",
        )
    }
    if !g.platforms.is_empty() {
        let both = fmt::pc_both(g.platforms.iter().map(String::as_str));
        b.a(format!(r#"<p class="chips{}">"#, rv(4)));
        for p in &g.platforms {
            b.a(format!(
                r#"<span class="chip" style="--c:{}">{}{}</span>"#,
                colour(p),
                platform_icons::use_icon(p),
                esc(&fmt::platform(p, both))
            ));
        }
        b.a("</p>");
    }
    if let Some(url) = game_key::game_href(g.game) {
        line(
            b,
            format!(r#"<a class="btn" href="{}">See the game</a>"#, esc(&url)),
            5,
            "",
        )
    }
    close(b)
}

fn ranking(b: &mut String, s: &ReplayStats, input: &ReplayInput) {
    let n = s.games.len().min(TOP);
    if n < 2 {
        return;
    }
    open(b, "t4", "Top games");
    b.a(r#"<div class="ranking">"#).a(art::CROWN);
    kicker(b, &format!("Your top {n}"));
    b.a(r#"</div><ol class="top">"#);
    for (i, g) in s.games.iter().take(n).enumerate() {
        b.a(format!(r#"<li class="{}"><span class="n">{}</span>"#, rv(i + 1), i + 1));
        poster(b, input, g, "sm");
        b.a(format!(
            r#"<span class="tb"><span class="tn">{}</span><span class="tm">{}</span>"#,
            name(g),
            if g.minutes > 0 { time(g) } else { plural(g.days, "day") }
        ));
        if g.minutes > 0 {
            b.a(format!(
                r#"<i class="meter" style="--v:{}"></i>"#,
                ratio(g.minutes, s.games[0].minutes)
            ));
        }
        b.a("</span></li>");
    }
    b.a("</ol>");
    close(b)
}

fn platforms(b: &mut String, s: &ReplayStats) {
    let Some(top) = s.platforms.first() else { return };
    open(b, "t5", "Platforms");
    let timed = top.minutes > 0;
    let both = fmt::pc_both(s.platforms.iter().map(|p| p.platform.as_str()));
    let one = s.platforms.len() == 1;
    let label = |p: &ReplayPlatform| fmt::platform(&p.platform, both);
    let duration = |p: &ReplayPlatform| {
        if timed {
            fmt::minutes(p.minutes)
        } else {
            plural(p.days, "day")
        }
    };
    let value = |p: &ReplayPlatform| if timed { p.minutes } else { p.days as i32 };
    emblem(b, &platform_icons::use_icon(&top.platform), colour(&top.platform));
    kicker(
        b,
        if one {
            "One platform did it all"
        } else {
            "Where you played"
        },
    );
    b.a(format!(
        r#"<h2 class="gt{};color:{}">{}</h2>"#,
        rv(1),
        colour(&top.platform),
        esc(&label(top))
    ));
    line(
        b,
        format!(
            "{} {}: <b>{}</b> over {}.",
            if one { "Total" } else { "Most of your" },
            if timed { "time" } else { "days" },
            duration(top),
            plural(top.games, "game")
        ),
        2,
        "t",
    );
    if !one {
        let total = s.platforms.iter().map(value).fold(0, i32::wrapping_add).max(1);
        let alt = s
            .platforms
            .iter()
            .map(|p| format!("{} {}", label(p), duration(p)))
            .collect::<Vec<_>>()
            .join(", ");
        b.a(format!(
            r#"<div class="stack{}" role="img" aria-label="{}">"#,
            rv(3),
            esc(&alt)
        ));
        for p in &s.platforms {
            if value(p) > 0 {
                b.a(format!(
                    r#"<i style="--c:{};flex:{}"></i>"#,
                    colour(&p.platform),
                    value(p)
                ));
            }
        }
        b.a(format!(r#"</div><ul class="legend{}">"#, rv(4)));
        for p in &s.platforms {
            let pct = if value(p) > 0 {
                format!("{}%", (value(p) as f64 * 100. / total as f64).round())
            } else {
                "–".into()
            };
            b.a(format!(
                r#"<li><i style="--c:{}">{}</i>{}<span>{pct}</span></li>"#,
                colour(&p.platform),
                platform_icons::use_icon(&p.platform),
                esc(&label(p))
            ));
        }
        b.a("</ul>");
    }
    close(b)
}

fn rhythm(b: &mut String, s: &ReplayStats, input: &ReplayInput) {
    open(b, "t6", "Your rhythm");
    kicker(b, "Your year, month by month");
    let timed = s.months.iter().any(|&m| m > 0);
    let values = if timed { s.months } else { s.month_days };
    let max = values.into_iter().max().unwrap().max(1);
    if let Some(m) = s.busiest_month {
        heading(b, MONTHS[m - 1]);
        let days = plural(s.month_days[m - 1] as usize, "day");
        let desc = if timed {
            format!("<b>{}</b> over {days}.", fmt::minutes(s.months[m - 1]))
        } else {
            format!("<b>{days}</b> of play.")
        };
        line(b, format!("was your biggest month: {desc}"), 2, "t");
    }
    let alt = MONTHS
        .iter()
        .zip(values)
        .map(|(month, n)| {
            format!(
                "{month} {}",
                if timed {
                    fmt::minutes(n)
                } else {
                    plural(n as usize, "day")
                }
            )
        })
        .collect::<Vec<_>>()
        .join(", ");
    b.a(format!(
        r#"<div class="months{}" role="img" aria-label="{}">"#,
        rv(3),
        esc(&alt)
    ));
    for (i, v) in values.into_iter().enumerate() {
        let m = i + 1;
        b.a(format!(
            r#"<span{}><i style="--step:{m};--v:{}"></i><b>{}</b></span>"#,
            highlight(Some(m) == s.busiest_month),
            ratio(v, max),
            &MONTHS[i][..1]
        ));
    }
    b.a("</div>");
    let mut facts = vec![];
    if let Some(d) = replay::favourite_weekday(s) {
        facts.push(format!("<b>{}s</b> were your day", WEEKDAYS[d - 1]))
    }
    if let Some(st) = s.streak.filter(|st| st.days >= 2) {
        facts.push(format!(
            "{} longest streak was <b>{} days</b> ({} to {})",
            if facts.is_empty() { "Your" } else { "your" },
            st.days,
            short(st.from),
            short(st.to)
        ))
    }
    if !facts.is_empty() {
        line(b, facts.join("; ") + ".", 4, "t dim")
    }
    close(b);
    if let Some(d) = &s.busiest_day {
        open(b, "t7", "Biggest day");
        illustration(b, &art::calendar(d.date.day));
        kicker(b, "Your biggest day");
        heading(b, &fmt::day_label(d.date));
        let (n, u) = replay::big(d.minutes);
        big(b, n, u, 2);
        b.a(format!(r#"<div class="row{}">"#, rv(3)));
        for g in d
            .games
            .iter()
            .filter_map(|id| s.games.iter().find(|g| g.game.id == *id))
            .take(4)
        {
            b.a(r#"<span class="rg">"#);
            poster(b, input, g, "xs");
            b.a("<span>").a(name(g)).a("</span></span>");
        }
        b.a("</div>");
        close(b);
    }
}

fn highlight(peak: bool) -> &'static str {
    if peak { r#" class="pk""# } else { "" }
}

fn clock(b: &mut String, s: &ReplayStats, zone: &Zone) {
    let Some(h) = s.hours else { return };
    open(b, "t8", "Time of day");
    let (peak, phrase) = replay::peak(&h);
    illustration(b, if (6..=17).contains(&peak) { art::SUN } else { art::MOON });
    kicker(b, "When you played");
    heading(b, &(phrase[..1].to_uppercase() + &phrase[1..]));
    line(b, format!("Your sessions peaked around <b>{peak:02}:00</b>."), 2, "t");
    b.a(format!(
        r#"<div class="hours{}" role="img" aria-label="Session time by hour of the day, peaking at {peak:02}:00">"#,
        rv(3)
    ));
    for (i, n) in h.into_iter().enumerate() {
        b.a(format!(
            r#"<i{} style="--step:{i};--v:{}"></i>"#,
            highlight(i == peak),
            ratio(n, h[peak].max(1))
        ));
    }
    b.a(format!(r#"</div><p class="axis{}" aria-hidden="true"><span>00</span><span>06</span><span>12</span><span>18</span><span>24</span></p>"#, rv(3)));
    if let Some((sess, mins)) = s.longest_session
        && let Some(g) = s.games.iter().find(|g| Some(g.game.id) == sess.game_id)
        && let Some(start) = Instant::parse(&sess.start)
    {
        line(
            b,
            format!(
                "Longest sitting: <b>{}</b> of {} on {}.",
                fmt::minutes(mins),
                name(g),
                fmt::day_label(start.date(zone))
            ),
            4,
            "t dim",
        );
    }
    line(
        b,
        format!("From {}.", plural(s.session_count, "timed session")),
        5,
        "t dim small",
    );
    close(b)
}

fn milestones(b: &mut String, s: &ReplayStats, input: &ReplayInput) {
    if let Some(best) = s.new_games.first() {
        open(b, "t9", "New games");
        illustration(b, brand::PLAYD_DLC);
        kicker(b, "New to you this year");
        let n = s.new_games.len();
        big(b, n, if n == 1 { "new game" } else { "new games" }, 1);
        let suffix = if best.minutes > 0 {
            format!(", <b>{}</b>", time(best))
        } else {
            String::new()
        };
        line(b, format!("The one that stuck: {}{suffix}.", name(best)), 2, "t");
        b.a(format!(
            r#"<div class="shelf{}{}">"#,
            if n <= 4 { " fan" } else { "" },
            rv(3)
        ));
        for g in s.new_games.iter().take(6) {
            poster(b, input, g, "md")
        }
        b.a("</div>");
        close(b);
    }
    if s.unlocks > 0 {
        open(b, "t10", "Achievements");
        illustration(b, brand::PLAYD_TROPHY);
        kicker(b, "Achievements and trophies");
        big(b, s.unlocks, "unlocked", 1);
        line(b, format!("across {}.", plural(s.unlock_games, "game")), 2, "t");
        if let Some(r) = s.rarest
            && let Some(rarity) = r.rarity
        {
            b.a(format!(r#"<div class="rare{}">"#, rv(3)));
            if let Some(icon) = &r.icon {
                b.a(format!(
                    r#"<img src="{}" width="64" height="64" alt=""{}>"#,
                    esc(icon),
                    html::img_attrs(html::ON_ERROR_DROP)
                ));
            }
            b.a(r#"<span><span class="rl">Your rarest</span><b>"#)
                .a(esc(&r.name))
                .a("</b>");
            if let Some(g) = s.games.iter().find(|g| g.game.id == r.game_id) {
                b.a(r#"<span class="rs">"#).a(name(g)).a("</span>");
            }
            let pct = if rarity < 1. {
                format!("{:.1}", (rarity * 10.).round() / 10.)
            } else {
                rarity.round().to_string()
            };
            b.a(format!(
                r#"<span class="rs">Only {pct}% of players have it</span></span></div>"#
            ));
        }
        if let Some((d, n)) = s.unlock_day.filter(|(_, n)| *n >= 3) {
            line(
                b,
                format!("Best haul: <b>{n}</b> on {}.", fmt::day_label(d)),
                4,
                "t dim",
            )
        }
        close(b)
    }
    let n = s.finished.len();
    if n > 0 || !s.completed.is_empty() {
        open(b, "t11", "Finished");
        illustration(b, brand::PLAYD_COMPLETED);
        kicker(b, "You saw it through");
        if n > 0 {
            big(b, n, if n == 1 { "story finished" } else { "stories finished" }, 1)
        } else {
            big(b, s.completed.len(), "at 100%", 1)
        }
        b.a(r#"<ul class="fin">"#);
        for (i, (g, d)) in s.finished.iter().take(6).enumerate() {
            b.a(format!(r#"<li class="{}">"#, rv(i + 2)));
            poster(b, input, g, "xs");
            b.a(format!(
                r#"<span>{}</span><span class="when">{}</span></li>"#,
                name(g),
                short(*d)
            ));
        }
        b.a("</ul>");
        if !s.completed.is_empty() {
            let prefix = if n > 0 {
                format!("And <b>{}</b> at 100%: ", plural(s.completed.len(), "game"))
            } else {
                String::new()
            };
            let names = s.completed.iter().take(4).map(name).collect::<Vec<_>>().join(", ");
            line(
                b,
                prefix + &names + if s.completed.len() > 4 { " and more." } else { "." },
                n.min(6) + 2,
                "t dim",
            );
        }
        close(b)
    }
    if let Some(p) = &s.persona {
        open(b, &format!("t12 p-{}", p.key), "Your player type");
        illustration(b, &art::persona(p.key, s.platforms.first().map_or("", |p| &p.platform)));
        kicker(b, &format!("Your {} player type", s.year));
        b.a(format!(r#"<h2 class="pt{}">{}</h2>"#, rv(1), esc(&p.title)));
        line(b, esc(&p.why), 2, "t");
        close(b)
    }
}

fn summary(b: &mut String, s: &ReplayStats, input: &ReplayInput, zone: &Zone) {
    open(b, "t13", "Summary");
    b.a(format!(
        r#"<div class="sc-box" data-year="{}"><div class="card{}"><div class="ch"><span class="logo sm">{}</span><b>{}{} Replay</b>"#,
        s.year,
        rv(0),
        brand::PLAYD_LOGO,
        brand::PLAYD_REPLAY,
        s.year
    ))
    .a("</div>");
    b.a(r#"<div class="cg">"#);
    poster(b, input, &s.games[0], "lg");
    b.a(r#"<div><span class="cl">Top games</span><ol>"#);
    for g in s.games.iter().take(TOP) {
        b.a("<li>").a(esc(&g.game.name)).a("</li>");
    }
    b.a(r#"</ol></div></div><dl class="cs">"#);
    fn cell(b: &mut String, label: &str, value: impl ToString) {
        b.a(format!(
            "<div><dt>{label}</dt><dd>{}</dd></div>",
            esc(&value.to_string())
        ));
    }
    if s.minutes > 0 {
        let (n, u) = replay::big(s.minutes);
        cell(b, "Time played", format!("{n} {u}{}", plus(s)))
    }
    cell(b, "Days played", s.active_days);
    cell(b, "Games", s.games.len());
    if let Some(p) = s.platforms.first() {
        b.a("<div><dt>Top platform</dt><dd>")
            .a(platform_icons::use_icon(&p.platform))
            .a(esc(&fmt::platform(&p.platform, false)))
            .a("</dd></div>");
    }
    if s.unlocks > 0 {
        cell(b, "Achievements", s.unlocks)
    }
    if let Some(p) = &s.persona {
        cell(b, "Player type", p.title.strip_prefix("The ").unwrap_or(&p.title))
    }
    b.a(r#"</dl><div class="strip" aria-hidden="true">"#);
    for g in s.games.iter().skip(1).take(4) {
        poster(b, input, g, "xs")
    }
    b.a("</div></div>");
    share_card::wait(b, brand::PLAYD_LOADING);
    b.a("</div>");
    share_card::actions(b, "");
    years(b, input);
    line(b, esc(&footnote(s, input, zone)), 2, "foot");
    back(b);
    close(b)
}

pub fn footnote(s: &ReplayStats, input: &ReplayInput, zone: &Zone) -> String {
    let mut parts = vec![];
    for (n, label) in [
        (s.sources.tracked, "tracked live"),
        (s.sources.imported, "from Sony's data report (times approximate)"),
        (
            s.sources.evidence_only,
            "known only from achievements or last-played dates (no time counted)",
        ),
    ] {
        if n > 0 {
            parts.push(format!("{} {label}", plural(n, "day")))
        }
    }
    let mut text = String::new();
    if s.partial {
        text.a(format!("{} so far, to {}. ", s.year, short(input.now.date(zone))));
    }
    if !parts.is_empty() {
        text.a("Built from ").a(parts.join(", ")).a(".");
    }
    if let Some(d) = input
        .tracked_since
        .filter(|d| d.year == s.year && (d.month, d.day) != (1, 1))
    {
        text.a(format!(
            " Live tracking began on {}; play before then counts only where a platform or import recorded it.",
            fmt::date_label(d)
        ));
    }
    text.a(format!(" Days are local ({}).", zone.id()));
    text
}
