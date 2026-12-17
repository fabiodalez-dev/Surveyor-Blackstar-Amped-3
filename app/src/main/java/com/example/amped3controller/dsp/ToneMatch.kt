package com.example.amped3controller.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Matching the tone of a recording.
 *
 * A song's guitar is the whole chain, not a cabinet, and a 16-section bank cannot copy it bin for
 * bin anyway. What carries across is the broad balance a player would set with an EQ: a lean, a
 * low and a high shelf, one mid bump or dip. So the match is a [CabLab.Shape] on top of the
 * current cabinet, fitted to the difference of long-term spectra, and it goes through the same
 * shaping, fitting and safety path as a hand-made shape.
 */
object ToneMatch {
    /**
     * Long-term average spectrum of [audio] on [CabLab.GRID_HZ], in dB: Welch's method (Hann
     * frames, half overlap, power averaged) and then third-octave smoothing. Averaging over the
     * whole recording is what makes it describe the tone rather than the notes.
     */
    fun longTermSpectrumDb(audio: Audio): DoubleArray {
        val x = audio.samples
        var n = 256
        while (n < 8192 && n * 2 <= max(x.size, 256)) n = n shl 1
        val window = DoubleArray(n) { 0.5 * (1 - cos(2 * PI * it / n)) }
        val power = DoubleArray(n / 2 + 1)
        val hop = n / 2
        var frames = 0
        var at = 0
        val re = DoubleArray(n); val im = DoubleArray(n)
        do {
            for (i in 0 until n) { re[i] = (if (at + i < x.size) x[at + i] else 0.0) * window[i]; im[i] = 0.0 }
            Fft.transform(re, im, false)
            for (k in power.indices) power[k] += re[k] * re[k] + im[k] * im[k]
            frames++
            at += hop
        } while (at + n <= x.size)
        val curve = DoubleArray(CabLab.GRID_HZ.size) { i ->
            val pos = CabLab.GRID_HZ[i] * n / audio.rate
            val k = pos.toInt()
            val p = when {
                k >= power.size - 1 -> 0.0
                else -> power[k] + (power[k + 1] - power[k]) * (pos - k)
            }
            10 * log10(max(p / frames, 1e-24))
        }
        return CabLab.thirdOctave(curve)
    }

