//! `report/IgdbView.kt`: IGDB match selection, genre tokens, summary, facts and match controls.

use super::report_data::KeyRef;
use super::{
    game_key,
    html::{self, Push, esc},
    report_data::{ReportKey, fmt},
};
use crate::art::ArtStatus;
use crate::igdb::meta::IgdbInfo;
use crate::igdb::{igdb_id, platforms};

/// A stored IGDB match (`igdb_game`) of one of a game's keys. A user row with no `igdb_id` and a `name` is a slug pin
/// still to be looked up.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbMatchInfo {
    pub source: String,
    pub source_game_id: String,
    pub status: ArtStatus,
    pub igdb_id: Option<i64>,
    pub name: Option<String>,
    pub how: Option<String>,
    pub cover_id: Option<String>,
}

/// `IgdbPick`: choosing among a game's stored IGDB matches.
pub mod igdb_pick {
    use super::IgdbMatchInfo;
    use crate::art::ArtStatus;
    use crate::report::art_view::SgdbAttention;
    use crate::report::art_view::art_pick::source_rank;

    fn rank(m: &IgdbMatchInfo) -> i32 {
        let ok = m.status == ArtStatus::Ok && m.igdb_id.is_some();
        let user = m.how.as_deref() == Some("user");
        match (ok, user) {
            (true, true) => 0,
            (true, false) => 1,
            (false, true) => 2,
            (false, false) => 3,
        }
    }

    /// The match in use: the user's pin first, then any matched, then a pin that has not worked, then whatever else.
    pub fn select(matches: &[IgdbMatchInfo]) -> Option<&IgdbMatchInfo> {
        let key = |m: &IgdbMatchInfo| (rank(m), source_rank(&m.source));
        let mut best: Option<&IgdbMatchInfo> = None;
        for m in matches {
            let better = match best {
                None => true,
                Some(b) => key(m)
                    .cmp(&key(b))
                    .then_with(|| m.source.cmp(&b.source))
                    .then_with(|| m.source_game_id.cmp(&b.source_game_id))
                    .is_lt(),
            };
            if better {
                best = Some(m);
            }
        }
        best
    }

    /// The badge reason: nothing while a match is in use, else a failed pin, else an ambiguous name.
    pub fn attention(matches: &[IgdbMatchInfo]) -> Option<SgdbAttention> {
        if matches.iter().any(|m| m.status == ArtStatus::Ok && m.igdb_id.is_some()) {
            None
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("user") && m.status == ArtStatus::Failed)
        {
            Some(SgdbAttention::IgdbFailedPin)
        } else if matches
            .iter()
            .any(|m| m.how.as_deref() == Some("ambiguous") && m.status != ArtStatus::Ok)
        {
            Some(SgdbAttention::IgdbAmbiguous)
        } else {
            None
        }
    }
}

/// `IgdbView.slug`: a genre as a short token for the card attribute and the filter (lower case letters and digits, one
/// hyphen between words).
pub fn slug(name: &str) -> String {
    let lower = crate::text::lowercase(name);
    let mut out = String::with_capacity(lower.len());
    let mut gap = false;
    for c in lower.chars() {
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            if gap && !out.is_empty() {
                out.push('-');
            }
            gap = false;
            out.push(c);
        } else {
            gap = true;
        }
    }
    // No hyphen at either end: the Kotlin's `trim('-')`.
    out
}

#[derive(Clone, Debug, Default)]
pub struct IgdbDetail {
    pub selected: Option<IgdbMatchInfo>,
    pub info: Option<IgdbInfo>,
    pub library: std::collections::HashMap<i64, KeyRef>,
    pub matches: Vec<IgdbMatchInfo>,
}

