// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * The page icon, served by the receiver as `GET /favicon.svg` (no login: it is the same constant for everyone and holds no data; the pages link it with
 * [LINK], so it is not repeated in each page). It is the Playd mark of `brand/playd-icon.svg` (purple disc, controller) with the dark variant of
 * `brand/playd-icon-on-dark.svg` chosen by `prefers-color-scheme` inside the SVG, so the disc is the lighter purple on a dark tab bar and the darker one on
 * a light one. Same shapes as the brand files (a test compares the paths); the colours are classes here because a favicon has no page variables.
 */
object Favicon {
    const val PATH = "/favicon.svg"
    /** The icon and the web app manifest ([WebApp]): every page's head carries both, so a browser can offer to install the report from any page. */
    const val LINK = "<link rel=\"icon\" type=\"image/svg+xml\" href=\"$PATH\">" + WebApp.LINK

    /** Long cache: the icon changes only with a new app version. */
    const val CACHE_CONTROL = "public, max-age=604800"

    const val SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\">" +
        "<style>.d{fill:#5135a4}.s{fill:none;stroke:#fff}.f{fill:#fff}@media (prefers-color-scheme:dark){.d{fill:#a08efe}.s{stroke:#0f0e11}.f{fill:#0f0e11}}</style>" +
        "<circle class=\"d\" cx=\"50\" cy=\"50\" r=\"50\"/>" +
        "<g class=\"s\" stroke-width=\"5.6\" stroke-linejoin=\"round\">" +
        "<path d=\"M65 32H71Q78 32 80 40L88 68Q90 77 81 77Q78 77 75 74L64 63H36L25 74Q22 77 19 77Q10 77 12 68L20 40Q22 32 29 32H44L50 38L72 16\"/>" +
        "<path d=\"M24 48H40M32 40V56\"/></g>" +
        "<path class=\"f\" d=\"M41 55L58 38H66L49 55Z\"/>" +
        "<g class=\"f\"><circle cx=\"63\" cy=\"52\" r=\"3.4\"/><circle cx=\"71\" cy=\"44\" r=\"3.4\"/></g></svg>"
}