    /**
     * The shape that, added to [currentCurveDb] (the cabinet now loaded, on [CabLab.GRID_HZ]),
     * brings it closest to the reference.
     *
     * With [sourceSpectrumDb], the spectrum of the dry signal that fed the reference (a DI, or a
     * recording made without the cabinet), the cabinet the reference implies is reference minus
     * source, and the shape closes the gap between that and the current one. Without it the
     * reference is taken as the whole chain and only its relative shape is matched against the
     * current cabinet. Level is removed in both cases: loudness is the level control's job.
     *
     * The fit is least squares between 60 Hz and 12 kHz, linear in the four gains for a given set
     * of corner frequencies and width, with those searched on a coarse grid. Gains are clamped to
     * [maxDb] and to the ranges Recipe accepts; [CabLab.Shape.scale] stays 1.
     */
    fun correction(
        currentCurveDb: DoubleArray, referenceSpectrumDb: DoubleArray,
        sourceSpectrumDb: DoubleArray? = null, maxDb: Double = 8.0
    ): CabLab.Shape {
        val grid = CabLab.GRID_HZ
        require(currentCurveDb.size == grid.size && referenceSpectrumDb.size == grid.size)
        require(sourceSpectrumDb == null || sourceSpectrumDb.size == grid.size)
        val current = CabLab.thirdOctave(currentCurveDb)
        val wanted = DoubleArray(grid.size) { i ->
            referenceSpectrumDb[i] - (sourceSpectrumDb?.get(i) ?: 0.0) - current[i]
        }
        val idx = grid.indices.filter { grid[it] in 60.0..12000.0 }
        val m = idx.size
        val octaves = DoubleArray(m) { ln(grid[idx[it]] / 1000.0) / ln(2.0) }
        val y = DoubleArray(m) { wanted[idx[it]] }
        val gainLimit = min(maxDb, 12.0)

        fun logSteps(from: Double, to: Double, count: Int) = DoubleArray(count) { exp(ln(from) + (ln(to) - ln(from)) * it / (count - 1.0)) }
        val lows = logSteps(40.0, 500.0, 9)
        val highs = logSteps(1000.0, 12000.0, 9)
        val peaks = logSteps(60.0, 10000.0, 26)
        val widths = doubleArrayOf(0.3, 0.5, 0.8, 1.2, 1.8, 2.5)

        // columns: level (dropped afterwards), tilt, low shelf, high shelf, peak
        val p = 5
        var best = Double.MAX_VALUE
        var bestShape = CabLab.Shape()
        val cols = Array(p) { DoubleArray(m) }
        for (i in 0 until m) { cols[0][i] = 1.0; cols[1][i] = octaves[i] }
        for (lo in lows) {
            for (i in 0 until m) { val r = grid[idx[i]] / lo; cols[2][i] = 1 / (1 + r * r) }
            for (hi in highs) {
                for (i in 0 until m) { val r = hi / grid[idx[i]]; cols[3][i] = 1 / (1 + r * r) }
                for (pk in peaks) for (w in widths) {
                    val sigma = max(w, 0.1) / 2.355
                    for (i in 0 until m) { val x = ln(grid[idx[i]] / pk) / ln(2.0); cols[4][i] = exp(-x * x / (2 * sigma * sigma)) }
                    val g = solve(cols, y, m) ?: continue
                    val tilt = g[1].coerceIn(-6.0, 6.0)
                    val low = g[2].coerceIn(-gainLimit, gainLimit)
                    val high = g[3].coerceIn(-gainLimit, gainLimit)
                    val peak = g[4].coerceIn(-gainLimit, gainLimit)
                    // score the clamped gains, with the level re-fitted, so clamping is not free
                    var mean = 0.0
                    for (i in 0 until m) mean += y[i] - (tilt * cols[1][i] + low * cols[2][i] + high * cols[3][i] + peak * cols[4][i])
                    mean /= m
                    var err = 0.0
                    for (i in 0 until m) {
                        val d = y[i] - mean - (tilt * cols[1][i] + low * cols[2][i] + high * cols[3][i] + peak * cols[4][i])
                        err += d * d
                    }
                    // a little cost per dB of boost or cut: between equal fits, the gentler one
                    err += RIDGE * m * (tilt * tilt + low * low + high * high + peak * peak)
                    if (err < best) {
                        best = err
                        bestShape = CabLab.Shape(
                            tiltDbPerOctave = tilt, lowShelfHz = lo, lowShelfDb = low,
                            highShelfHz = hi, highShelfDb = high, peakHz = pk, peakDb = peak, peakOctaves = w
                        )
                    }
                }
            }
        }
        return bestShape
    }

    private const val RIDGE = 1e-3

    /** Ridge-regularised normal equations for five columns; the level column is not penalised. */
    private fun solve(cols: Array<DoubleArray>, y: DoubleArray, m: Int): DoubleArray? {
        val p = cols.size
        val a = Array(p) { i -> DoubleArray(p) { j -> var s = 0.0; for (k in 0 until m) s += cols[i][k] * cols[j][k]; s } }
        val b = DoubleArray(p) { i -> var s = 0.0; for (k in 0 until m) s += cols[i][k] * y[k]; s }
        for (i in 1 until p) a[i][i] += RIDGE * m
        // Gaussian elimination with partial pivoting
        for (c in 0 until p) {
            var piv = c
            for (r in c + 1 until p) if (abs(a[r][c]) > abs(a[piv][c])) piv = r
            if (abs(a[piv][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[piv]; a[piv] = t
            val tb = b[c]; b[c] = b[piv]; b[piv] = tb
            for (r in c + 1 until p) {
                val f = a[r][c] / a[c][c]
                for (k in c until p) a[r][k] -= f * a[c][k]
                b[r] -= f * b[c]
            }
        }
        val x = DoubleArray(p)
        for (r in p - 1 downTo 0) {
            var s = b[r]
            for (k in r + 1 until p) s -= a[r][k] * x[k]
            x[r] = s / a[r][r]
        }
        return x
    }
}
