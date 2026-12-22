package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.host.SecretStore
import io.github.robhannan.playtracker.core.setup.SignInCode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class CliTest {
    private val dir: File = Files.createTempDirectory("playd-cli").toFile()
    private val store = FileSecrets(File(dir, "data/secrets"), FileSecrets.loadKey(File(dir, "keys/playd.key"), create = true))

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun set(key: String, value: String) = Cli.secretSet(store, key, value.toByteArray())

    private fun refused(block: () -> Unit): String {
        try { block() } catch (e: IllegalArgumentException) { return e.message!! }
        fail("should be refused"); throw AssertionError()
    }

    @Test fun aSettingsKeyGetsSettingsCheckAndNeverEchoesTheValue() {
        val msg = set("steam.apikey", "0123456789ABCDEF0123456789abcdef\n")
        assertEquals("0123456789ABCDEF0123456789abcdef", store.get("steam.apikey"))
        assertTrue(msg.startsWith("stored steam.apikey")); assertFalse(msg.contains("0123"))
        val bad = refused { set("steam.apikey", "not hex") }
        assertTrue(bad.contains("32 hexadecimal")); assertFalse(bad.contains("not hex"))
        assertEquals("unchanged after a refusal", "0123456789ABCDEF0123456789abcdef", store.get("steam.apikey"))
    }

    @Test fun aNewNpssoClearsThePsnRefreshTokenAsSettingsDoes() {
        store.put("psn.refresh", "old")
        val msg = set("psn.npsso", "a".repeat(64))
        assertNull(store.get("psn.refresh"))
        assertTrue(msg.contains("removed psn.refresh"))
    }

    @Test fun tokensMustBe64HexAndPlaydsOwnKeysAreOffLimits() {
        set(SecretStore.PHONE_TOKEN, "ab".repeat(32))
        assertEquals("ab".repeat(32), store.get(SecretStore.PHONE_TOKEN))
        refused { set(SecretStore.RECEIVER_TOKEN, "short") }
        refused { set(SignInCode.KEY, "x") }
        refused { set(SignInCode.OWNER, "x") }
        refused { set("../etc", "x") }
        refused { set("ea.cookies", "") }
        refused { Cli.secretSet(store, "ea.cookies", ByteArray(16 * 1024 + 1) { 'a'.code.toByte() }) }
    }

    @Test fun anyOtherValidKeyIsStoredWithANoteToCheckItsName() {
        val msg = set("nintendo.session", "eyJhbGciOi.x.y")
        assertEquals("eyJhbGciOi.x.y", store.get("nintendo.session"))
        assertTrue(msg.contains("Settings does not show this key"))
    }

    @Test fun deleteRemovesAValueButNeverATokenAndListShowsNamesOnly() {
        set("steamgriddb.apikey", "abcdefghijklmnop")
        store.ensureToken(SecretStore.RECEIVER_TOKEN)
        assertEquals(listOf(SecretStore.RECEIVER_TOKEN, "steamgriddb.apikey"), store.keys())
        assertEquals("removed steamgriddb.apikey", Cli.secretDelete(store, "steamgriddb.apikey"))
        assertEquals("steamgriddb.apikey is not set", Cli.secretDelete(store, "steamgriddb.apikey"))
        refused { Cli.secretDelete(store, SecretStore.RECEIVER_TOKEN) }
        assertTrue(store.has(SecretStore.RECEIVER_TOKEN))
    }

    @Test fun setupCodePrintsACodeTheReceiverAccepts() {
        val now = Instant.parse("2026-12-22T14:00:00Z")
        val out = Cli.setupCode(store, now)
        val code = Regex("Sign-in code: (\\S+)").find(out)!!.groupValues[1]
        assertTrue(out.contains("15 minutes"))
        assertEquals(SignInCode.Result.Ok(first = true), SignInCode.redeem(Cli.adapter(store), code, now.plusSeconds(30)))
    }

    @Test fun stdinIsReadJustPastTheLimit() {
        val big = ByteArray(100_000) { 'a'.code.toByte() }
        assertEquals(16 * 1024 + 3, Cli.readValue("k", big.inputStream()).size)
    }
}
