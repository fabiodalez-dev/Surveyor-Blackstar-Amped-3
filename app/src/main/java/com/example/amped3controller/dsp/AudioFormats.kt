package com.example.amped3controller.dsp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * Impulse response packs ship as WAV most of the time, but AIFF (Logic, older Mac tools) and FLAC
 * (download stores that save bandwidth) are common enough that refusing them sends people to a
 * converter on a computer, which is exactly what a phone app is meant to spare them.
 */
object AudioFile {
    /** Sniffs the container from its magic bytes, not the file name: shared files lose their
     *  extension often enough on Android that the name cannot be trusted. */
    fun decode(bytes: ByteArray, channel: Int = 0): Audio? {
        if (bytes.size < 12) return null
        val magic = String(bytes, 0, 4, Charsets.US_ASCII)
        return runCatching {
            when (magic) {
                "RIFF" -> Wav.decode(bytes, channel)
                "FORM" -> Aiff.decode(bytes, channel)
                "fLaC" -> Flac.decode(bytes, channel)
                else -> if (magic.startsWith("ID3")) Flac.decode(bytes, channel) else null
            }
        }.getOrNull()
    }

    /** Picks [channel] out of interleaved frames, or averages them all for [Wav.MIX]. */
    internal fun pick(frames: Int, channels: Int, channel: Int, rate: Double, sample: (frame: Int, ch: Int) -> Double): Audio? {
        if (frames < 8 || channels < 1 || rate < 8000 || rate > 384000) return null
        if (channel != Wav.MIX && channel !in 0 until channels) return null
        val out = DoubleArray(frames)
        for (i in 0 until frames) {
            out[i] = if (channel == Wav.MIX) {
                var s = 0.0
                for (c in 0 until channels) s += sample(i, c)
                s / channels
            } else sample(i, channel)
            if (!out[i].isFinite()) return null
        }
        return Audio(rate, out, channels)
    }
}

/** AIFF and AIFF-C: big-endian PCM 8/16/24/32, little-endian 'sowt', and 'fl32'/'fl64' floats. */
object Aiff {
    fun decode(bytes: ByteArray, channel: Int = 0): Audio? {
        if (bytes.size < 12 || str(bytes, 0) != "FORM") return null
        val kind = str(bytes, 8)
        if (kind != "AIFF" && kind != "AIFC") return null
        var at = 12
        var channels = 0; var frames = 0; var bits = 0; var rate = 0.0; var compression = "NONE"
        var dataAt = -1; var dataLen = 0
        while (at + 8 <= bytes.size) {
            val id = str(bytes, at)
            val size = be32(bytes, at + 4)
            if (size < 0) return null
            val body = at + 8
            when (id) {
                "COMM" -> {
                    if (size < 18 || body + 18 > bytes.size) return null
                    channels = be16(bytes, body); frames = be32(bytes, body + 2)
                    bits = be16(bytes, body + 6); rate = extended(bytes, body + 8)
                    if (kind == "AIFC" && size >= 22) compression = str(bytes, body + 18)
                }
                "SSND" -> {
                    if (body + 8 > bytes.size) return null
                    val offset = be32(bytes, body)
                    dataAt = body + 8 + offset
                    dataLen = minOf(size - 8 - offset, bytes.size - dataAt)
                }
            }
            if (body.toLong() + size > bytes.size && id != "SSND") return null
            at = body + size + (size and 1)
        }
        if (dataAt < 0 || dataLen <= 0 || channels < 1) return null
        val little = compression == "sowt"
        val float = when (compression.lowercase()) { "fl32" -> 32; "fl64" -> 64; else -> 0 }
        if (compression != "NONE" && compression != "twos" && !little && float == 0) return null
        val width = if (float != 0) float else bits
        val step = (width + 7) / 8
        if (step !in 1..8 || (float == 0 && bits !in 1..32)) return null
        val available = dataLen / (step * channels)
        val n = if (frames in 1..available) frames else available
        fun sample(p: Int): Double = when {
            float == 64 -> Double.fromBits(be64(bytes, p))
            float == 32 -> Float.fromBits(be32(bytes, p)).toDouble()
            else -> {
                // AIFF stores the sample left-justified in its container and, unlike WAV, 8 bit is signed
                var v = 0L
                for (k in 0 until step) {
                    val b = bytes[p + if (little) step - 1 - k else k].toLong() and 255
                    v = (v shl 8) or b
                }
                v = v shl (64 - 8 * step) shr (64 - 8 * step)
                v / Math.pow(2.0, 8.0 * step - 1)
            }
        }
        return AudioFile.pick(n, channels, channel, rate) { i, c -> sample(dataAt + (i * channels + c) * step) }
    }

