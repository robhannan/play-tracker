package io.github.robhannan.playtracker.phone.core

/**
 * What the phone knows about an installed app (from `PackageManager`; null when it is not installed or not visible). [declaredGame] is the app's own
 * claim: `ApplicationInfo.category == CATEGORY_GAME`, or the older `FLAG_IS_GAME`.
 */
data class AppMeta(val pkg: String, val label: String?, val declaredGame: Boolean)

/**
 * "Is it a game" (WP14 A4), in this order: the deny list; the allow list; the built-in non-games ([BUILT_IN_NON_GAMES] and the phone's launchers);
 * the packages Google Play Games knows as games ([gpgGames], from part B, empty until it exists); the app's declared category.
 * The lists are package names, set on the app's screen.
 */
class GameRules(
    val allow: Set<String> = emptySet(),
    val deny: Set<String> = emptySet(),
    private val launchers: Set<String> = emptySet(),
    private val gpgGames: Set<String> = emptySet(),
) {
    fun isGame(pkg: String, meta: AppMeta?): Boolean = when {
        pkg in deny -> false
        pkg in allow -> true
        pkg in BUILT_IN_NON_GAMES || pkg in launchers -> false
        pkg in gpgGames -> true
        else -> meta?.declaredGame == true
    }

    /** The [GameInfo] for [pkg] when it is a game: titled with the app's label, else the package name. */
    fun detect(pkg: String, meta: AppMeta?): GameInfo? = if (isGame(pkg, meta)) GameInfo(pkg, meta?.label?.trim()?.takeIf { it.isNotEmpty() } ?: pkg) else null

    /**
     * As [detect], but a package that is no longer installed ([meta] null) and was seen as a game before ([known], package -> label) still counts:
     * a game played and uninstalled before the job ran keeps its session.
     */
    fun detect(pkg: String, meta: AppMeta?, known: Map<String, String>): GameInfo? =
        detect(pkg, meta ?: known[pkg]?.let { AppMeta(pkg, it, declaredGame = true) })

    companion object {
        /** Apps that are about games but are not games, and the phone app itself. */
        val BUILT_IN_NON_GAMES = setOf(
            "com.google.android.play.games",   // Google Play Games
            "com.android.vending",             // Play Store
            "io.github.robhannan.playtracker.phone",
            "com.android.systemui",
            "com.android.settings",
        )

        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        fun isPackageName(s: String): Boolean = s.length <= 255 && PACKAGE.matches(s)

        /** A list typed on the screen: package names separated by new lines, commas or spaces. Returns the valid ones (sorted, no repeats) and the rest. */
        fun parseList(text: String): Pair<Set<String>, List<String>> {
            val words = text.split(Regex("[\\s,]+")).map { it.trim() }.filter { it.isNotEmpty() }
            val (ok, bad) = words.partition(::isPackageName)
            return ok.toSortedSet() to bad.distinct()
        }
    }
}
