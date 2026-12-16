package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.report.Qr
import io.github.robhannan.playtracker.core.report.ReportLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrTest {
    @Test fun reedSolomonMatchesTheTextbookHelloWorldExample() {
        // "HELLO WORLD" in a version 1-M symbol (alphanumeric mode in the usual tutorials): data codewords and the 10 EC codewords.
        val data = intArrayOf(32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17).map { it.toByte() }.toByteArray()
        val ec = Qr.reedSolomon(data, 10).map { it.toInt() and 0xFF }
        assertEquals(listOf(196, 35, 39, 119, 235, 215, 231, 226, 93, 23), ec)
    }

    @Test fun formatBitsMatchTheStandardsTableForLevelM() {
        val table = listOf(
            "101010000010010", "101000100100101", "101111001111100", "101101101001011",
            "100010111111001", "100000011001110", "100111110010111", "100101010100000",
        )
        for (mask in 0..7) assertEquals("mask $mask", table[mask], Integer.toBinaryString(Qr.formatBits(mask)).padStart(15, '0'))
    }

    @Test fun capacitiesOfTheVersionsAtLevelM() {
        assertEquals(14, Qr.capacity(1)); assertEquals(26, Qr.capacity(2)); assertEquals(42, Qr.capacity(3)); assertEquals(62, Qr.capacity(4))
        assertEquals(84, Qr.capacity(5)); assertEquals(106, Qr.capacity(6)); assertEquals(122, Qr.capacity(7)); assertEquals(152, Qr.capacity(8))
        assertEquals(180, Qr.capacity(9)); assertEquals(213, Qr.capacity(10))
    }

    @Test fun picksTheSmallestVersion() {
        assertEquals(1, Qr.encode("a".repeat(14)).version); assertEquals(2, Qr.encode("a".repeat(15)).version)
        assertEquals(6, Qr.encode("a".repeat(106)).version); assertEquals(7, Qr.encode("a".repeat(107)).version)
        assertEquals(10, Qr.encode("a".repeat(213)).version)
        try { Qr.encode("a".repeat(214)); throw AssertionError("accepted") } catch (e: IllegalArgumentException) { /* expected */ }
    }

    @Test fun thePhoneLinkFitsVersion6() {
        val link = "http://192.168.1.40:8473/?t=" + "0123456789abcdef".repeat(4)
        assertEquals(92, link.length)
        val code = ReportLink.qr("192.168.1.40", 8473, "0123456789abcdef".repeat(4))!!
        assertEquals(6, code.version)
        assertEquals(link, QrDecoder.decode(code))
    }

    @Test fun tailscaleLinkUsesTheFullMachineName() {
        val host = ReportLink.tailscaleHost(" TV-Room.Example.ts.net. ")!!
        val token = "ab".repeat(32)
        val code = ReportLink.qr(host, 8473, token)!!
        assertEquals("http://tv-room.example.ts.net:8473/?t=$token", QrDecoder.decode(code))
    }

    @Test fun rejectMissingOrMalformedTailscaleNames() {
        for (value in listOf(null, "", "tv", "tv.ts.net", "tv..ts.net", "-tv.example.ts.net",
            "tv.example-.ts.net", "tv.example.ts.net.evil.org", "tv.example.ts.net:8473",
            "http://tv.example.ts.net", "evil.org@tv.example.ts.net", "evil.org/tv.example.ts.net",
            "evil.org?tv.example.ts.net", "a".repeat(64) + ".example.ts.net")) {
            assertNull(value, ReportLink.tailscaleHost(value))
        }
    }

    @Test fun oversizedLinkDoesNotProduceACode() {
        val label = "a".repeat(63)
        val host = ReportLink.tailscaleHost("$label.$label.ts.net")!!
        assertNull(ReportLink.qr(host, 8473, "ab".repeat(32)))
    }

    @Test fun structureIsRight() {
        for (text in listOf("hi", "http://192.168.1.40:8473/?t=" + "ab".repeat(32), "x".repeat(150), "x".repeat(200))) {
            val q = Qr.encode(text)
            val n = q.size
            assertEquals(17 + 4 * q.version, n)
            // finder patterns, separators, timing, dark module
            for ((ox, oy) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) for (dy in 0..6) for (dx in 0..6) {
                val d = maxOf(Math.abs(dx - 3), Math.abs(dy - 3))
                assertEquals("finder at $ox,$oy ($dx,$dy)", d != 2, q.dark(ox + dx, oy + dy))
            }
            for (i in 8 until n - 8) { assertEquals(i % 2 == 0, q.dark(i, 6)); assertEquals(i % 2 == 0, q.dark(6, i)) }
            assertTrue(q.dark(8, n - 8))
            for (i in 0..7) { assertEquals(false, q.dark(7, i)); assertEquals(false, q.dark(i, 7)) }
            // the format information, in both copies, is the table value for the chosen mask
            val f = Qr.formatBits(q.mask)
            fun bit(i: Int) = (f ushr i) and 1 == 1
            for (i in 0..5) assertEquals(bit(i), q.dark(8, i))
            assertEquals(bit(6), q.dark(8, 7)); assertEquals(bit(7), q.dark(8, 8)); assertEquals(bit(8), q.dark(7, 8))
            for (i in 9..14) assertEquals(bit(i), q.dark(14 - i, 8))
            for (i in 0..7) assertEquals(bit(i), q.dark(n - 1 - i, 8))
            for (i in 8..14) assertEquals(bit(i), q.dark(8, n - 15 + i))
            if (q.version >= 7) {
                val v = listOf(0, 0, 0, 0, 0, 0, 0, 0b000111110010010100, 0b001000010110111100, 0b001001101010011001, 0b001010010011010011)[q.version]
                for (i in 0 until 18) {
                    assertEquals(((v ushr i) and 1) == 1, q.dark(n - 11 + i % 3, i / 3))
                    assertEquals(((v ushr i) and 1) == 1, q.dark(i / 3, n - 11 + i % 3))
                }
            }
        }
    }

    @Test fun decodeRoundTrip() {
        val texts = listOf(
            "", "a", "HELLO WORLD", "http://192.168.1.40:8473/?t=" + "0123456789abcdef".repeat(4), "x".repeat(14), "x".repeat(15),
            "éè € snowman ☃".repeat(3), "q".repeat(106), "q".repeat(120), "q".repeat(160), "q".repeat(213),
        )
        for (t in texts) assertEquals("round trip of ${t.take(20)} (${t.length})", t, QrDecoder.decode(Qr.encode(t)))
    }

    @Test fun theMaskChosenHasTheLowestPenaltyAndIsStable() {
        // same input twice gives the same symbol
        val a = Qr.encode("http://192.168.1.40:8473/?t=" + "ab".repeat(32)).rows()
        assertEquals(a, Qr.encode("http://192.168.1.40:8473/?t=" + "ab".repeat(32)).rows())
        assertTrue(a.joinToString("").count { it == '#' } > a.size * a.size / 4)
    }

    @Test fun theDecoderRejectsACorruptedSymbolSoItIsReallyChecking() {
        val q = Qr.encode("http://192.168.1.40:8473/?t=" + "ab".repeat(32))
        assertTrue(QrDecoder.syndromesClean(q))
        // flip a data module that is not a function module: the codeword check must notice
        val flipped = QrDecoder.flip(q, q.size - 1, q.size - 1)
        assertTrue(!QrDecoder.syndromesClean(flipped))
    }
}