pub fn summary(sb: &mut String, info: Option<&IgdbInfo>) {
    let Some(s) = info.and_then(|i| i.summary.as_deref()) else {
        return;
    };
    if crate::json::utf16_len(s) > 330 {
        sb.a(r#"<div class="sumw"><input type="checkbox" id="sumt" class="sumt" aria-label="Show the whole summary"><p class="sum">"#)
        .a(esc(s))
        .a(r#"</p><label for="sumt" class="sumb"></label></div>"#);
    } else {
        sb.a(r#"<p class="sum1">"#).a(esc(s)).a("</p>");
    }
}

fn safe(url: &str) -> bool {
    url.starts_with("https://") || url.starts_with("http://")
}

fn link(sb: &mut String, url: &str, text: &str) {
    sb.a(r#"<a href=""#)
        .a(esc(url))
        .a(r#"" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">"#)
        .a(esc(text))
        .a("</a>");
}

fn hours(sec: Option<i32>) -> String {
    let Some(sec) = sec else { return "–".into() };
    let h = sec as f64 / 3600.;
    if h < 1. {
        format!("{} m", (sec as f64 / 60.).round().max(1.))
    } else if h >= 10. {
        format!("{} h", h.round())
    } else {
        format!("{} h", (h * 2.).round() / 2.)
    }
}

fn count(n: Option<i32>, unit: &str) -> String {
    let Some(n) = n else { return String::new() };
    let digits = super::server_panel::grouped(n.into());
    format!(
        r#" <span class="muted">({digits} {unit}{})</span>"#,
        if n == 1 { "" } else { "s" }
    )
}

fn released(i: &IgdbInfo) -> String {
    let Some(date) = i.release_date() else {
        return String::new();
    };
    let first = fmt::date_label(date);
    let per: Vec<_> = i
        .releases
        .iter()
        .filter_map(|&(p, t)| Some((platforms::name(p)?, t)))
        .collect();
    if per.len() < 2 {
        return first;
    }
    let mut s = format!(r#"<details class="rd"><summary title="Dates by platform">{first}</summary><ul>"#);
    for (name, t) in per {
        s.a("<li><span>")
            .a(esc(name))
            .a("</span> ")
            .a(fmt::date_label(crate::zone::Zone::utc().date(t)))
            .a("</li>");
    }
    s.a("</ul></details>");
    s
}

pub fn about(sb: &mut String, d: Option<&IgdbDetail>) {
    let Some(d) = d else { return };
    let Some(i) = d.info.as_ref().filter(|i| i.has_content()) else {
        return;
    };
    sb.a(r#"<section class="about" id="about"><h2>About <span class="sub">details from IGDB</span></h2>"#);
    let mut facts = String::new();
    let mut fact = |label: &str, value: String| {
        if !value.is_empty() {
            facts
                .a(r#"<div class="f"><dt>"#)
                .a(label)
                .a("</dt><dd>")
                .a(value)
                .a("</dd></div>");
        }
    };
    fact("Released", released(i));
    for (label, list) in [
        ("Developer", &i.developers),
        ("Publisher", &i.publishers),
        ("Genres", &i.genres),
        ("Themes", &i.themes),
        ("Modes", &i.modes),
        ("Perspective", &i.perspectives),
        ("Series", &i.series),
    ] {
        fact(label, esc(&list.join(", ")));
    }
    let mut ratings = vec![];
    for (label, score, n, unit) in [
        ("Critics", i.critic_score, i.critic_count, "review"),
        ("Users", i.user_score, i.user_count, "rating"),
    ] {
        if let Some(score) = score {
            ratings.push(format!("{label} <b>{score}</b>/100{}", count(n, unit)));
        }
    }
    fact("Rating", ratings.join("<br>"));
    if let Some(t) = &i.ttb {
        fact(
            "Time to beat",
            format!(
                r#"<span title="Main story, main story and extras, completionist">{} · {} · {}</span>{}<span class="lg2">main · + extras · 100%</span>"#,
                hours(t.hastily),
                hours(t.normally),
                hours(t.completely),
                count(t.count, "player")
            ),
        );
    }
    if !facts.is_empty() {
        sb.a(r#"<dl class="facts">"#).a(facts).a("</dl>");
    }
    let mut links = String::new();
    for (url, name) in [
        (&i.igdb_url, "IGDB"),
        (&i.official_url, "Official site"),
        (&i.steam_url, "Steam"),
        (&i.wiki_url, "Wikipedia"),
    ] {
        if let Some(u) = url.as_deref().filter(|u| safe(u)) {
            link(&mut links, u, name);
        }
    }
    for t in &i.trailers {
        link(
            &mut links,
            &format!("https://www.youtube.com/watch?v={}", t.video_id),
            &format!(
                "▶ {}",
                if crate::text::kt_is_blank(&t.name) {
                    "Trailer"
                } else {
                    &t.name
                }
            ),
        );
    }
    if !links.is_empty() {
        sb.a(r#"<p class="lnks">"#).a(links).a("</p>");
    }
    let mut rel = String::new();
    for (label, items) in [("Expansions &amp; DLC", &i.addons), ("Similar games", &i.similar)] {
        if items.is_empty() {
            continue;
        }
        rel.a(r#"<p class="rl"><b>"#).a(label).a("</b> ");
        for (n, r) in items.iter().enumerate() {
            if n > 0 {
                rel.a(" · ");
            }
            if let Some(k) = d.library.get(&r.id) {
                rel.a(r#"<a class="gl2" href=""#)
                    .a(esc(&game_key::href(k)))
                    .a("\">")
                    .a(esc(&r.name))
                    .a("</a>");
            } else {
                rel.a(esc(&r.name));
            }
        }
        rel.a("</p>");
    }
    if !rel.is_empty() {
        sb.a(r#"<div class="rel">"#).a(rel).a("</div>");
    }
    sb.a("</section>");
}

pub fn match_note(m: Option<&IgdbMatchInfo>) -> &'static str {
    let Some(m) = m else { return "no IGDB match yet" };
    match m.how.as_deref() {
        Some("user") if m.status == ArtStatus::Failed => {
            if m.igdb_id.is_none() {
                "set by you, but IGDB has no game with this address"
            } else {
                "set by you, but IGDB has no game with this id"
            }
        }
        Some("user") if m.igdb_id.is_none() => "set by you, looked up on the next run",
        Some("user") => "set by you",
        how if matches!(m.status, ArtStatus::None | ArtStatus::Failed) => match how {
            Some("ambiguous") => "ambiguous: several IGDB games have this name",
            Some("failed") => "lookup failed, will retry",
            _ => "no IGDB match",
        },
        Some("steam") => "matched by Steam id",
        Some("psn") => "matched by PlayStation id",
        Some("xbox") => "matched by Xbox 360 title id",
        Some("android") => "matched by Android package name",
        Some("exact") => "matched by name",
        Some("near") => "matched by a close name",
        _ => "matched",
    }
}

pub fn match_box(sb: &mut String, d: Option<&IgdbDetail>, name: &str, keys: &[ReportKey]) {
    let m = d.and_then(|d| d.selected.as_ref());
    let i = d.and_then(|d| d.info.as_ref());
    sb.a(r#"<section id="igdb"><h2>Game details</h2><p class="small" id="ignow">IGDB game: "#);
    if let Some(id) = m.and_then(|m| m.igdb_id) {
        if let Some(url) = i.and_then(|i| i.igdb_url.as_deref()).filter(|u| safe(u)) {
            link(sb, url, &id.to_string());
        } else {
            sb.a(id.to_string());
        }
        if let Some(n) = i
            .map(|i| &i.name)
            .or_else(|| m?.name.as_ref())
            .filter(|n| !n.is_empty())
        {
            sb.a(" · ").a(esc(n));
        }
        sb.a(" · ");
    } else if let Some(n) = m
        .filter(|m| m.how.as_deref() == Some("user"))
        .and_then(|m| m.name.as_ref())
        .filter(|n| !n.is_empty())
    {
        sb.a(esc(n)).a(" · ");
    }
    sb.a(match_note(m)).a(" · ");
    link(sb, &igdb_id::search_url(name), "Search on IGDB");
    sb.a(r#"</p><div class="edit sgform"><label for="igid">IGDB game</label>"#)
        .a(r#"<input id="igid" type="text" maxlength="200" autocomplete="off" spellcheck="false" placeholder="ID or igdb.com/games/...">"#)
        .a(r#"<button type="button" data-act="igpin" data-keys=""#)
        .a(esc(&html::keys_json(keys)))
        .a(r#"">Use this</button><span class="msg" role="status"></span></div><p class="muted small">Game details come from "#)
        .a(r#"<a href="https://www.igdb.com" target="_blank" rel="noopener noreferrer" referrerpolicy="no-referrer">IGDB.com"#)
        .a(r#"</a>, used for this personal, non-commercial tracker.</p></section>"#);
}

pub const CSS: &str = r##"
.sumw{position:relative;margin:0 0 12px}.sumw .sum{margin:0 0 4px;display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:4;overflow:hidden}
.sumt{position:absolute;opacity:0;width:1px;height:1px;margin:0}.sumt:checked~.sum{display:block;-webkit-line-clamp:unset;overflow:visible}
.sumb{cursor:pointer;color:var(--accent);font-size:.85rem;font-weight:500}.sumb::before{content:"More"}.sumt:checked~.sumb::before{content:"Less"}.sumt:focus-visible~.sumb{outline:2px solid var(--accent);outline-offset:2px}
.facts{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:10px 16px;margin:0 0 12px}
.facts .f{min-width:0;border-top:1px solid var(--border);padding-top:6px}.facts dt{font-size:.74rem;color:var(--muted);margin:0 0 1px}.facts dd{margin:0;font-weight:500}
.facts dd .muted{font-weight:400;font-size:.82rem}.facts dd b{font-weight:600;font-variant-numeric:tabular-nums}
.lg2{display:block;font-size:.74rem;font-weight:400;color:var(--muted)}
details.rd>summary{display:inline;color:inherit;font-size:inherit;font-weight:500}
details.rd ul{list-style:none;margin:4px 0 0;padding:0;font-size:.82rem;font-weight:400}details.rd li span{color:var(--muted);display:inline-block;min-width:6.5em}
.lnks{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 12px}
.lnks a{text-decoration:none;font-size:.82rem;font-weight:500;padding:4px 12px;border-radius:999px;border:1px solid var(--border);background:var(--raised);color:var(--text)}
@media(hover:hover){.lnks a:hover{border-color:var(--accent);color:var(--accent)}}
.rel{display:grid;gap:6px;font-size:.85rem}.rl{margin:0;color:var(--muted)}.rl b{color:var(--text);font-weight:600;margin-right:4px}.rl .gl2{color:var(--accent)}
@media (max-width:640px){.facts{grid-template-columns:1fr 1fr}}
"##;

#[cfg(test)]
mod tests {
    use super::slug;

    #[test]
    fn slugs() {
        assert_eq!(slug("Role-playing (RPG)"), "role-playing-rpg");
        assert_eq!(slug("  Hack and slash/Beat 'em up "), "hack-and-slash-beat-em-up");
        assert_eq!(slug("!!!"), "");
        assert_eq!(slug("Ünïcode"), "n-code");
    }
}
