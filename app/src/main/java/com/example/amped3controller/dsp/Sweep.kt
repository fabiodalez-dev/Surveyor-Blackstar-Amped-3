package com.example.amped3controller.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Measuring a cabinet with an exponential sine sweep (Farina's method).
 *
 * An exponential sweep spends equal time per octave, so it carries enough low-end energy to rise
 * above room noise, and after deconvolution the harmonic distortion of the speaker lands at
 * negative time, ahead of the linear response, where cutting from the main peak drops it. That is
 * why it beats a click or noise for measuring a loud, slightly nonlinear guitar cabinet.
 */
object Sweep {
    /** Peak level of the generated sweep: 6 dB under full scale so a DAC or phone output stage
     *  never clips on the fades. */
    const val LEVEL = 0.5
    private const val PRE_ROLL_MS = 1.0

    /** An exponential sweep from [f1] to [f2] (capped below Nyquist), with raised-cosine fades so
     *  the start and stop do not click; the click would be a broadband impulse in the measurement. */
    fun exponential(rate: Int, seconds: Double, f1: Double = 20.0, f2: Double = 20000.0, fadeMs: Double = 20.0): FloatArray {
        require(rate > 0 && seconds > 0 && f1 > 0)
        val top = min(f2, rate * 0.48)
        require(top > f1)
        val n = (rate * seconds).toInt()
        val l = seconds / ln(top / f1)
        val fade = min((fadeMs / 1000 * rate).toInt(), n / 4)
        return FloatArray(n) { i ->
            val t = i.toDouble() / rate
            var x = LEVEL * sin(2 * PI * f1 * l * (exp(t / l) - 1))
            if (i < fade) x *= 0.5 * (1 - cos(PI * i / fade))
            if (i >= n - fade) x *= 0.5 * (1 - cos(PI * (n - 1 - i) / fade))
            x.toFloat()
        }
    }

    /**
     * The impulse response hidden in [recorded], the sweep as it came back through the cabinet.
     *
     * Farina's inverse filter is the time-reversed sweep with a 6 dB per octave envelope, which is
     * an analytic approximation of conj(X) / |X|^2. Here that inverse is computed from the sweep's
     * own spectrum instead, regularised 60 dB under its peak, so the fades, the band edges and
     * whatever f1 and f2 were used come out exact with no parameters to pass. The result starts
     * [PRE_ROLL_MS] before the main peak (distortion products sit earlier still and are cut), is
     * [irLengthMs] long and peaks at 1.
     */
    fun deconvolve(recorded: FloatArray, sweep: FloatArray, rate: Int, irLengthMs: Int = 200): DoubleArray {
        require(recorded.isNotEmpty() && sweep.isNotEmpty() && rate > 0)
        var n = 1
        while (n < recorded.size + sweep.size) n = n shl 1
        val yr = DoubleArray(n); val yi = DoubleArray(n)
        val xr = DoubleArray(n); val xi = DoubleArray(n)
        for (i in recorded.indices) yr[i] = recorded[i].toDouble()
        for (i in sweep.indices) xr[i] = sweep[i].toDouble()
        Fft.transform(yr, yi, false)
        Fft.transform(xr, xi, false)
        var peak = 0.0
        for (k in 0 until n) peak = max(peak, xr[k] * xr[k] + xi[k] * xi[k])
        val eps = peak * 1e-6
        for (k in 0 until n) {
            // Y conj(X) / (|X|^2 + eps)
            val d = xr[k] * xr[k] + xi[k] * xi[k] + eps
            val re = (yr[k] * xr[k] + yi[k] * xi[k]) / d
            val im = (yi[k] * xr[k] - yr[k] * xi[k]) / d
            yr[k] = re; yi[k] = im
        }
        Fft.transform(yr, yi, true)
        // the causal part of the system lives in the first half; the second half is negative time
        var at = 0; var best = 0.0
        for (i in 0 until n / 2) if (abs(yr[i]) > best) { best = abs(yr[i]); at = i }
        if (best <= 0.0) return DoubleArray(0)
        val start = max(at - (PRE_ROLL_MS / 1000 * rate).toInt(), 0)
        val length = (irLengthMs / 1000.0 * rate).toInt().coerceIn(1, n - start)
        return DoubleArray(length) { yr[start + it] / best }
    }
}
