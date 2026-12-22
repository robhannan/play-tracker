//! Ported from `SgdbTest.kt` (WP16 R2d), the logic: parsing, name matching, API addresses, image choice, the planner,
//! backoff and limits. The run (`SgdbRun`, HTTP) is R5's; `ArtPick` and the pages are R3's.

use std::cell::Cell;
use std::collections::HashMap;
use std::rc::Rc;

use playd_core::art::sgdb::{
    Confidence, Scope, SgdbGame, SgdbGameIn, SgdbImage, SgdbLimits, SgdbMatchRow, SgdbRoleRow, SgdbTask, api, matching,
    parse, pick, planner,
};
use playd_core::art::{ArtRole, ArtShape, ArtStatus};
use playd_core::model::GameKey;
use playd_core::zone::Instant;

fn now() -> Instant {
    Instant::parse("2026-12-15T21:00:00Z").unwrap()
}

fn res(n: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources/sgdb")
        .join(n);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

// ---- parsing ----

#[test]
fn parses_the_steam_game_and_search_answers() {
    let g = parse::game(&res("game-portal2.json")).unwrap();
    assert_eq!(
        g,
        SgdbGame {
            id: 17830,
            name: "Portal 2".into(),
            year: Some(2011),
            verified: true
        }
    );
    let s = parse::search(&res("search-portal2.json")).unwrap();
    assert_eq!(s.len(), 5);
    assert_eq!(s[1].name, "Portal 2: The Final Hours");
    assert_eq!(s[2].year, None, "no release date given");
    assert_eq!(parse::search(&res("search-none.json")), Some(vec![]));
    assert_eq!(parse::game(&res("notfound.json")), None);
    assert_eq!(parse::search("not json"), None);
    assert_eq!(parse::images(r#"{"success":false}"#), None);
}

#[test]
fn parses_grids_heroes_and_logos_with_their_thumbs() {
    let grids = parse::images(&res("grids-portal2.json")).unwrap();
    assert_eq!(grids.len(), 5);
    assert_eq!((grids[0].width, grids[0].height), (600, 900));
    assert_eq!(grids[0].style, "alternate");
    assert_eq!(
        grids[0].thumb.as_deref(),
        Some("https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg")
    );
    let logos = parse::images(&res("logos-portal2.json")).unwrap();
    assert!(
        logos
            .iter()
            .all(|l| l.mime == "image/png" && l.thumb.as_deref().unwrap().contains("/logo_thumb/"))
    );
    assert!(
        parse::images(&res("heroes-astro.json")).unwrap().iter().all(|h| h
            .thumb
            .as_deref()
            .unwrap()
            .contains("/hero_thumb/"))
    );
}

// ---- matching ----

fn cands(f: &str) -> Vec<SgdbGame> {
    parse::search(&res(f)).unwrap()
}

fn g(id: i64, name: &str, year: Option<i32>) -> SgdbGame {
    SgdbGame {
        id,
        name: name.into(),
        year,
        verified: true,
    }
}

fn conf(name: &str, year: Option<i32>, c: &[SgdbGame]) -> Confidence {
    matching::choose(name, year, c).confidence
}

fn id(name: &str, year: Option<i32>, c: &[SgdbGame]) -> Option<i64> {
    matching::choose(name, year, c).game.map(|g| g.id)
}

#[test]
fn exact_matches_are_accepted_when_unique() {
    let portal = matching::choose("Portal 2", None, &cands("search-portal2.json"));
    assert_eq!(portal.confidence, Confidence::Exact);
    assert_eq!(portal.game.unwrap().id, 17830);
    assert_eq!(id("Astro Bot", None, &cands("search-astro.json")), Some(5454475));
    assert_eq!(id("HADES™", None, &cands("search-hades.json")), Some(4997889));
    assert_eq!(
        conf(
            "the legend of zelda - tears of the kingdom",
            None,
            &[g(5303117, "The Legend of Zelda: Tears of the Kingdom", None)]
        ),
        Confidence::Exact,
        "case, punctuation and accents do not matter"
    );
    assert_eq!(
        conf(
            "Pokémon: Legends Arceus",
            None,
            &[g(1, "Pokemon Legends: Arceus", None)]
        ),
        Confidence::Exact
    );
    assert_eq!(
        conf("Assassin’s Creed", None, &[g(1, "Assassins Creed", None)]),
        Confidence::Exact
    );
    assert_eq!(
        conf("Tom & Jerry", None, &[g(1, "Tom and Jerry", None)]),
        Confidence::Exact
    );
}

#[test]
fn near_matches_ignore_edition_and_platform_words_and_an_unambiguous_the() {
    assert_eq!(
        conf("Hades Standard Edition", None, &[g(1, "Hades", None)]),
        Confidence::Near
    );
    assert_eq!(
        conf("Hollow Knight PS4", None, &[g(1, "Hollow Knight", None)]),
        Confidence::Near
    );
    assert_eq!(
        conf(
            "The Witcher 3: Wild Hunt - Complete Edition",
            None,
            &[g(7, "Witcher 3: Wild Hunt", None), g(8, "The Witcher", None)]
        ),
        Confidence::Near
    );
    assert_eq!(
        conf("Celeste for Nintendo Switch", None, &[g(1, "Celeste", None)]),
        Confidence::Near
    );
    // The more specific result wins when our name is exactly that one.
    let totk = cands("search-totk.json");
    assert_eq!(
        id("The Legend of Zelda: Tears of the Kingdom", None, &totk),
        Some(5303117)
    );
    assert_eq!(
        id(
            "The Legend of Zelda: Tears of the Kingdom - Nintendo Switch 2 Edition",
            None,
            &totk
        ),
        Some(5483965)
    );
}

#[test]
fn ambiguous_and_missing_names_give_no_match() {
    let two = [g(1, "Astro", Some(2022)), g(2, "Astro", Some(2023))];
    assert_eq!(conf("Astro", None, &two), Confidence::Ambiguous);
    assert_eq!(id("Astro", None, &two), None);
    assert_eq!(id("Astro", Some(2023), &two), Some(2));
    assert_eq!(conf("Astro", Some(2020), &two), Confidence::Ambiguous);
    assert_eq!(
        conf(
            "Game Deluxe Edition",
            None,
            &[g(1, "Game", None), g(2, "The Game", None)]
        ),
        Confidence::Ambiguous
    );
    assert_eq!(
        conf("Astro Bot Rescue", None, &cands("search-astro.json")),
        Confidence::None
    );
    assert_eq!(conf("Zzzqx Nonexistent Game", None, &[]), Confidence::None);
    assert_eq!(conf("  ™ ", None, &cands("search-astro.json")), Confidence::None);
    assert_eq!(
        conf("Hades", None, &[g(5, "Hades", None), g(5, "Hades", None)]),
        Confidence::Exact
    );
    // "Portal" must not match "Portal 2".
    let others: Vec<SgdbGame> = cands("search-portal2.json")
        .into_iter()
        .filter(|c| c.id != 17830 && !c.name.eq_ignore_ascii_case("Portal"))
        .collect();
    assert_eq!(conf("Portal", None, &others), Confidence::None);
}

#[test]
fn normalisation_rules() {
    assert_eq!(
        matching::normalise("Assassin's Creed® Brotherhood™"),
        "assassins creed brotherhood"
    );
    assert_eq!(matching::normalise("Pokémon & More"), "pokemon and more");
    assert_eq!(
        matching::loose("The Witcher 3: Wild Hunt - Digital Deluxe Edition"),
        "witcher 3 wild hunt"
    );
    assert_eq!(matching::loose("Hades (Nintendo Switch Edition)"), "hades");
    assert_eq!(
        matching::loose("PC"),
        "pc",
        "a name that is only a platform word is left alone"
    );
}

// ---- API addresses ----

#[test]
fn addresses_and_parameters_are_the_tested_ones() {
    assert_eq!(
        api::steam_game("620"),
        "https://www.steamgriddb.com/api/v2/games/steam/620"
    );
    assert_eq!(
        api::steam_game("620/../x"),
        "https://www.steamgriddb.com/api/v2/games/steam/620"
    );
    assert_eq!(
        api::search("Portal 2"),
        "https://www.steamgriddb.com/api/v2/search/autocomplete/Portal%202"
    );
    assert_eq!(
        api::search("The Legend of Zelda: Tears of the Kingdom"),
        "https://www.steamgriddb.com/api/v2/search/autocomplete/The%20Legend%20of%20Zelda%3A%20Tears%20of%20the%20Kingdom"
    );
    assert_eq!(
        api::search("Fate/Samurai™"),
        "https://www.steamgriddb.com/api/v2/search/autocomplete/Fate%20Samurai"
    );
    assert!(
        api::grids(17830).ends_with(
            "/grids/game/17830?dimensions=600x900,342x482,660x930&types=static&nsfw=false&humor=false&limit=8"
        )
    );
    assert!(api::heroes(17830).ends_with("/heroes/game/17830?types=static&nsfw=false&humor=false&limit=8"));
    assert!(api::logos(17830).ends_with("/logos/game/17830?types=static&nsfw=false&humor=false&limit=8"));
    assert_eq!(api::clean_term(&"x".repeat(300)).len(), 100);
    assert_eq!(
        api::icons(17830),
        "https://www.steamgriddb.com/api/v2/icons/game/17830?types=static&nsfw=false&humor=false&limit=8"
    );
    assert_eq!(api::images(ArtRole::Icon, 5), api::icons(5));
    assert!(
        api::landscape(42).contains("/grids/game/42?dimensions=920x430,460x215&types=static&nsfw=false&humor=false")
    );
    assert_eq!(ArtRole::Icon.wire(), "icon");
    assert_eq!(ArtRole::parse("icon"), Some(ArtRole::Icon));
    assert_eq!(ArtShape::Square.default_size(ArtRole::Icon), (64, 64));
}

// ---- choosing an image ----

#[derive(Clone)]
struct Img {
    w: i32,
    h: i32,
    style: &'static str,
    mime: &'static str,
    thumb: Option<String>,
    epilepsy: bool,
    nsfw: bool,
    humor: bool,
    url: &'static str,
}

fn img(w: i32, h: i32, style: &'static str) -> Img {
    Img {
        w,
        h,
        style,
        mime: "image/png",
        thumb: Some(format!("https://cdn2.steamgriddb.com/thumb/t{w}{h}{style}.jpg")),
        epilepsy: false,
        nsfw: false,
        humor: false,
        url: "https://cdn2.steamgriddb.com/grid/x.png",
    }
}

impl Img {
    fn thumb(mut self, t: Option<&str>) -> Img {
        self.thumb = t.map(str::to_string);
        self
    }
    fn i(&self) -> SgdbImage {
        SgdbImage {
            url: self.url.into(),
            thumb: self.thumb.clone(),
            width: self.w,
            height: self.h,
            style: self.style.into(),
            mime: self.mime.into(),
            epilepsy: self.epilepsy,
            nsfw: self.nsfw,
            humor: self.humor,
        }
    }
}

fn imgs(list: &[Img]) -> Vec<SgdbImage> {
    list.iter().map(Img::i).collect()
}

#[test]
fn posters_prefer_portrait_alternate_art_and_never_unsuitable_ones() {
    let items = parse::images(&res("grids-portal2.json")).unwrap();
    let p = pick::poster(&items).unwrap();
    assert_eq!(
        p.url,
        "https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg"
    );
    assert_eq!(p.shape, ArtShape::Portrait);
    assert_eq!((p.width, p.height), (600, 900));
    assert_eq!(
        pick::poster(&imgs(&[
            img(600, 900, "no_logo"),
            img(600, 900, "no_logo").thumb(Some("https://cdn2.steamgriddb.com/thumb/other.jpg"))
        ]))
        .unwrap()
        .url,
        "https://cdn2.steamgriddb.com/thumb/t600900no_logo.jpg",
        "a textless no_logo grid only when nothing else"
    );
    assert_eq!(
        pick::poster(&imgs(&[img(600, 900, "no_logo"), img(600, 900, "alternate")]))
            .unwrap()
            .url,
        "https://cdn2.steamgriddb.com/thumb/t600900alternate.jpg",
        "alternate beats no_logo even later in the list"
    );
    let mut evil = img(600, 900, "alternate").thumb(Some("https://evil.example.com/t.jpg"));
    evil.url = "https://evil.example.com/a.png";
    let bad = [
        Img {
            epilepsy: true,
            ..img(600, 900, "alternate")
        },
        Img {
            nsfw: true,
            ..img(600, 900, "alternate")
        },
        Img {
            humor: true,
            ..img(600, 900, "alternate")
        },
        img(920, 430, "alternate"),
        evil,
    ];
    assert_eq!(pick::poster(&imgs(&bad)), None);
    assert_eq!(
        pick::poster(&imgs(&[img(342, 482, "alternate")])).unwrap().shape,
        ArtShape::Portrait
    );
    assert_eq!(
        pick::poster(&imgs(&[img(600, 900, "alternate").thumb(None)]))
            .unwrap()
            .url,
        "https://cdn2.steamgriddb.com/grid/x.png",
        "without a thumb the full image url is the address"
    );
}

#[test]
fn backdrops_are_wide_and_logos_are_wide_official_and_not_black() {
    let b = pick::backdrop(&parse::images(&res("heroes-astro.json")).unwrap()).unwrap();
    assert_eq!(b.shape, ArtShape::Landscape);
    assert!(b.url.contains("/hero_thumb/"));
    assert_eq!((b.width, b.height), (3840, 1240));
    assert_eq!(
        pick::backdrop(&imgs(&[img(600, 900, "alternate"), img(1000, 900, "alternate")])),
        None
    );
    let l = pick::logo(&parse::images(&res("logos-astro.json")).unwrap()).unwrap();
    assert!(l.url.contains("/logo_thumb/"));
    assert_eq!(l.shape, ArtShape::Landscape);
    let mixed = [
        img(500, 500, "official"),
        img(900, 300, "black"),
        img(900, 300, "white").thumb(Some("https://cdn2.steamgriddb.com/logo_thumb/w.png")),
        img(800, 200, "official").thumb(Some("https://cdn2.steamgriddb.com/logo_thumb/o.png")),
    ];
    assert_eq!(
        pick::logo(&imgs(&mixed)).unwrap().url,
        "https://cdn2.steamgriddb.com/logo_thumb/o.png"
    );
    assert_eq!(pick::logo(&imgs(&[img(500, 500, "official")])).unwrap().width, 500);
    assert_eq!(
        pick::logo(&imgs(&[Img {
            mime: "image/jpeg",
            ..img(900, 300, "alternate")
        }])),
        None
    );
}

#[test]
fn landscape_grids_prefer_titles_and_reject_other_shapes_and_unsafe_art() {
    let small = img(460, 215, "alternate");
    let big = img(920, 430, "alternate");
    assert_eq!(pick::landscape(&imgs(&[small.clone(), big])).unwrap().width, 920);
    assert_eq!(
        pick::landscape(&imgs(&[img(920, 430, "no_logo"), small]))
            .unwrap()
            .width,
        460
    );
    assert_eq!(
        pick::landscape(&imgs(&[
            img(600, 900, "alternate"),
            img(1920, 620, "alternate"),
            Img {
                nsfw: true,
                ..img(920, 430, "alternate")
            }
        ])),
        None
    );
}

#[test]
fn a_poster_keeps_its_full_image_address_but_other_roles_do_not() {
    let p = pick::poster(&parse::images(&res("grids-portal2.json")).unwrap()).unwrap();
    assert_eq!(
        p.url,
        "https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg"
    );
    assert_eq!(
        p.full.as_deref(),
        Some("https://cdn2.steamgriddb.com/grid/7668636048c4fbe8df8ffb388679e933.png")
    );
    assert_eq!(
        pick::logo(&parse::images(&res("logos-portal2.json")).unwrap())
            .unwrap()
            .full,
        None
    );
    assert_eq!(
        pick::backdrop(&parse::images(&res("heroes-portal2.json")).unwrap())
            .unwrap()
            .full,
        None
    );
}

#[test]
fn icons_prefer_the_official_one_then_png_and_always_store_a_png_thumb() {
    let all = parse::images(&res("icons-portal2.json")).unwrap();
    assert_eq!(all.len(), 4);
    let s = pick::icon(&all).unwrap();
    assert_eq!(
        s.url,
        "https://cdn2.steamgriddb.com/icon/aaaa0000aaaa0000aaaa0000aaaa0003/32/256x256.png"
    );
    assert_eq!(s.shape, ArtShape::Square);
    assert_eq!(s.width, 256);
    assert_eq!(pick::pick(ArtRole::Icon, &all), Some(s));
    let png = pick::icon(&parse::images(&res("icons-astro.json")).unwrap()).unwrap();
    assert_eq!(
        png.url,
        "https://cdn2.steamgriddb.com/icon_thumb/bbbb0000bbbb0000bbbb0000bbbb0002.png"
    );
    let ico = Img {
        mime: "image/vnd.microsoft.icon",
        url: "https://cdn2.steamgriddb.com/icon/x.ico",
        ..img(0, 0, "official").thumb(None)
    };
    assert_eq!(pick::icon(&imgs(&[ico])), None);
}

#[test]
fn unsuitable_icons_are_never_picked() {
    assert_eq!(pick::icon(&[]), None);
    assert_eq!(pick::icon(&imgs(&[img(300, 100, "custom")])), None);
    assert_eq!(pick::icon(&imgs(&[img(16, 16, "custom")])), None);
    assert_eq!(
        pick::icon(&imgs(&[
            Img {
                epilepsy: true,
                ..img(64, 64, "custom")
            },
            Img {
                nsfw: true,
                ..img(64, 64, "custom")
            },
            Img {
                humor: true,
                ..img(64, 64, "custom")
            }
        ])),
        None
    );
    assert_eq!(
        pick::icon(&imgs(&[Img {
            url: "https://evil.example/i.png",
            ..img(64, 64, "custom").thumb(None)
        }])),
        None
    );
    assert_eq!(
        pick::icon(&imgs(&[img(64, 64, "custom").thumb(None)])).unwrap().url,
        "https://cdn2.steamgriddb.com/grid/x.png"
    );
}

// ---- planner ----

fn game(
    id: &str,
    last: Option<&str>,
    m: Option<SgdbMatchRow>,
    roles: HashMap<ArtRole, SgdbRoleRow>,
    src: &str,
) -> SgdbGameIn {
    SgdbGameIn {
        key: GameKey::new(src, id),
        name: format!("Game {id}"),
        steam_app_id: None,
        last_played: last.map(str::to_string),
        match_: m,
        roles,
        scope: Scope::Tracked,
        release_year: None,
    }
}

fn plain(id: &str, last: Option<&str>) -> SgdbGameIn {
    game(id, last, None, HashMap::new(), "steam")
}

fn ok(id: i64) -> SgdbMatchRow {
    SgdbMatchRow {
        status: ArtStatus::Ok,
        sgdb_id: Some(id),
        name: Some("Game".into()),
        tries: 0,
        next_try: None,
        how: None,
    }
}

fn mrow(status: ArtStatus, id: Option<i64>, name: Option<&str>, tries: i32, next: Option<&str>) -> SgdbMatchRow {
    SgdbMatchRow {
        status,
        sgdb_id: id,
        name: name.map(str::to_string),
        tries,
        next_try: next.map(str::to_string),
        how: None,
    }
}

fn role(status: ArtStatus, tries: i32, next: Option<&str>) -> SgdbRoleRow {
    SgdbRoleRow {
        tries,
        next_try: next.map(str::to_string),
        ..SgdbRoleRow::new(status)
    }
}

fn roles(list: &[(ArtRole, SgdbRoleRow)]) -> HashMap<ArtRole, SgdbRoleRow> {
    list.iter().cloned().collect()
}

fn desc(p: &[SgdbTask]) -> Vec<String> {
    p.iter()
        .map(|t| {
            let what = match t {
                SgdbTask::Fetch { role, .. } => role.wire(),
                SgdbTask::Resolve(_) => "resolve",
            };
            format!("{what}:{}", t.game().key.source_game_id)
        })
        .collect()
}

fn plan(games: &[SgdbGameIn]) -> Vec<String> {
    desc(&planner::plan(games, now(), 200))
}

#[test]
fn planner_orders_recent_posters_first_then_logos_and_backdrops_then_older_posters() {
    let games = [
        plain("ancient", Some("2024-01-01")),
        plain("a", Some("2026-12-14")),
        plain("b", Some("2026-12-01")),
        plain("never", None),
        plain("quiet", Some("2026-06-01")),
    ];
    assert_eq!(
        plan(&games),
        [
            "resolve:a",
            "poster:a",
            "resolve:b",
            "poster:b",
            "logo:a",
            "logo:b",
            "backdrop:a",
            "backdrop:b",
            "resolve:quiet",
            "poster:quiet",
            "resolve:ancient",
            "poster:ancient",
            "resolve:never",
            "poster:never",
            "logo:quiet",
            "backdrop:quiet",
            "icon:a",
            "icon:b",
            "icon:quiet",
            "landscape:a",
            "landscape:b",
            "landscape:quiet",
            "landscape:ancient",
            "landscape:never",
            "logo:ancient",
            "logo:never",
            "backdrop:ancient",
            "backdrop:never",
            "icon:ancient",
            "icon:never",
        ]
    );
}

#[test]
fn undated_matched_game_backfills_logo_first_and_waits_when_nothing_is_due() {
    let done = SgdbRoleRow::new(ArtStatus::Ok);
    let input = game(
        "legacy",
        None,
        Some(ok(17830)),
        roles(&[(ArtRole::Poster, done.clone()), (ArtRole::Landscape, done.clone())]),
        "xbox",
    );
    assert_eq!(
        plan(std::slice::from_ref(&input)),
        ["logo:legacy", "backdrop:legacy", "icon:legacy"]
    );
    let mut cached = input.clone();
    cached.roles.insert(ArtRole::Logo, done);
    assert_eq!(plan(std::slice::from_ref(&cached)), ["backdrop:legacy", "icon:legacy"]);
    let mut waiting = cached;
    waiting.roles.insert(
        ArtRole::Backdrop,
        role(ArtStatus::None, 0, Some("2027-01-01T00:00:00Z")),
    );
    waiting
        .roles
        .insert(ArtRole::Icon, role(ArtStatus::Failed, 1, Some("2027-01-01T00:00:00Z")));
    assert!(plan(&[waiting]).is_empty());
}

#[test]
fn manual_scopes_need_only_their_roles() {
    let mut historical = plain("72", None);
    historical.key = GameKey::new("start", "72");
    historical.scope = Scope::Historical;
    let fresh = plain("fresh", Some("2026-12-14"));
    let p = plan(&[historical, fresh]);
    assert_eq!(p[p.len() - 3..], ["resolve:72", "logo:72", "backdrop:72"]);
}

#[test]
fn planner_skips_resolved_cleared_waiting_and_done_work() {
    let future = Some("2026-12-20T00:00:00Z");
    let past = Some("2026-12-15T20:00:00Z");
    let games = [
        game(
            "resolved",
            Some("2026-12-14"),
            Some(ok(5)),
            roles(&[
                (ArtRole::Poster, SgdbRoleRow::new(ArtStatus::Ok)),
                (ArtRole::Logo, role(ArtStatus::None, 0, future)),
                (ArtRole::Backdrop, role(ArtStatus::Failed, 2, past)),
            ]),
            "steam",
        ),
        game(
            "cleared",
            Some("2026-12-14"),
            Some(mrow(ArtStatus::Cleared, Some(5), Some("x"), 0, None)),
            HashMap::new(),
            "steam",
        ),
        game(
            "none-wait",
            Some("2026-12-14"),
            Some(mrow(ArtStatus::None, None, None, 0, future)),
            HashMap::new(),
            "steam",
        ),
        game(
            "none-due",
            Some("2026-12-14"),
            Some(mrow(ArtStatus::None, None, None, 0, past)),
            HashMap::new(),
            "steam",
        ),
        game(
            "failed-wait",
            Some("2026-12-14"),
            Some(mrow(ArtStatus::Failed, None, None, 2, future)),
            HashMap::new(),
            "steam",
        ),
    ];
    assert_eq!(
        plan(&games),
        [
            "backdrop:resolved",
            "resolve:none-due",
            "poster:none-due",
            "logo:none-due",
            "backdrop:none-due",
            "icon:none-due",
            "icon:resolved",
            "landscape:none-due",
            "landscape:resolved",
        ]
    );
}

#[test]
fn backoff_doubles_is_capped_and_none_waits_a_month() {
    let hour = 3600;
    assert_eq!(planner::backoff(1), 2 * hour);
    assert_eq!(planner::backoff(2), 4 * hour);
    assert_eq!(planner::backoff(4), 16 * hour);
    assert_eq!(planner::backoff(12), 7 * 24 * hour);
    assert_eq!(planner::backoff(100), 7 * 24 * hour);
    assert_eq!(planner::NONE_RETRY, 30 * 24 * hour);
}

#[test]
fn limits_stop_at_requests_bytes_or_time_and_share_the_runs_network_total() {
    let t = Rc::new(Cell::new(0_i64));
    let clock = |t: &Rc<Cell<i64>>| {
        let t = t.clone();
        Box::new(move || t.get()) as Box<dyn Fn() -> i64>
    };
    let mut l = SgdbLimits::new(2, 100, 1000, clock(&t));
    assert!(l.allows());
    l.spent(10);
    assert!(l.allows());
    l.spent(10);
    assert!(!l.allows());
    let mut b = SgdbLimits::new(40, 50, 1000, clock(&t));
    b.spent(60);
    assert!(!b.allows());
    let tm = SgdbLimits::new(40, 1000, 1000, clock(&t));
    t.set(1001);
    assert!(!tm.allows());
    assert_eq!(SgdbLimits::bytes_for(0, 950_000, 200_000), 200_000);
    assert_eq!(SgdbLimits::bytes_for(800_000, 950_000, 200_000), 150_000);
    assert_eq!(SgdbLimits::bytes_for(2_000_000, 950_000, 200_000), 0);
    assert_eq!(SgdbLimits::bytes_for(-1, 950_000, 200_000), 200_000);
}

#[test]
fn posters_without_a_full_image_are_backfilled_last_of_all() {
    let old = "https://cdn2.steamgriddb.com/thumb/7668636048c4fbe8df8ffb388679e933.jpg";
    let stale = || {
        let mut r: HashMap<ArtRole, SgdbRoleRow> = ArtRole::ALL
            .iter()
            .map(|r| (*r, SgdbRoleRow::new(ArtStatus::Ok)))
            .collect();
        r.insert(
            ArtRole::Poster,
            SgdbRoleRow {
                url: Some(old.into()),
                needs_full: true,
                ..SgdbRoleRow::new(ArtStatus::Ok)
            },
        );
        r
    };
    let games = [
        game("old", Some("2026-12-14"), Some(ok(17830)), stale(), "steam"),
        plain("new", Some("2025-01-01")),
        game("unmatched", Some("2026-12-14"), None, stale(), "steam"),
    ];
    let p = planner::plan(&games, now(), 200);
    assert_eq!(desc(&p).last().unwrap(), "poster:old");
    let backfills: Vec<&SgdbTask> = p
        .iter()
        .filter(|t| matches!(t, SgdbTask::Fetch { backfill: true, .. }))
        .collect();
    assert_eq!(backfills.len(), 1, "only matched games are backfilled");
    assert!(matches!(p.last().unwrap(), SgdbTask::Fetch { backfill: true, .. }));
}

#[test]
fn matched_games_are_back_filled_with_only_their_icon() {
    let done = || {
        roles(&[
            (ArtRole::Poster, SgdbRoleRow::new(ArtStatus::Ok)),
            (ArtRole::Logo, SgdbRoleRow::new(ArtStatus::Ok)),
            (ArtRole::Backdrop, SgdbRoleRow::new(ArtStatus::Ok)),
            (ArtRole::Landscape, SgdbRoleRow::new(ArtStatus::Ok)),
        ])
    };
    let with = |extra: (ArtRole, SgdbRoleRow)| {
        let mut r = done();
        r.insert(extra.0, extra.1);
        r
    };
    let games = [
        game("old-done", Some("2026-12-14"), Some(ok(17830)), done(), "steam"),
        plain("fresh", Some("2026-12-13")),
        game(
            "stale",
            Some("2024-01-01"),
            Some(ok(5454475)),
            roles(&[(ArtRole::Poster, SgdbRoleRow::new(ArtStatus::Ok))]),
            "steam",
        ),
        game(
            "has-icon",
            Some("2026-12-12"),
            Some(ok(5)),
            with((ArtRole::Icon, SgdbRoleRow::new(ArtStatus::Ok))),
            "steam",
        ),
        game(
            "icon-waits",
            Some("2026-12-12"),
            Some(ok(6)),
            with((ArtRole::Icon, role(ArtStatus::None, 0, Some("2027-01-01T00:00:00Z")))),
            "steam",
        ),
    ];
    assert_eq!(
        plan(&games),
        [
            "resolve:fresh",
            "poster:fresh",
            "logo:fresh",
            "backdrop:fresh",
            "icon:old-done",
            "icon:fresh",
            "landscape:fresh",
            "landscape:stale",
            "logo:stale",
            "backdrop:stale",
            "icon:stale",
        ]
    );
}
