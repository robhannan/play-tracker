package io.github.robhannan.playtracker.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import io.github.robhannan.playtracker.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-backed secrets (4.5): an AES-256-GCM key (alias play-tracker, non-exportable) encrypts each value into
 * files/secrets/<key>.enc as IV + ciphertext. The key name is bound in as associated data so files can't be swapped.
 * Values and token never go to the log. The Rust library reads and writes it through [NativeShell] (WP16 R8); it also ingests files/inbox.
 */
class KeystoreSecrets private constructor(context: Context) {
    private val root = context.applicationContext.filesDir
    private val secretsDir = File(root, "secrets")
    private val outboxDir = File(root, "outbox")

    @Synchronized
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun file(key: String) = File(secretsDir, "$key.enc")

    @Synchronized
    fun put(key: String, value: String) {
        require(isValidKey(key)) { "bad key name" }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(key.toByteArray())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        secretsDir.mkdirs()
        val tmp = File(secretsDir, "$key.tmp")
        FileOutputStream(tmp).use { it.write(cipher.iv + ct); it.fd.sync() }
        if (!tmp.renameTo(file(key))) throw IllegalStateException("could not store secret")
    }

    @Synchronized
    fun get(key: String): String? {
        if (!isValidKey(key)) return null
        val f = file(key)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
            cipher.updateAAD(key.toByteArray())
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            FileJournal.log("secret $key unreadable: ${e.javaClass.simpleName}")
            null
        }
    }

    fun has(key: String): Boolean = isValidKey(key) && file(key).isFile

    /** Deletes a stored secret (a token a new setting makes stale). */
    @Synchronized
    fun remove(key: String) {
        if (isValidKey(key)) file(key).delete()
    }

    /** Generates receiver.token (32 random bytes, hex) on first start. */
    @Synchronized
    fun ensureReceiverToken() {
        if (has(RECEIVER_TOKEN)) return
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        put(RECEIVER_TOKEN, b.joinToString("") { "%02x".format(it) })
        FileJournal.log("receiver token generated")
    }

    /**
     * Generates phone.token (32 random bytes, hex) on first start: the phone app's own token (WP14 part A), which the receiver accepts only for
     * Android icon uploads and `android` sessions on `POST /v1/observations`. It reaches the phone only in the pairing QR code on the TV screen. To revoke it, push a new
     * value with `tools/push-secret phone.token` (any 64 hex characters) and pair the phone again.
     */
    @Synchronized
    fun ensurePhoneToken() {
        if (has(PHONE_TOKEN)) return
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        put(PHONE_TOKEN, b.joinToString("") { "%02x".format(it) })
        FileJournal.log("phone token generated")
    }

    /**
     * Debug builds only. Writes the receiver token to files/outbox/receiver.token (dir 0700, file 0600) for the
     * coordinator to read once with run-as and delete. Returns whether it wrote.
     */
    @Synchronized
    fun exportReceiverToken(): Boolean {
        if (!BuildConfig.DEBUG) return false
        val token = get(RECEIVER_TOKEN) ?: return false
        outboxDir.mkdirs()
        Os.chmod(outboxDir.path, 0b111000000)
        val f = File(outboxDir, "receiver.token")
        f.delete()
        f.createNewFile()
        Os.chmod(f.path, 0b110000000)
        f.writeText(token)
        FileJournal.log("receiver token exported to outbox (read it once, then delete)")
        return true
    }

    /** An exported token nobody collected is removed after [maxAgeMs]. */
    fun purgeStaleOutbox(maxAgeMs: Long = 10 * 60_000L) {
        val f = File(outboxDir, "receiver.token")
        if (f.isFile && System.currentTimeMillis() - f.lastModified() > maxAgeMs) f.delete()
    }

    companion object {
        const val ALIAS = "play-tracker"
        const val RECEIVER_TOKEN = "receiver.token"
        const val PHONE_TOKEN = "phone.token"
        private val KEY = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        /**
         * The store's own file-name guard, the rule of `Inbox.isValidKey` (`playd_core::inbox::is_valid_key`): lowercase letters, digits, dot, dash,
         * underscore; starts alphanumeric; 1 to 64 characters; no `..`, no trailing dot. The library checks every name before it calls in; this keeps
         * a name from ever leaving `files/secrets/`.
         */
        fun isValidKey(name: String): Boolean = KEY.matches(name) && !name.contains("..") && !name.endsWith(".")
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        @Volatile private var instance: KeystoreSecrets? = null

        fun get(context: Context): KeystoreSecrets =
            instance ?: synchronized(this) { instance ?: KeystoreSecrets(context).also { instance = it } }
    }
}
