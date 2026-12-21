package com.example.amped3controller.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class ToneMatchTest {
    private val grid = CabLab.GRID_HZ
    private val current = CabLab.curveDb(FitTestSupport.library().getValue("21:0:0"))

    /** RMS between 60 Hz and 12 kHz of two shapes' gains, level ignored: what a player would hear
     *  as the difference between the two EQ moves. */
    private fun shapeDistance(a: CabLab.Shape, b: CabLab.Shape) =
        CabLab.distanceDb(DoubleArray(grid.size) { a.gainDb(grid[it]) }, DoubleArray(grid.size) { b.gainDb(grid[it]) })

    private val wanted = CabLab.Shape(tiltDbPerOctave = -0.8, lowShelfHz = 150.0, lowShelfDb = 3.0,
        highShelfHz = 5000.0, highShelfDb = -4.0, peakHz = 800.0, peakDb = 2.5, peakOctaves = 1.0)

    @Test fun aSyntheticShapeIsRecoveredWithoutASource() {
        val reference = DoubleArray(grid.size) { current[it] + wanted.gainDb(grid[it]) + 11.0 }
        val got = ToneMatch.correction(current, CabLab.thirdOctave(reference))
        val d = shapeDistance(got, wanted)
        println("recovered %s, off by %.2f dB".format(got, d))
        assertTrue("shape off by $d dB", d < 0.5)
        assertEquals(1.0, got.scale, 0.0)
    }

    @Test fun aSourceSpectrumIsTakenOut() {
        val source = DoubleArray(grid.size) { -3.0 * Math.log(grid[it] / 100.0) / Math.log(2.0) }   // a DI that leans dark
        val reference = DoubleArray(grid.size) { source[it] + current[it] + wanted.gainDb(grid[it]) - 4.0 }
        val got = ToneMatch.correction(current, CabLab.thirdOctave(reference), CabLab.thirdOctave(source))
        assertTrue(shapeDistance(got, wanted) < 0.5)
    }

    @Test fun gainsAreClampedToTheLimits() {
        val huge = CabLab.Shape(highShelfHz = 3000.0, highShelfDb = -20.0, tiltDbPerOctave = 0.0)
        val reference = DoubleArray(grid.size) { current[it] + huge.gainDb(grid[it]) }
        val got = ToneMatch.correction(current, reference, maxDb = 6.0)
        for (g in listOf(got.lowShelfDb, got.highShelfDb, got.peakDb)) assertTrue(g in -6.0..6.0)
        assertTrue(got.tiltDbPerOctave in -6.0..6.0)
        assertTrue(got.lowShelfHz in 40.0..500.0 && got.highShelfHz in 1000.0..12000.0)
        assertTrue(got.peakHz in 60.0..10000.0 && got.peakOctaves in 0.2..3.0)
    }

    /** Noise through a cabinet has the cabinet's long-term spectrum. */
    @Test fun theLongTermSpectrumOfFilteredNoiseIsTheFilter() {
        val cab = CabProfile.impulse(FitTestSupport.library().getValue("21:0:0"), 4096)
        val random = Random(7)
        val noise = DoubleArray(48000 * 3) { random.nextGaussian() }
        val y = DoubleArray(noise.size)
        // FFT-free overlap would be faster; a direct convolution over 3 s is still well under a second
        for (i in noise.indices) {
            var s = 0.0
            val top = minOf(i, cab.size - 1)
            for (k in 0..top) s += cab[k] * noise[i - k]
            y[i] = s
        }
        val spectrum = ToneMatch.longTermSpectrumDb(Audio(48000.0, y))
        val d = CabLab.distanceDb(spectrum, CabLab.thirdOctave(current))
        println("long-term spectrum vs cabinet: %.2f dB".format(d))
        assertTrue("long-term spectrum off by $d dB", d < 1.0)
    }
}
