package com.example.amped3controller

import com.example.amped3controller.dsp.CabLab
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The whole CabRig as one curve: cabinet, the four EQ bands and the two cut filters.
 *
 * The band gains are calibrated (see [AmpedProtocol.eqDb]); their centre frequencies and the cut
 * filters' slopes are not, so the shapes here are nominal: shelves at 100 Hz and 6 kHz, peaks at
 * 500 Hz and 2 kHz one octave wide, cuts as 12 dB/octave filters at the frequency the knob shows.
 * Good for seeing what a move does, not for measuring it.
 */
object ChainCurve {
    fun eqDb(hz: Double, cab: List<Int>): Double {
        if (cab.getOrNull(74) == 1) return 0.0
        val low = AmpedProtocol.eqDb(cab[70]); val lowMid = AmpedProtocol.eqDb(cab[73])
        val highMid = AmpedProtocol.eqDb(cab[77]); val high = AmpedProtocol.eqDb(cab[81])
        fun peak(f: Double, g: Double): Double { val x = ln(hz / f) / ln(2.0); return g * kotlin.math.exp(-x * x / (2 * 0.42 * 0.42)) }
        return low / (1 + (hz / 100.0) * (hz / 100.0)) + high / (1 + (6000.0 / hz) * (6000.0 / hz)) + peak(500.0, lowMid) + peak(2000.0, highMid)
    }

    fun cutsDb(hz: Double, cab: List<Int>): Double {
        var g = 0.0
        if (cab.getOrNull(AmpedProtocol.CAB_LOW_CUT_ON) == 1) {
            val fc = 20.0 * Math.pow(400.0 / 20.0, cab[AmpedProtocol.CAB_LOW_CUT_FREQ] / 255.0)
            val r = hz / fc; g += 20 * log10(r * r / sqrt(1 + r * r * r * r))
        }
        if (cab.getOrNull(AmpedProtocol.CAB_HIGH_CUT_ON) == 1) {
            val fc = 2000.0 * Math.pow(20000.0 / 2000.0, cab[AmpedProtocol.CAB_HIGH_CUT_FREQ] / 255.0)
            val r = hz / fc; g += 20 * log10(1 / sqrt(1 + r * r * r * r))
        }
        return g
    }

    /** [cabinet] in dB on [CabLab.GRID_HZ], plus the EQ and cuts read from the live CabRig values. */
    fun total(cabinet: DoubleArray, cab: List<Int>): DoubleArray =
        if (cab.size < 84 || cab.any { it < 0 }) cabinet
        else DoubleArray(cabinet.size) { i -> val hz = CabLab.GRID_HZ[i]; cabinet[i] + eqDb(hz, cab) + cutsDb(hz, cab) }
}
