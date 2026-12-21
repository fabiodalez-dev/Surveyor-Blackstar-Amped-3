package com.example.amped3controller.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One channel of an impulse response, the rate it was recorded at, and how many channels the
 *  file had, so the app can say it took the first one rather than quietly discarding the rest. */
class Audio(val rate: Double, val samples: DoubleArray, val channels: Int = 1)

/** Minimal WAV reader: PCM 8/16/24/32 bit integer and 32/64 bit float, plain or
 *  WAVE_FORMAT_EXTENSIBLE (which most DAWs write for 24 bit and for anything over two channels). */
object Wav {
    /** Which channel of a multi-channel file to take; [MIX] averages them all. */
    const val MIX = -1
    private const val EXTENSIBLE = 0xfffe

    fun decode(bytes: ByteArray, channel: Int = 0): Audio? {
        if (bytes.size < 44 || str(bytes, 0, 4) != "RIFF" || str(bytes, 8, 4) != "WAVE") return null
        var at = 12
        var format = 0; var channels = 0; var rate = 0; var bits = 0
        var dataAt = -1; var dataLen = 0
        while (at + 8 <= bytes.size) {
            val id = str(bytes, at, 4)
            val size = le32(bytes, at + 4)
            if (size < 0 || at + 8 + size > bytes.size && id != "data") return null
            when (id) {
                "fmt " -> {
                    if (size < 16) return null
                    format = le16(bytes, at + 8); channels = le16(bytes, at + 10)
                    rate = le32(bytes, at + 12); bits = le16(bytes, at + 22)
                    // the real format sits in the first two bytes of the sub-format GUID
                    if (format == EXTENSIBLE) format = if (size >= 40) le16(bytes, at + 8 + 24) else 0
                }
                "data" -> { dataAt = at + 8; dataLen = min(size, bytes.size - dataAt) }
            }
            at += 8 + size + (size and 1)
            if (dataAt >= 0) break
        }
        if (dataAt < 0 || channels < 1 || rate < 8000 || rate > 384000) return null
        val step = bits / 8
        if (step < 1 || (format != 1 && format != 3) || (format == 3 && bits != 32 && bits != 64)) return null
        val frames = dataLen / (step * channels)
        if (frames < 8) return null
        if (channel != MIX && channel !in 0 until channels) return null
        fun sample(p: Int): Double? = when {
            format == 3 && bits == 64 -> Double.fromBits((le32(bytes, p).toLong() and 0xffffffffL) or (le32(bytes, p + 4).toLong() shl 32))
            format == 3 -> Float.fromBits(le32(bytes, p)).toDouble()
            bits == 8 -> ((bytes[p].toInt() and 255) - 128) / 128.0
            bits == 16 -> le16signed(bytes, p) / 32768.0
            bits == 24 -> (((bytes[p].toInt() and 255) or ((bytes[p + 1].toInt() and 255) shl 8) or
                (bytes[p + 2].toInt() shl 16)) shl 8 shr 8) / 8388608.0
            bits == 32 -> le32(bytes, p) / 2147483648.0
            else -> null
        }
        val out = DoubleArray(frames)
        for (i in 0 until frames) {
            val frame = dataAt + i * step * channels
            if (channel == MIX) {
                var sum = 0.0
                for (c in 0 until channels) sum += sample(frame + c * step) ?: return null
                out[i] = sum / channels
            } else out[i] = sample(frame + channel * step) ?: return null
            if (!out[i].isFinite()) return null
        }
        return Audio(rate.toDouble(), out, channels)
    }
    private fun str(b: ByteArray, at: Int, n: Int) = String(b, at, n, Charsets.US_ASCII)
    private fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8)
    private fun le16signed(b: ByteArray, at: Int) = le16(b, at).toShort().toInt()
    private fun le32(b: ByteArray, at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8) or
        ((b[at + 2].toInt() and 255) shl 16) or ((b[at + 3].toInt() and 255) shl 24)
}

/** In-place iterative radix-2 FFT. */
object Fft {
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        require(n and (n - 1) == 0) { "length must be a power of two" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = (if (inverse) 2 * PI else -2 * PI) / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]; val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val vi = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) for (i in 0 until n) { re[i] /= n; im[i] /= n }
    }
}

