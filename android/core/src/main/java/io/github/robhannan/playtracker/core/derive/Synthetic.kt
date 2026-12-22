// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Instant
import java.util.Random

/**
 * A year of made-up observations for timing derive (tests and the debug-only on-device benchmark; never written to the real db).
 * 5 platforms, [games] games (a quarter on two platforms, with the same name so they merge by name), one first-sighting total
 * for every game, and for the [played] busiest ones hourly totals on about 40% of days (four snapshots a day, +15 min each),
 * plus a daily series for Xbox and Mac sessions.
 */
object Synthetic {
    private val PLATFORMS = listOf("ps5", "ps4", "steam", "deck", "xbox")

    fun year(seed: Long = 7, games: Int = 200, played: Int = 60, start: Instant = Instant.parse("2026-01-01T00:00:00Z"), days: Int = 365): List<Observation> {
        val rnd = Random(seed)
        val out = ArrayList<Observation>()
        class G(val id: String, val name: String, val platform: String, var minutes: Int)
        val gs = ArrayList<G>()
        for (i in 0 until games) {
            val p = PLATFORMS[i % PLATFORMS.size]
            gs.add(G("id$i", "Game number $i", p, 100 + rnd.nextInt(5000)))
            if (i % 4 == 0) gs.add(G("alt$i", "Game number $i", PLATFORMS[(i + 1) % PLATFORMS.size], 50))
        }
        fun total(g: G, at: Instant, lp: Instant) = Observation(
            sourceFor(g.platform), Kind.TOTAL, at.iso(), g.id, g.name, g.platform,
            JSONObject().put("minutes", if (g.platform == "xbox") JSONObject.NULL else g.minutes).put("last_played", lp.iso()).put("first_played", JSONObject.NULL),
            "syn:${g.id}:${g.platform}:${at.epochSecond}",
        )
        for (g in gs) out.add(total(g, start, start.minusSeconds(86400L * 30)))
        for (g in gs.take(played)) {
            for (d in 0 until days) {
                if (rnd.nextInt(100) >= 40) continue
                val hour0 = 17 + rnd.nextInt(4)
                for (h in 0 until 4) {
                    val at = start.plusSeconds(d * 86400L + (hour0 + h) * 3600L)
                    g.minutes += 15
                    out.add(total(g, at, at.minusSeconds(600)))
                }
                if (g.platform == "xbox") out.add(
                    Observation("xbox", Kind.DAILY, start.plusSeconds(d * 86400L + 82800L).iso(), g.id, g.name, "xbox",
                        JSONObject().put("date", start.plusSeconds(d * 86400L).iso().substring(0, 10)).put("minutes", 60), "syn:daily:${g.id}:$d"),
                )
            }
        }
        for (d in 0 until days step 3) {
            val s = start.plusSeconds(d * 86400L + 72000L)
            out.add(Observation("mac", Kind.SESSION, s.plusSeconds(3600).iso(), "com.example.game", "Mac Game", "mac",
                JSONObject().put("start", s.iso()).put("end", s.plusSeconds(3600).iso()), "syn:mac:$d"))
        }
        return out
    }

    private fun sourceFor(platform: String) = when (platform) { "ps5", "ps4" -> "psn"; "xbox" -> "xbox"; else -> "steam" }
}
