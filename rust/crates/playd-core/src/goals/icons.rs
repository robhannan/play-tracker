//! `goals/GoalIcons.kt`: inline 24 × 24 goal markers, sized for the report's 26 px rows.

use super::GoalGroup;

/// A shape: the pieces of a marker (wrapped in [`MARKER_OPEN`]) or one bare element.
enum Shape {
    Marker(&'static [&'static str]),
    Bare(&'static str),
}

const MARKER_OPEN: &str = r##"<g fill="#491f12" stroke="#491f12" stroke-width="1.4" stroke-linejoin="round">"##;

const COMPLETED_EVENT: &[&str] = &[
    r##"<path d="M9 2H15L14 6 20 12 14 18 15 22H9L10 18 4 12 10 6Z"/>"##,
    r##"<path stroke="#e7a471" stroke-width=".85" fill="none" d="M10 2 14 6 19 12 12 19 10 17V20L14 22M14 2 10 6 5 12 12 19 14 17V20L10 22"/>"##,
    r##"<path fill="#f06e39" stroke="none" d="M12 7 17 12 12 17 7 12Z"/>"##,
];

/// `SHAPES`, in its (linked) order.
const SHAPES: &[(&str, Shape)] = &[
    ("story", Shape::Marker(COMPLETED_EVENT)),
    (
        "heart",
        Shape::Marker(&[
            r##"<path fill="#c9e6c5" d="M12 21C10 19 2.6 15.8 2.6 9A5.7 5.7 0 0 1 12 4.7 5.7 5.7 0 0 1 21.4 9C21.4 15.8 14 19 12 21Z"/>"##,
            r##"<path fill="#91bc9a" stroke="none" d="M4 12Q7 16 12 17.6Q17 16 20 12Q18 16 12 20Q6 16 4 12"/>"##,
            r##"<path fill="#e75b52" stroke="none" d="M12 15.5Q7.7 13 8 10Q8.1 7 12 9Q15.9 7 16 10Q16.3 13 12 15.5"/>"##,
        ]),
    ),
    (
        "skull",
        Shape::Marker(&[
            r##"<path fill="#ebc347" d="M5.5 16Q3.2 14.5 4 9C4.5 5 8 2.5 12 2.5S19.5 5 20 9Q20.8 14.5 18.5 16L16 17 17 19 14 20 12 21 10 20 7 19 8 17Z"/>"##,
            r##"<path stroke="none" d="M10.4 13C10 9 7 10 6.6 13S10.8 16.6 10.4 13M13.6 13C14 9 17 10 17.4 13S13.2 16.6 13.6 13M10.7 17.4 12 15 13.3 17.4 12 17Z"/>"##,
            r##"<path stroke-width=".8" d="M10 20.5V18.6M14 20.5V18.6"/>"##,
        ]),
    ),
    (
        "bean",
        Shape::Marker(&[
            r##"<path fill="#e1b889" d="M1 14C5 12 6 5.5 12 5.5S19 12 23 14Q21 18.5 12 18.5T1 14Z"/>"##,
            r##"<path fill="#b98253" stroke="none" d="M2.3 14Q6 16 9 15L10 16 14 15.4 16 16 21.7 14Q20 17.7 12 17.7T2.3 14"/>"##,
            r##"<ellipse cx="12" cy="8.6" rx="2.6" ry=".85" stroke="none"/>"##,
        ]),
    ),
    (
        "upgrade",
        Shape::Marker(&[
            r##"<path fill="#f4c365" d="M10.5 2Q14 5 19 5V12Q18 18 10.5 22Q3 18 2 12V5Q7 5 10.5 2Z"/>"##,
            r##"<path fill="#267774" stroke="none" d="M10.5 4.6Q14 7 16.8 7V12Q16 16.3 10.5 19.5Q5 16.3 4.2 12V7Q7 7 10.5 4.6"/>"##,
            r##"<path fill="#fff1a5" stroke="none" d="M6 10 10.5 6.5 15 10V12.8L10.5 9.5 6 12.8ZM7 14.1 10.5 11.5 14 14.1V16.7L10.5 14.3 7 16.7Z"/>"##,
            r##"<path fill="#ffdc69" stroke-width="1" d="M19 1 20.3 4.2 23.5 5.5 20.3 6.8 19 10 17.7 6.8 14.5 5.5 17.7 4.2Z"/>"##,
        ]),
    ),
    (
        "fairy",
        Shape::Marker(&[
            r##"<path fill="#ffe1a0" d="M5.5 14 1 11 1.5 9 3 8.5 2.5 7 5 5.5 6 6 6.5 4 9.5 4.5 11 2.5H13L14.5 4.5 17.5 4 18 6 19 5.5 21.5 7 21 8.5 22.5 9 23 11 18.5 14Z"/>"##,
            r##"<path fill="none" stroke="#a65c27" stroke-width=".85" d="M3 8.5 7 12M6 6 9 11M9.5 4.5 11 11M14.5 4.5 13 11M18 6 15 11M21 8.5 17 12"/>"##,
            r##"<path fill="#c99c60" d="M5 14H19L18.5 19Q12 21.5 5.5 19Z"/>"##,
            r##"<ellipse cx="12" cy="14" rx="6.6" ry="3.4" fill="#487fca" stroke="#fbdfac" stroke-width="1.1"/>"##,
            r##"<path fill="none" stroke="#8ad5ff" stroke-width=".8" d="M8 13Q6 15.5 12 15.5"/>"##,
            r##"<path fill="#ffeb78" stroke="none" d="M15 11 15.6 13 17.5 13.6 15.6 14.2 15 16 14.4 14.2 12.5 13.6 14.4 13ZM12 13.4 12.4 14.6 13.5 15 12.4 15.4 12 16.6 11.6 15.4 10.5 15 11.6 14.6Z"/>"##,
        ]),
    ),
    (
        "hole",
        Shape::Marker(&[
            r##"<ellipse cx="12" cy="12" rx="10.7" ry="7.4" fill="#9eb376"/>"##,
            r##"<ellipse cx="12" cy="12" rx="8" ry="5.1" fill="#715846" stroke="#f4d99a" stroke-width="1.1"/>"##,
            r##"<path fill="#241715" stroke="none" d="M5 13Q12 8.2 19 13C17.5 17.6 6.5 17.6 5 13"/>"##,
        ]),
    ),
    (
        "scarecrow",
        Shape::Marker(&[
            r##"<path fill="#b36c39" d="M10 13H12L13 22H10Z"/>"##,
            r##"<path fill="#e9c28d" d="M9 9 6 6 3.5 6 5.5 11 9 12 7 17 12 18 15 16 13 13 19 16 21 15 18 11 14 10Z"/>"##,
            r##"<path fill="#ae3020" stroke="none" d="M9 9 15 10 10 15Z"/>"##,
            r##"<circle cx="12.5" cy="7.6" r="3" fill="#f1d39c"/>"##,
            r##"<path fill="#a34a26" d="M6 5 11 4 12 1.7 16 3 16 5 19 8Z"/>"##,
        ]),
    ),
    (
        "scrub",
        Shape::Marker(&[
            r##"<circle cx="12" cy="14.6" r="7.1" fill="#a35024"/>"##,
            r##"<path fill="#68a143" d="M12 8 6 10 2 7 4 5 9 6 8 3 12 2 15 3 14 6 20 4.5 22 7.5 19 9Z"/>"##,
            r##"<path fill="#ffe36d" stroke="none" d="M8.5 12Q9 10 11.2 10Q11.2 12 8.5 12M15.5 12Q15 10 12.8 10Q12.8 12 15.5 12"/>"##,
            r##"<circle cx="12" cy="17.5" r="3.4" fill="#35140e" stroke="#ffbd5a"/>"##,
        ]),
    ),
    (
        "chest",
        Shape::Marker(&[
            r##"<path fill="#ed8b31" d="M4 12V9Q4 5.8 7 5.8H17Q20 5.8 20 9V12L18 18.5H6Z"/>"##,
            r##"<path fill="#c76321" stroke="none" d="M5 12 7 16.4H17L19 12 17.5 17.8H6.5Z"/>"##,
            r##"<path d="M4 12H20M10.6 12H13.4Q12 16 10.6 12Z"/>"##,
        ]),
    ),
    (
        "poe",
        Shape::Marker(&[
            r##"<path fill="#c683da" d="M13.5 1.5 8 5 8.5 10.5 5.3 13 6 19.5 12 22.5 17.6 20 19 13.5 16 12 16 8 13.5 5Z"/>"##,
            r##"<path fill="#e4ebff" stroke="none" d="M12 4.3 9.6 6 11.5 11.3 7 14.3 7.6 18.3 12 20.6 16.3 18.6 17.2 14.5 14.1 13 11 16 12.6 17.5 14.6 15.8 15.3 17.3 12.4 19.1 9.1 16 14.4 11.1 14.4 8.7 12 6Z"/>"##,
        ]),
    ),
    (
        "fishing",
        Shape::Marker(&[
            r##"<path fill="#56a340" d="M4 6 5 3 8 1.5 12 3.5 15 5 18 3.6 20 10 19 14 16 18 14.5 22.5 10 21.8 6.5 18.7 12.5 17.5 10 15 5.5 14 4.5 12.5 5.5 10Z"/>"##,
            r##"<path fill="#e5654c" stroke="none" d="M5.5 6 6.4 4.3 8 4 10.2 6 11.4 11.5 9 13.5 6 12.7 6.8 10Z"/>"##,
            r##"<path fill="#fff0ba" stroke="none" d="M14.9 5.8 17.5 4.9 19.1 10.3 17.5 8ZM10.3 14 12.4 11.7 15.8 9.5 17.4 10.2 17.4 12.3 14 12.7 16.2 14.1 15.3 17.7 12.6 18.2 12.1 15.6Z"/>"##,
            r##"<circle cx="12.2" cy="5.5" r=".85" stroke="none"/>"##,
        ]),
    ),
    ("event", Shape::Marker(COMPLETED_EVENT)),
    (
        "star",
        Shape::Bare(
            r##"<path d="M12 2.8l2.8 5.8 6.3.9-4.6 4.4 1.1 6.3L12 17.2l-5.6 3 1.1-6.3-4.6-4.4 6.3-.9Z" fill="#f2c94c" stroke="#a87b12" stroke-width="1"/>"##,
        ),
    ),
];