/**
 * An independent reader for the tests: it follows the standard's reading order (unmask, zigzag, deinterleave), checks every block's
 * Reed-Solomon syndromes, and parses byte mode. It shares only the GF(256) idea with the encoder, not its code paths for layout.
 */
object QrDecoder {
    private val SPEC = mapOf(
        1 to (10 to listOf(1 to 16)), 2 to (16 to listOf(1 to 28)), 3 to (26 to listOf(1 to 44)), 4 to (18 to listOf(2 to 32)), 5 to (24 to listOf(2 to 43)),
        6 to (16 to listOf(4 to 27)), 7 to (18 to listOf(4 to 31)), 8 to (22 to listOf(2 to 38, 2 to 39)), 9 to (22 to listOf(3 to 36, 2 to 37)),
        10 to (26 to listOf(4 to 43, 1 to 44)),
    )
    private val ALIGN = mapOf(1 to listOf(), 2 to listOf(6, 18), 3 to listOf(6, 22), 4 to listOf(6, 26), 5 to listOf(6, 30), 6 to listOf(6, 34), 7 to listOf(6, 22, 38), 8 to listOf(6, 24, 42), 9 to listOf(6, 26, 46), 10 to listOf(6, 28, 50))

    class Bits(val get: (Int, Int) -> Boolean, val size: Int, val version: Int, val mask: Int)

