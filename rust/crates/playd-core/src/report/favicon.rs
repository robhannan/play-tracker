//! `report/Favicon.kt`: the page icon, served as `GET /favicon.svg` (the Playd mark of `brand/playd-icon.svg`, with
//! the dark variant chosen by `prefers-color-scheme` inside the SVG).

pub const PATH: &str = "/favicon.svg";

/// The icon and the web app manifest: every page's head carries both.
pub const LINK: &str = concat!(
    r#"<link rel="icon" type="image/svg+xml" href="/favicon.svg">"#,
    r#"<link rel="manifest" href="/manifest.webmanifest">"#
);

/// Long cache: the icon changes only with a new app version.
pub const CACHE_CONTROL: &str = "public, max-age=604800";

pub const SVG: &str = concat!(
    r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">"#,
    r#"<style>.d{fill:#5135a4}.s{fill:none;stroke:#fff}.f{fill:#fff}@media (prefers-color-scheme:dark){.d{fill:#a08efe}.s{stroke:#0f0e11}.f{fill:#0f0e11}}</style>"#,
    r#"<circle class="d" cx="50" cy="50" r="50"/>"#,
    r#"<g class="s" stroke-width="5.6" stroke-linejoin="round">"#,
    r#"<path d="M65 32H71Q78 32 80 40L88 68Q90 77 81 77Q78 77 75 74L64 63H36L25 74Q22 77 19 77Q10 77 12 68L20 40Q22 32 29 32H44L50 38L72 16"/>"#,
    r#"<path d="M24 48H40M32 40V56"/></g>"#,
    r#"<path class="f" d="M41 55L58 38H66L49 55Z"/>"#,
    r#"<g class="f"><circle cx="63" cy="52" r="3.4"/><circle cx="71" cy="44" r="3.4"/></g></svg>"#,
);

#[cfg(test)]
mod tests {
    #[test]
    fn link_names_both_paths() {
        assert!(super::LINK.contains(super::PATH));
        assert!(super::LINK.ends_with(crate::report::web_app::LINK));
    }
}