/**
 * Fitting an impulse response onto a factory pole bank.
 *
 * Only the numerators move: the sixteen denominators are copied bit for bit from the template, so
 * a fitted profile has exactly the poles of a profile Blackstar ships and its stability is not a
 * property we have to argue about. That leaves 33 real unknowns, one direct term and two per
 * section, and the response is linear in them, which is why a drawn curve and an imported WAV are
 * the same problem.
 *
 * The response model is unverified against a measured sweep, so a fit is an approximation under a
 * hypothesis. Everything it produces still has to pass SafetyCheck before it can reach the pedal.
 */
object Fit {
    const val UNKNOWNS = 33
    private const val GRID = 1024
    private const val PRIOR_ROWS = 64
    private const val LOW_HZ = 5.0
    private const val HIGH_HZ = 20000.0

    class Result(
        val values: FloatArray,
        val verdict: SafetyCheck.Verdict,
        val errorDb: Double,
        val ridge: Double,
        val attenuatedDb: Double,
        /** True when the poles were moved by [fitFreePoles]: the pole bank is no longer a factory
         *  one, so the result must be verified without a template. */
        val freePoles: Boolean = false
    )

    /** The longest impulse sixteen sections can be asked to represent. */
    const val MAX_MS = 170

    /** Trims silence, limits the length to what sixteen sections can represent, and fades the end.
     *  [lengthMs] can shorten that further, to drop a room tail the file carries. */
    fun prepare(audio: Audio, lengthMs: Int = MAX_MS): DoubleArray {
        val h = audio.samples
        var peak = 0.0
        for (x in h) peak = max(peak, abs(x))
        if (peak <= 0.0) return DoubleArray(0)
        val threshold = peak * 1e-3
        var start = 0
        while (start < h.size && abs(h[start]) < threshold) start++
        val maxLength = (lengthMs.coerceIn(10, MAX_MS) / 1000.0 * audio.rate).toInt()
        val n = min(h.size - start, maxLength)
        if (n < 8) return DoubleArray(0)
        val out = DoubleArray(n) { h[start + it] }
        val fade = n / 10
        for (i in 0 until fade) {
            val w = 0.5 * (1 + cos(PI * i / fade))
            out[n - fade + i] *= w
        }
        return out
    }

    /**
     * Same magnitude, no bulk delay and no non-minimum-phase reflections. A sixteen-section IIR
     * cannot represent those, and left in they drag the complex fit away from the magnitude.
     */
    fun minimumPhase(h: DoubleArray): DoubleArray {
        var n = 32768
        while (n < 4 * h.size) n = n shl 1
        val re = DoubleArray(n); val im = DoubleArray(n)
        h.copyInto(re)
        Fft.transform(re, im, false)
        var peak = 0.0
        for (i in 0 until n) peak = max(peak, sqrt(re[i] * re[i] + im[i] * im[i]))
        val floor = max(peak * 1e-5, 1e-12)
        for (i in 0 until n) { re[i] = ln(max(sqrt(re[i] * re[i] + im[i] * im[i]), floor)); im[i] = 0.0 }
        Fft.transform(re, im, true)                       // real cepstrum
        for (i in 1 until n / 2) { re[i] *= 2; im[i] *= 2 }
        for (i in n / 2 + 1 until n) { re[i] = 0.0; im[i] = 0.0 }
        Fft.transform(re, im, false)
        for (i in 0 until n) {                             // exp of the folded cepstrum
            val m = exp(re[i]); val p = im[i]
            re[i] = m * cos(p); im[i] = m * sin(p)
        }
        Fft.transform(re, im, true)
        return DoubleArray(h.size) { re[it] }
    }

    /**
     * Solves the weighted least squares with a ridge term, escalating the ridge while the result
     * is rejected. Returns the best candidate it managed, passed or not, so the caller can show why.
     */
    fun fit(template: FloatArray, ir: DoubleArray, rateIn: Double): Result {
        require(template.size == CabProfile.VALUES)
        val t = target(ir, rateIn)
        if (t.peak <= 0.0) return Result(template.copyOf(), SafetyCheck.verify(template), Double.NaN, 0.0, 0.0)
        return escalate(template, t, rateIn)
    }

