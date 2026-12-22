// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * A QR Code encoder (ISO/IEC 18004), pure Kotlin: byte mode, error correction level M, versions 1 to 10 (up to 213 bytes),
 * all eight masks tried and the lowest penalty chosen (ties go to the lower mask number). Used by the SHIELD screen to show
 * the phone link; no library, no `android.*`.
 */
object Qr {
    /** A finished symbol: [size] x [size] modules, [dark] true for a dark one. [mask] is the mask pattern number chosen (0 to 7). */
    class Code(val version: Int, val mask: Int, val size: Int, private val modules: BooleanArray) {
        fun dark(x: Int, y: Int): Boolean = x in 0 until size && y in 0 until size && modules[y * size + x]

        /** One text row per module row, '#' for dark and '.' for light. */
        fun rows(): List<String> = (0 until size).map { y -> String(CharArray(size) { x -> if (dark(x, y)) '#' else '.' }) }
    }

    private class Block(val count: Int, val data: Int)

    /** Level M per version 1..10: error-correction codewords per block, and the blocks (groups 1 and 2) as (count, data codewords). */
    private class Spec(val ecPerBlock: Int, vararg val groups: Block) {
        val dataCodewords: Int get() = groups.sumOf { it.count * it.data }
        val blocks: Int get() = groups.sumOf { it.count }
    }

    private val SPECS = listOf(
        Spec(10, Block(1, 16)), Spec(16, Block(1, 28)), Spec(26, Block(1, 44)), Spec(18, Block(2, 32)), Spec(24, Block(2, 43)),
        Spec(16, Block(4, 27)), Spec(18, Block(4, 31)), Spec(22, Block(2, 38), Block(2, 39)), Spec(22, Block(3, 36), Block(2, 37)),
        Spec(26, Block(4, 43), Block(1, 44)),
    )
    private val ALIGN = listOf(
        listOf(), listOf(6, 18), listOf(6, 22), listOf(6, 26), listOf(6, 30), listOf(6, 34), listOf(6, 22, 38), listOf(6, 24, 42), listOf(6, 26, 46), listOf(6, 28, 50),
    )
    const val MAX_VERSION = 10

    /** The most bytes a version can hold in byte mode at level M. */
    fun capacity(version: Int): Int = (SPECS[version - 1].dataCodewords * 8 - 4 - countBits(version)) / 8

    fun encode(text: String): Code {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val version = (1..MAX_VERSION).firstOrNull { v ->
            4 + countBits(v) + 8 * bytes.size <= 8 * SPECS[v - 1].dataCodewords
        } ?: throw IllegalArgumentException("text too long for a version $MAX_VERSION QR code")
        val spec = SPECS[version - 1]
        val data = dataCodewords(bytes, version, spec.dataCodewords)
        val all = interleave(data, spec)
        val size = 17 + 4 * version
        val base = Grid(size)
        drawFunctionPatterns(base, version)
        placeData(base, all, version)
        var best: Grid? = null
        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        for (mask in 0..7) {
            val g = base.copy()
            applyMask(g, mask)
            drawFormat(g, mask)
            val score = penalty(g)
            if (score < bestScore) { bestScore = score; best = g; bestMask = mask }
        }
        return Code(version, bestMask, size, best!!.dark)
    }

    private fun countBits(version: Int) = if (version >= 10) 16 else 8

    // ---- data ----

    private fun dataCodewords(bytes: ByteArray, version: Int, total: Int): ByteArray {
        val bits = ArrayList<Boolean>()
        fun put(value: Int, n: Int) { for (i in n - 1 downTo 0) bits.add((value ushr i) and 1 == 1) }
        put(0b0100, 4)
        put(bytes.size, countBits(version))
        for (b in bytes) put(b.toInt() and 0xFF, 8)
        val capacity = total * 8
        repeat(minOf(4, capacity - bits.size)) { bits.add(false) }
        while (bits.size % 8 != 0) bits.add(false)
        val out = ByteArray(total)
        for (i in 0 until bits.size / 8) {
            var v = 0
            for (j in 0 until 8) v = (v shl 1) or (if (bits[i * 8 + j]) 1 else 0)
            out[i] = v.toByte()
        }
        var pad = 0xEC
        for (i in bits.size / 8 until total) { out[i] = pad.toByte(); pad = if (pad == 0xEC) 0x11 else 0xEC }
        return out
    }