    /** IEEE 754 80-bit extended, the way AIFF stores its sample rate. */
    internal fun extended(b: ByteArray, at: Int): Double {
        val exponent = be16(b, at) and 0x7fff
        val sign = if (b[at].toInt() and 0x80 != 0) -1.0 else 1.0
        val mantissa = be64(b, at + 2)
        if (exponent == 0 && mantissa == 0L) return 0.0
        // the mantissa has an explicit integer bit, so it is read as an unsigned 64-bit number
        val m = (mantissa ushr 11).toDouble() * 2048.0 + (mantissa and 2047L).toDouble()
        return sign * m * Math.pow(2.0, (exponent - 16383 - 63).toDouble())
    }

    private fun str(b: ByteArray, at: Int) = if (at + 4 <= b.size) String(b, at, 4, Charsets.US_ASCII) else ""
    private fun be16(b: ByteArray, at: Int) = ((b[at].toInt() and 255) shl 8) or (b[at + 1].toInt() and 255)
    private fun be32(b: ByteArray, at: Int) = (be16(b, at) shl 16) or be16(b, at + 2)
    private fun be64(b: ByteArray, at: Int) = (be32(b, at).toLong() shl 32) or (be32(b, at + 4).toLong() and 0xffffffffL)
}

/**
 * A small FLAC decoder: STREAMINFO, constant, verbatim, fixed and LPC subframes, Rice residuals
 * with escapes, and the three stereo decorrelation modes. Each frame's CRC-16 is checked, so a
 * truncated download fails instead of loading as a click. Speed is not a goal: an impulse
 * response is a few thousand samples.
 */
object Flac {
    /** Generous for an impulse response, small enough that a hostile header cannot exhaust memory. */
    const val MAX_FRAMES = 1 shl 22

    fun decode(bytes: ByteArray, channel: Int = 0): Audio? = runCatching { decodeOrThrow(bytes, channel) }.getOrNull()

    private class Bits(val b: ByteArray, var pos: Long) {
        fun bit(): Int {
            val i = (pos ushr 3).toInt()
            if (i >= b.size) throw IndexOutOfBoundsException()
            val v = (b[i].toInt() shr (7 - (pos and 7).toInt())) and 1
            pos++
            return v
        }
        fun u(n: Int): Long { var v = 0L; repeat(n) { v = (v shl 1) or bit().toLong() }; return v }
        fun s(n: Int): Long = if (n == 0) 0 else u(n).let { it shl (64 - n) shr (64 - n) }
        fun unary(): Long { var q = 0L; while (bit() == 0) { q++; if (q > 1 shl 20) throw IllegalStateException() }; return q }
        fun align() { pos = (pos + 7) and 7L.inv() }
        val byte get() = (pos ushr 3).toInt()
    }