    /** The target response on the fit grid, with the weights that make the error relative. */
    private class Target(val frequencies: DoubleArray, val re: DoubleArray, val im: DoubleArray, val weights: DoubleArray, val peak: Double)

    private fun target(ir: DoubleArray, rateIn: Double): Target {
        val frequencies = DoubleArray(GRID) {
            exp(ln(LOW_HZ) + (ln(HIGH_HZ) - ln(LOW_HZ)) * it / (GRID - 1.0))
        }
        // Target spectrum taken straight at the file's own rate: the sample rate only enters this
        // exponent, so a 44.1 kHz impulse response needs no resampling.
        val targetRe = DoubleArray(GRID); val targetIm = DoubleArray(GRID)
        for (k in 0 until GRID) {
            if (frequencies[k] > rateIn / 2) continue
            val w = -2 * PI * frequencies[k] / rateIn
            val cr = cos(w); val ci = sin(w)
            var zr = 1.0; var zi = 0.0; var sr = 0.0; var si = 0.0
            for (x in ir) {
                sr += x * zr; si += x * zi
                val nr = zr * cr - zi * ci; zi = zr * ci + zi * cr; zr = nr
            }
            targetRe[k] = sr; targetIm[k] = si
        }
        var targetPeak = 0.0
        for (k in 0 until GRID) targetPeak = max(targetPeak, sqrt(targetRe[k] * targetRe[k] + targetIm[k] * targetIm[k]))
        val floor = targetPeak * 0.0631            // 24 dB below the peak
        val weights = DoubleArray(GRID) { k ->
            1.0 / max(sqrt(targetRe[k] * targetRe[k] + targetIm[k] * targetIm[k]), floor)
        }
        var maxWeight = 0.0
        for (w in weights) maxWeight = max(maxWeight, w)
        if (maxWeight > 0 && maxWeight.isFinite()) for (k in 0 until GRID) weights[k] /= maxWeight
        return Target(frequencies, targetRe, targetIm, weights, targetPeak)
    }

    private fun escalate(template: FloatArray, t: Target, rateIn: Double): Result {
        var ridge = 1e-8
        var best: Result? = null
        repeat(5) {
            val values = solve(template, t.frequencies, t.re, t.im, t.weights, rateIn, ridge)
            val result = finish(values, template, t, rateIn, ridge)
            if (best == null || (!best.verdict.passed && result.verdict.passed)) best = result
            if (result.verdict.passed) return result
            ridge *= 100
        }
        return best!!
    }

    /** Normalises, quantises, checks, pulls the level down if the peak is too hot, and scores. */
    private fun finish(values: DoubleArray, template: FloatArray?, t: Target, rateIn: Double, ridge: Double, free: Boolean = false): Result {
        val normalised = normalise(values)
        var candidate = CabProfile.quantise(normalised)
        var attenuated = 0.0
        var verdict = SafetyCheck.verify(candidate, template)
        val metrics = verdict.metrics
        if (metrics != null && metrics.peakDb > SafetyCheck.PEAK_DB_MAX) {
            // pull the whole thing down rather than reshape it: quieter is the safe direction
            val scale = Math.pow(10.0, -(metrics.peakDb - SafetyCheck.PEAK_DB_MAX + 0.3) / 20)
            attenuated = 20 * log10(scale)
            val quieter = DoubleArray(CabProfile.VALUES) { i ->
                if (i % 4 == 3 || i % 4 == 0 && i != 0) normalised[i] else normalised[i] * scale
            }
            for (s in 0 until CabProfile.SECTIONS) {
                quieter[3 + 4 * s] = normalised[3 + 4 * s]; quieter[4 + 4 * s] = normalised[4 + 4 * s]
            }
            candidate = CabProfile.quantise(quieter)
            verdict = SafetyCheck.verify(candidate, template)
        }
        val error = shapeErrorDb(candidate, t.frequencies, t.re, t.im, rateIn)
        return Result(candidate, verdict, error, ridge, attenuated, free)
    }

