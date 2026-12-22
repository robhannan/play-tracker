// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.derive.Games
import org.json.JSONObject

/** The edition represented by a title ID, independent of the Xbox service and the machine used to play it. */
enum class XboxEdition(val platformId: Int, val label: String) {
    WINDOWS(6, "Windows"), X360(12, "Xbox 360"), ONE(49, "Xbox One"), SERIES(169, "Xbox Series X|S");

    companion object {
        /** A 360 title can also list One and Series through backwards compatibility. */
        fun fromHistory(name: String?, devices: Set<String>, mediaType: String): XboxEdition? = when {
            Games.pcTitle(name) -> WINDOWS
            devices.isNotEmpty() && devices.all { it == "PC" || it == "Win32" } -> WINDOWS
            "Xbox360" in devices || mediaType == "Xbox360Game" || mediaType == "XboxArcadeGame" -> X360
            devices == setOf("XboxOne") -> ONE
            devices == setOf("XboxSeries") -> SERIES
            else -> null
        }

        /** Only use the catalogue for legacy records with one possible Xbox release. */
        fun resolve(name: String?, id: String, editions: JSONObject?, releases: () -> List<Int>): XboxEdition? {
            if (Games.pcTitle(name)) return WINDOWS
            if (editions?.has(id) == true) return entries.find { it.platformId == editions.optInt(id) }
            val consoles = releases().filter { it == 11 || it == 12 || it == 49 || it == 169 }.toSet()
            return X360.takeIf { consoles == setOf(12) }
        }
    }
}
