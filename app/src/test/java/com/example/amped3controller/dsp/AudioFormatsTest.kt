package com.example.amped3controller.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The fixtures under src/test/resources/audio were made from ir24s.wav (3000 frames of 24-bit
 * stereo) with the reference tools: `flac -0` (fixed subframes), `flac -8` (LPC, mid/side),
 * `sox` (AIFF) and `ffmpeg` (AIFF-C 'sowt' and 'fl32', WAVE_FORMAT_EXTENSIBLE).
 */
class AudioFormatsTest {
    private fun fixture(name: String) = File("src/test/resources/audio/$name").readBytes()
    private val reference = Wav.decode(fixture("ir24s.wav"), 0)!!
    private val referenceRight = Wav.decode(fixture("ir24s.wav"), 1)!!

    private fun assertSame(expected: Audio, actual: Audio?, tolerance: Double, what: String) {
        assertNotNull("$what did not decode", actual)
        assertEquals("$what rate", expected.rate, actual!!.rate, 0.0)
        assertEquals("$what length", expected.samples.size, actual.samples.size)
        var worst = 0.0
        for (i in expected.samples.indices) worst = maxOf(worst, abs(expected.samples[i] - actual.samples[i]))
        assertTrue("$what differs by $worst", worst <= tolerance)
    }

    @Test fun extensibleWavIsReadLikeAPlainOne() {
        val ext = fixture("ir24s_ext.wav")
        assertEquals("fixture must be WAVE_FORMAT_EXTENSIBLE", 0xfffe, (ext[20].toInt() and 255) or ((ext[21].toInt() and 255) shl 8))
        assertSame(reference, Wav.decode(ext, 0), 0.0, "extensible left")
        assertSame(referenceRight, Wav.decode(ext, 1), 0.0, "extensible right")
    }

    @Test fun float64WavIsRead() {
        val samples = DoubleArray(500) { sin(2 * PI * 440 * it / 48000) * 0.7 }
        val body = java.nio.ByteBuffer.allocate(samples.size * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        samples.forEach { body.putDouble(it) }
        val head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()).putInt(36 + samples.size * 8).put("WAVE".toByteArray())
        head.put("fmt ".toByteArray()).putInt(16).putShort(3).putShort(1).putInt(48000).putInt(48000 * 8).putShort(8).putShort(64)
        head.put("data".toByteArray()).putInt(samples.size * 8)
        val audio = Wav.decode(head.array() + body.array())!!
        for (i in samples.indices) assertEquals(samples[i], audio.samples[i], 0.0)
    }

    @Test fun aiffVariantsMatchTheWav() {
        assertSame(reference, Aiff.decode(fixture("ir24s.aiff"), 0), 0.0, "AIFF 24 bit")
        assertSame(referenceRight, Aiff.decode(fixture("ir24s.aiff"), 1), 0.0, "AIFF 24 bit right")
        assertSame(reference, Aiff.decode(fixture("ir16_sowt.aifc"), 0), 1.0 / 32768, "AIFF-C sowt")
        assertSame(reference, Aiff.decode(fixture("ir_fl32.aifc"), 0), 1e-6, "AIFF-C fl32")
        assertNull("a channel the file does not have", Aiff.decode(fixture("ir24s.aiff"), 2))
    }

    @Test fun extendedSampleRatesDecode() {
        fun ext(hex: String) = Aiff.extended(CabProfile.hexToBytes(hex), 0)
        assertEquals(48000.0, ext("400ebb80000000000000"), 0.0)
        assertEquals(44100.0, ext("400eac44000000000000"), 0.0)
        assertEquals(96000.0, ext("400fbb80000000000000"), 0.0)
    }