    // --- free poles --------------------------------------------------------------------------

    /**
     * Pole radius ceiling for [fitFreePoles]. A pole at this radius decays 60 dB in
     * ln(1000) / -ln(0.9976) = 2875 samples, 60 ms at 48 kHz, just inside the 62 ms ring limit of
     * SafetyCheck; factory banks go further (0.99996) only for the few-hertz poles that shape the
     * low roll-off, which a fit has no reason to recreate.
     */
    const val FREE_RADIUS_MAX = 0.9976
    private const val FREE_RADIUS_MIN = 0.4
    private const val FREE_LOW_HZ = 25.0          // keeps 1+a1+a2 above 4e-6, far over the DC margin
    /** 1-a1+a2 = 1+2r cos(theta)+r^2 has its minimum over r at 1-cos^2(theta), which is 0.565 at
     *  17.5 kHz: safely over SafetyCheck.POLE_NYQUIST_MARGIN_MIN (0.5) for every radius. */
    private const val FREE_HIGH_HZ = 17500.0
    private const val FREE_POINTS = 300

    /**
     * A higher fidelity fit that also moves the poles of every complex-pole section, by radius and
     * angle, starting from [template]'s bank. Sixteen fixed resonances are the main reason a
     * converted cabinet misses (2.1 dB median error over a real IR library against 1.6 dB with the
     * poles freed, research/ir_fit_experiment.py), so letting them slide to where the target's
     * resonances are is where the remaining accuracy is.
     *
     * The search is variable projection: for a given pole bank the numerators are linear, so they
     * are solved exactly (magnitude-only, with the phase iterated from the model) and only the 2n
     * pole parameters go to a Levenberg-Marquardt loop with a finite-difference Jacobian. The poles
     * live in log(1-r) and log(theta), so they stay inside [FREE_RADIUS_MAX] and the angle band by
     * construction, and the stability margins follow from those bounds.
     *
     * The poles no longer match a factory profile, so the result is verified without a template
     * and is returned only if it passes and beats the ordinary [fit]; otherwise that fit is
     * returned unchanged, which makes this a strict improvement over calling [fit].
     */
    fun fitFreePoles(template: FloatArray, ir: DoubleArray, rate: Double, iterations: Int = 20): Result {
        val base = fit(template, ir, rate)
        if (!base.errorDb.isFinite()) return base
        val free = runCatching { freePoles(base.values, ir, rate, iterations) }.getOrNull() ?: return base
        return if (free.verdict.passed && (!base.verdict.passed || free.errorDb < base.errorDb)) free else base
    }

