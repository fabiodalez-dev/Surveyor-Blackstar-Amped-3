package com.example.amped3controller

/**
 * Self-contained QR Code encoder (ISO/IEC 18004, Model 2), pure Kotlin so it runs in plain
 * JVM unit tests and needs no third-party library.
 *
 * Scope and choices:
 * - **Byte mode only.** The payload is a deep link carrying base64url text; numeric/alphanumeric
 *   modes would not apply to lowercase base64url anyway, and a single mode keeps the encoder
 *   small. Text is encoded as UTF-8 without an ECI header (what every mainstream reader expects).
 * - **Smallest version 1..40** that fits the data at the requested error-correction level, so a
 *   ~1200-byte payload lands around version 25-30 at level M.
 * - **Reed-Solomon over GF(256)** with the field polynomial 0x11D and generator roots α^0..α^(n-1),
 *   using the standard block-structure tables (ECC codewords per block, number of blocks).
 * - **All 8 masks are evaluated** with the four standard penalty rules (N1=3, N2=3, N3=40, N4=10),
 *   scored on the final symbol including format/version information, and the lowest wins.
 *
 * The result is the module matrix only (true = dark), without quiet zone: the renderer adds the
 * 4-module margin and chooses the pixel scale.
 */
object QrCode {

    /** Error-correction level. [formatBits] are the 2-bit values used in the format information. */
    enum class Ecc(internal val formatBits: Int) { L(1), M(0), Q(3), H(2) }

    /**
     * Encodes [data] as a QR Code in byte mode.
     *
     * @return modules indexed `[y][x]`, true = dark; size = 17 + 4 * version.
     * @throws IllegalArgumentException if the data does not fit in version 40 at [ecc].
     */
    fun encode(data: ByteArray, ecc: Ecc = Ecc.M): Array<BooleanArray> = encode(data, ecc, null, 1)

    /** Encodes [text] as UTF-8 bytes; see the [ByteArray] overload. */
    fun encode(text: String, ecc: Ecc = Ecc.M): Array<BooleanArray> =
        encode(text.toByteArray(Charsets.UTF_8), ecc)

    /**
     * Full-control variant, used by tests to compare against reference encoders module for module.
     *
     * @param forceMask 0..7 to skip mask evaluation, or null for automatic selection.
     * @param minVersion lowest version to consider (1..40).
     */
    internal fun encode(data: ByteArray, ecc: Ecc, forceMask: Int?, minVersion: Int): Array<BooleanArray> {
        require(minVersion in MIN_VERSION..MAX_VERSION) { "minVersion out of range: $minVersion" }
        require(forceMask == null || forceMask in 0..7) { "mask out of range: $forceMask" }

        val version = (minVersion..MAX_VERSION).firstOrNull { v ->
            4 + charCountBits(v) + data.size.toLong() * 8 <= numDataCodewords(v, ecc) * 8L
        } ?: throw IllegalArgumentException(
            "Data too long for a QR Code: ${data.size} bytes (max ${maxBytes(MAX_VERSION, ecc)} at level $ecc)"
        )

        val codewords = addEccAndInterleave(buildDataCodewords(data, version, ecc), version, ecc)
        val symbol = Symbol(version)
        symbol.drawFunctionPatterns(ecc)
        symbol.drawCodewords(codewords)

        val mask = forceMask ?: (0..7).minBy { m ->
            symbol.applyMask(m)
            symbol.drawFormatBits(ecc, m)
            val penalty = symbol.penaltyScore()
            symbol.applyMask(m) // XOR is its own inverse
            penalty
        }
        symbol.applyMask(mask)
        symbol.drawFormatBits(ecc, mask)
        return symbol.modules
    }

    /** Maximum byte-mode payload for [version] at [ecc] (e.g. 2953 for 40-L). */
    internal fun maxBytes(version: Int, ecc: Ecc): Int =
        (numDataCodewords(version, ecc) * 8 - 4 - charCountBits(version)) / 8

    internal const val MIN_VERSION = 1
    internal const val MAX_VERSION = 40

    // ---------------------------------------------------------------- data segment

    /** Byte-mode character count indicator: 8 bits up to version 9, 16 bits from version 10. */
    private fun charCountBits(version: Int): Int = if (version <= 9) 8 else 16

    private fun buildDataCodewords(data: ByteArray, version: Int, ecc: Ecc): ByteArray {
        val capacityBits = numDataCodewords(version, ecc) * 8
        val bits = BitBuffer(capacityBits)
        bits.append(0b0100, 4) // byte mode indicator
        bits.append(data.size, charCountBits(version))
        for (b in data) bits.append(b.toInt() and 0xFF, 8)
        bits.append(0, minOf(4, capacityBits - bits.size)) // terminator
        bits.append(0, (8 - bits.size % 8) % 8) // byte alignment
        var pad = 0xEC
        while (bits.size < capacityBits) { // alternating pad codewords
            bits.append(pad, 8)
            pad = pad xor 0xEC xor 0x11
        }
        return bits.toBytes()
    }

