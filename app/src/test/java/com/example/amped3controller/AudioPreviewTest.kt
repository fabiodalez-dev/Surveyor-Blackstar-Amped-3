package com.example.amped3controller

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class AudioPreviewTest {
    private fun rms(x: FloatArray) = sqrt(x.sumOf { it.toDouble() * it } / x.size)

    @Test fun everyRenderHasTheSameLoudnessAndNeverClips() {
        val dry = AudioPreview.amp(AudioPreview.riff())
        val quiet = DoubleArray(300) { if (it == 0) 0.01 else 0.0 }
        val loud = DoubleArray(300) { if (it == 0) 5.0 else if (it == 1) -2.0 else 0.0 }
        val a = AudioPreview.render(dry, quiet); val b = AudioPreview.render(dry, loud)
        assertEquals(rms(a), rms(b), 0.02)
        assertTrue(a.all { abs(it) <= 0.951f } && b.all { abs(it) <= 0.951f })
    }

    @Test fun convolutionMatchesTheDirectSum() {
        val dry = FloatArray(5000) { ((it * 7919) % 200 - 100) / 100f }
        val ir = DoubleArray(700) { Math.exp(-it / 60.0) * Math.sin(it * 0.3) }
        val out = AudioPreview.render(dry, ir, targetRms = 1.0)
        val direct = DoubleArray(dry.size) { n -> var s = 0.0; for (k in 0..minOf(n, ir.size - 1)) s += ir[k] * dry[n - k]; s }
        val scale = out[2000] / direct[2000]
        for (n in listOf(10, 699, 1234, 4999)) assertEquals(direct[n] * scale, out[n].toDouble(), 1e-3)
    }

    @Test fun resamplingKeepsTheDuration() {
        val x = DoubleArray(44100) { Math.sin(it * 0.01) }
        assertEquals(48000, AudioPreview.resample(x, 44100.0).size)
        assertSame(x, AudioPreview.resample(x, 48000.0))
    }
}
