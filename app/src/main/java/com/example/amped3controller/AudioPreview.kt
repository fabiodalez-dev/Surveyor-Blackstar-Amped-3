package com.example.amped3controller

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.example.amped3controller.dsp.CabProfile
import com.example.amped3controller.dsp.Fft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Hearing a cabinet on the phone, with no pedal attached.
 *
 * A dry guitar goes through a rough amplifier (gain and a soft clipper, enough to light up the
 * upper mids where cabinets differ most) and then through the cabinet. Every render is brought to
 * the same RMS, so an A/B compares tone, not level. It is a preview: the pedal's own amp models
 * and its line output are not reproduced, only the cabinet's share of the sound.
 */
object AudioPreview {
    const val RATE = 48000

    /**
     * Four seconds of palm-muted power chords and an open chord, by Karplus–Strong. Synthetic on
     * purpose: no recording to license, and the same riff every time, so differences are the cabinet's.
     */
    fun riff(rate: Int = RATE): FloatArray {
        val out = FloatArray(rate * 4)
        val random = java.util.Random(7)
        // (start s, root Hz, duration s, muted)
        val hits = listOf(0.0 to 82.41, 0.25 to 82.41, 0.5 to 98.0, 0.75 to 82.41, 1.0 to 110.0, 1.25 to 82.41, 1.5 to 98.0, 1.75 to 73.42)
        fun pluck(start: Double, hz: Double, seconds: Double, decay: Double, level: Double) {
            val n = max(2, (rate / hz).toInt())
            val line = DoubleArray(n) { random.nextDouble() * 2 - 1 }
            var p = 0
            val from = (start * rate).toInt()
            val len = min((seconds * rate).toInt(), out.size - from)
            for (i in 0 until len) {
                val next = (p + 1) % n
                val v = line[p]
                line[p] = decay * 0.5 * (line[p] + line[next])
                p = next
                out[from + i] += (v * level * min(1.0, (len - i) / 400.0)).toFloat()
            }
        }
        for ((t, hz) in hits) { pluck(t, hz, 0.24, 0.985, 0.6); pluck(t, hz * 1.5, 0.24, 0.985, 0.45); pluck(t, hz * 2, 0.24, 0.985, 0.3) }
        // an open E major to finish, ringing
        listOf(82.41, 123.47, 164.81, 207.65, 246.94, 329.63).forEachIndexed { i, hz -> pluck(2.0 + i * 0.012, hz, 2.0, 0.9965, 0.35) }
        return out
    }

    /** A rough amplifier: drive, a soft clipper, and a little smoothing before the cabinet. */
    fun amp(input: FloatArray, drive: Double = 12.0): FloatArray {
        val out = FloatArray(input.size)
        var lp = 0.0
        for (i in input.indices) {
            val x = tanh(drive * input[i]) / tanh(drive)
            lp += 0.6 * (x - lp)
            out[i] = lp.toFloat()
        }
        return out
    }

    /** The modelled cabinet response of a profile, as an impulse at 48 kHz. */
    fun impulse(values: FloatArray): DoubleArray = CabProfile.impulse(values, 8192)

    /** An impulse from a file at its own rate, brought to 48 kHz by linear interpolation. */
    fun resample(x: DoubleArray, from: Double, to: Int = RATE): DoubleArray {
        if (from == to.toDouble()) return x
        val n = (x.size * to / from).toInt()
        return DoubleArray(n) { i ->
            val pos = i * from / to; val k = pos.toInt()
            if (k + 1 >= x.size) x.last() else x[k] + (x[k + 1] - x[k]) * (pos - k)
        }
    }

    /** FFT convolution, overlap-add, then the same RMS for every result. */
    fun render(dry: FloatArray, ir: DoubleArray, targetRms: Double = 0.12): FloatArray {
        var size = 1
        while (size < ir.size * 2) size = size shl 1
        size = max(size, 4096)
        val block = size - ir.size + 1
        val hr = DoubleArray(size); val hi = DoubleArray(size)
        ir.copyInto(hr); Fft.transform(hr, hi, false)
        val out = DoubleArray(dry.size + ir.size)
        var at = 0
        while (at < dry.size) {
            val re = DoubleArray(size); val im = DoubleArray(size)
            for (i in 0 until min(block, dry.size - at)) re[i] = dry[at + i].toDouble()
            Fft.transform(re, im, false)
            for (k in 0 until size) { val r = re[k] * hr[k] - im[k] * hi[k]; im[k] = re[k] * hi[k] + im[k] * hr[k]; re[k] = r }
            Fft.transform(re, im, true)
            for (i in 0 until size) if (at + i < out.size) out[at + i] += re[i]
            at += block
        }
        var sum = 0.0
        for (v in out) sum += v * v
        val rms = sqrt(sum / out.size)
        val gain = if (rms > 0) targetRms / rms else 0.0
        var peak = 0.0
        for (v in out) peak = max(peak, abs(v * gain))
        val limit = if (peak > 0.95) 0.95 / peak else 1.0     // never clip the phone's output
        return FloatArray(dry.size) { (out[it] * gain * limit).toFloat() }
    }

    /** A dry track at its own rate, mono, at most twenty seconds, at 48 kHz. */
    fun dry(audio: com.example.amped3controller.dsp.Audio): FloatArray {
        val x = resample(audio.samples, audio.rate)
        val n = min(x.size, RATE * 20)
        var peak = 0.0
        for (i in 0 until n) peak = max(peak, abs(x[i]))
        val g = if (peak > 0) 0.9 / peak else 0.0
        return FloatArray(n) { (x[it] * g).toFloat() }
    }

    /** A short fade so a stopped or finished render never clicks. */
    fun fade(x: FloatArray): FloatArray {
        val f = min(480, x.size / 2)
        for (i in 0 until f) { val w = (0.5 - 0.5 * kotlin.math.cos(PI * i / f)).toFloat(); x[i] *= w; x[x.size - 1 - i] *= w }
        return x
    }
}

/** Plays one render at a time. */
class PreviewPlayer {
    private var track: AudioTrack? = null
    val playing = MutableStateFlow<String?>(null)

    @Synchronized fun play(label: String, samples: FloatArray) {
        stop()
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(AudioPreview.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 4).build()
        t.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
        t.setNotificationMarkerPosition(samples.size - 1)
        t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack) { if (this@PreviewPlayer.track === track) playing.value = null }
            override fun onPeriodicNotification(track: AudioTrack) {}
        })
        t.play()
        track = t
        playing.value = label
    }

    @Synchronized fun stop() {
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
        playing.value = null
    }
}
