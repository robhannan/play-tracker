//! Ported from `DiscoverTest.kt` (refresh and ranking; the views and `WantToPlay` are R3's) and the URL and sink parts of
//! `ArtTest.kt` (WP16 R2d). `ArtPick` and the pages are R3's.

use std::collections::BTreeSet;

use playd_core::art::{ArtHint, ArtRole, ArtShape, ArtSink, urls};
use playd_core::igdb::discover::{self, Taste};
use playd_core::igdb::meta;
use playd_core::json::{JsonObject, OrgJson};
use playd_core::prefs::GamePrefs;
use playd_core::zone::LocalDate;

fn day() -> LocalDate {
    LocalDate::parse("2026-12-19").unwrap()
}

fn now_second() -> i64 {
    day().epoch_day() * 86_400
}

fn liked(rating: i32) -> Taste {
    Taste {
        info: meta::parse(Some(
            r#"{"n":"Portal <2>","g":["Puzzle"],"sim":[[7,"Test"]],"dev":["A studio"]}"#,
        ))
        .unwrap(),
        prefs: GamePrefs {
            rating,
            ..GamePrefs::default()
        },
    }
}

fn games() -> String {
    let n = now_second();
    format!(
        r#"[
        {{"id":7,"name":"Test <script>","platforms":[6,41],"genres":[{{"name":"Puzzle"}}],"cover":{{"image_id":"co7"}},"screenshots":[{{"image_id":"sc7"}}],"summary":"Test & play"}},
        {{"id":8,"name":"Next","platforms":[6],"first_release_date":{},"cover":{{"image_id":"../bad"}}}},
        {{"id":9,"name":"Released","platforms":[6],"first_release_date":{n},"rating":85,"rating_count":35,"involved_companies":[{{"developer":true,"company":{{"name":"A studio"}}}}]}},
        {{"id":10,"name":"Console only","platforms":[167]}}]"#,
        n + 86_400
    )
}

const CHART: &str = r#"[{"game_id":9},{"game_id":7},{"game_id":8}]"#;

fn pc() -> BTreeSet<i32> {
    [6].into()
}

fn cache() -> JsonObject {
    let mut cache = JsonObject::new();
    let g = games();
    discover::refresh(&mut cache, day(), &pc(), &[liked(5)], &mut |endpoint, query| {
        assert!(!query.contains("Portal"));
        if endpoint == "games" {
            assert!(query.contains("platforms = (6)"), "{query}");
            Some(g.clone())
        } else {
            Some(CHART.into())
        }
    });
    cache
}

#[test]
fn refresh_resumes_without_replacing_successful_batches_and_trims_history() {
    let mut cache = cache();
    assert_eq!(cache.opt_string("day"), day().to_string());
    discover::refresh(&mut cache, day(), &pc(), &[liked(5)], &mut |_, _| {
        panic!("already fetched")
    });
    let tomorrow = day().plus_days(1);
    discover::refresh(&mut cache, tomorrow, &pc(), &[liked(5)], &mut |endpoint, _| {
        (endpoint != "games").then(|| CHART.to_string())
    });
    assert_eq!(cache.opt_string("day"), day().to_string());
    assert_eq!(discover::games(&cache, &pc()).len(), 3);
    let g = games();
    discover::refresh(&mut cache, tomorrow, &pc(), &[liked(5)], &mut |endpoint, _| {
        assert_eq!(endpoint, "games");
        Some(g.clone())
    });
    assert_eq!(cache.opt_string("day"), tomorrow.to_string());
    discover::refresh(&mut cache, day().plus_days(33), &pc(), &[], &mut |_, _| None);
    assert!(discover::ranks(&cache, day()).is_empty());
}

#[test]
fn ratings_change_recommendations_offline_and_platforms_are_filtered() {
    let cards = discover::games(&cache(), &pc());
    assert_eq!(cards.iter().map(|c| c.id).collect::<BTreeSet<_>>(), [7, 8, 9].into());
    assert_eq!(discover::rank(&cards, &[liked(5)])[0].game.id, 7);
    assert_eq!(discover::rank(&cards, &[liked(1)]).last().unwrap().game.id, 7);
    assert_eq!(cards.iter().find(|c| c.id == 8).unwrap().cover, None);
    let console = discover::games(&cache(), &[167].into());
    assert_eq!(console.len(), 1);
    assert_eq!(console[0].id, 10);
}

#[test]
fn search_results_drop_unsafe_covers() {
    let hits = discover::search_results(&games()).unwrap();
    assert_eq!(hits.len(), 4);
    assert_eq!(hits[0].cover.as_deref(), Some("co7"));
    assert_eq!(hits[1].cover, None);
    assert_eq!(discover::search_results("{}"), None);
}

// ---- ArtTest: URLs ----

const PSN: &str = "https://image.api.playstation.com/vulcan/ap/rnd/202611/2619/";

