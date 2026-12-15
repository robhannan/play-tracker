package io.github.robhannan.playtracker.core.report

/**
 * Monochrome platform icons as inline SVG (`fill="currentColor"`, 24x24 viewBox), one per platform id the app uses ([IDS], the ids [Fmt.platform] labels).
 *
 * Sources (see docs/PLAN.md, "Report: hero banner"):
 *  - Simple Icons 16.41.0 (https://github.com/simple-icons/simple-icons, npm `simple-icons`), data licensed CC0-1.0, paths copied unchanged:
 *    `playstation` (ps5 and ps4 share it: the PS4/PS5 wordmark icons are unreadable at 18 px), `steam` (steam), `steamdeck` (deck), `apple` (mac).
 *    The brands' trademarks stay with their owners; the icons only label which platform a game was played on.
 *  - Not in Simple Icons 16.41.0: `xbox`, `microsoft`, `nintendoswitch` (removed at the owners' request). Those three are small original glyphs drawn for
 *    this project (a gamepad for xbox, a handheld console with two side grips for switch and switch2, a monitor for pc, the Xbox/Game Pass PC platform),
 *    not traced from any logo.
 */
object PlatformIcons {
    private const val PLAYSTATION = "M8.984 2.596v17.547l3.915 1.261V6.688c0-.69.304-1.151.794-.991.636.18.76.814.76 1.505v5.875c2.441 1.193 4.362-.002 4.362-3.152 0-3.237-1.126-4.675-4.438-5.827-1.307-.448-3.728-1.186-5.39-1.502zm4.656 16.241l6.296-2.275c.715-.258.826-.625.246-.818-.586-.192-1.637-.139-2.357.123l-4.205 1.5V14.98l.24-.085s1.201-.42 2.913-.615c1.696-.18 3.785.03 5.437.661 1.848.601 2.04 1.472 1.576 2.072-.465.6-1.622 1.036-1.622 1.036l-8.544 3.107V18.86zM1.807 18.6c-1.9-.545-2.214-1.668-1.352-2.32.801-.586 2.16-1.052 2.16-1.052l5.615-2.013v2.313L4.205 17c-.705.271-.825.632-.239.826.586.195 1.637.15 2.343-.12L8.247 17v2.074c-.12.03-.256.044-.39.073-1.939.331-3.996.196-6.038-.479z"
    private const val STEAM = "M11.979 0C5.678 0 .511 4.86.022 11.037l6.432 2.658c.545-.371 1.203-.59 1.912-.59.063 0 .125.004.188.006l2.861-4.142V8.91c0-2.495 2.028-4.524 4.524-4.524 2.494 0 4.524 2.031 4.524 4.527s-2.03 4.525-4.524 4.525h-.105l-4.076 2.911c0 .052.004.105.004.159 0 1.875-1.515 3.396-3.39 3.396-1.635 0-3.016-1.173-3.331-2.727L.436 15.27C1.862 20.307 6.486 24 11.979 24c6.627 0 11.999-5.373 11.999-12S18.605 0 11.979 0zM7.54 18.21l-1.473-.61c.262.543.714.999 1.314 1.25 1.297.539 2.793-.076 3.332-1.375.263-.63.264-1.319.005-1.949s-.75-1.121-1.377-1.383c-.624-.26-1.29-.249-1.878-.03l1.523.63c.956.4 1.409 1.5 1.009 2.455-.397.957-1.497 1.41-2.454 1.012H7.54zm11.415-9.303c0-1.662-1.353-3.015-3.015-3.015-1.665 0-3.015 1.353-3.015 3.015 0 1.665 1.35 3.015 3.015 3.015 1.663 0 3.015-1.35 3.015-3.015zm-5.273-.005c0-1.252 1.013-2.266 2.265-2.266 1.249 0 2.266 1.014 2.266 2.266 0 1.251-1.017 2.265-2.266 2.265-1.253 0-2.265-1.014-2.265-2.265z"
    private const val STEAMDECK = "M8.999 0v4.309c4.242 0 7.694 3.45 7.694 7.691s-3.452 7.691-7.694 7.691V24c6.617 0 12-5.383 12-12s-5.383-12-12-12Zm0 6.011c-3.313 0-6 2.687-5.998 6a5.999 5.999 0 1 0 5.998-6z"
    private const val APPLE = "M12.152 6.896c-.948 0-2.415-1.078-3.96-1.04-2.04.027-3.91 1.183-4.961 3.014-2.117 3.675-.546 9.103 1.519 12.09 1.013 1.454 2.208 3.09 3.792 3.039 1.52-.065 2.09-.987 3.935-.987 1.831 0 2.35.987 3.96.948 1.637-.026 2.676-1.48 3.676-2.948 1.156-1.688 1.636-3.325 1.662-3.415-.039-.013-3.182-1.221-3.22-4.857-.026-3.04 2.48-4.494 2.597-4.559-1.429-2.09-3.623-2.324-4.39-2.376-2-.156-3.675 1.09-4.61 1.09zM15.53 3.83c.843-1.012 1.4-2.427 1.245-3.83-1.207.052-2.662.805-3.532 1.818-.78.896-1.454 2.338-1.273 3.714 1.338.104 2.715-.688 3.559-1.701"
    // Original glyphs (fill-rule evenodd: the inner shapes are holes).
    private const val GAMEPAD = "M7 5.5h10a5.5 5.5 0 015.3 4.1l1 4a3.4 3.4 0 01-5.6 3.3L16 16h-8l-.7.9a3.4 3.4 0 01-5.6-3.3l1-4A5.5 5.5 0 017 5.5zM6.9 8.7v1.7H5.2v1.2h1.7v1.7h1.2v-1.7h1.7v-1.2H8.1V8.7zm9.6.1a1 1 0 100 2 1 1 0 000-2zm2.2 2.3a1 1 0 100 2 1 1 0 000-2z"
    private const val HANDHELD = "M7 3H4.5A2.5 2.5 0 002 5.5v13A2.5 2.5 0 004.5 21H7zm10 0h2.5A2.5 2.5 0 0122 5.5v13a2.5 2.5 0 01-2.5 2.5H17zM8.5 4v16h7V4zm1 1h5v14h-5zM4.5 6.8a1.3 1.3 0 100 2.6 1.3 1.3 0 000-2.6zm15 7.8a1.3 1.3 0 100 2.6 1.3 1.3 0 000-2.6z"
    private const val MONITOR = "M3 4h18a1 1 0 011 1v11a1 1 0 01-1 1h-7v2h3v2H7v-2h3v-2H3a1 1 0 01-1-1V5a1 1 0 011-1zm1 2v9h16V6z"

    private val PATHS: Map<String, String> = linkedMapOf(
        "ps5" to PLAYSTATION, "ps4" to PLAYSTATION, "switch2" to HANDHELD, "switch" to HANDHELD, "xbox" to GAMEPAD,
        "steam" to STEAM, "pc" to MONITOR, "deck" to STEAMDECK, "mac" to APPLE,
    )

    /** Every platform id that has an icon (the ids [Fmt.platform] names). */
    val IDS: List<String> get() = PATHS.keys.toList()

    /** The icon for [platform] named [label] (aria-label and `<title>`, which also shows on hover), or an empty string for an id with no icon. */
    fun svg(platform: String, label: String, cls: String = "pi"): String {
        val d = PATHS[platform] ?: return ""
        return "<svg class=\"" + cls + "\" viewBox=\"0 0 24 24\" role=\"img\" aria-label=\"" + Html.esc(label) + "\" fill=\"currentColor\" fill-rule=\"evenodd\"><title>" +
            Html.esc(label) + "</title><path d=\"" + d + "\"/></svg>"
    }
}
