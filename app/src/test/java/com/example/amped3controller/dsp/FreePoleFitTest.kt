package com.example.amped3controller.dsp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class FreePoleFitTest {
    private val library get() = FitTestSupport.library()

    private fun target(ir: DoubleArray) = Fit.minimumPhase(Fit.prepare(Audio(48000.0, ir)))

    private fun moved(values: FloatArray) = (0 until CabProfile.SECTIONS).map { s ->
        sqrt(values[4 + 4 * s].toDouble())
    }

    /** A target that is not on the template's pole bank: another cabinet, shaped. This is the case
     *  the free poles exist for, so here they must win and the result must be loadable. */
    @Test fun freePolesBeatFixedPolesOnAForeignCabinet() {
        val template = library.getValue("21:5:0")
        val ir = target(CabLab.shaped(library.getValue("12:4:1"), CabLab.Shape(peakHz = 2200.0, peakDb = 5.0, peakOctaves = 0.4)))
        val fixed = Fit.fit(template, ir, 48000.0)
        val started = System.nanoTime()
        val free = Fit.fitFreePoles(template, ir, 48000.0)
        val ms = (System.nanoTime() - started) / 1e6
        println("foreign cabinet: fixed %.2f dB, free %.2f dB, %.0f ms".format(fixed.errorDb, free.errorDb, ms))
        assertTrue("free poles were not used", free.freePoles)
        assertTrue("free ${free.errorDb} not better than fixed ${fixed.errorDb}", free.errorDb < fixed.errorDb)
        assertTrue("refused without template: ${SafetyCheck.verify(free.values).summary}", SafetyCheck.verify(free.values).passed)
        assertFalse("the bank was meant to move", CabProfile.samePoleBank(free.values, template))
        val (dc, ny) = CabProfile.poleMargins(free.values)
        assertTrue(dc >= SafetyCheck.POLE_DC_MARGIN_MIN && ny >= SafetyCheck.POLE_NYQUIST_MARGIN_MIN)
        // sections whose poles moved stay under the radius ceiling
        val before = moved(template); val after = moved(free.values)
        for (s in 0 until CabProfile.SECTIONS) if (before[s] != after[s]) assertTrue(after[s] <= Fit.FREE_RADIUS_MAX + 1e-6)
        assertTrue("took $ms ms", ms < 5000)
    }

    /** Never worse than the ordinary fit, whatever happens: a cabinet fitting itself is already
     *  near perfect on its own bank. */
    @Test fun neverWorseThanTheOrdinaryFit() {
        for (key in listOf("21:5:0", "9:0:0")) {
            val template = library.getValue(key)
            val ir = target(CabProfile.impulse(template, 8192))
            val fixed = Fit.fit(template, ir, 48000.0)
            val free = Fit.fitFreePoles(template, ir, 48000.0)
            assertTrue("$key refused: ${free.verdict.summary}", free.verdict.passed)
            assertTrue("$key: free ${free.errorDb} worse than fixed ${fixed.errorDb}", free.errorDb <= fixed.errorDb + 1e-9)
            if (!free.freePoles) assertTrue(CabProfile.samePoleBank(free.values, template))
        }
    }

    /** Figures for the report: several foreign pairs, error and time. */
    @Test fun errorAndRuntimeOnSeveralPairs() {
        val pairs = listOf("12:4:1" to "21:5:0", "3:0:0" to "21:5:0", "9:0:0" to "14:2:1", "21:0:0" to "3:2:1", "8:5:1" to "12:4:1")
        var worstMs = 0.0
        for ((source, key) in pairs) {
            val template = library.getValue(key)
            val ir = target(CabProfile.impulse(library.getValue(source), 8192))
            val fixed = Fit.fit(template, ir, 48000.0)
            val started = System.nanoTime()
            val free = Fit.fitFreePoles(template, ir, 48000.0)
            val ms = (System.nanoTime() - started) / 1e6
            worstMs = maxOf(worstMs, ms)
            val third = CabLab.thirdOctaveErrorDb(CabLab.curveDb(free.values), CabLab.curveDb(ir, 48000.0))
            println("%s on %s: fixed %.2f dB, free %.2f dB (third-octave %.2f, %s), poles moved %s, %.0f ms"
                .format(source, key, fixed.errorDb, free.errorDb, third, CabLab.quality(third), free.freePoles, ms))
            assertTrue(free.errorDb <= fixed.errorDb + 1e-9)
            assertTrue(free.verdict.passed || !fixed.verdict.passed)
        }
        assertTrue("slowest fit took $worstMs ms", worstMs < 5000)
    }

    @Test fun theOrdinaryResultIsUntouchedByTheNewFlag() {
        val t = library.getValue("21:5:0")
        val r = Fit.fit(t, target(CabProfile.impulse(t, 8192)), 48000.0)
        assertFalse(r.freePoles)
    }
}
