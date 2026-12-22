// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * Monochrome platform icons as inline SVG (`fill="currentColor"`), one per platform id the app uses ([IDS], the ids [Fmt.platform] labels). Every icon is a real
 * logo mark, none is drawn here. Trademarks stay with their owners; the icons only label which platform a game was played on. Each has its own `viewBox`
 * (the optical padding that makes them look balanced at one height); the Switch 2 mark is wide, so it gets the `pw` class (wider box, same height).
 *
 * Sources (see docs/PLAN.md, "Report: hero banner"), paths copied unchanged:
 *  - Simple Icons (https://github.com/simple-icons/simple-icons, npm `simple-icons`), data licensed CC0-1.0 (no attribution needed):
 *    - 16.41.0 (https://cdn.jsdelivr.net/npm/simple-icons@16.41.0/icons/<name>.svg): `playstation` (ps5 and ps4 share it: the PS4/PS5 wordmark icons are
 *      unreadable at 18 px), `steam` (steam, which is also what PC (Steam) shows), `steamdeck` (deck), `apple` (mac), `android` (android, added for WP14).
 *    - 12.4.0, the last release with them, pinned at https://cdn.jsdelivr.net/npm/simple-icons@12.4.0/icons/<name>.svg: `xbox` (xbox), `windows` (pc, the
 *      Xbox/Game Pass PC platform: the Windows logo).
 *    - 13.21.0, the last release with it: https://cdn.jsdelivr.net/npm/simple-icons@13.21.0/icons/nintendoswitch.svg (switch; 12.4.0 has the same path).
 *  - Switch 2: the user's source, Wikimedia Commons "File:Nintendo Switch 2 logo.svg" (https://commons.wikimedia.org/wiki/File:Nintendo_Switch_2_logo.svg),
 *    original https://upload.wikimedia.org/wikipedia/commons/c/c9/Nintendo_Switch_2_logo.svg, licence shown on the page: "Public domain" (simple geometry,
 *    tagged "trademarked"). The file is the full logo on a red square with the NINTENDO SWITCH wordmark; only the compact mark is kept (its last three paths: the
 *    two Joy-Con and the 2), as one path with the red square and the wordmark dropped, the paths unchanged, viewBox cropped to the mark (its drawn bounds, 36.3 44.3 189.3 x 100.5, plus about 4 units each side: 32 40 198 109, so it is
 *    centred and as tall as the other marks; the first crop left 28 empty units under it).
 *    The Joy-Con pair plus the 2 reads differently from `switch` (the single rounded pair with two dots).
 *  - EA: the round badge (the circle with the EA letters cut out, its first three subpaths, unchanged) from the full logo the Played picker uses,
 *    Wikimedia Commons "File:Electronic Arts Logo Blue.svg" (https://commons.wikimedia.org/wiki/File:Electronic_Arts_Logo_Blue.svg), "Public domain";
 *    the "Electronic Arts" lettering is dropped and the viewBox is the circle's bounds, like Steam's.
 *  - Font Awesome Free 6.7.2 brands (CC BY 4.0) were checked: they have `xbox`, `windows`, `playstation`, `steam`, `apple` but no Nintendo Switch logo, and the
 *    Simple Icons marks above are the same shapes under a licence that needs no attribution, so none is used.
 */
object PlatformIcons {
    private class Icon(val d: String, val box: String, val wide: Boolean = false)

    private val PLAYSTATION = Icon("M8.984 2.596v17.547l3.915 1.261V6.688c0-.69.304-1.151.794-.991.636.18.76.814.76 1.505v5.875c2.441 1.193 4.362-.002 4.362-3.152 0-3.237-1.126-4.675-4.438-5.827-1.307-.448-3.728-1.186-5.39-1.502zm4.656 16.241l6.296-2.275c.715-.258.826-.625.246-.818-.586-.192-1.637-.139-2.357.123l-4.205 1.5V14.98l.24-.085s1.201-.42 2.913-.615c1.696-.18 3.785.03 5.437.661 1.848.601 2.04 1.472 1.576 2.072-.465.6-1.622 1.036-1.622 1.036l-8.544 3.107V18.86zM1.807 18.6c-1.9-.545-2.214-1.668-1.352-2.32.801-.586 2.16-1.052 2.16-1.052l5.615-2.013v2.313L4.205 17c-.705.271-.825.632-.239.826.586.195 1.637.15 2.343-.12L8.247 17v2.074c-.12.03-.256.044-.39.073-1.939.331-3.996.196-6.038-.479z", "0 0 24 24")
    private val STEAM = Icon("M11.979 0C5.678 0 .511 4.86.022 11.037l6.432 2.658c.545-.371 1.203-.59 1.912-.59.063 0 .125.004.188.006l2.861-4.142V8.91c0-2.495 2.028-4.524 4.524-4.524 2.494 0 4.524 2.031 4.524 4.527s-2.03 4.525-4.524 4.525h-.105l-4.076 2.911c0 .052.004.105.004.159 0 1.875-1.515 3.396-3.39 3.396-1.635 0-3.016-1.173-3.331-2.727L.436 15.27C1.862 20.307 6.486 24 11.979 24c6.627 0 11.999-5.373 11.999-12S18.605 0 11.979 0zM7.54 18.21l-1.473-.61c.262.543.714.999 1.314 1.25 1.297.539 2.793-.076 3.332-1.375.263-.63.264-1.319.005-1.949s-.75-1.121-1.377-1.383c-.624-.26-1.29-.249-1.878-.03l1.523.63c.956.4 1.409 1.5 1.009 2.455-.397.957-1.497 1.41-2.454 1.012H7.54zm11.415-9.303c0-1.662-1.353-3.015-3.015-3.015-1.665 0-3.015 1.353-3.015 3.015 0 1.665 1.35 3.015 3.015 3.015 1.663 0 3.015-1.35 3.015-3.015zm-5.273-.005c0-1.252 1.013-2.266 2.265-2.266 1.249 0 2.266 1.014 2.266 2.266 0 1.251-1.017 2.265-2.266 2.265-1.253 0-2.265-1.014-2.265-2.265z", "0 0 24 24")
    private val STEAMDECK = Icon("M8.999 0v4.309c4.242 0 7.694 3.45 7.694 7.691s-3.452 7.691-7.694 7.691V24c6.617 0 12-5.383 12-12s-5.383-12-12-12Zm0 6.011c-3.313 0-6 2.687-5.998 6a5.999 5.999 0 1 0 5.998-6z", "0 0 24 24")
    private val APPLE = Icon("M12.152 6.896c-.948 0-2.415-1.078-3.96-1.04-2.04.027-3.91 1.183-4.961 3.014-2.117 3.675-.546 9.103 1.519 12.09 1.013 1.454 2.208 3.09 3.792 3.039 1.52-.065 2.09-.987 3.935-.987 1.831 0 2.35.987 3.96.948 1.637-.026 2.676-1.48 3.676-2.948 1.156-1.688 1.636-3.325 1.662-3.415-.039-.013-3.182-1.221-3.22-4.857-.026-3.04 2.48-4.494 2.597-4.559-1.429-2.09-3.623-2.324-4.39-2.376-2-.156-3.675 1.09-4.61 1.09zM15.53 3.83c.843-1.012 1.4-2.427 1.245-3.83-1.207.052-2.662.805-3.532 1.818-.78.896-1.454 2.338-1.273 3.714 1.338.104 2.715-.688 3.559-1.701", "0 0 24 24")
    private val ANDROID = Icon("M18.4395 5.5586c-.675 1.1664-1.352 2.3318-2.0274 3.498-.0366-.0155-.0742-.0286-.1113-.043-1.8249-.6957-3.484-.8-4.42-.787-1.8551.0185-3.3544.4643-4.2597.8203-.084-.1494-1.7526-3.021-2.0215-3.4864a1.1451 1.1451 0 0 0-.1406-.1914c-.3312-.364-.9054-.4859-1.379-.203-.475.282-.7136.9361-.3886 1.5019 1.9466 3.3696-.0966-.2158 1.9473 3.3593.0172.031-.4946.2642-1.3926 1.0177C2.8987 12.176.452 14.772 0 18.9902h24c-.119-1.1108-.3686-2.099-.7461-3.0683-.7438-1.9118-1.8435-3.2928-2.7402-4.1836a12.1048 12.1048 0 0 0-2.1309-1.6875c.6594-1.122 1.312-2.2559 1.9649-3.3848.2077-.3615.1886-.7956-.0079-1.1191a1.1001 1.1001 0 0 0-.8515-.5332c-.5225-.0536-.9392.3128-1.0488.5449zm-.0391 8.461c.3944.5926.324 1.3306-.1563 1.6503-.4799.3197-1.188.0985-1.582-.4941-.3944-.5927-.324-1.3307.1563-1.6504.4727-.315 1.1812-.1086 1.582.4941zM7.207 13.5273c.4803.3197.5506 1.0577.1563 1.6504-.394.5926-1.1038.8138-1.584.4941-.48-.3197-.5503-1.0577-.1563-1.6504.4008-.6021 1.1087-.8106 1.584-.4941z", "0 0 24 24")
    private val XBOX = Icon("M4.102 21.033C6.211 22.881 8.977 24 12 24c3.026 0 5.789-1.119 7.902-2.967 1.877-1.912-4.316-8.709-7.902-11.417-3.582 2.708-9.779 9.505-7.898 11.417zm11.16-14.406c2.5 2.961 7.484 10.313 6.076 12.912C23.002 17.48 24 14.861 24 12.004c0-3.34-1.365-6.362-3.57-8.536 0 0-.027-.022-.082-.042-.063-.022-.152-.045-.281-.045-.592 0-1.985.434-4.805 3.246zM3.654 3.426c-.057.02-.082.041-.086.042C1.365 5.642 0 8.664 0 12.004c0 2.854.998 5.473 2.661 7.533-1.401-2.605 3.579-9.951 6.08-12.91-2.82-2.813-4.216-3.245-4.806-3.245-.131 0-.223.021-.281.046v-.002zM12 3.551S9.055 1.828 6.755 1.746c-.903-.033-1.454.295-1.521.339C7.379.646 9.659 0 11.984 0H12c2.334 0 4.605.646 6.766 2.085-.068-.046-.615-.372-1.52-.339C14.946 1.828 12 3.545 12 3.545v.006z", "0 0 24 24")
    private val WINDOWS = Icon("M0,0H11.377V11.372H0ZM12.623,0H24V11.372H12.623ZM0,12.623H11.377V24H0Zm12.623,0H24V24H12.623", "-1.5 -1.5 27 27")
    private val EA = Icon("M0.625 199.473C0.625 89.626 89.7992 0.465332 199.633 0.465332C309.597 0.465332 398.64 89.4951 398.64 199.473C398.64 309.451 309.597 398.481 199.633 398.481C89.6684 398.481 0.625 309.32 0.625 199.473ZM234.413 120.917H120.919L103.659 148.543H217.154L234.413 120.917ZM293.383 231.288L310.643 258.782L310.512 258.913H343.07L256.903 120.917L187.996 231.288H109.935L127.195 203.663H180.019L197.279 176.037H86.6611L69.4016 203.663H94.7679L60.2488 258.782H203.424L257.034 172.895L276.254 203.663H260.302L243.043 231.288H293.383Z", "0.6 0.5 398 398")
    private val SWITCH = Icon("M14.176 24h3.674c3.376 0 6.15-2.774 6.15-6.15V6.15C24 2.775 21.226 0 17.85 0H14.1c-.074 0-.15.074-.15.15v23.7c-.001.076.075.15.226.15zm4.574-13.199c1.351 0 2.399 1.125 2.399 2.398 0 1.352-1.125 2.4-2.399 2.4-1.35 0-2.4-1.049-2.4-2.4-.075-1.349 1.05-2.398 2.4-2.398zM11.4 0H6.15C2.775 0 0 2.775 0 6.15v11.7C0 21.226 2.775 24 6.15 24h5.25c.074 0 .15-.074.15-.149V.15c.001-.076-.075-.15-.15-.15zM9.676 22.051H6.15c-2.326 0-4.201-1.875-4.201-4.201V6.15c0-2.326 1.875-4.201 4.201-4.201H9.6l.076 20.102zM3.75 7.199c0 1.275.975 2.25 2.25 2.25s2.25-.975 2.25-2.25c0-1.273-.975-2.25-2.25-2.25s-2.25.977-2.25 2.25z", "-1 -1 26 26")
    private val SWITCH2 = Icon("M83.3 45.87H61.67c-14.01 0-25.37 11.36-25.37 25.37v48.2c0 14.01 11.36 25.37 25.37 25.37H83.3c.4 0 .73-.32.73-.73V46.59c0-.4-.32-.72-.73-.72m-7.26 90.96H61.67c-4.65 0-9.01-1.81-12.3-5.09s-5.09-7.65-5.09-12.3v-48.2c0-4.65 1.81-9.02 5.09-12.3a17.3 17.3 0 0 1 12.3-5.09h14.37v82.99ZM61.01 66.25c5.14 0 9.3 4.17 9.3 9.3s-4.16 9.3-9.3 9.3-9.3-4.17-9.3-9.3 4.17-9.3 9.3-9.3m48.86-20.38H94.56a.64.64 0 0 0-.64.65v97.57c0 .4.32.73.72.73h15.23c14.01 0 25.37-11.36 25.37-25.37v-48.2c0-14.01-11.36-25.37-25.37-25.37Zm3.63 64.42c-5.53 0-10-4.48-10-10s4.48-10 10-10 10 4.48 10 10-4.48 10-10 10M151.91 144.81V127.8c1.76-1.44 8.4-7.16 15.43-13.2 6.32-5.44 12.63-10.89 19.07-16.18 4.85-3.99 14.07-11.31 14.36-18.49.35-8.44-5.64-13.91-14.58-13.91-5.33 0-11.58 2.96-15.37 6.18s-8.65 7.38-8.65 7.38L148.16 64.4c11.89-13.33 24.68-20.09 38-20.09 28.4-.7 49.8 30.95 28.2 55.76-7.84 8.64-16.73 16.73-25.88 23.92h37.08v20.82h-73.67z", "32 40 198 109", wide = true)

    private val ICONS: Map<String, Icon> = linkedMapOf(
        "ps5" to PLAYSTATION, "ps4" to PLAYSTATION, "switch2" to SWITCH2, "switch" to SWITCH, "xbox" to XBOX,
        "steam" to STEAM, "ea" to EA, "pc" to WINDOWS, "deck" to STEAMDECK, "mac" to APPLE, "android" to ANDROID,
    )

    /** Every platform id that has an icon (the ids [Fmt.platform] names). */
    val IDS: List<String> get() = ICONS.keys.toList()

    /**
     * The icons once per page as `<symbol id="pi-<platform>">`, for [use] to point at: a chip shows on every day row of a game page, and a few hundred copies
     * of the paths would add hundreds of KB. Goes right after `<body>` on pages with chips.
     */
    fun sprite(): String {
        val sb = StringBuilder("<svg width=\"0\" height=\"0\" style=\"position:absolute\" aria-hidden=\"true\" focusable=\"false\"><defs>")
        for ((id, i) in ICONS) sb.append("<symbol id=\"pi-").append(id).append("\" viewBox=\"").append(i.box).append("\"><path fill-rule=\"evenodd\" d=\"").append(i.d).append("\"/></symbol>")
        return sb.append("</defs></svg>").toString()
    }

    /** A decorative copy of [platform]'s icon from the page's [sprite] (the chip's text names the platform), or an empty string for an id with no icon. */
    fun use(platform: String): String {
        val i = ICONS[platform] ?: return ""
        return "<svg class=\"ci" + (if (i.wide) " pw" else "") + "\" aria-hidden=\"true\" focusable=\"false\"><use href=\"#pi-" + platform + "\"/></svg>"
    }

    /** The icon for [platform] named [label] (aria-label and `<title>`, which also shows on hover), or an empty string for an id with no icon. */
    fun svg(platform: String, label: String, cls: String = "pi"): String {
        val i = ICONS[platform] ?: return ""
        return "<svg class=\"" + cls + (if (i.wide) " pw" else "") + "\" viewBox=\"" + i.box + "\" role=\"img\" aria-label=\"" + Html.esc(label) + "\" fill=\"currentColor\" fill-rule=\"evenodd\"><title>" +
            Html.esc(label) + "</title><path d=\"" + i.d + "\"/></svg>"
    }
}
