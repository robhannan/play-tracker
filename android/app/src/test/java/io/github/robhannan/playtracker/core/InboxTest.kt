package io.github.robhannan.playtracker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxTest {
    @Test fun keyNames() {
        for (k in listOf("steam.apikey", "psn.npsso", "xbox.openxbl", "nintendo.session", "receiver.token", "test.key", "a", "a_b-c.1"))
            assertTrue(k, Inbox.isValidKey(k))
        for (k in listOf("", ".hidden", "-x", "Steam.apikey", "a b", "a/b", "../x", "a..b", "a.", "x".repeat(65), "k\n", "a;b", "é"))
            assertFalse(k, Inbox.isValidKey(k))
    }

    @Test fun trailingNewlineIsTrimmedOnce() {
        assertEquals("abc", Inbox.parseValue("abc".toByteArray()))
        assertEquals("abc", Inbox.parseValue("abc\n".toByteArray()))
        assertEquals("abc", Inbox.parseValue("abc\r\n".toByteArray()))
        assertEquals("abc\n", Inbox.parseValue("abc\n\n".toByteArray()))
        assertEquals(" abc ", Inbox.parseValue(" abc \n".toByteArray()))
    }

    @Test fun emptyOversizeAndBinaryAreRefused() {
        assertNull(Inbox.parseValue(ByteArray(0)))
        assertNull(Inbox.parseValue("\n".toByteArray()))
        assertNull(Inbox.parseValue("\r\n".toByteArray()))
        assertNull(Inbox.parseValue(ByteArray(Inbox.MAX_VALUE_BYTES + 1) { 'a'.code.toByte() }))
        assertEquals(Inbox.MAX_VALUE_BYTES, Inbox.parseValue(ByteArray(Inbox.MAX_VALUE_BYTES) { 'a'.code.toByte() })!!.length)
        assertNull(Inbox.parseValue(byteArrayOf(0xC3.toByte(), 0x28)))
    }

    @Test fun utf8SurvivesRoundTrip() {
        assertEquals("päss", Inbox.parseValue("päss\n".toByteArray(Charsets.UTF_8)))
    }

    @Test fun planSplitsNames() {
        val p = Inbox.plan(listOf("steam.apikey", ".steam.apikey.tmp", "Bad Name", "test.key"))
        assertEquals(listOf("steam.apikey", "test.key"), p.ingest)
        assertEquals(listOf(".steam.apikey.tmp"), p.skip)
        assertEquals(listOf("Bad Name"), p.discard)
    }
}