    private fun freePoles(start: FloatArray, ir: DoubleArray, rate: Double, iterations: Int): Result? {
        val top = min(18000.0, rate / 2 * 0.95)
        val fo = DoubleArray(FREE_POINTS) { exp(ln(30.0) + (ln(top) - ln(30.0)) * it / (FREE_POINTS - 1.0)) }
        val tl = DoubleArray(FREE_POINTS) { k ->
            val w = -2 * PI * fo[k] / rate
            val cr = cos(w); val ci = sin(w)
            var zr = 1.0; var zi = 0.0; var sr = 0.0; var si = 0.0
            for (x in ir) { sr += x * zr; si += x * zi; val nr = zr * cr - zi * ci; zi = zr * ci + zi * cr; zr = nr }
            CabProfile.db(sqrt(sr * sr + si * si))
        }
        val tMax = tl.max()
        for (k in tl.indices) tl[k] = max(tl[k], tMax - 50)
        val weight = DoubleArray(FREE_POINTS) { if (fo[it] < 60 || fo[it] > 12000) 0.5 else 1.0 }
        // keep the model quiet at DC and at the top of the band, where the target says nothing
        val quietHz = doubleArrayOf(0.0, 5.0, 10.0, 20000.0, 22000.0, 24000.0)
        val quietWeight = 40 / Math.pow(10.0, tMax / 20)

        val sections = (0 until CabProfile.SECTIONS).filter {
            val a1 = start[3 + 4 * it].toDouble(); val a2 = start[4 + 4 * it].toDouble()
            a1 * a1 - 4 * a2 < 0
        }
        val n = sections.size
        if (n == 0) return null
        val lo = DoubleArray(2 * n) { if (it < n) ln(1 - FREE_RADIUS_MAX) else ln(2 * PI * FREE_LOW_HZ / CabProfile.SAMPLE_RATE) }
        val hi = DoubleArray(2 * n) { if (it < n) ln(1 - FREE_RADIUS_MIN) else ln(2 * PI * FREE_HIGH_HZ / CabProfile.SAMPLE_RATE) }
        val q0 = DoubleArray(2 * n) { i ->
            val s = sections[i % n]
            val a1 = start[3 + 4 * s].toDouble(); val a2 = start[4 + 4 * s].toDouble()
            val r = sqrt(a2)
            val q = if (i < n) ln(1 - r) else ln(kotlin.math.acos((-a1 / 2 / r).coerceIn(-1.0, 1.0)))
            q.coerceIn(lo[i] + 1e-6, hi[i] - 1e-6)
        }
        val base = DoubleArray(CabProfile.VALUES) { start[it].toDouble() }

        fun unpack(q: DoubleArray): DoubleArray {
            val u = base.copyOf()
            for (i in 0 until n) {
                val r = 1 - exp(q[i]); val th = exp(q[n + i])
                u[3 + 4 * sections[i]] = -2 * r * cos(th); u[4 + 4 * sections[i]] = r * r
            }
            return u
        }

        /** Numerators for the pole bank in [u], fitted to the target magnitude; returns the
         *  completed values and the model's magnitude in dB at the grid. */
        fun project(u: DoubleArray): Pair<DoubleArray, DoubleArray> {
            val a = Array(FREE_POINTS) { k -> basis(u, fo[k]) }
            val q = Array(quietHz.size) { k -> basis(u, quietHz[k]) }
            var x = DoubleArray(UNKNOWNS) { c -> if (c == 0) u[0] else u[if (c % 2 == 1) 1 + 4 * (c / 2) else 2 + 4 * (c / 2 - 1)] }
            val g = Array(UNKNOWNS) { DoubleArray(UNKNOWNS) }; val rhs = DoubleArray(UNKNOWNS)
            val row = DoubleArray(UNKNOWNS)
            fun accumulate(b: Double) {
                for (i in 0 until UNKNOWNS) {
                    val ri = row[i]
                    if (ri == 0.0) continue
                    rhs[i] += ri * b
                    val gi = g[i]
                    for (j in i until UNKNOWNS) gi[j] += ri * row[j]
                }
            }
            repeat(3) {
                for (i in 0 until UNKNOWNS) { g[i].fill(0.0); rhs[i] = 0.0 }
                for (k in 0 until FREE_POINTS) {
                    // relative error: the row is the basis over |target|, the right-hand side a
                    // unit phasor carrying the model's own phase
                    val m = Math.pow(10.0, tl[k] / 20)
                    val ak = a[k]
                    var yr = 0.0; var yi = 0.0
                    for (c in 0 until UNKNOWNS) { yr += ak[c] * x[c]; yi += ak[UNKNOWNS + c] * x[c] }
                    val mag = sqrt(yr * yr + yi * yi)
                    val pr = if (mag > 0) yr / mag else 1.0; val pi = if (mag > 0) yi / mag else 0.0
                    for (c in 0 until UNKNOWNS) row[c] = ak[c] / m
                    accumulate(pr)
                    for (c in 0 until UNKNOWNS) row[c] = ak[UNKNOWNS + c] / m
                    accumulate(pi)
                }
                for (qk in q) {
                    for (c in 0 until UNKNOWNS) row[c] = qk[c] * quietWeight
                    accumulate(0.0)
                    for (c in 0 until UNKNOWNS) row[c] = qk[UNKNOWNS + c] * quietWeight
                    accumulate(0.0)
                }
                for (i in 0 until UNKNOWNS) for (j in 0 until i) g[i][j] = g[j][i]
                // equilibrated columns and a small ridge, as in solve()
                val scale = DoubleArray(UNKNOWNS) { if (g[it][it] > 0) sqrt(g[it][it]) else 1.0 }
                val gs = Array(UNKNOWNS) { i -> DoubleArray(UNKNOWNS) { j -> g[i][j] / (scale[i] * scale[j]) + if (i == j) 1e-6 else 0.0 } }
                val sol = cholesky(gs, DoubleArray(UNKNOWNS) { rhs[it] / scale[it] }) ?: return@repeat
                x = DoubleArray(UNKNOWNS) { sol[it] / scale[it] }
            }
            val out = u.copyOf()
            out[0] = x[0]
            for (s in 0 until CabProfile.SECTIONS) { out[1 + 4 * s] = x[1 + 2 * s]; out[2 + 4 * s] = x[2 + 2 * s] }
            val db = DoubleArray(FREE_POINTS) { k ->
                var yr = 0.0; var yi = 0.0
                for (c in 0 until UNKNOWNS) { yr += a[k][c] * x[c]; yi += a[k][UNKNOWNS + c] * x[c] }
                CabProfile.db(sqrt(yr * yr + yi * yi))
            }
            return out to db
        }

        fun residual(q: DoubleArray): DoubleArray {
            val (_, db) = project(unpack(q))
            return DoubleArray(FREE_POINTS) { weight[it] * (db[it] - tl[it]) }
        }
        fun cost(r: DoubleArray) = r.sumOf { it * it }

        // Levenberg-Marquardt, projected onto the box
        var q = q0
        var r = residual(q)
        var c = cost(r)
        var lambda = 1e-2
        val p = 2 * n
        for (iteration in 0 until iterations) {
            val jac = Array(p) { DoubleArray(FREE_POINTS) }
            for (j in 0 until p) {
                val h = if (q[j] + 1e-4 <= hi[j]) 1e-4 else -1e-4
                val qj = q.copyOf(); qj[j] += h
                val rj = residual(qj)
                for (k in 0 until FREE_POINTS) jac[j][k] = (rj[k] - r[k]) / h
            }
            val jtj = Array(p) { i -> DoubleArray(p) { j -> var s = 0.0; for (k in 0 until FREE_POINTS) s += jac[i][k] * jac[j][k]; s } }
            val jtr = DoubleArray(p) { i -> var s = 0.0; for (k in 0 until FREE_POINTS) s += jac[i][k] * r[k]; -s }
            var improved = false
            for (attempt in 0 until 6) {
                val m = Array(p) { i -> DoubleArray(p) { j -> jtj[i][j] + if (i == j) lambda * jtj[i][i] + 1e-9 else 0.0 } }
                val step = cholesky(m, jtr)
                if (step == null) { lambda *= 4; continue }
                val qn = DoubleArray(p) { (q[it] + step[it]).coerceIn(lo[it], hi[it]) }
                val rn = residual(qn)
                val cn = cost(rn)
                if (cn < c) {
                    improved = c - cn > 1e-6 * c
                    q = qn; r = rn; c = cn; lambda = max(lambda / 3, 1e-7)
                    break
                }
                lambda *= 4
            }
            if (!improved) break
        }

        val (fitted, _) = project(unpack(q))
        val poles = CabProfile.quantise(fitted)
        val t = target(ir, rate)
        if (t.peak <= 0.0) return null
        // two numerator solutions on the new bank: the magnitude fit the search used, and the
        // complex least squares the ordinary fit uses; keep whichever passes with less error
        val candidates = listOf(
            finish(fitted, null, t, rate, 0.0, free = true),
            escalate(poles, t, rate).let { Result(it.values, SafetyCheck.verify(it.values), it.errorDb, it.ridge, it.attenuatedDb, true) }
        )
        return candidates.filter { it.verdict.passed && it.errorDb.isFinite() }.minByOrNull { it.errorDb }
            ?: candidates.first()
    }

