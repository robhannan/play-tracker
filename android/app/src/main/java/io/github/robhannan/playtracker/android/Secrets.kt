package io.github.robhannan.playtracker.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.Inbox
import io.github.robhannan.playtracker.core.Secrets
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import io.github.robhannan.playtracker.core.host.Journal

/**
 * Keystore-backed secrets (4.5): an AES-256-GCM key (alias play-tracker, non-exportable) encrypts each value into
 * files/secrets/<key>.enc as IV + ciphertext. The key name is bound in as associated data so files can't be swapped.
 * Values and token never go to the Journal.
 */
class KeystoreSecrets private constructor(context: Context) : io.github.robhannan.playtracker.core.host.SecretStore {
    private val root = context.applicationContext.filesDir
    private val secretsDir = File(root, "secrets")
    private val inboxDir = File(root, "inbox")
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
    override fun put(key: String, value: String) {
        require(Inbox.isValidKey(key)) { "bad key name" }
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
    override fun get(key: String): String? {
        if (!Inbox.isValidKey(key)) return null
        val f = file(key)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
            cipher.updateAAD(key.toByteArray())
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            Journal.log("secret $key unreadable: ${e.javaClass.simpleName}")
            null
        }
    }

    override fun has(key: String): Boolean = file(key).isFile

    /** Deletes a stored secret (a token a new setting makes stale). */
    @Synchronized
    override fun remove(key: String) {
        if (Inbox.isValidKey(key)) file(key).delete()
    }

    /** Encrypts every valid file in files/inbox into secrets/ and deletes the plaintext. Bad names are deleted unread. */
    @Synchronized
    fun ingestInbox(): Int {
        val names = inboxDir.list()?.toList() ?: return 0
        val plan = Inbox.plan(names)
        for (n in plan.discard) { File(inboxDir, n).delete(); Journal.log("inbox: discarded a file with an invalid name") }
        var done = 0
        for (n in plan.ingest) {
            val f = File(inboxDir, n)
            val value = try { Inbox.parseValue(f.readBytes()) } catch (e: Exception) { null }
            if (value == null) {
                Journal.log("inbox: $n is empty, too big or not UTF-8; deleted")
            } else try {
                put(n, value)
                done++
                Journal.log("inbox: stored $n")
            } catch (e: Exception) {
                Journal.log("inbox: could not store $n (${e.javaClass.simpleName}); plaintext deleted anyway")
            }
            f.delete()
        }
        return done
    }

    /** Generates receiver.token (32 random bytes, hex) on first start. */
    @Synchronized
    fun ensureReceiverToken() {
        if (has(RECEIVER_TOKEN)) return
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        put(RECEIVER_TOKEN, b.joinToString("") { "%02x".format(it) })
        Journal.log("receiver token generated")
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
        Journal.log("phone token generated")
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
        Journal.log("receiver token exported to outbox (read it once, then delete)")
        return true
    }

    /** An exported token nobody collected is removed after [maxAgeMs]. */
    fun purgeStaleOutbox(maxAgeMs: Long = 10 * 60_000L) {
        val f = File(outboxDir, "receiver.token")
        if (f.isFile && System.currentTimeMillis() - f.lastModified() > maxAgeMs) f.delete()
    }

    companion object {
        const val ALIAS = "play-tracker"
        const val RECEIVER_TOKEN = io.github.robhannan.playtracker.core.host.SecretStore.RECEIVER_TOKEN
        const val PHONE_TOKEN = io.github.robhannan.playtracker.core.host.SecretStore.PHONE_TOKEN
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        @Volatile private var instance: KeystoreSecrets? = null

        fun get(context: Context): KeystoreSecrets =
            instance ?: synchronized(this) { instance ?: KeystoreSecrets(context).also { instance = it } }
    }
}
