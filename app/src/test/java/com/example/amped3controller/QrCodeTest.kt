package com.example.amped3controller

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.random.Random

/**
 * Tests for [QrCode].
 *
 * External tools are optional and the corresponding tests are skipped (Assume) when missing:
 * - reference encoder: python `qrcode` (module-for-module comparison with the same version/mask).
 *   `segno` is not used: it emits an extra 0x00 codeword after the terminator instead of the 0xEC
 *   pad, so its symbols differ from the spec (still decodable, but not a valid known answer);
 * - decoder: `zbarimg` if on PATH, otherwise python OpenCV (`cv2.QRCodeDetector`).
 * Tool-independent checks (format information read-back, capacity limits) always run.
 */
class QrCodeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------ helpers

    private class ProcResult(val exit: Int, val stdout: ByteArray, val stderr: String)

    private fun run(vararg cmd: String, timeoutSec: Long = 60): ProcResult? = try {
        val p = ProcessBuilder(*cmd).start()
        val out = p.inputStream.readBytes()
        val err = p.errorStream.readBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); null } else ProcResult(p.exitValue(), out, err)
    } catch (e: Exception) {
        null
    }

    private fun pythonWith(module: String): String? {
        val home = System.getProperty("user.home")
        val candidates = listOf("python3", "$home/miniconda3/bin/python3", "/opt/homebrew/bin/python3", "/usr/local/bin/python3", "/usr/bin/python3")
        return candidates.firstOrNull { run(it, "-c", "import $module")?.exit == 0 }
    }

    private fun versionOf(m: Array<BooleanArray>) = (m.size - 17) / 4

    private fun deepLink(payloadBytes: Int, seed: Int): String {
        val raw = Random(seed).nextBytes(payloadBytes)
        return "surveyor://cab?v=1&d=" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    /** Reads the 15-bit format information from the top-left copy and checks it matches the second copy. */
    private fun readFormat(m: Array<BooleanArray>): Pair<QrCode.Ecc, Int> {
        val size = m.size
        fun bitAt(x: Int, y: Int) = if (m[y][x]) 1 else 0
        var a = 0
        for (i in 0..5) a = a or (bitAt(8, i) shl i)
        a = a or (bitAt(8, 7) shl 6) or (bitAt(8, 8) shl 7) or (bitAt(7, 8) shl 8)
        for (i in 9..14) a = a or (bitAt(14 - i, 8) shl i)
        var b = 0
        for (i in 0..7) b = b or (bitAt(size - 1 - i, 8) shl i)
        for (i in 8..14) b = b or (bitAt(8, size - 15 + i) shl i)
        assertEquals("format copies differ", a, b)
        assertTrue("dark module missing", m[size - 8][8])
        val data = (a xor 0x5412) ushr 10
        val ecc = QrCode.Ecc.entries.first { it.formatBits == data ushr 3 }
        return ecc to (data and 7)
    }

    // ------------------------------------------------------------ structure & capacity

    @Test
    fun sizeAndFormatInfo() {
        for (ecc in QrCode.Ecc.entries) {
            for (mask in 0..7) {
                val m = QrCode.encode("HELLO".toByteArray(), ecc, mask, 1)
                assertEquals(21, m.size)
                assertEquals(ecc to mask, readFormat(m))
            }
        }
        val auto = QrCode.encode(deepLink(900, 1))
        assertEquals(QrCode.Ecc.M, readFormat(auto).first)
        assertEquals(auto.size, 17 + 4 * versionOf(auto))
        assertTrue(versionOf(auto) in 20..40)
    }

    @Test
    fun capacityLimits() {
        assertEquals(2953, QrCode.maxBytes(40, QrCode.Ecc.L))
        val fits = QrCode.encode(ByteArray(2953) { it.toByte() }, QrCode.Ecc.L)
        assertEquals(177, fits.size)
        try {
            QrCode.encode(ByteArray(2954), QrCode.Ecc.L)
            fail("2954 bytes at 40-L should not fit")
        } catch (expected: IllegalArgumentException) {
        }
        // Standard version-40 byte capacities for the other levels.
        assertEquals(1663, QrCode.maxBytes(40, QrCode.Ecc.Q))
        assertEquals(1273, QrCode.maxBytes(40, QrCode.Ecc.H))
        // Default level M: 2331 bytes max at version 40.
        assertEquals(2331, QrCode.maxBytes(40, QrCode.Ecc.M))
        assertEquals(177, QrCode.encode(ByteArray(2331)).size)
        // Version boundaries: 17 bytes = 1-L, 18 bytes needs version 2.
        assertEquals(21, QrCode.encode(ByteArray(17), QrCode.Ecc.L).size)
        assertEquals(25, QrCode.encode(ByteArray(18), QrCode.Ecc.L).size)
    }

    // ------------------------------------------------------------ known answer vs python-qrcode

    private fun referenceMatrix(py: String, data: ByteArray, ecc: QrCode.Ecc, version: Int, mask: Int?): Pair<Int, List<String>> {
        val dataFile = tmp.newFile().apply { writeBytes(data) }
        val script = """
            import sys, qrcode, qrcode.util as u
            data = open(sys.argv[1], 'rb').read()
            mask = None if sys.argv[4] == 'auto' else int(sys.argv[4])
            levels = {'l': qrcode.constants.ERROR_CORRECT_L, 'm': qrcode.constants.ERROR_CORRECT_M,
                      'q': qrcode.constants.ERROR_CORRECT_Q, 'h': qrcode.constants.ERROR_CORRECT_H}
            qr = qrcode.QRCode(version=int(sys.argv[3]), error_correction=levels[sys.argv[2]], border=0, mask_pattern=mask)
            qr.add_data(u.QRData(data, mode=u.MODE_8BIT_BYTE))
            qr.make(fit=False)
            print(mask if mask is not None else qr.best_mask_pattern())
            for row in qr.get_matrix():
                print(''.join('1' if b else '0' for b in row))
        """.trimIndent()
        val r = run(py, "-c", script, dataFile.path, ecc.name.lowercase(), version.toString(), mask?.toString() ?: "auto")
        if (r == null || r.exit != 0) fail("python qrcode failed: ${r?.stderr}")
        val lines = r!!.stdout.toString(Charsets.UTF_8).trim().lines()
        return lines[0].trim().toInt() to lines.drop(1)
    }

    @Test
    fun matchesPythonQrcodeModuleForModule() {
        val py = pythonWith("qrcode")
        assumeTrue("python qrcode not available", py != null)
        val inputs = listOf(
            "HELLO WORLD".toByteArray() to QrCode.Ecc.Q,
            "https://example.com/".toByteArray() to QrCode.Ecc.L,
            "Ünïcödé ✓ text".toByteArray(Charsets.UTF_8) to QrCode.Ecc.H,
            deepLink(300, 2).toByteArray() to QrCode.Ecc.M,
            deepLink(700, 3).toByteArray() to QrCode.Ecc.L,
            deepLink(1200, 4).toByteArray() to QrCode.Ecc.M,
            ByteArray(2953) { (it * 7).toByte() } to QrCode.Ecc.L, // version 40
            ByteArray(1273) { (it * 13).toByte() } to QrCode.Ecc.H, // 40-H, 81 blocks
        )
        var autoMaskAgreements = 0
        for ((data, ecc) in inputs) {
            val auto = QrCode.encode(data, ecc)
            val version = versionOf(auto)
            for (mask in 0..7) {
                val ours = QrCode.encode(data, ecc, mask, 1)
                assertEquals(version, versionOf(ours))
                val (refMask, ref) = referenceMatrix(py!!, data, ecc, version, mask)
                assertEquals(mask, refMask)
                val oursRows = ours.map { row -> row.joinToString("") { if (it) "1" else "0" } }
                assertEquals("v$version-$ecc mask $mask (${data.size} B)", ref, oursRows)
            }
            // python-qrcode's mask scoring is a variant of the standard rules (N3 is counted differently),
            // so its automatic choice may legitimately differ; report rather than fail.
            if (referenceMatrix(py!!, data, ecc, version, null).first == readFormat(auto).second) autoMaskAgreements++
        }
        println("QrCodeTest: automatic mask agreed with python-qrcode for $autoMaskAgreements/${inputs.size} inputs")
    }

    // ------------------------------------------------------------ decode round trip

    private fun renderPng(m: Array<BooleanArray>, scale: Int = 8, quiet: Int = 4): File {
        val px = (m.size + 2 * quiet) * scale
        val img = BufferedImage(px, px, BufferedImage.TYPE_BYTE_GRAY)
        for (y in 0 until px) for (x in 0 until px) {
            val mx = x / scale - quiet
            val my = y / scale - quiet
            val dark = mx in m.indices && my in m.indices && m[my][mx]
            img.raster.setSample(x, y, 0, if (dark) 0 else 255)
        }
        return tmp.newFile("qr${System.nanoTime()}.png").also { ImageIO.write(img, "png", it) }
    }

    /** Returns a decoder function (PNG → decoded bytes or null), or null if no decoder is installed. */
    private fun decoder(): ((File) -> ByteArray?)? {
        val zbar = listOf("zbarimg", "/opt/homebrew/bin/zbarimg", "/usr/local/bin/zbarimg")
            .firstOrNull { run(it, "--version")?.exit == 0 }
        if (zbar != null) {
            return { png -> run(zbar, "--raw", "-q", "-Sbinary", png.path)?.takeIf { it.exit == 0 }?.stdout }
        }
        val py = pythonWith("cv2") ?: return null
        val script = """
            import sys, cv2
            img = cv2.imread(sys.argv[1], cv2.IMREAD_GRAYSCALE)
            dets = [cv2.QRCodeDetector()]
            if hasattr(cv2, 'QRCodeDetectorAruco'):
                dets.append(cv2.QRCodeDetectorAruco())
            for d in dets:
                s, pts, _ = d.detectAndDecode(img)
                if s:
                    sys.stdout.buffer.write(s.encode('utf-8'))
                    sys.exit(0)
            sys.exit(1)
        """.trimIndent()
        return { png -> run(py, "-c", script, png.path)?.takeIf { it.exit == 0 }?.stdout }
    }

    @Test
    fun decodesWithExternalReader() {
        val decode = decoder()
        assumeTrue("no QR decoder (zbarimg / python cv2) available", decode != null)
        val cases = listOf(
            "surveyor://cab?v=1&d=AAEC" to QrCode.Ecc.M,
            "Hello, QR!" to QrCode.Ecc.H,
            deepLink(300, 10) to QrCode.Ecc.M,
            deepLink(750, 11) to QrCode.Ecc.M, // ~1000 characters
            deepLink(900, 12) to QrCode.Ecc.L,
        )
        for ((text, ecc) in cases) {
            val m = QrCode.encode(text, ecc)
            val decoded = decode!!(renderPng(m))
            assertTrue("v${versionOf(m)}-$ecc (${text.length} chars) not decoded", decoded != null)
            assertArrayEquals("v${versionOf(m)}-$ecc", text.toByteArray(), decoded!!.toString(Charsets.UTF_8).trimEnd('\n').toByteArray())
        }
    }
}
