package io.github.robhannan.playtracker.phone.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.robhannan.playtracker.phone.core.GameRules
import io.github.robhannan.playtracker.phone.core.PairLink
import io.github.robhannan.playtracker.phone.core.Pairing
import io.github.robhannan.playtracker.phone.core.PhoneState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The pairing (receiver URLs and the phone-only token), encrypted with an AES-256-GCM key in the Android Keystore (alias `playd-phone`,
 * non-exportable) into `files/secrets/pairing.enc` as IV + ciphertext, the key name bound in as associated data. As the SHIELD's Secrets.kt.
 * The token is never logged or shown.
 */
object SecretStore {
    private const val ALIAS = "playd-phone"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val PAIRING = "pairing"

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

    private fun file(c: Context, name: String) = File(File(c.filesDir, "secrets"), "$name.enc")

    @Synchronized
    fun savePairing(c: Context, p: Pairing) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(PAIRING.toByteArray())
        val ct = cipher.doFinal(p.toStored().toByteArray(Charsets.UTF_8))
        val f = file(c, PAIRING)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "$PAIRING.tmp")
        FileOutputStream(tmp).use { it.write(cipher.iv + ct); it.fd.sync() }
        if (!tmp.renameTo(f)) throw IllegalStateException("could not store the pairing")
        AppIcons.reset(c)
    }

    @Synchronized
    fun pairing(c: Context): Pairing? {
        val f = file(c, PAIRING)
        if (!f.isFile) return null
        return try {
            val bytes = f.readBytes()
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
            cipher.updateAAD(PAIRING.toByteArray())
            Pairing.fromStored(String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8))
        } catch (e: Exception) {
            Log.add(c, "pairing unreadable: ${e.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    fun forget(c: Context) { file(c, PAIRING).delete() }
}

/** The job's state ([PhoneState], one file written atomically), the screen's allow and deny lists, and the last run and send for the screen. */
object Store {
    /** One run at a time (the periodic job and a "Read and send now" run can overlap). */
    val lock = Any()

    private fun write(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!tmp.renameTo(f)) throw IllegalStateException("could not write ${f.name}")
    }

    private fun read(f: File): String? = if (f.isFile) runCatching { f.readText() }.getOrNull() else null

    fun loadState(c: Context): PhoneState = PhoneState.fromJson(read(File(c.filesDir, "phone-state.json")))
    fun saveState(c: Context, s: PhoneState) = write(File(c.filesDir, "phone-state.json"), s.toJson().toString())

    fun rules(c: Context, launchers: Set<String> = emptySet()): GameRules {
        val o = read(File(c.filesDir, "rules.json"))?.let { runCatching { JSONObject(it) }.getOrNull() }
        fun list(k: String) = o?.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter(GameRules::isPackageName).toSet() } ?: emptySet()
        return GameRules(list("allow"), list("deny"), launchers)
    }

    fun saveLists(c: Context, allow: Set<String>, deny: Set<String>) =
        write(File(c.filesDir, "rules.json"), JSONObject().put("allow", JSONArray(allow.sorted())).put("deny", JSONArray(deny.sorted())).toString())

    /** The last run and send, for the screen: `{"run_at","run_note","send_at","send_ok","send_note"}`. */
    fun status(c: Context): JSONObject = read(File(c.filesDir, "status.json"))?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    fun saveStatus(c: Context, o: JSONObject) = runCatching { write(File(c.filesDir, "status.json"), o.toString()) }

    /** The report screen's receiver (`http://host:port`, checked as a pairing URL), or null before the first sign-in. Not a secret: no token. */
    fun reportOrigin(c: Context): String? = read(File(c.filesDir, "report-origin.txt"))?.trim()?.takeIf { PairLink.receiverUrl(it) == it }

    fun saveReportOrigin(c: Context, origin: String) = write(File(c.filesDir, "report-origin.txt"), origin)
}

/** A short log in `files/log.txt` (the last 200 lines), shown on the screen. Never holds the token or the receiver's answer bodies. */
object Log {
    private const val MAX = 200

    @Synchronized
    fun add(c: Context, line: String) {
        val f = File(c.filesDir, "log.txt")
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.UK).format(Date())
        val lines = (if (f.isFile) runCatching { f.readLines() }.getOrDefault(emptyList()) else emptyList()) + "$stamp $line"
        runCatching { f.writeText(lines.takeLast(MAX).joinToString("\n", postfix = "\n")) }
    }

    fun lines(c: Context): List<String> = File(c.filesDir, "log.txt").let { if (it.isFile) runCatching { it.readLines() }.getOrDefault(emptyList()) else emptyList() }
}