    private class BitBuffer(capacity: Int) {
        private val bits = BooleanArray(capacity)
        var size = 0
            private set

        fun append(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits[size++] = (value ushr i) and 1 != 0
        }

        fun toBytes(): ByteArray = ByteArray(size / 8) { i ->
            var b = 0
            for (j in 0 until 8) if (bits[i * 8 + j]) b = b or (0x80 ushr j)
            b.toByte()
        }
    }

    // ---------------------------------------------------------------- capacity tables

    /** Data + ECC modules available in a symbol of [version] (excludes all function patterns). */
    private fun numRawDataModules(version: Int): Int {
        var result = (16 * version + 128) * version + 64
        if (version >= 2) {
            val numAlign = version / 7 + 2
            result -= (25 * numAlign - 10) * numAlign - 55
            if (version >= 7) result -= 36 // two version-information blocks
        }
        return result
    }

    private fun numDataCodewords(version: Int, ecc: Ecc): Int =
        numRawDataModules(version) / 8 -
            ECC_CODEWORDS_PER_BLOCK[ecc.ordinal][version] * NUM_ECC_BLOCKS[ecc.ordinal][version]

    // Indexed [ecc.ordinal][version]; index 0 is unused. ISO/IEC 18004 Table 9.
    private val ECC_CODEWORDS_PER_BLOCK = arrayOf(
        intArrayOf(-1, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30), // L
        intArrayOf(-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28), // M
        intArrayOf(-1, 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30), // Q
        intArrayOf(-1, 17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30), // H
    )
    private val NUM_ECC_BLOCKS = arrayOf(
        intArrayOf(-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25), // L
        intArrayOf(-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49), // M
        intArrayOf(-1, 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68), // Q
        intArrayOf(-1, 1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81), // H
    )

    // ---------------------------------------------------------------- Reed-Solomon

    /**
     * Splits [data] into blocks (short blocks first, long blocks one codeword longer), appends the
     * RS check codewords to each block, then interleaves data codewords column-wise followed by
     * ECC codewords column-wise, as the standard prescribes.
     */
    private fun addEccAndInterleave(data: ByteArray, version: Int, ecc: Ecc): ByteArray {
        val numBlocks = NUM_ECC_BLOCKS[ecc.ordinal][version]
        val eccLen = ECC_CODEWORDS_PER_BLOCK[ecc.ordinal][version]
        val rawCodewords = numRawDataModules(version) / 8
        val numShortBlocks = numBlocks - rawCodewords % numBlocks
        val shortDataLen = rawCodewords / numBlocks - eccLen

        val divisor = rsGenerator(eccLen)
        val dataBlocks = ArrayList<ByteArray>(numBlocks)
        val eccBlocks = ArrayList<ByteArray>(numBlocks)
        var offset = 0
        for (i in 0 until numBlocks) {
            val len = shortDataLen + if (i < numShortBlocks) 0 else 1
            val block = data.copyOfRange(offset, offset + len)
            offset += len
            dataBlocks += block
            eccBlocks += rsRemainder(block, divisor)
        }

        val result = ByteArray(rawCodewords)
        var k = 0
        for (i in 0..shortDataLen) for (block in dataBlocks) if (i < block.size) result[k++] = block[i]
        for (i in 0 until eccLen) for (block in eccBlocks) result[k++] = block[i]
        check(k == rawCodewords)
        return result
    }

