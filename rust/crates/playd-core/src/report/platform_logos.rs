//! The platform logo files `PlayedPlatforms.logoPaths` serves (`/platforms/<id>.svg|png`), embedded from
//! `web/assets/platforms/`.

/// `(served path, bytes)`, sorted by path.
const LOGOS: &[(&str, &[u8])] = &[
    ("/platforms/11.svg", include_bytes!("../../web/assets/platforms/11.svg")),
    ("/platforms/12.svg", include_bytes!("../../web/assets/platforms/12.svg")),
    ("/platforms/13.svg", include_bytes!("../../web/assets/platforms/13.svg")),
    (
        "/platforms/130.svg",
        include_bytes!("../../web/assets/platforms/130.svg"),
    ),
    (
        "/platforms/137.svg",
        include_bytes!("../../web/assets/platforms/137.svg"),
    ),
    ("/platforms/14.svg", include_bytes!("../../web/assets/platforms/14.svg")),
    (
        "/platforms/167.svg",
        include_bytes!("../../web/assets/platforms/167.svg"),
    ),
    (
        "/platforms/169.png",
        include_bytes!("../../web/assets/platforms/169.png"),
    ),
    ("/platforms/18.svg", include_bytes!("../../web/assets/platforms/18.svg")),
    ("/platforms/19.svg", include_bytes!("../../web/assets/platforms/19.svg")),
    ("/platforms/20.svg", include_bytes!("../../web/assets/platforms/20.svg")),
    ("/platforms/21.svg", include_bytes!("../../web/assets/platforms/21.svg")),
    ("/platforms/22.svg", include_bytes!("../../web/assets/platforms/22.svg")),
    ("/platforms/23.svg", include_bytes!("../../web/assets/platforms/23.svg")),
    ("/platforms/24.svg", include_bytes!("../../web/assets/platforms/24.svg")),
    ("/platforms/29.svg", include_bytes!("../../web/assets/platforms/29.svg")),
    ("/platforms/3.svg", include_bytes!("../../web/assets/platforms/3.svg")),
    ("/platforms/33.svg", include_bytes!("../../web/assets/platforms/33.svg")),
    ("/platforms/34.svg", include_bytes!("../../web/assets/platforms/34.svg")),
    ("/platforms/35.svg", include_bytes!("../../web/assets/platforms/35.svg")),
    ("/platforms/37.svg", include_bytes!("../../web/assets/platforms/37.svg")),
    ("/platforms/38.svg", include_bytes!("../../web/assets/platforms/38.svg")),
    ("/platforms/39.svg", include_bytes!("../../web/assets/platforms/39.svg")),
    ("/platforms/4.svg", include_bytes!("../../web/assets/platforms/4.svg")),
    ("/platforms/41.svg", include_bytes!("../../web/assets/platforms/41.svg")),
    ("/platforms/46.svg", include_bytes!("../../web/assets/platforms/46.svg")),
    ("/platforms/48.svg", include_bytes!("../../web/assets/platforms/48.svg")),
    ("/platforms/49.svg", include_bytes!("../../web/assets/platforms/49.svg")),
    ("/platforms/5.svg", include_bytes!("../../web/assets/platforms/5.svg")),
    (
        "/platforms/508.svg",
        include_bytes!("../../web/assets/platforms/508.svg"),
    ),
    ("/platforms/6.svg", include_bytes!("../../web/assets/platforms/6.svg")),
    ("/platforms/7.png", include_bytes!("../../web/assets/platforms/7.png")),
    ("/platforms/8.svg", include_bytes!("../../web/assets/platforms/8.svg")),
    ("/platforms/9.svg", include_bytes!("../../web/assets/platforms/9.svg")),
    (
        "/platforms/deck.svg",
        include_bytes!("../../web/assets/platforms/deck.svg"),
    ),
    ("/platforms/ea.svg", include_bytes!("../../web/assets/platforms/ea.svg")),
    (
        "/platforms/steam.svg",
        include_bytes!("../../web/assets/platforms/steam.svg"),
    ),
];

/// The logo file served at `path`, or None when `path` is not one.
pub fn logo(path: &str) -> Option<&'static [u8]> {
    LOGOS.iter().find(|(p, _)| *p == path).map(|(_, b)| *b)
}

#[cfg(test)]
mod tests {
    #[test]
    fn every_logo_path_has_a_file() {
        for p in super::super::played_platforms::logo_paths() {
            assert!(super::logo(&p).is_some(), "{p}");
        }
    }
}