    private fun interleave(data: ByteArray, spec: Spec): ByteArray {
        val blocksData = ArrayList<ByteArray>()
        var at = 0
        for (g in spec.groups) repeat(g.count) { blocksData.add(data.copyOfRange(at, at + g.data)); at += g.data }
        val ecs = blocksData.map { reedSolomon(it, spec.ecPerBlock) }
        val out = ArrayList<Byte>()
        val maxData = blocksData.maxOf { it.size }
        for (i in 0 until maxData) for (b in blocksData) if (i < b.size) out.add(b[i])
        for (i in 0 until spec.ecPerBlock) for (e in ecs) out.add(e[i])
        return out.toByteArray()
    }

    // ---- Reed-Solomon over GF(256), polynomial 0x11D ----

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x; LOG[x] = i
            x = x shl 1
            if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    /** The [ecLen] error-correction codewords of [data] (remainder of data * x^ecLen divided by the generator polynomial). */
    fun reedSolomon(data: ByteArray, ecLen: Int): ByteArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecLen) {
            val next = IntArray(gen.size + 1)
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor mul(gen[j], EXP[i])
            }
            gen = next
        }
        // gen[0] is the leading coefficient (1); the remainder is built the usual shift-register way.
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            for (i in 0 until ecLen - 1) rem[i] = rem[i + 1]
            rem[ecLen - 1] = 0
            for (i in 0 until ecLen) rem[i] = rem[i] xor mul(gen[i + 1], factor)
        }
        return ByteArray(ecLen) { rem[it].toByte() }
    }

    // ---- the matrix ----

    private class Grid(val size: Int, val dark: BooleanArray = BooleanArray(size * size), val fn: BooleanArray = BooleanArray(size * size)) {
        fun copy() = Grid(size, dark.copyOf(), fn)
        fun set(x: Int, y: Int, v: Boolean) { dark[y * size + x] = v; fn[y * size + x] = true }
        fun get(x: Int, y: Int) = dark[y * size + x]
    }

    private fun drawFunctionPatterns(g: Grid, version: Int) {
        val n = g.size
        for (i in 0 until n) { g.set(6, i, i % 2 == 0); g.set(i, 6, i % 2 == 0) }  // timing, overwritten by finders where they meet
        for ((cx, cy) in listOf(3 to 3, n - 4 to 3, 3 to n - 4)) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x < 0 || y < 0 || x >= n || y >= n) continue
                val d = maxOf(Math.abs(dx), Math.abs(dy))
                g.set(x, y, d != 4 && d != 2)  // 7x7 finder: dark ring, light ring, dark 3x3 core; the outer ring of this loop is the separator
            }
        }
        val pos = ALIGN[version - 1]
        for (a in pos) for (b in pos) {
            if ((a == pos.first() && b == pos.first()) || (a == pos.first() && b == pos.last()) || (a == pos.last() && b == pos.first())) continue
            for (dy in -2..2) for (dx in -2..2) g.set(a + dx, b + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
        }
        // Reserve the format areas (real bits are drawn after masking) and the dark module.
        for (i in 0..8) { if (i != 6) { g.set(8, i, false); g.set(i, 8, false) } }
        for (i in 0 until 8) { g.set(n - 1 - i, 8, false); g.set(8, n - 1 - i, false) }
        g.set(8, n - 8, true)
        if (version >= 7) drawVersion(g, version)
    }

    private fun drawVersion(g: Grid, version: Int) {
        var rem = version
        for (i in 0 until 12) rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val bit = (bits ushr i) and 1 == 1
            val a = g.size - 11 + i % 3
            val b = i / 3
            g.set(a, b, bit); g.set(b, a, bit)
        }
    }

    /** The 15 format bits for level M and [mask] (BCH(15,5) with 0x537, XOR 0x5412). */
    fun formatBits(mask: Int): Int {
        val data = (0 shl 3) or mask  // level M is 00
        var rem = data
        for (i in 0 until 10) rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun drawFormat(g: Grid, mask: Int) {
        val bits = formatBits(mask)
        fun bit(i: Int) = (bits ushr i) and 1 == 1
        val n = g.size
        for (i in 0..5) g.set(8, i, bit(i))
        g.set(8, 7, bit(6)); g.set(8, 8, bit(7)); g.set(7, 8, bit(8))
        for (i in 9..14) g.set(14 - i, 8, bit(i))
        for (i in 0..7) g.set(n - 1 - i, 8, bit(i))
        for (i in 8..14) g.set(8, n - 15 + i, bit(i))
        g.set(8, n - 8, true)
    }

    private fun placeData(g: Grid, data: ByteArray, version: Int) {
        val n = g.size
        val total = data.size * 8
        var i = 0
        var x = n - 1
        while (x >= 1) {
            if (x == 6) x = 5
            for (v in 0 until n) {
                for (j in 0..1) {
                    val cx = x - j
                    val up = ((x + 1) and 2) == 0
                    val cy = if (up) n - 1 - v else v
                    if (!g.fn[cy * n + cx] && i < total) {
                        g.dark[cy * n + cx] = (data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1 == 1
                        i++
                    }
                }
            }
            x -= 2
        }
        check(i == total) { "placed $i of $total bits" }
    }

    private fun maskBit(mask: Int, row: Int, col: Int): Boolean = when (mask) {
        0 -> (row + col) % 2 == 0
        1 -> row % 2 == 0
        2 -> col % 3 == 0
        3 -> (row + col) % 3 == 0
        4 -> (row / 2 + col / 3) % 2 == 0
        5 -> (row * col) % 2 + (row * col) % 3 == 0
        6 -> ((row * col) % 2 + (row * col) % 3) % 2 == 0
        else -> ((row + col) % 2 + (row * col) % 3) % 2 == 0
    }

    private fun applyMask(g: Grid, mask: Int) {
        for (y in 0 until g.size) for (x in 0 until g.size) {
            if (!g.fn[y * g.size + x] && maskBit(mask, y, x)) g.dark[y * g.size + x] = !g.dark[y * g.size + x]
        }
    }

    /** Public so the tests can apply the same rules independently of the encoder's choice. */
    fun isMasked(mask: Int, x: Int, y: Int): Boolean = maskBit(mask, y, x)

    // ---- penalty (rules N1 to N4 of the standard) ----

    private fun penalty(g: Grid): Int {
        val n = g.size
        var score = 0
        // N1: runs of five or more of one colour in a row or column: 3 + (length - 5)
        for (line in 0 until n) for (vertical in listOf(false, true)) {
            var run = 1
            for (i in 1 until n) {
                val cur = if (vertical) g.get(line, i) else g.get(i, line)
                val prev = if (vertical) g.get(line, i - 1) else g.get(i - 1, line)
                if (cur == prev) run++ else { if (run >= 5) score += 3 + run - 5; run = 1 }
            }
            if (run >= 5) score += 3 + run - 5
        }
        // N2: 2x2 blocks of one colour: 3 each
        for (y in 0 until n - 1) for (x in 0 until n - 1) {
            val c = g.get(x, y)
            if (c == g.get(x + 1, y) && c == g.get(x, y + 1) && c == g.get(x + 1, y + 1)) score += 3
        }
        // N3: 1:1:3:1:1 with four light modules on either side: 40 each
        val a = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
        val b = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)
        for (line in 0 until n) for (vertical in listOf(false, true)) {
            for (start in 0..n - 11) {
                var ma = true; var mb = true
                for (k in 0 until 11) {
                    val v = if (vertical) g.get(line, start + k) else g.get(start + k, line)
                    if (v != a[k]) ma = false
                    if (v != b[k]) mb = false
                    if (!ma && !mb) break
                }
                if (ma) score += 40
                if (mb) score += 40
            }
        }
        // N4: balance of dark modules: 10 per 5% step away from 50%
        val dark = g.dark.count { it }
        val percent = dark * 100 / (n * n)
        val lower = percent / 5 * 5
        val k = minOf(Math.abs(lower - 50), Math.abs(lower + 5 - 50)) / 5
        score += 10 * k
        return score
    }
}
