// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.igdb

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * The IGDB game a person says a game is (the game page's "IGDB game" box). Stored like the artwork choices: an observation of kind `art` (source `manual`, one per
 * key, dedupe key `art:<uuid>`), so a backup holds it and [Db.replayIgdb] applies it again after a restore. Derive never reads kind `art`. The art code
 * ignores these rows (its `use` is `igdb`, not `platform` or `sgdb`) and this code ignores theirs.
 *
 * Payload: `{"key": {"source", "source_game_id"}, "use": "igdb", "igdb_id": 123}` or `"igdb_slug": "portal-2"` (the lookup of a slug happens in the next phase run).
 */
data class IgdbPin(val key: KeyRef, val ref: IgdbRef) {
    fun payload(): JSONObject = JSONObject().put("key", key.toJson()).put("use", "igdb").also {
        when (ref) { is IgdbRef.Id -> it.put("igdb_id", ref.id); is IgdbRef.Slug -> it.put("igdb_slug", ref.slug) }
    }
}

/** A stored pin observation: its row id and time with the pin (the same shape as [StoredArt]). */
class StoredIgdbPin(val id: Long, val observedAt: String, val pin: IgdbPin)

object IgdbPins {
    private const val MAX_PART = 256

    fun parse(payload: JSONObject): IgdbPin? {
        if (payload.opt("use") != "igdb") return null
        val k = payload.optJSONObject("key") ?: return null
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val ref = when {
            payload.has("igdb_id") -> (payload.opt("igdb_id") as? Number)?.toLong()?.let(IgdbId::fromLong)?.let { IgdbRef.Id(it) }
            payload.has("igdb_slug") -> (payload.opt("igdb_slug") as? String)?.takeIf(IgdbId::validSlug)?.let { IgdbRef.Slug(it) }
            else -> null
        } ?: return null
        return IgdbPin(KeyRef(s, g), ref)
    }

    /** One observation per key, a second apart from [startAt] (a time after every stored `art` row, so the latest per key is the latest in time). A new id every time. */
    fun toObservations(keys: List<KeyRef>, ref: IgdbRef, startAt: Instant, newId: () -> String = { UUID.randomUUID().toString() }): List<Observation> =
        keys.mapIndexed { i, k -> Observation("manual", Kind.ART, startAt.plusSeconds(i.toLong()).iso(), null, null, null, IgdbPin(k, ref).payload(), "art:${newId()}") }

    /** The latest pin per key (by `observed_at`, then id) among [all], kept only when that row's id is above [appliedUpTo]. */
    fun pending(all: List<StoredIgdbPin>, appliedUpTo: Long): List<IgdbPin> {
        val latest = LinkedHashMap<KeyRef, StoredIgdbPin>()
        for (a in all.sortedWith(compareBy({ it.observedAt }, { it.id }))) latest[a.pin.key] = a
        return latest.values.filter { it.id > appliedUpTo }.map { it.pin }
    }
}
