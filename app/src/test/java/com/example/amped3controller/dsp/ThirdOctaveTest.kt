package com.example.amped3controller.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ThirdOctaveTest {
    private val grid = CabLab.GRID_HZ

    @Test fun levelDoesNotCount() {
        val a = DoubleArray(grid.size) { sin(it * 0.1) * 6 }
        assertEquals(0.0, CabLab.thirdOctaveErrorDb(a, DoubleArray(a.size) { a[it] + 7.5 }), 1e-9)
    }

    /** A notch a twelfth of an octave wide is barely audible; smoothing must shrink it, while a
     *  broad shelf keeps almost all of its error. */
    @Test fun narrowNotchesCountLessThanBroadShelves() {
        val flat = DoubleArray(grid.size)
        val notch = DoubleArray(grid.size) { if (Math.abs(Math.log(grid[it] / 2000.0) / Math.log(2.0)) < 1.0 / 24) -20.0 else 0.0 }
        val shelf = DoubleArray(grid.size) { if (grid[it] > 3000) -3.0 else 0.0 }
        assertTrue(CabLab.thirdOctaveErrorDb(notch, flat) < 0.5 * CabLab.distanceDb(notch, flat))
        assertTrue(CabLab.thirdOctaveErrorDb(shelf, flat) > 0.8 * CabLab.distanceDb(shelf, flat))
    }

    @Test fun smoothingAveragesPowerNotDecibels() {
        // alternating 0 and -inf (as -120) dB averages to about -3 dB in power, not -60
        val comb = DoubleArray(grid.size) { if (it % 2 == 0) 0.0 else -120.0 }
        val s = CabLab.thirdOctave(comb)
        assertEquals(-3.0, s[grid.size / 2], 0.5)
    }

    @Test fun qualityThresholds() {
        assertEquals(CabLab.Quality.EXCELLENT, CabLab.quality(0.5))
        assertEquals(CabLab.Quality.GOOD, CabLab.quality(1.0))
        assertEquals(CabLab.Quality.FAIR, CabLab.quality(1.6))
        assertEquals(CabLab.Quality.POOR, CabLab.quality(2.5))
        assertEquals(CabLab.Quality.POOR, CabLab.quality(Double.NaN))
    }

    @Test fun aSineRippleIsScoredLowerOnceSmoothed() {
        val ripple = DoubleArray(grid.size) { 3 * sin(2 * PI * it / 4.0) }
        assertTrue(CabLab.thirdOctaveErrorDb(ripple, DoubleArray(grid.size)) < CabLab.distanceDb(ripple, DoubleArray(grid.size)))
    }
}