/// `NAMES`: every icon name, in order.
pub fn names() -> impl Iterator<Item = &'static str> {
    SHAPES.iter().map(|(n, _)| *n)
}

/// `name in NAMES`.
pub fn is_name(name: &str) -> bool {
    SHAPES.iter().any(|(n, _)| *n == name)
}

const WORDS: &[(&str, &[&str])] = &[
    ("heart", &["heart"]),
    ("skull", &["skull", "skulltula"]),
    ("bean", &["bean", "soil"]),
    ("fairy", &["fairy", "fairies", "fountain"]),
    ("upgrade", &["upgrade", "wallet", "quiver", "bomb bag"]),
    ("fishing", &["loach", "fishing hole", "fishing pond"]),
    ("hole", &["grotto", "hole", "cave"]),
    ("scarecrow", &["scarecrow"]),
    ("scrub", &["scrub"]),
    ("chest", &["chest", "treasure"]),
    ("poe", &["poe", "ghost shop"]),
    ("event", &["event", "quest", "side "]),
];

/// `guess`: the icon the words of a goal suggest; story goals without a better match get the completed event diamond,
/// everything else a star.
pub fn guess(name: &str, group: GoalGroup) -> &'static str {
    let n = format!(" {} ", crate::text::lowercase(name));
    WORDS
        .iter()
        .find(|(_, ws)| ws.iter().any(|w| n.contains(w)))
        .map(|(icon, _)| *icon)
        .unwrap_or(if group == GoalGroup::Story { "story" } else { "star" })
}

/// `svg`: the icon (a star for an unknown name) as an inline `<svg>`.
pub fn svg(name: &str) -> String {
    let shape = SHAPES
        .iter()
        .find(|(n, _)| *n == name)
        .or_else(|| SHAPES.iter().find(|(n, _)| *n == "star"))
        .map(|(_, s)| s)
        .expect("star is a shape");
    let inner = match shape {
        Shape::Marker(parts) => format!("{MARKER_OPEN}{}</g>", parts.concat()),
        Shape::Bare(s) => (*s).to_string(),
    };
    format!(r#"<svg class="gi" viewBox="0 0 24 24" aria-hidden="true">{inner}</svg>"#)
}
