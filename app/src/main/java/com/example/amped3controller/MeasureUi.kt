package com.example.amped3controller

import android.media.AudioDeviceInfo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.amped3controller.dsp.CabLab
import java.util.Locale

/**
 * Sweep measurements: capture a real cabinet, or check the pedal's line output against the model.
 */
@Composable internal fun MeasureSection(s: AmpState, c: AmpedMidiController, actions: UiActions) {
    val m = c.measure
    val stage by m.stage.collectAsState()
    val result by m.result.collectAsState()
    val message by m.message.collectAsState()
    var mode by remember { mutableIntStateOf(0) }       // 0 = my cabinet, 1 = pedal line output
    var level by remember { mutableFloatStateOf(0.25f) }
    var refresh by remember { mutableIntStateOf(0) }
    val inputs = remember(refresh) { m.inputs() }
    val outputs = remember(refresh) { m.outputs() }
    var input by remember { mutableStateOf<AudioDeviceInfo?>(null) }
    var output by remember { mutableStateOf<AudioDeviceInfo?>(null) }

    Section(T("Misura con sweep", "Sweep measurement"))
    Choices("", mode, listOf(T("La mia cassa", "My cabinet") to 0, T("Uscita della pedaliera", "Pedal line output") to 1), true) { mode = it }
    Text(if (mode == 0) T("Collega l'uscita del telefono (o di un'interfaccia audio) a un finale e alla cassa, e un microfono davanti al cono all'ingresso dell'interfaccia. Parti con il volume basso.",
            "Connect the phone's output (or an audio interface's) to a power amp and the cabinet, and a microphone in front of the cone to the interface input. Start with the volume low.")
        else T("Collega l'uscita del telefono all'ingresso della pedaliera e l'uscita di linea della pedaliera all'ingresso di un'interfaccia audio. Il confronto con la curva calcolata dice quanto il modello dell'app è fedele.",
            "Connect the phone's output to the pedal's input and the pedal's line output to an audio interface input. Comparing with the computed curve tells how faithful the app's model is."),
        color = Muted, fontSize = 12.sp)
    fun label(d: AudioDeviceInfo) = "${d.productName} · " + when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> T("microfono", "mic"); AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> T("altoparlante", "speaker")
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"; AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> T("jack", "jack")
        else -> "#${d.type}"
    }
    Text(T("Ingresso", "Input").uppercase(), color = Muted, fontSize = 11.sp)
    FlowRowCompat {
        Chip(T("Predefinito", "Default"), input == null) { input = null }
        inputs.forEach { d -> Chip(label(d), input?.id == d.id) { input = d } }
    }
    Text(T("Uscita", "Output").uppercase(), color = Muted, fontSize = 11.sp)
    FlowRowCompat {
        Chip(T("Predefinita", "Default"), output == null) { output = null }
        outputs.filter { it.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE && it.type != AudioDeviceInfo.TYPE_TELEPHONY }.forEach { d -> Chip(label(d), output?.id == d.id) { output = d } }
    }
    TextButton(onClick = { refresh++ }) { Text(T("Aggiorna dispositivi", "Refresh devices"), fontSize = 12.sp) }
    Row(Modifier.fillMaxWidth()) {
        Text(T("Livello sweep", "Sweep level"), color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text("%.0f dBFS".format(Locale.US, 20 * kotlin.math.log10(level.toDouble())), color = Paper, fontSize = 12.sp)
    }
    Slider(value = level, onValueChange = { level = it }, valueRange = 0.03f..0.7f, colors = SliderDefaults.colors(thumbColor = Red, activeTrackColor = Red))
    Button(onClick = { actions.withMicrophone { m.run(input, output, level) } }, enabled = stage != Measure.Stage.RUNNING, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = Red, contentColor = Color.White)) { Text(if (stage == Measure.Stage.RUNNING) T("Misura in corso…", "Measuring…") else T("Avvia lo sweep", "Run the sweep")) }
    if (message.isNotBlank()) Text(message, color = if (stage == Measure.Stage.FAILED) Red else Muted, fontSize = 12.sp)
    result?.let { r ->
        Text(T(r.noteIt, r.noteEn) + " · " + T("picco %.0f dBFS", "peak %.0f dBFS").format(Locale.US, 20 * kotlin.math.log10(r.peakLevel)), color = Muted, fontSize = 12.sp)
        val curves = arrayListOf(Curve(r.curve, Red, T("misurata", "measured")))
        if (mode == 1 && s.cab[0] in 0..23 && s.cab[1] in 0..5 && s.cab[2] in 0..1 && !s.customLoaded) {
            val model = ChainCurve.total(c.factory.curve(FactoryProfiles.key(s.cab[0], s.cab[1], s.cab[2])), s.cab)
            curves += Curve(model, CurveColours[2], T("modello dell'app", "app's model"), 1.5f)
            Text(T("Scarto tra misura e modello: %.1f dB (60 Hz–12 kHz, livello escluso)", "Measured vs model: %.1f dB (60 Hz–12 kHz, level ignored)")
                .format(Locale.US, CabLab.distanceDb(r.curve, model)), color = Paper, fontSize = 12.sp)
        }
        ResponseGraph(curves)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { c.convertIr(m.wav(r), T("Misura", "Measurement") + " " + java.text.SimpleDateFormat("dd-MM HH:mm", Locale.US).format(java.util.Date())) }, modifier = Modifier.weight(1f)) {
                Text(T("Converti in profilo", "Convert to a profile"), fontSize = 12.sp)
            }
            OutlinedButton(onClick = { actions.saveWav(m.wav(r)) }, modifier = Modifier.weight(1f)) { Text(T("Salva WAV", "Save WAV"), fontSize = 12.sp) }
        }
    }
}
