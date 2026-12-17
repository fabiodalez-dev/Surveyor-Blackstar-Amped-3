package com.example.amped3controller

import com.example.amped3controller.dsp.Audio
import com.example.amped3controller.dsp.AudioFile
import com.example.amped3controller.dsp.Wav
import com.example.amped3controller.dsp.ZipIrs

/** Where audio enters the app: one place that knows which formats and packs are accepted. */
object IrInput {
    /** WAV (PCM, float, extensible), AIFF/AIFF-C and FLAC. */
    fun decode(bytes: ByteArray, channel: Int = Wav.MIX): Audio =
        AudioFile.decode(bytes, channel) ?: error(T("Formato audio non supportato: servono WAV, AIFF o FLAC", "Unsupported audio format: WAV, AIFF or FLAC needed"))

    /** The impulse responses in an IR pack, as (bytes, file name) for the batch converter. */
    fun unzip(bytes: ByteArray): List<Pair<ByteArray, String>> =
        ZipIrs.extract(bytes, maxFiles = 200).map { (name, data) -> data to name.substringAfterLast('/').take(80) }
}