    /** Coefficients (highest degree first, monic term omitted) of ∏(x - α^i), i in 0 until degree. */
    private fun rsGenerator(degree: Int): IntArray {
        val result = IntArray(degree)
        result[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in result.indices) {
                result[j] = gfMul(result[j], root)
                if (j + 1 < result.size) result[j] = result[j] xor result[j + 1]
            }
            root = gfMul(root, 0x02)
        }
        return result
    }

    private fun rsRemainder(data: ByteArray, divisor: IntArray): ByteArray {
        val result = IntArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor result[0]
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in result.indices) result[i] = result[i] xor gfMul(divisor[i], factor)
        }
        return ByteArray(result.size) { result[it].toByte() }
    }

    /** Multiplication in GF(2^8) modulo x^8 + x^4 + x^3 + x^2 + 1 (0x11D). */
    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    // ---------------------------------------------------------------- symbol layout

    private class Symbol(val version: Int) {
        val size = 17 + 4 * version
        val modules = Array(size) { BooleanArray(size) }
        private val isFunction = Array(size) { BooleanArray(size) }

        private fun setFunction(x: Int, y: Int, dark: Boolean) {
            modules[y][x] = dark
            isFunction[y][x] = true
        }

        fun drawFunctionPatterns(ecc: Ecc) {
            for (i in 0 until size) { // timing patterns
                setFunction(6, i, i % 2 == 0)
                setFunction(i, 6, i % 2 == 0)
            }
            drawFinder(3, 3)
            drawFinder(size - 4, 3)
            drawFinder(3, size - 4)

            val pos = alignmentPositions()
            val last = pos.size - 1
            for (i in pos.indices) for (j in pos.indices) {
                // Skip the three positions that overlap finder patterns.
                if ((i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)) continue
                drawAlignment(pos[i], pos[j])
            }

            drawFormatBits(ecc, 0) // reserve the area; rewritten once the mask is known
            drawVersion()
        }

        /** Finder pattern plus its light separator (clipped at the symbol edge). */
        private fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunction(x, y, dist != 2 && dist != 4)
            }
        }

        private fun drawAlignment(cx: Int, cy: Int) {
            for (dy in -2..2) for (dx in -2..2) {
                setFunction(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
        }

        /** Alignment pattern centre coordinates (ISO/IEC 18004 Annex E), evenly spaced from the far edge. */
        private fun alignmentPositions(): IntArray {
            if (version == 1) return IntArray(0)
            val numAlign = version / 7 + 2
            val step = (version * 8 + numAlign * 3 + 5) / (numAlign * 4 - 4) * 2
            val result = IntArray(numAlign)
            result[0] = 6
            var p = size - 7
            for (i in numAlign - 1 downTo 1) {
                result[i] = p
                p -= step
            }
            return result
        }

        /** 15-bit format information: (ECC level, mask) + BCH(15,5) remainder, XOR 0x5412, drawn twice. */
        fun drawFormatBits(ecc: Ecc, mask: Int) {
            val data = (ecc.formatBits shl 3) or mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            fun bit(i: Int) = (bits ushr i) and 1 != 0

            // Copy around the top-left finder.
            for (i in 0..5) setFunction(8, i, bit(i))
            setFunction(8, 7, bit(6))
            setFunction(8, 8, bit(7))
            setFunction(7, 8, bit(8))
            for (i in 9..14) setFunction(14 - i, 8, bit(i))

            // Copy split between the top-right and bottom-left finders.
            for (i in 0..7) setFunction(size - 1 - i, 8, bit(i))
            for (i in 8..14) setFunction(8, size - 15 + i, bit(i))
            setFunction(8, size - 8, true) // the always-dark module
        }

        /** 18-bit version information (version + BCH(18,6) remainder), versions 7+ only. */
        private fun drawVersion() {
            if (version < 7) return
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val dark = (bits ushr i) and 1 != 0
                val a = size - 11 + i % 3
                val b = i / 3
                setFunction(a, b, dark)
                setFunction(b, a, dark)
            }
        }

        /** Zig-zag placement in 2-module columns from bottom-right, skipping the vertical timing column. */
        fun drawCodewords(data: ByteArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                val upward = (right + 1) and 2 == 0
                for (vert in 0 until size) {
                    val y = if (upward) size - 1 - vert else vert
                    for (j in 0..1) {
                        val x = right - j
                        if (!isFunction[y][x] && i < data.size * 8) {
                            modules[y][x] = (data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1 != 0
                            i++
                        }
                        // Remainder bits (if any) stay light, as the standard requires.
                    }
                }
                right -= 2
            }
            check(i == data.size * 8)
        }

        /** XORs the data area with mask pattern [mask]; calling it twice restores the original. */
        fun applyMask(mask: Int) {
            for (y in 0 until size) for (x in 0 until size) {
                if (isFunction[y][x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    7 -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    else -> error("mask $mask")
                }
                if (invert) modules[y][x] = !modules[y][x]
            }
        }

        /**
         * Standard penalty (ISO/IEC 18004 §7.8.3): N1 runs of ≥5 same-colour modules, N2 2×2
         * blocks, N3 finder-like 1:1:3:1:1 patterns with 4 light modules on one side (the area
         * outside the symbol counts as light), N4 deviation of the dark ratio from 50 %.
         */
        fun penaltyScore(): Int {
            var result = 0
            for (y in 0 until size) result += linePenalty { modules[y][it] }
            for (x in 0 until size) result += linePenalty { modules[it][x] }

            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) result += PENALTY_N2
            }

            var dark = 0
            for (row in modules) for (m in row) if (m) dark++
            val total = size * size
            val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            result += k * PENALTY_N4
            return result
        }

        /** N1 and N3 for one row or column. */
        private fun linePenalty(get: (Int) -> Boolean): Int {
            var result = 0
            var runColor = get(0)
            var runLen = 1
            for (i in 1..size) {
                if (i < size && get(i) == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) result += PENALTY_N1 + (runLen - 5)
                    if (i < size) {
                        runColor = get(i)
                        runLen = 1
                    }
                }
            }
            // N3: dark-light-dark×3-light-dark with 4 light modules before or after.
            fun dark(i: Int) = i in 0 until size && get(i)
            for (i in -4 until size) {
                if (dark(i) && !dark(i + 1) && dark(i + 2) && dark(i + 3) && dark(i + 4) && !dark(i + 5) && dark(i + 6)) {
                    val lightBefore = (1..4).none { dark(i - it) }
                    val lightAfter = (7..10).none { dark(i + it) }
                    if (lightBefore || lightAfter) result += PENALTY_N3
                }
            }
            return result
        }
    }

    private const val PENALTY_N1 = 3
    private const val PENALTY_N2 = 3
    private const val PENALTY_N3 = 40
    private const val PENALTY_N4 = 10
}