    @Test fun flacFixedAndLpcAreBitExact() {
        assertSame(reference, Flac.decode(fixture("ir24s_fixed.flac"), 0), 0.0, "FLAC fixed left")
        assertSame(referenceRight, Flac.decode(fixture("ir24s_fixed.flac"), 1), 0.0, "FLAC fixed right")
        assertSame(reference, Flac.decode(fixture("ir24s_lpc.flac"), 0), 0.0, "FLAC LPC left")
        assertSame(referenceRight, Flac.decode(fixture("ir24s_lpc.flac"), 1), 0.0, "FLAC LPC right")
        assertSame(Wav.decode(fixture("ir24s.wav"), Wav.MIX)!!, Flac.decode(fixture("ir24s_lpc.flac"), Wav.MIX), 1e-12, "FLAC mix")
        assertSame(Wav.decode(fixture("ir16m.wav"))!!, Flac.decode(fixture("ir16m.flac")), 0.0, "FLAC 16 bit mono")
        assertEquals(2, Flac.decode(fixture("ir24s_lpc.flac"))!!.channels)
    }

    @Test fun aDamagedFlacFrameIsRefused() {
        val bytes = fixture("ir24s_fixed.flac")
        bytes[bytes.size - 200] = (bytes[bytes.size - 200].toInt() xor 0x10).toByte()
        assertNull(Flac.decode(bytes))
        assertNull(Flac.decode(fixture("ir24s_fixed.flac").copyOf(3000)))
    }

    /** Covers what the reference encoder rarely writes: verbatim, constant, wasted bits, escaped
     *  Rice partitions and the left/side and side/right assignments. */
    @Test fun handWrittenFlacFramesDecode() {
        val block = 64
        val left = IntArray(4 * block) { (sin(it * 0.21) * 6000).toInt() * 4 }
        val right = IntArray(4 * block) { i -> (sin(i * 0.13 + 1) * 9000).toInt() + if (i % 7 == 0) 30000 - 9000 else 0 }
        for (i in block until 2 * block) left[i] = -1234                    // constant subframe
        val bytes = TinyFlac.encode(left, right, block)
        val l = Flac.decode(bytes, 0)!!; val r = Flac.decode(bytes, 1)!!
        for (i in left.indices) {
            assertEquals("left $i", left[i] / 32768.0, l.samples[i], 0.0)
            assertEquals("right $i", right[i] / 32768.0, r.samples[i], 0.0)
        }
    }

    @Test fun audioFileSniffsTheContainer() {
        assertSame(reference, AudioFile.decode(fixture("ir24s.wav")), 0.0, "wav")
        assertSame(reference, AudioFile.decode(fixture("ir24s.aiff")), 0.0, "aiff")
        assertSame(reference, AudioFile.decode(fixture("ir24s_lpc.flac")), 0.0, "flac")
        assertNull(AudioFile.decode(ByteArray(100) { it.toByte() }))
        assertNull(AudioFile.decode("fLaC".toByteArray() + ByteArray(40)))
    }

    private fun zip(vararg entries: Pair<String, ByteArray?>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, data) in entries) {
                z.putNextEntry(ZipEntry(name))
                if (data != null) z.write(data)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun zipPacksYieldOnlyTheAudio() {
        val wav = fixture("ir16m.wav")
        val bytes = zip(
            "Pack/" to null, "Pack/SM57/cap.wav" to wav, "Pack/readme.txt" to "hi".toByteArray(),
            "__MACOSX/Pack/SM57/._cap.wav" to ByteArray(10), "Pack/._hidden.wav" to ByteArray(10),
            "Pack/R121/edge.WAV" to wav, "Pack/a.aif" to fixture("ir24s.aiff"), "Pack/b.flac" to fixture("ir16m.flac"),
        )
        val got = ZipIrs.extract(bytes)
        assertEquals(listOf("Pack/SM57/cap.wav", "Pack/R121/edge.WAV", "Pack/a.aif", "Pack/b.flac"), got.map { it.first })
        assertTrue(got.all { AudioFile.decode(it.second) != null })
        assertEquals(2, ZipIrs.extract(bytes, maxFiles = 2).size)
        assertTrue(ZipIrs.extract("not a zip".toByteArray()).isEmpty())
    }

    @Test fun zipBombsStopAtTheLimit() {
        val small = fixture("ir16m.wav")
        val bytes = zip("a.wav" to small, "bomb.wav" to ByteArray(20 shl 20), "c.wav" to small)
        assertTrue("20 MB of zeros should compress to almost nothing", bytes.size < 100_000)
        val got = ZipIrs.extract(bytes, maxTotal = 1 shl 20)
        assertEquals(listOf("a.wav"), got.map { it.first })
    }
}