    private fun decodeOrThrow(bytes: ByteArray, channel: Int): Audio? {
        var start = 0
        if (bytes.size > 10 && String(bytes, 0, 3, Charsets.US_ASCII) == "ID3") {
            // an ID3v2 tag in front of the stream: its size is four 7-bit bytes
            val size = (0 until 4).fold(0) { a, k -> (a shl 7) or (bytes[6 + k].toInt() and 127) }
            start = 10 + size
        }
        if (start + 4 > bytes.size || String(bytes, start, 4, Charsets.US_ASCII) != "fLaC") return null
        var at = start + 4
        var rate = 0; var channels = 0; var bps = 0; var total = 0L
        while (true) {
            if (at + 4 > bytes.size) return null
            val last = bytes[at].toInt() and 0x80 != 0
            val type = bytes[at].toInt() and 0x7f
            val len = ((bytes[at + 1].toInt() and 255) shl 16) or ((bytes[at + 2].toInt() and 255) shl 8) or (bytes[at + 3].toInt() and 255)
            if (type == 0) {
                val r = Bits(bytes, (at + 4 + 10).toLong() * 8)
                rate = r.u(20).toInt(); channels = r.u(3).toInt() + 1; bps = r.u(5).toInt() + 1; total = r.u(36)
            }
            at += 4 + len
            if (last) break
        }
        if (rate == 0 || channels == 0) return null
        if (channel != Wav.MIX && channel !in 0 until channels) return null
        val capacity = if (total in 1..MAX_FRAMES.toLong()) total.toInt() else 4096
        var out = DoubleArray(capacity)
        var n = 0
        val r = Bits(bytes, at.toLong() * 8)
        while (r.byte + 2 <= bytes.size) {
            val frameStart = r.byte
            if (r.u(15) != 0x7ffcL) break                  // 14 sync bits plus the reserved zero
            r.u(1)                                             // blocking strategy: no effect on decoding
            val sizeCode = r.u(4).toInt(); val rateCode = r.u(4).toInt()
            val assignment = r.u(4).toInt(); val sizeBits = r.u(3).toInt(); r.u(1)
            // frame or sample number, UTF-8 style: leading ones give the number of continuation bytes
            val first = r.u(8).toInt()
            var extra = 0
            while (extra < 7 && first and (0x80 ushr extra) != 0) extra++
            repeat(maxOf(extra - 1, 0)) { r.u(8) }
            val block = when (sizeCode) {
                1 -> 192
                in 2..5 -> 576 shl (sizeCode - 2)
                6 -> r.u(8).toInt() + 1
                7 -> r.u(16).toInt() + 1
                in 8..15 -> 256 shl (sizeCode - 8)
                else -> return null
            }
            when (rateCode) { 12 -> r.u(8); 13, 14 -> r.u(16) }
            r.u(8)                                             // header CRC-8, covered by the frame CRC-16
            val depth = when (sizeBits) { 0 -> bps; 1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24; 7 -> 32; else -> return null }
            val chans = if (assignment < 8) assignment + 1 else 2
            if (chans != channels || assignment > 10) return null
            val data = Array(chans) { c ->
                val extraBit = (assignment == 8 && c == 1) || (assignment == 9 && c == 0) || (assignment == 10 && c == 1)
                subframe(r, block, depth + if (extraBit) 1 else 0)
            }
            when (assignment) {
                8 -> for (i in 0 until block) data[1][i] = data[0][i] - data[1][i]
                9 -> for (i in 0 until block) data[0][i] = data[0][i] + data[1][i]
                10 -> for (i in 0 until block) {
                    val side = data[1][i]
                    val mid = (data[0][i] shl 1) or (side and 1)
                    data[0][i] = (mid + side) shr 1; data[1][i] = (mid - side) shr 1
                }
            }
            r.align()
            if (r.byte + 2 > bytes.size) return null
            val crc = r.u(16).toInt()
            if (crc != crc16(bytes, frameStart, r.byte - 2)) return null
            if (n + block > MAX_FRAMES) return null
            if (n + block > out.size) out = out.copyOf(maxOf(out.size * 2, n + block))
            val full = Math.pow(2.0, depth - 1.0)
            for (i in 0 until block) {
                out[n + i] = if (channel == Wav.MIX) data.sumOf { it[i].toDouble() } / chans / full
                else data[channel][i] / full
            }
            n += block
            if (total > 0 && n >= total) break
        }
        val frames = if (total in 1..n.toLong()) total.toInt() else n
        return AudioFile.pick(frames, 1, 0, rate.toDouble()) { i, _ -> out[i] }
            ?.let { Audio(it.rate, it.samples, channels) }
    }

