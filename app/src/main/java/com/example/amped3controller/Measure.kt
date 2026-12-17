package com.example.amped3controller

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.example.amped3controller.dsp.Audio
import com.example.amped3controller.dsp.CabLab
import com.example.amped3controller.dsp.Sweep
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.max

/**
 * Measuring with a sine sweep: a cabinet through a microphone, or the pedal's own line output.
 *
 * The phone plays an exponential sweep out of the chosen output and records the chosen input at
 * the same time; deconvolution turns the recording into an impulse response. Two uses:
 * a player's own cabinet (sweep into a power amp, microphone back into an audio interface), and
 * checking the app's model (sweep into the pedal's input, its line output back into an
 * interface), which is the measurement every curve in this app has so far been missing.
 */
class Measure(private val context: Context) {
    enum class Stage { IDLE, RUNNING, DONE, FAILED }
    data class Result(val ir: DoubleArray, val rate: Int, val curve: DoubleArray, val peakLevel: Double, val noteIt: String, val noteEn: String)

    val stage = MutableStateFlow(Stage.IDLE)
    val result = MutableStateFlow<Result?>(null)
    val message = MutableStateFlow("")

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun inputs(): List<AudioDeviceInfo> = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
    fun outputs(): List<AudioDeviceInfo> = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

    /** Runs on its own thread. [level] is the sweep's peak, kept low: the first sweep into a power amp should not be loud. */
    @SuppressLint("MissingPermission")
    fun run(input: AudioDeviceInfo?, output: AudioDeviceInfo?, level: Float = 0.25f, seconds: Double = 4.0) {
        if (stage.value == Stage.RUNNING) return
        stage.value = Stage.RUNNING; result.value = null
        message.value = T("Sweep in corso…", "Sweeping…")
        Thread {
            runCatching {
                val rate = 48000
                val sweep = Sweep.exponential(rate, seconds)
                val play = FloatArray(sweep.size + rate) { if (it < sweep.size) sweep[it] * level else 0f }   // one second of tail
                val minRec = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                check(minRec > 0) { T("Ingresso audio a 48 kHz non disponibile", "48 kHz audio input not available") }
                val record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(max(minRec * 4, rate * 4)).build()
                input?.let { record.setPreferredDevice(it) }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(play.size * 4).build()
                output?.let { track.setPreferredDevice(it) }
                track.write(play, 0, play.size, AudioTrack.WRITE_BLOCKING)
                val captured = FloatArray(play.size + rate / 2)
                try {
                    record.startRecording()
                    track.play()
                    var at = 0
                    while (at < captured.size) {
                        val n = record.read(captured, at, minOf(4096, captured.size - at), AudioRecord.READ_BLOCKING)
                        check(n >= 0) { "AudioRecord error $n" }
                        at += n
                    }
                } finally {
                    runCatching { track.stop() }; track.release()
                    runCatching { record.stop() }; record.release()
                }
                var peak = 0.0
                for (x in captured) peak = max(peak, abs(x.toDouble()))
                check(peak > 1e-4) { T("Nessun segnale registrato: controlla ingresso e cavi", "Nothing was recorded: check the input and cables") }
                val ir = Sweep.deconvolve(captured, sweep, rate, 200)
                val curve = CabLab.curveDb(ir, rate.toDouble())
                val (it_, en) = when {
                    peak > 0.98 -> "Registrazione saturata: abbassa il volume e ripeti" to "The recording clipped: lower the level and repeat"
                    peak < 0.01 -> "Segnale molto basso: alza il guadagno dell'ingresso" to "Very low signal: raise the input gain"
                    else -> "Livello buono" to "Good level"
                }
                result.value = Result(ir, rate, curve, peak, it_, en)
                stage.value = Stage.DONE
                message.value = T("Misura completata", "Measurement done")
            }.onFailure { e ->
                stage.value = Stage.FAILED
                message.value = e.message ?: T("Misura non riuscita", "Measurement failed")
            }
        }.also { it.isDaemon = true; it.start() }
    }

    /** The measured impulse as a 32-bit float WAV, so it can be kept, shared or converted like any other IR. */
    fun wav(r: Result): ByteArray {
        val n = r.ir.size
        val b = java.nio.ByteBuffer.allocate(44 + n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + n * 4).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(3).putShort(1).putInt(r.rate).putInt(r.rate * 4).putShort(4).putShort(32)
        b.put("data".toByteArray()).putInt(n * 4)
        var peak = 0.0
        for (x in r.ir) peak = max(peak, abs(x))
        val g = if (peak > 0) 0.9 / peak else 1.0
        for (x in r.ir) b.putFloat((x * g).toFloat())
        return b.array()
    }

    fun asAudio(r: Result) = Audio(r.rate.toDouble(), r.ir)
}
