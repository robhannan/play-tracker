// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.setup

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant

/**
 * The home server's way into the report without a Mac or adb (WP15 step 4). `playd setup-code` (on the server's own terminal, `docker exec`) makes a
 * one-time code; the report's sign-in page takes it and sets the same cookie as the token link. The first code ever used also shows the receiver token
 * once, for the Mac agent. Later codes only sign a new browser in.
 *
 * - A code is [LENGTH] characters from [ALPHABET] (no I, L, O, 0 or 1, which read alike), shown as two groups of four; about 2^39 codes.
 * - Only a hash is kept (in the secrets store, so encrypted too), with its expiry ([VALID]) and the wrong tries so far: after [MAX_TRIES] the code
 *   is gone. A new code replaces the old one; a used code is removed.
 * - Input is forgiving: case, spaces and dashes are ignored.
 */
object SignInCode {
    const val KEY = "signin.code"
    /** Set the first time a code is used: from then on, a code signs a browser in without showing the token again. */
    const val OWNER = "signin.owner"
    const val LENGTH = 8
    const val MAX_TRIES = 5
    val VALID: Duration = Duration.ofMinutes(15)
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    /** Where a code is kept: the secrets store. */
    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
        fun remove(key: String)
    }

    sealed class Result {
        /** The code was right; [first] when this is the first sign-in ever (show the token once). */
        data class Ok(val first: Boolean) : Result()
        /** Wrong, expired, used up or never made: the page says the same for each. */
        object Refused : Result()
    }

    /** Makes a new code, replacing any other, and returns it as it is shown (`ABCD-EFGH`). */
    @Synchronized
    fun issue(store: Store, now: Instant, random: SecureRandom = SecureRandom()): String {
        val code = String(CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })
        store.put(KEY, JSONObject().put("hash", hash(code)).put("expires", now.plus(VALID).toEpochMilli()).put("tries", 0).toString())
        return code.substring(0, 4) + "-" + code.substring(4)
    }

    /** What the user typed, as the code it means: letters upper-cased, everything but letters and digits dropped. */
    fun normalise(input: String): String = input.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    @Synchronized
    fun redeem(store: Store, input: String, now: Instant): Result {
        val o = store.get(KEY)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return Result.Refused
        if (now.toEpochMilli() >= o.optLong("expires", 0L)) { store.remove(KEY); return Result.Refused }
        val given = normalise(input)
        val ok = given.length == LENGTH && MessageDigest.isEqual(hash(given).toByteArray(), o.optString("hash").toByteArray())
        if (!ok) {
            val tries = o.optInt("tries", 0) + 1
            if (tries >= MAX_TRIES) store.remove(KEY) else store.put(KEY, o.put("tries", tries).toString())
            return Result.Refused
        }
        store.remove(KEY)
        val first = store.get(OWNER) == null
        if (first) store.put(OWNER, now.toString())
        return Result.Ok(first)
    }

    private fun hash(code: String): String =
        MessageDigest.getInstance("SHA-256").digest("playd sign-in\n$code".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
