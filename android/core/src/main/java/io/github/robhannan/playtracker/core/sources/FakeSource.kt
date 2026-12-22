// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject

/**
 * Debug-only source: exactly one observation per run. Uniqueness comes from a run counter kept in the source state,
 * which is written in the same transaction as the observation, so each run gets a fresh dedupe_key (`fake:<n>`) and a
 * re-delivered run would be a no-op.
 */
class FakeSource : RemoteSource {
    override val name = "fake"

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> {
        val n = (state?.optInt("runs", 0) ?: 0) + 1
        val now = ctx.now()
        val obs = Observation(
            source = name, kind = Kind.DAILY, observedAt = now.iso(),
            sourceGameId = "fake-1", title = "Fake game", platform = null,
            payload = JSONObject().put("date", now.iso().substring(0, 10)).put("minutes", 1),
            dedupeKey = "fake:$n",
        )
        return listOf(obs) to JSONObject().put("runs", n)
    }
}