    private fun subframe(r: Bits, block: Int, depth: Int): LongArray {
        if (r.bit() != 0) throw IllegalStateException("subframe padding")
        val type = r.u(6).toInt()
        var wasted = 0
        if (r.bit() == 1) wasted = r.unary().toInt() + 1
        val bps = depth - wasted
        val s = LongArray(block)
        when {
            type == 0 -> { val v = r.s(bps); s.fill(v) }
            type == 1 -> for (i in 0 until block) s[i] = r.s(bps)
            type in 8..12 -> {
                val order = type - 8
                for (i in 0 until order) s[i] = r.s(bps)
                residual(r, s, block, order)
                for (i in order until block) s[i] += when (order) {
                    0 -> 0
                    1 -> s[i - 1]
                    2 -> 2 * s[i - 1] - s[i - 2]
                    3 -> 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3]
                    else -> 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4]
                }
            }
            type >= 32 -> {
                val order = (type and 31) + 1
                for (i in 0 until order) s[i] = r.s(bps)
                val precision = r.u(4).toInt() + 1
                if (precision == 16) throw IllegalStateException("invalid LPC precision")
                val shift = r.s(5).toInt()
                if (shift < 0) throw IllegalStateException("negative LPC shift")
                val coef = LongArray(order) { r.s(precision) }
                residual(r, s, block, order)
                for (i in order until block) {
                    var sum = 0L
                    for (j in 0 until order) sum += coef[j] * s[i - 1 - j]
                    s[i] += sum shr shift
                }
            }
            else -> throw IllegalStateException("reserved subframe type $type")
        }
        if (wasted > 0) for (i in 0 until block) s[i] = s[i] shl wasted
        return s
    }

    /** Rice-coded residual, written into [s] after the warm-up samples. */
    private fun residual(r: Bits, s: LongArray, block: Int, order: Int) {
        val method = r.u(2).toInt()
        if (method > 1) throw IllegalStateException("reserved residual method")
        val paramBits = if (method == 0) 4 else 5
        val escape = (1 shl paramBits) - 1
        val partitionOrder = r.u(4).toInt()
        val partitions = 1 shl partitionOrder
        if (block % partitions != 0 || (block shr partitionOrder) < order) throw IllegalStateException("bad partitions")
        var i = order
        for (p in 0 until partitions) {
            val count = (block shr partitionOrder) - if (p == 0) order else 0
            val k = r.u(paramBits).toInt()
            if (k == escape) {
                val raw = r.u(5).toInt()
                repeat(count) { s[i++] = r.s(raw) }
            } else repeat(count) {
                val u = (r.unary() shl k) or r.u(k)
                s[i++] = (u ushr 1) xor -(u and 1)
            }
        }
    }

    /** CRC-16, polynomial 0x8005, as FLAC puts at the end of each frame. */
    internal fun crc16(b: ByteArray, from: Int, until: Int): Int {
        var c = 0
        for (i in from until until) {
            c = c xor ((b[i].toInt() and 255) shl 8)
            repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xffff else (c shl 1) and 0xffff }
        }
        return c
    }
}

/**
 * Impulse response packs are usually sold as one zip with a folder per microphone. Reading the
 * archive on the phone saves the user an unzip app, but a zip is also the classic way to make a
 * small file inflate into gigabytes, so both the count and the total inflated size are capped and
 * reading stops, keeping what it already has, the moment either limit is reached.
 */
object ZipIrs {
    private val EXTENSIONS = listOf(".wav", ".aif", ".aiff", ".flac")

    fun extract(bytes: ByteArray, maxFiles: Int = 200, maxTotal: Int = 64 shl 20): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        var total = 0L
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                val buffer = ByteArray(16384)
                while (out.size < maxFiles) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    val base = name.substringAfterLast('/')
                    if (entry.isDirectory || name.contains("__MACOSX") || base.startsWith("._") ||
                        EXTENSIONS.none { base.lowercase().endsWith(it) }) continue
                    // the size in the header is the attacker's to write, so count what really inflates
                    val sink = ByteArrayOutputStream()
                    while (true) {
                        val got = zip.read(buffer)
                        if (got < 0) break
                        total += got
                        if (total > maxTotal) return out
                        sink.write(buffer, 0, got)
                    }
                    out += name to sink.toByteArray()
                }
            }
        }
        return out
    }
}