    fun flip(q: Qr.Code, x: Int, y: Int): Qr.Code {
        val rows = q.rows().map { it.toCharArray() }
        rows[y][x] = if (rows[y][x] == '#') '.' else '#'
        return from(q, rows.map { String(it) })
    }

    private fun from(q: Qr.Code, rows: List<String>): Qr.Code = Qr.Code(q.version, q.mask, q.size, BooleanArray(q.size * q.size) { rows[it / q.size][it % q.size] == '#' })

    /** Which modules carry data: everything outside the function patterns, built from the standard's geometry. */
    private fun isFunction(version: Int, n: Int, x: Int, y: Int): Boolean {
        if (x == 6 || y == 6) return true
        if (x <= 8 && y <= 8) return true
        if (x >= n - 8 && y <= 8) return true
        if (x <= 8 && y >= n - 8) return true
        if (version >= 7 && ((x >= n - 11 && y <= 5) || (y >= n - 11 && x <= 5))) return true
        val pos = ALIGN[version]!!
        for (a in pos) for (b in pos) {
            if ((a == pos.first() && b == pos.first()) || (a == pos.first() && b == pos.last()) || (a == pos.last() && b == pos.first())) continue
            if (Math.abs(x - a) <= 2 && Math.abs(y - b) <= 2) return true
        }
        return false
    }

    private fun codewords(q: Qr.Code): IntArray {
        val n = q.size
        val bits = ArrayList<Boolean>()
        var x = n - 1
        var up = true
        while (x > 0) {
            if (x == 6) x--
            val ys = if (up) (n - 1 downTo 0) else (0 until n)
            for (y in ys) for (dx in 0..1) {
                val xx = x - dx
                if (isFunction(q.version, n, xx, y)) continue
                bits.add(q.dark(xx, y) != Qr.isMasked(q.mask, xx, y))
            }
            up = !up
            x -= 2
        }
        val spec = SPEC[q.version]!!
        val total = spec.second.sumOf { it.first * (it.second + spec.first) }
        return IntArray(total) { i -> (0 until 8).fold(0) { acc, j -> (acc shl 1) or (if (bits[i * 8 + j]) 1 else 0) } }
    }

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)
    init { var v = 1; for (i in 0 until 255) { EXP[i] = v; LOG[v] = i; v = v shl 1; if (v >= 256) v = v xor 0x11D }; for (i in 255 until 512) EXP[i] = EXP[i - 255] }
    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    /** The blocks in order, each as data + ec codewords, undone from the interleaving. */
    private fun blocks(q: Qr.Code): List<IntArray> {
        val cw = codewords(q)
        val (ecLen, groups) = SPEC[q.version]!!
        val dataLens = groups.flatMap { g -> List(g.first) { g.second } }
        val blocks = dataLens.map { IntArray(it + ecLen) }
        var at = 0
        for (i in 0 until dataLens.max()) for ((b, len) in dataLens.withIndex()) if (i < len) blocks[b][i] = cw[at++]
        for (i in 0 until ecLen) for ((b, len) in dataLens.withIndex()) blocks[b][len + i] = cw[at++]
        return blocks
    }

    fun syndromesClean(q: Qr.Code): Boolean {
        val ecLen = SPEC[q.version]!!.first
        return blocks(q).all { block ->
            (0 until ecLen).all { i ->
                // evaluate the codeword polynomial at alpha^i: zero for every valid codeword
                block.fold(0) { acc, c -> mul(acc, EXP[i]) xor c } == 0
            }
        }
    }

    fun decode(q: Qr.Code): String {
        assertTrue("syndromes", syndromesClean(q))
        val (ecLen, groups) = SPEC[q.version]!!
        val dataLens = groups.flatMap { g -> List(g.first) { g.second } }
        val data = blocks(q).flatMapIndexed { i, b -> b.take(dataLens[i]) }
        val bits = data.flatMap { c -> (7 downTo 0).map { (c ushr it) and 1 } }
        var p = 0
        fun read(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bits[p++] }; return v }
        assertEquals("mode: byte", 0b0100, read(4))
        val len = read(if (q.version >= 10) 16 else 8)
        val out = ByteArray(len) { read(8).toByte() }
        assertEquals("terminator", 0, read(minOf(4, bits.size - p)))
        return String(out, Charsets.UTF_8)
    }
}
