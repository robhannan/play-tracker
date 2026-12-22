// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.art

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.Resolve
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * What the user chose for one game key on the report's artwork controls (`POST /v1/art`): the platforms' images ([usePlatform]), or SteamGridDB's,
 * optionally a specific SteamGridDB game ([sgdbId], the hand pin). Stored as an observation of kind `art` (source `manual`, one per key) so a backup
 * holds it; derive never reads kind `art` (it is not in `Derive.KINDS`), so games, merges and totals cannot change because of it. The tables
 * (`sgdb_game`, `art`) are what the pages read; [Db.replayArt] brings them in line with the observations.
 *
 * Payload: `{"key": {"source", "source_game_id"}, "use": "platform" | "sgdb", "sgdb_id"?: 123}`.
 */
data class ArtDecision(val key: KeyRef, val usePlatform: Boolean, val sgdbId: Long?) {
    fun payload(): JSONObject = JSONObject().put("key", key.toJson()).put("use", if (usePlatform) "platform" else "sgdb").also { if (sgdbId != null) it.put("sgdb_id", sgdbId) }
}

/** A stored `art` observation: its row id (restore assigns new ones, in file order), time and decision. */
class StoredArt(val id: Long, val observedAt: String, val decision: ArtDecision)

/** A `sgdb_game` row as the version 11 migration finds it. */
class SgdbUserRow(val source: String, val sourceGameId: String, val sgdbId: Long?, val how: String?, val status: String)

object ArtDecisions {
    private const val MAX_PART = 256

    fun parse(payload: JSONObject): ArtDecision? {
        val k = payload.optJSONObject("key") ?: return null
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val use = payload.opt("use") as? String ?: return null
        if (use != "platform" && use != "sgdb") return null
        val id = if (payload.has("sgdb_id")) (payload.opt("sgdb_id") as? Number)?.toLong()?.takeIf { it > 0 } ?: return null else null
        if (id != null && use != "sgdb") return null
        return ArtDecision(KeyRef(s, g), use == "platform", id)
    }

    private fun observation(d: ArtDecision, at: Instant, dedupe: String) =
        Observation("manual", Kind.ART, at.iso(), null, null, null, d.payload(), dedupe)

    /**
     * One observation per key of [choice], a second apart from [startAt] (the caller passes a time after every stored art decision, so the latest
     * decision per key is the latest in time). Each has its own dedupe key, a new id every time.
     */
    fun toObservations(choice: Resolve.ArtChoice, startAt: Instant, newId: () -> String = { UUID.randomUUID().toString() }): List<Observation> =
        choice.keys.mapIndexed { i, k -> observation(ArtDecision(k, choice.usePlatform, choice.sgdbId), startAt.plusSeconds(i.toLong()), "art:${newId()}") }

    /**
     * The decisions still to apply: the latest decision per key (by `observed_at`, then id) among [all], kept only when that latest row's id is above
     * [appliedUpTo]. A decision made after, or restored from a backup older than, one already applied never overrides it.
     */
    fun pending(all: List<StoredArt>, appliedUpTo: Long): List<ArtDecision> {
        val latest = LinkedHashMap<KeyRef, StoredArt>()
        for (a in all.sortedWith(compareBy({ it.observedAt }, { it.id }))) latest[a.decision.key] = a
        return latest.values.filter { it.id > appliedUpTo }.map { it.decision }
    }

    /**
     * Version 11: one observation for each existing user choice, so the backup holds what was decided before art choices were observations. A row the
     * user cleared (`status` cleared) is a "platform" choice; a row with `how` user and a SteamGridDB id is a pin. Stable dedupe keys, so running it
     * twice stores each once.
     */
    fun fromExistingRows(rows: List<SgdbUserRow>, at: Instant): List<Observation> = rows.mapNotNull { r ->
        val k = KeyRef(r.source, r.sourceGameId)
        val d = when {
            r.status == "cleared" -> ArtDecision(k, true, null)
            r.how == "user" && r.sgdbId != null && r.sgdbId > 0 -> ArtDecision(k, false, r.sgdbId)
            else -> null
        } ?: return@mapNotNull null
        observation(d, at, "art:v11:${r.source}|${r.sourceGameId}")
    }
}
