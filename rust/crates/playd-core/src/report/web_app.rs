//! `report/WebApp.kt`: the web app manifest and its icons, so a phone's browser can install the report. The PNGs are
//! the Kotlin class-path resources, embedded from the same files.

pub const PATH: &str = "/manifest.webmanifest";
pub const LINK: &str = r#"<link rel="manifest" href="/manifest.webmanifest">"#;
pub const CONTENT_TYPE: &str = "application/manifest+json";

/// A day, not the icons' week: a changed manifest should reach installed apps soon.
pub const MANIFEST_CACHE_CONTROL: &str = "public, max-age=86400";

/// Dark like the report's night colours (`report_bg` in values-night).
const BACKGROUND: &str = "#151418";

/// `ICON_LIST`: `(file name, size, purpose, bytes)`, in the manifest's order.
const ICON_LIST: [(&str, i32, &str, &[u8]); 4] = [
    (
        "app-icon-192.png",
        192,
        "any",
        include_bytes!(
            "../../../../../android/core/src/main/resources/io/github/robhannan/playtracker/core/report/app-icon-192.png"
        ),
    ),
    (
        "app-icon-maskable-192.png",
        192,
        "maskable",
        include_bytes!(
            "../../../../../android/core/src/main/resources/io/github/robhannan/playtracker/core/report/app-icon-maskable-192.png"
        ),
    ),
    (
        "app-icon-512.png",
        512,
        "any",
        include_bytes!(
            "../../../../../android/core/src/main/resources/io/github/robhannan/playtracker/core/report/app-icon-512.png"
        ),
    ),
    (
        "app-icon-maskable-512.png",
        512,
        "maskable",
        include_bytes!(
            "../../../../../android/core/src/main/resources/io/github/robhannan/playtracker/core/report/app-icon-maskable-512.png"
        ),
    ),
];

/// `ICONS.keys`: the served icon paths.
pub fn icon_paths() -> Vec<String> {
    ICON_LIST.iter().map(|(n, ..)| format!("/{n}")).collect()
}

/// `JSON`: the manifest.
pub fn json() -> String {
    let icons: Vec<String> = ICON_LIST
        .iter()
        .map(|(name, size, purpose, _)| {
            format!(r#"{{"src":"/{name}","sizes":"{size}x{size}","type":"image/png","purpose":"{purpose}"}}"#)
        })
        .collect();
    format!(
        r#"{{"name":"Playd","short_name":"Playd","id":"/","start_url":"/","scope":"/","display":"standalone","background_color":"{BACKGROUND}","theme_color":"{BACKGROUND}","icons":[{}]}}"#,
        icons.join(",")
    )
}

/// `icon(path)`: the PNG for a served icon path, or None if `path` is not one.
pub fn icon(path: &str) -> Option<&'static [u8]> {
    ICON_LIST
        .iter()
        .find(|(n, ..)| path.strip_prefix('/') == Some(n))
        .map(|(.., b)| *b)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn manifest_lists_every_icon_and_each_is_a_png() {
        let j = json();
        assert!(j.starts_with(r#"{"name":"Playd","#));
        for p in icon_paths() {
            assert!(j.contains(&format!(r#""src":"{p}""#)));
            assert_eq!(&icon(&p).unwrap()[..4], b"\x89PNG");
        }
        assert!(icon("/app-icon-1.png").is_none());
    }
}