#[test]
fn only_listed_image_hosts_and_unsigned_urls_are_kept() {
    let n = |s: &str| urls::normalize(Some(s));
    assert_eq!(
        n("http://store-images.s-microsoft.com/image/apps.1").as_deref(),
        Some("https://store-images.s-microsoft.com/image/apps.1")
    );
    assert_eq!(
        n(" https://IMAGE.api.playstation.com/a/b.png?x=1#frag ").as_deref(),
        Some("https://image.api.playstation.com/a/b.png?x=1")
    );
    assert_eq!(
        n("https://cdn2.steamgriddb.com/thumb/abc.jpg").as_deref(),
        Some("https://cdn2.steamgriddb.com/thumb/abc.jpg")
    );
    assert_eq!(
        n("http://cdn2.steamgriddb.com/logo_thumb/abc.png").as_deref(),
        Some("https://cdn2.steamgriddb.com/logo_thumb/abc.png")
    );
    let long = format!("https://image.api.playstation.com/{}", "a".repeat(600));
    for bad in [
        "https://evil.example.com/a.png",
        "https://playstation.com.evil.com/a.png",
        "ftp://image.api.playstation.com/a.png",
        "file:///etc/passwd",
        "https://user:pw@image.api.playstation.com/a.png",
        "https://image.api.playstation.com:8443/a.png",
        "javascript:alert(1)",
        "",
        "https://image.api.playstation.com/a.png?X-Amz-Signature=abc",
        "https://img-eshop.cdn.nintendo.net/i/a.jpg?token=zzz",
        "https://img-eshop.cdn.nintendo.net/i/a.jpg?Expires=1&Signature=2",
        &long,
        "https://www.steamgriddb.com/api/v2/games/steam/620",
        "https://steamgriddb.com/a.png",
        "https://cdn2.steamgriddb.com.evil.com/a.png",
        "https://evilsteamgriddb.com/a.png",
        "https://gs2-sec.ww.prod.dl.playstation.net/a.png",
        "https://cdn3.steamgriddb.com/thumb/a.jpg",
        "https://cdn2.steamgriddb.com/thumb/a.jpg?token=1",
    ] {
        assert_eq!(n(bad), None, "{bad}");
    }
    assert_eq!(urls::normalize(None), None);
}

#[test]
fn display_urls_ask_resizing_hosts_for_the_roles_width() {
    assert_eq!(
        urls::display_url(&format!("{PSN}a.png"), ArtRole::Poster),
        format!("{PSN}a.png?w=300")
    );
    assert_eq!(
        urls::display_url(&format!("{PSN}a.png"), ArtRole::Backdrop),
        format!("{PSN}a.png?w=640")
    );
    assert_eq!(
        urls::display_url("https://store-images.s-microsoft.com/image/apps.1", ArtRole::Logo),
        "https://store-images.s-microsoft.com/image/apps.1?w=400"
    );
    let steam = "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg";
    assert_eq!(urls::display_url(steam, ArtRole::Poster), steam);
    let sg = "https://cdn2.steamgriddb.com/thumb/abc.jpg";
    assert_eq!(urls::display_url(sg, ArtRole::Poster), sg);
    assert_eq!(
        urls::display_url(&format!("{PSN}a.png?x=1"), ArtRole::Poster),
        format!("{PSN}a.png?x=1")
    );
}

#[test]
fn the_big_poster_asks_for_a_sharper_copy_where_the_host_has_one() {
    assert_eq!(
        urls::large_url(&format!("{PSN}a.png"), ArtRole::Poster),
        Some(format!("{PSN}a.png?w=720"))
    );
    assert_eq!(
        urls::large_url("https://store-images.s-microsoft.com/image/apps.1", ArtRole::Poster).as_deref(),
        Some("https://store-images.s-microsoft.com/image/apps.1?w=720")
    );
    assert_eq!(
        urls::large_url(
            "https://images.igdb.com/igdb/image/upload/t_cover_big/co1.jpg",
            ArtRole::Poster
        )
        .as_deref(),
        Some("https://images.igdb.com/igdb/image/upload/t_cover_big_2x/co1.jpg")
    );
    assert_eq!(
        urls::large_url(
            "https://cdn.cloudflare.steamstatic.com/steam/apps/1/library_600x900.jpg",
            ArtRole::Poster
        ),
        None,
        "Steam's 600x900 is enough"
    );
    assert_eq!(urls::large_url(&format!("{PSN}a.png?x=1"), ArtRole::Poster), None);
    assert_eq!(
        urls::large_url(&format!("{PSN}a.png"), ArtRole::Backdrop),
        None,
        "posters only"
    );
}

#[test]
fn the_csp_lists_exactly_the_normalized_hosts() {
    let csp = urls::csp_img_src();
    for h in urls::IMG_HOSTS {
        assert!(csp.contains(&format!("https://{h}")), "{h}");
    }
    assert!(csp.contains("https://cdn2.steamgriddb.com") && csp.contains("https://image.api.playstation.com"));
    assert!(
        !(csp.contains("*.steamgriddb")
            || csp.contains("https://*.playstation")
            || csp.contains("data:")
            || csp.contains("'self'")
            || csp.contains(" *"))
    );
}

#[test]
fn sink_keeps_the_last_hint_per_key_and_role_and_drops_bad_urls() {
    let hint = |role: ArtRole, url: &str, shape: ArtShape| ArtHint {
        source: "steam".into(),
        source_game_id: "1".into(),
        role,
        url: url.into(),
        shape,
    };
    let mut s = ArtSink::default();
    s.add(hint(
        ArtRole::Poster,
        "https://cdn.cloudflare.steamstatic.com/a.jpg",
        ArtShape::Portrait,
    ));
    s.add(hint(
        ArtRole::Poster,
        "https://cdn.cloudflare.steamstatic.com/b.jpg",
        ArtShape::Portrait,
    ));
    s.add(hint(
        ArtRole::Logo,
        "https://evil.example.com/l.png",
        ArtShape::Landscape,
    ));
    let out = s.drain();
    assert_eq!(out.len(), 1);
    assert!(out[0].url.ends_with("b.jpg"));
    assert_eq!(s.size(), 0);
}