/** Just enough of a FLAC encoder to write the frame types the decoder must accept. */
private object TinyFlac {
    class Bits {
        val out = ByteArrayOutputStream(); private var acc = 0; private var n = 0
        fun put(v: Long, bits: Int) { for (i in bits - 1 downTo 0) bit(((v shr i) and 1).toInt()) }
        fun bit(b: Int) { acc = (acc shl 1) or b; if (++n == 8) { out.write(acc); acc = 0; n = 0 } }
        fun align() { while (n != 0) bit(0) }
        fun unary(q: Int) { repeat(q) { bit(0) }; bit(1) }
        fun rice(e: Long, k: Int) { val u = if (e >= 0) 2 * e else -2 * e - 1; unary((u shr k).toInt()); put(u, k) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    fun encode(left: IntArray, right: IntArray, block: Int): ByteArray {
        val file = ByteArrayOutputStream()
        file.write("fLaC".toByteArray())
        val info = Bits()
        info.put(0x80, 8); info.put(34, 24)                                  // last block, STREAMINFO
        info.put(block.toLong(), 16); info.put(block.toLong(), 16); info.put(0, 24); info.put(0, 24)
        info.put(48000, 20); info.put(1, 3); info.put(15, 5); info.put(left.size.toLong(), 36)
        repeat(16) { info.put(0, 8) }
        file.write(info.bytes())
        val assignments = intArrayOf(8, 1, 10, 9)
        for (f in 0 until left.size / block) {
            val l = LongArray(block) { left[f * block + it].toLong() }
            val r = LongArray(block) { right[f * block + it].toLong() }
            val b = Bits()
            b.put(0x3ffe, 14); b.put(0, 1); b.put(0, 1); b.put(7, 4); b.put(0, 4)
            b.put(assignments[f].toLong(), 4); b.put(0, 3); b.put(0, 1)
            b.put(f.toLong(), 8); b.put((block - 1).toLong(), 16); b.put(0, 8)   // CRC-8 is not checked
            when (assignments[f]) {
                8 -> { verbatim(b, l, 16, wasted = 2); fixed2(b, LongArray(block) { l[it] - r[it] }, 17) }
                1 -> { constant(b, l[0], 16); verbatim(b, r, 16) }
                10 -> { verbatim(b, LongArray(block) { (l[it] + r[it]) shr 1 }, 16); verbatim(b, LongArray(block) { l[it] - r[it] }, 17) }
                9 -> { verbatim(b, LongArray(block) { l[it] - r[it] }, 17); fixed2(b, r, 16) }
            }
            b.align()
            val frame = b.bytes()
            val crc = Flac.crc16(frame, 0, frame.size)
            file.write(frame); file.write(crc shr 8); file.write(crc and 255)
        }
        return file.toByteArray()
    }

    private fun constant(b: Bits, v: Long, bps: Int) { b.put(0, 1); b.put(0, 6); b.bit(0); b.put(v, bps) }

    private fun verbatim(b: Bits, s: LongArray, bps: Int, wasted: Int = 0) {
        b.put(0, 1); b.put(1, 6)
        if (wasted > 0) { b.bit(1); b.unary(wasted - 1) } else b.bit(0)
        for (x in s) b.put(x shr wasted, bps - wasted)
    }

    /** Fixed order 2, two partitions: the first Rice coded, the second escaped to raw 20-bit values. */
    private fun fixed2(b: Bits, s: LongArray, bps: Int) {
        b.put(0, 1); b.put(10, 6); b.bit(0)
        b.put(s[0], bps); b.put(s[1], bps)
        val e = LongArray(s.size) { if (it < 2) 0 else s[it] - (2 * s[it - 1] - s[it - 2]) }
        b.put(0, 2); b.put(1, 4)
        val half = s.size / 2
        b.put(9, 4)
        for (i in 2 until half) b.rice(e[i], 9)
        b.put(15, 4); b.put(20, 5)
        for (i in half until s.size) b.put(e[i], 20)
    }
}
