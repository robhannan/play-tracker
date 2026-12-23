// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Inbox
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.SecretStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The home server's secrets store (4.5; WP15 decision "secrets key"): each value AES-256-GCM encrypted into `<dir>/<key>.enc` as IV + ciphertext,
 * with the key name bound in as associated data, the same format as the SHIELD's Keystore store. The AES key comes from [keyFile], which is never
 * inside the data volume, so a copy or backup of the data alone gives away no secret. Values never go to the Journal.
 */
class FileSecrets(private val dir: File, private val aes: SecretKey) : SecretStore {
    private fun file(key: String) = File(dir, "$key.enc")

    @Synchronized
    override fun put(key: String, value: String) {
        require(Inbox.isValidKey(key)) { "bad key name" }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, aes)
        cipher.updateAAD(key.toByteArray())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        privateDir(dir)
        val tmp = File(dir, "$key.tmp")
        tmp.delete()
        privateFile(tmp)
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
            cipher.init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, bytes, 0, IV_BYTES))
            cipher.updateAAD(key.toByteArray())
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: Exception) {
            Journal.log("secret $key unreadable: ${e.javaClass.simpleName}")
            null
        }
    }

    override fun has(key: String): Boolean = Inbox.isValidKey(key) && file(key).isFile

    /** The names of the stored secrets, sorted (`playd secret list`); never their values. */
    fun keys(): List<String> =
        dir.list()?.filter { it.endsWith(".enc") }?.map { it.removeSuffix(".enc") }?.filter(Inbox::isValidKey)?.sorted().orEmpty()

    @Synchronized
    override fun remove(key: String) {
        if (Inbox.isValidKey(key)) file(key).delete()
    }

    /** Generates [name] (32 random bytes, hex) unless it exists: the receiver token and the phone token, as on the SHIELD. */
    @Synchronized
    fun ensureToken(name: String) {
        if (has(name)) return
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        put(name, b.joinToString("") { "%02x".format(it) })
        Journal.log("${name.substringBefore('.')} token generated")
    }

    companion object {
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12

        /** A key supplied by the user (a Docker secret) is read from here when present. */
        const val SUPPLIED_KEY = "/run/secrets/playd_key"
        /** Otherwise the server makes its own key here, on first start, in its own small volume. */
        const val MADE_KEY = "/keys/playd.key"

        /**
         * The key file: [explicit] (`PLAYD_KEY_FILE`) when set, else [SUPPLIED_KEY] when it exists, else [MADE_KEY]. Refuses a key file inside
         * [dataDir]: the point of a separate file is that a copy of the data volume holds no readable secret.
         */
        fun keyFile(explicit: String?, dataDir: File, supplied: File = File(SUPPLIED_KEY), made: File = File(MADE_KEY)): File {
            val f = when {
                !explicit.isNullOrBlank() -> File(explicit)
                supplied.isFile -> supplied
                else -> made
            }.absoluteFile
            val data = dataDir.absoluteFile.toPath().normalize()
            require(!f.toPath().normalize().startsWith(data)) { "the secrets key file must not be inside the data directory ($data)" }
            return f
        }

        /**
         * The AES key from [f]: exactly 32 bytes are used as they are; any other content of at least 32 characters (a passphrase, base64 or hex from
         * `openssl rand`) is hashed with SHA-256. A missing file is made (32 random bytes, mode 0600) when [create]; a supplied key is never made.
         */
        fun loadKey(f: File, create: Boolean): SecretKey {
            if (!f.exists()) {
                check(create) { "no secrets key at $f" }
                f.absoluteFile.parentFile?.let(::privateDir)
                privateFile(f)
                FileOutputStream(f).use { it.write(ByteArray(32).also { b -> SecureRandom().nextBytes(b) }); it.fd.sync() }
                Journal.log("secrets key made at $f")
            }
            val raw = f.readBytes()
            val bytes = if (raw.size == 32) raw else {
                val text = String(raw, Charsets.UTF_8).trim()
                require(text.length >= 32) { "the secrets key file $f is too short (32 bytes, or a passphrase of at least 32 characters)" }
                MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            }
            return SecretKeySpec(bytes, "AES")
        }

        /** Makes [d] with mode 0700 if it does not exist. An existing directory keeps its mode (it may be the user's own, such as a home directory). */
        private fun privateDir(d: File) {
            if (d.isDirectory) return
            d.mkdirs()
            runCatching { Files.setPosixFilePermissions(d.toPath(), PosixFilePermissions.fromString("rwx------")) }
        }

        /** Creates [f] empty with mode 0600 before anything is written to it (where the file system has POSIX modes). */
        private fun privateFile(f: File) {
            f.createNewFile()
            runCatching { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }
    }
}
