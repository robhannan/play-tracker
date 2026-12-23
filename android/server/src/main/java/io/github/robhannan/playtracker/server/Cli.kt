// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Inbox
import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.setup.Setup
import io.github.robhannan.playtracker.core.setup.SignInCode
import java.io.InputStream
import java.time.Instant

/**
 * The server's commands besides `serve` (WP15 step 4), run in the container with `docker exec`. What they print goes to that terminal only, never to
 * the log. A value to store comes from stdin (`docker exec -i playd playd secret set steam.apikey < file`) or, in a terminal, a prompt that does not
 * echo; never from the command line, where `ps` and the shell history would see it.
 */
object Cli {
    /** Keys the server keeps for itself: never set or removed by hand. */
    private val INTERNAL = setOf(SignInCode.KEY, SignInCode.OWNER)
    private val TOKENS = setOf(SecretStore.RECEIVER_TOKEN, SecretStore.PHONE_TOKEN)
    private val HEX64 = Regex("[0-9a-f]{64}")

    /**
     * `secret set <key>`: stores [raw] (stdin's bytes: UTF-8, one trailing newline dropped, at most 16 KiB, as `tools/push-secret`) under [key]. A key
     * Settings knows gets Settings' check and clears what Settings clears (a new NPSSO drops the PSN refresh token); a token must be 64 hex
     * characters; any other valid key is stored as it is. Returns what to tell the user (the key, never the value); throws [IllegalArgumentException].
     */
    fun secretSet(store: SecretStore, key: String, raw: ByteArray): String {
        require(Inbox.isValidKey(key)) { "\"$key\" is not a key name (lowercase letters, digits, . _ -)" }
        require(key !in INTERNAL) { "$key is kept by Playd itself" }
        val value = Inbox.parseValue(raw) ?: throw IllegalArgumentException("the value is empty, over 16 KiB or not UTF-8")
        val field = Setup.field(key)
        val kept = when {
            field != null -> field.normalise(value) ?: throw IllegalArgumentException("${field.label} must be ${field.shape}")
            key in TOKENS -> value.trim().takeIf(HEX64::matches) ?: throw IllegalArgumentException("$key must be 64 lowercase hex characters")
            else -> value
        }
        store.put(key, kept)
        val cleared = Setup.clears(key).filter(store::has).onEach(store::remove)
        return buildString {
            append("stored $key")
            if (cleared.isNotEmpty()) append(" (removed ${cleared.joinToString()})")
            if (field == null && key !in TOKENS) append("; Settings does not show this key, so check its name")
            append(". The next hourly run uses it.")
        }
    }

    /** `secret delete <key>`. The tokens stay: removing one would lock the Mac agent or the phone out until the next start. */
    fun secretDelete(store: SecretStore, key: String): String {
        require(Inbox.isValidKey(key)) { "\"$key\" is not a key name" }
        require(key !in INTERNAL) { "$key is kept by Playd itself" }
        require(key !in TOKENS) { "$key cannot be removed; set a new one with: playd secret set $key" }
        if (!store.has(key)) return "$key is not set"
        store.remove(key)
        return "removed $key"
    }

    /** `setup-code`: a new one-time sign-in code ([SignInCode]), replacing any other; the lines to print. */
    fun setupCode(store: SecretStore, now: Instant = Instant.now()): String {
        val code = SignInCode.issue(adapter(store), now)
        return "Sign-in code: $code\nEnter it on Playd's sign-in page within ${SignInCode.VALID.toMinutes()} minutes. It works once."
    }

    fun adapter(store: SecretStore) = object : SignInCode.Store {
        override fun get(key: String) = store.get(key)
        override fun put(key: String, value: String) = store.put(key, value)
        override fun remove(key: String) = store.remove(key)
    }

    /** The value for `secret set`: a prompt without echo in a terminal, else stdin (read up to just past the limit, so too big is refused). */
    fun readValue(key: String, stdin: InputStream = System.`in`): ByteArray {
        val console = System.console()
        if (console != null) {
            val chars = console.readPassword("Value for %s (not shown): ", key) ?: CharArray(0)
            try { return String(chars).toByteArray(Charsets.UTF_8) } finally { chars.fill(' ') }
        }
        return stdin.readNBytes(Inbox.MAX_VALUE_BYTES + 3)
    }
}
