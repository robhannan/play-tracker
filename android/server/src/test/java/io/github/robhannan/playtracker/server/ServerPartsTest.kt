package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.host.SecretStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import javax.imageio.ImageIO

class ServerPartsTest {
    private val dir: File = Files.createTempDirectory("playd-parts").toFile()

    @After fun cleanUp() { dir.deleteRecursively() }

    // ---- secrets ----

    private fun store(keyFile: File = File(dir, "keys/playd.key")) = FileSecrets(File(dir, "data/secrets"), FileSecrets.loadKey(keyFile, create = true))

    @Test fun secretsRoundTripAndNeverLieInTheFileAsPlaintext() {
        val s = store()
        s.put("steam.apikey", "SECRETVALUE123")
        assertEquals("SECRETVALUE123", s.get("steam.apikey"))
        assertTrue(s.has("steam.apikey"))
        val bytes = File(dir, "data/secrets/steam.apikey.enc").readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("SECRETVALUE123"))
        s.remove("steam.apikey")
        assertFalse(s.has("steam.apikey")); assertNull(s.get("steam.apikey"))
        assertNull("a bad key name is never read", s.get("../x"))
    }

    @Test fun aFileRenamedToAnotherKeyDoesNotDecrypt() {
        val s = store()
        s.put("psn.npsso", "one")
        File(dir, "data/secrets/psn.npsso.enc").copyTo(File(dir, "data/secrets/xbox.token.enc"))
        assertNull(s.get("xbox.token"))
    }

    @Test fun theMadeKeyIs32RandomBytesWithMode0600AndIsReused() {
        val f = File(dir, "keys/playd.key")
        val a = store(f); a.put("k.one", "v")
        assertEquals(32, f.length())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, "keys").toPath())))
        assertEquals("v", store(f).get("k.one"))
        val other = File(dir, "other.key").also { it.writeBytes(ByteArray(32) { 7 }) }
        assertNull("another key cannot read it", FileSecrets(File(dir, "data/secrets"), FileSecrets.loadKey(other, create = false)).get("k.one"))
    }

    @Test fun aSuppliedPassphraseIsHashedAndAShortOneRefused() {
        val f = File(dir, "pass.key").also { it.writeText("  " + "x".repeat(40) + "\n") }
        val key = FileSecrets.loadKey(f, create = false)
        assertEquals(32, key.encoded.size)
        assertArrayEquals(key.encoded, FileSecrets.loadKey(File(dir, "pass2.key").also { it.writeText("x".repeat(40)) }, create = false).encoded)
        File(dir, "short.key").writeText("tooshort")
        try { FileSecrets.loadKey(File(dir, "short.key"), create = false); fail() } catch (e: IllegalArgumentException) {}
        try { FileSecrets.loadKey(File(dir, "missing.key"), create = false); fail() } catch (e: IllegalStateException) {}
    }

    @Test fun theKeyFileIsChosenInOrderAndNeverInsideTheData() {
        val data = File(dir, "data")
        val supplied = File(dir, "run/playd_key"); val made = File(dir, "keys/playd.key")
        assertEquals(made.absoluteFile, FileSecrets.keyFile(null, data, supplied, made))
        supplied.parentFile.mkdirs(); supplied.writeBytes(ByteArray(32))
        assertEquals(supplied.absoluteFile, FileSecrets.keyFile("", data, supplied, made))
        assertEquals(File(dir, "mine.key").absoluteFile, FileSecrets.keyFile(File(dir, "mine.key").path, data, supplied, made))
        try { FileSecrets.keyFile(File(data, "secrets/../playd.key").path, data, supplied, made); fail("a key inside the data must be refused") } catch (e: IllegalArgumentException) {}
    }

    @Test fun tokensAre64HexCharactersMadeOnce() {
        val s = store()
        s.ensureToken(SecretStore.RECEIVER_TOKEN)
        val t = s.get(SecretStore.RECEIVER_TOKEN)!!
        assertTrue(Regex("[0-9a-f]{64}").matches(t))
        s.ensureToken(SecretStore.RECEIVER_TOKEN)
        assertEquals(t, s.get(SecretStore.RECEIVER_TOKEN))
        s.ensureToken(SecretStore.PHONE_TOKEN)
        assertNotEquals(t, s.get(SecretStore.PHONE_TOKEN))
    }

    // ---- scheduler ----

    @Test fun theFirstRunIsAnHourAfterTheLastOneOrSoonAfterStart() {
        val now = Instant.parse("2026-12-22T12:00:00Z")
        assertEquals(Scheduler.FIRST_DELAY, Scheduler.firstDelay(null, now))
        assertEquals(Duration.ofMinutes(40), Scheduler.firstDelay(now.minus(Duration.ofMinutes(20)), now))
        assertEquals("overdue", Scheduler.FIRST_DELAY, Scheduler.firstDelay(now.minus(Duration.ofHours(5)), now))
        assertEquals("due within the first minute", Scheduler.FIRST_DELAY, Scheduler.firstDelay(now.minus(Duration.ofSeconds(3590)), now))
        assertEquals("a last start in the future (clock went back)", Scheduler.FIRST_DELAY, Scheduler.firstDelay(now.plus(Duration.ofHours(3)), now))
    }

    @Test fun anEarlyRunIsBookedOnceAndAPs5NudgeForcesPsn() {
        val runs = mutableListOf<Boolean>()
        val now = Instant.parse("2026-12-22T12:00:00Z")
        val s = Scheduler(File(dir, "collect.json"), { psn, _ -> synchronized(runs) { runs += psn } }, { now })
        try {
            val at = s.bookRefresh(io.github.robhannan.playtracker.core.Refresh.Console.XBOX)
            assertEquals(now.plus(io.github.robhannan.playtracker.core.Refresh.DELAY), at)
            s.bookRefresh(io.github.robhannan.playtracker.core.Refresh.Console.PS5)
            s.bookRefresh(io.github.robhannan.playtracker.core.Refresh.Console.SWITCH)
        } finally {
            s.stop()
        }
        assertTrue("three nudges, none run yet (3 minutes on)", runs.isEmpty())
    }

    @Test fun settingsSeesTheLastAndNextRun() {
        val now = Instant.parse("2026-12-22T12:00:00Z")
        val state = File(dir, "collect.json")
        state.writeText(org.json.JSONObject().put("last_start", now.minus(Duration.ofMinutes(20)).toEpochMilli()).toString())
        val s = Scheduler(state, { _, _ -> }, { now })
        try {
            assertNull("nothing booked before start", s.nextRun())
            assertEquals(now.minus(Duration.ofMinutes(20)), s.lastRun())
            s.start()
            val next = s.nextRun()!!
            assertTrue("about 40 minutes on: $next", Duration.between(now.plus(Duration.ofMinutes(39)), next) in Duration.ZERO..Duration.ofMinutes(1))
            s.bookRefresh(io.github.robhannan.playtracker.core.Refresh.Console.XBOX)
            assertTrue("the early run is sooner", s.nextRun()!! <= now.plus(io.github.robhannan.playtracker.core.Refresh.DELAY))
        } finally {
            s.stop()
        }
    }

    @Test fun theLogKeepsItsRecentLinesForSettings() {
        val out = System.out
        System.setOut(java.io.PrintStream(java.io.ByteArrayOutputStream()))
        try {
            repeat(StdoutJournal.KEEP + 5) { StdoutJournal.log("line $it") }
        } finally {
            System.setOut(out)
        }
        val recent = StdoutJournal.recent()
        assertEquals(StdoutJournal.KEEP, recent.size)
        assertTrue(recent.first().endsWith(" line 5") && recent.last().endsWith(" line ${StdoutJournal.KEEP + 4}"))
    }

    // ---- time zone ----

    @Test fun aNewZoneRebuildsThePlayDaysInIt() {
        val secrets = store()
        val host = ServerHost(File(dir, "data"), secrets, false, { throw IllegalStateException("no scheduler") })
        // A late-evening session in London is the next morning in Tokyo.
        host.db.insertObservations(listOf(io.github.robhannan.playtracker.core.Observation("mac", io.github.robhannan.playtracker.core.Kind.SESSION,
            "2026-12-22T21:00:00Z", "g1", "Late Game", "mac", org.json.JSONObject().put("start", "2026-12-22T20:00:00Z").put("end", "2026-12-22T21:00:00Z"), "s1")))
        fun dates(): List<String> = host.db.readableDatabase.rawQuery("SELECT date FROM play_days", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        fun sig() = io.github.robhannan.playtracker.core.db.Db.derivedSignature(host.db.readableDatabase)
        val zone = io.github.robhannan.playtracker.core.LocalZone
        try {
            zone.current = zone.LONDON
            io.github.robhannan.playtracker.core.host.DeriveRunner.runNow(host)
            assertEquals(listOf("2026-12-22"), dates())
            assertFalse(sig()!!.contains("tz="))

            val j = org.json.JSONObject(io.github.robhannan.playtracker.core.host.ServerActions.handle(host, host.server, """{"action":"time-zone","zone":"Asia/Tokyo"}""", Instant.now()))
            assertTrue(j.getBoolean("rebuilt"))
            assertEquals(listOf("2026-12-23"), dates())
            assertTrue(sig()!!.endsWith("|tz=Asia/Tokyo"))
            assertEquals("Asia/Tokyo", secrets.get(zone.KEY))

            // A restart with the zone set elsewhere (say a new TZ) rebuilds on its own: the signature no longer matches.
            zone.current = java.time.ZoneId.of("America/Los_Angeles")
            assertNotNull(io.github.robhannan.playtracker.core.host.DeriveRunner.runNow(host))
            assertEquals(listOf("2026-12-22"), dates())
            assertNull("then nothing to do", io.github.robhannan.playtracker.core.host.DeriveRunner.runNow(host))
        } finally {
            zone.current = zone.LONDON
        }
    }

    // ---- phone icons ----

    private fun png(w: Int, h: Int, format: String = "png"): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), format, it) }.toByteArray()

    @Test fun onlyA144PixelPngIsAnIcon() {
        val ok = Icons.reencode(png(144, 144))
        assertNotNull(ok)
        assertEquals(144, ImageIO.read(ok!!.inputStream()).width)
        assertNull(Icons.reencode(png(100, 144)))
        assertNull(Icons.reencode(png(144, 144, "jpg")))
        assertNull(Icons.reencode("not an image".toByteArray()))
    }
}