    /** Real parts then imaginary parts of the 33 basis functions at [hz] for the poles in [u]. */
    private fun basis(u: DoubleArray, hz: Double): DoubleArray {
        val omega = 2 * PI * hz / CabProfile.SAMPLE_RATE
        val zr = cos(-omega); val zi = sin(-omega)
        val z2r = zr * zr - zi * zi; val z2i = 2 * zr * zi
        val out = DoubleArray(2 * UNKNOWNS)
        out[0] = 1.0
        for (s in 0 until CabProfile.SECTIONS) {
            val a1 = u[3 + 4 * s]; val a2 = u[4 + 4 * s]
            val dr = 1 + a1 * zr + a2 * z2r; val di = a1 * zi + a2 * z2i
            val den = dr * dr + di * di
            val invR = dr / den; val invI = -di / den
            out[1 + 2 * s] = invR; out[UNKNOWNS + 1 + 2 * s] = invI
            out[2 + 2 * s] = zr * invR - zi * invI; out[UNKNOWNS + 2 + 2 * s] = zr * invI + zi * invR
        }
        return out
    }

    /** Solves a symmetric positive definite system; null if it is not positive definite. */
    private fun cholesky(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val l = Array(n) { DoubleArray(n) }
        for (i in 0 until n) for (j in 0..i) {
            var s = a[i][j]
            for (k in 0 until j) s -= l[i][k] * l[j][k]
            if (i == j) { if (s <= 0 || !s.isFinite()) return null; l[i][i] = sqrt(s) } else l[i][j] = s / l[j][j]
        }
        val y = DoubleArray(n)
        for (i in 0 until n) { var s = b[i]; for (k in 0 until i) s -= l[i][k] * y[k]; y[i] = s / l[i][i] }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) { var s = y[i]; for (k in i + 1 until n) s -= l[k][i] * x[k]; x[i] = s / l[i][i] }
        return x
    }

    private fun solve(
        template: FloatArray, frequencies: DoubleArray,
        targetRe: DoubleArray, targetIm: DoubleArray, weights: DoubleArray,
        rateIn: Double, ridge: Double
    ): DoubleArray {
        val priorFrom = CabProfile.SAMPLE_RATE / 2 - 4000
        val rows = ArrayList<DoubleArray>(2 * GRID + PRIOR_ROWS + UNKNOWNS + 1)
        val rhs = ArrayList<Double>(rows.size)

        fun addRow(hz: Double, tr: Double, ti: Double, w: Double, realOnly: Boolean) {
            val omega = 2 * PI * hz / CabProfile.SAMPLE_RATE
            val zr = cos(-omega); val zi = sin(-omega)
            val z2r = zr * zr - zi * zi; val z2i = 2 * zr * zi
            val re = DoubleArray(UNKNOWNS); val im = DoubleArray(UNKNOWNS)
            re[0] = 1.0
            for (s in 0 until CabProfile.SECTIONS) {
                val a1 = template[3 + 4 * s].toDouble(); val a2 = template[4 + 4 * s].toDouble()
                val dr = 1 + a1 * zr + a2 * z2r; val di = a1 * zi + a2 * z2i
                val den = dr * dr + di * di
                val invR = dr / den; val invI = -di / den          // 1/D
                re[1 + 2 * s] = invR; im[1 + 2 * s] = invI          // b0 column
                re[2 + 2 * s] = zr * invR - zi * invI               // b1 column: z/D
                im[2 + 2 * s] = zr * invI + zi * invR
            }
            rows.add(DoubleArray(UNKNOWNS) { re[it] * w }); rhs.add(tr * w)
            if (!realOnly) { rows.add(DoubleArray(UNKNOWNS) { im[it] * w }); rhs.add(ti * w) }
        }

        for (k in 0 until GRID) addRow(frequencies[k], targetRe[k], targetIm[k], weights[k], false)
        // roll-off prior: the model must not park energy above the audio band where the target says nothing
        for (i in 0 until PRIOR_ROWS) {
            val hz = priorFrom + (CabProfile.SAMPLE_RATE / 2 - priorFrom) * i / (PRIOR_ROWS - 1.0)
            addRow(hz, 0.0, 0.0, 4.0, false)
        }

        val m = rows.size
        val a = Array(m + UNKNOWNS) { r -> if (r < m) rows[r] else DoubleArray(UNKNOWNS) }
        val b = DoubleArray(m + UNKNOWNS) { r -> if (r < m) rhs[r] else 0.0 }
        // equilibrate the columns before regularising, otherwise the ridge means something
        // different for each unknown
        val scale = DoubleArray(UNKNOWNS)
        for (c in 0 until UNKNOWNS) {
            var s = 0.0
            for (r in 0 until m) s += a[r][c] * a[r][c]
            scale[c] = if (s > 0) sqrt(s) else 1.0
            for (r in 0 until m) a[r][c] /= scale[c]
        }
        for (c in 0 until UNKNOWNS) a[m + c][c] = sqrt(ridge)

        val x = householder(a, b)
        for (c in 0 until UNKNOWNS) x[c] /= scale[c]

        val values = DoubleArray(CabProfile.VALUES)
        values[0] = x[0]
        for (s in 0 until CabProfile.SECTIONS) {
            values[1 + 4 * s] = x[1 + 2 * s]
            values[2 + 4 * s] = x[2 + 2 * s]
            values[3 + 4 * s] = template[3 + 4 * s].toDouble()
            values[4 + 4 * s] = template[4 + 4 * s].toDouble()
        }
        return values
    }

    /** Householder QR with back substitution. Never forms the normal equations. */
    private fun householder(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val m = a.size; val n = UNKNOWNS
        val rhs = b.copyOf()
        for (c in 0 until n) {
            var norm = 0.0
            for (r in c until m) norm += a[r][c] * a[r][c]
            norm = sqrt(norm)
            if (norm < 1e-300) continue
            if (a[c][c] > 0) norm = -norm
            val v = DoubleArray(m)
            for (r in c until m) v[r] = a[r][c]
            v[c] -= norm
            var vv = 0.0
            for (r in c until m) vv += v[r] * v[r]
            if (vv < 1e-300) continue
            for (col in c until n) {
                var dot = 0.0
                for (r in c until m) dot += v[r] * a[r][col]
                val f = 2 * dot / vv
                for (r in c until m) a[r][col] -= f * v[r]
            }
            var dot = 0.0
            for (r in c until m) dot += v[r] * rhs[r]
            val f = 2 * dot / vv
            for (r in c until m) rhs[r] -= f * v[r]
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = rhs[r]
            for (c in r + 1 until n) s -= a[r][c] * x[c]
            x[r] = if (abs(a[r][r]) > 1e-300) s / a[r][r] else 0.0
        }
        return x
    }

    /** Every factory profile carries almost the same energy; a fit must land on that reference. */
    private fun normalise(values: DoubleArray): DoubleArray {
        val quantised = CabProfile.quantise(values)
        val h = CabProfile.impulse(quantised, CabProfile.SAMPLE_RATE.toInt())
        var energy = 0.0
        for (x in h) energy += x * x
        energy = sqrt(energy)
        if (energy <= 0 || !energy.isFinite()) return values
        val scale = SafetyCheck.ENERGY_TARGET / energy
        val out = values.copyOf()
        out[0] *= scale
        for (s in 0 until CabProfile.SECTIONS) { out[1 + 4 * s] *= scale; out[2 + 4 * s] *= scale }
        return out
    }

    /** RMS difference in dB between candidate and target over the band a guitar cabinet lives in. */
    private fun shapeErrorDb(
        values: FloatArray, frequencies: DoubleArray,
        targetRe: DoubleArray, targetIm: DoubleArray, rateIn: Double
    ): Double {
        var sum = 0.0; var count = 0; var bias = 0.0
        val diffs = ArrayList<Double>(GRID)
        for (k in 0 until GRID) {
            val hz = frequencies[k]
            if (hz < 60 || hz > 12000 || hz > rateIn / 2) continue
            val t = sqrt(targetRe[k] * targetRe[k] + targetIm[k] * targetIm[k])
            if (t <= 0) continue
            val c = CabProfile.magnitudeAtHz(values, hz)
            val d = 20 * log10(max(c, 1e-12)) - 20 * log10(t)
            diffs.add(d); bias += d; count++
        }
        if (count == 0) return Double.NaN
        bias /= count
        for (d in diffs) sum += (d - bias) * (d - bias)
        return sqrt(sum / count)
    }
}
