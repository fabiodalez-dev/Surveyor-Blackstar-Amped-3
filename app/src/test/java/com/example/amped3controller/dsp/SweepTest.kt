package com.example.amped3controller.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class SweepTest {
    private val rate = 48000

    @Test fun theSweepStaysInsideItsLevelAndFadesInAndOut() {
        val s = Sweep.exponential(rate, 2.0)
        assertEquals(2 * rate, s.size)
        assertTrue(s.all { abs(it) <= Sweep.LEVEL + 1e-6 })
        assertTrue(abs(s[0]) < 1e-6 && abs(s.last()) < 1e-3)
    }

    /** A cabinet measured through the sweep must come back as itself: same shape in the band a
     *  cabinet lives in, peak at the start, and the delay of the "room" removed. */
    @Test fun aKnownImpulseIsRecovered() {
        val cab = CabProfile.impulse(FitTestSupport.library().getValue("21:5:0"), 4800)
        val sweep = Sweep.exponential(rate, 2.0)
        val delay = 700
        val recorded = FloatArray(sweep.size + delay + cab.size)
        // direct convolution: slow but exact, and the test only does it once
        for (i in sweep.indices) {
            val x = sweep[i].toDouble()
            if (x == 0.0) continue
            for (k in cab.indices) recorded[i + delay + k] += (x * cab[k]).toFloat()
        }
        val noise = Random(1)
        for (i in recorded.indices) recorded[i] += (noise.nextGaussian() * 1e-5).toFloat()
        val ir = Sweep.deconvolve(recorded, sweep, rate, irLengthMs = 100)
        assertEquals(4800, ir.size)
        var peakAt = 0
        for (i in ir.indices) if (abs(ir[i]) > abs(ir[peakAt])) peakAt = i
        assertEquals(1.0, abs(ir[peakAt]), 1e-9)
        assertTrue("main peak at $peakAt, expected one millisecond in", abs(peakAt - 48) <= 1)
        val d = CabLab.distanceDb(CabLab.curveDb(ir, rate.toDouble()), CabLab.curveDb(cab, rate.toDouble()))
        println("sweep round trip: %.3f dB".format(d))
        assertTrue("recovered response differs by $d dB", d < 0.3)
    }
}
