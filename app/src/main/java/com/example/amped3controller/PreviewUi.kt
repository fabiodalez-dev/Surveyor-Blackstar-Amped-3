package com.example.amped3controller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Where the preview's guitar comes from, and a stop button while something plays. */
@Composable internal fun PreviewSourceBar(c: AmpedMidiController, actions: UiActions) {
    val dry by c.dryTrack.collectAsState()
    val playing by c.player.playing.collectAsState()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(T("Anteprima sul telefono: ", "Phone preview: ") + (dry?.name ?: T("riff di prova", "test riff")), color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
        if (playing != null) TextButton(onClick = { c.stopPreview() }) { Text("■ Stop", color = Red, fontSize = 12.sp) }
        if (dry == null) TextButton(onClick = actions.pickDryTrack) { Text(T("Usa la mia DI", "Use my DI"), fontSize = 12.sp) }
        else TextButton(onClick = { c.dryTrack.value = null }) { Text(T("Riff di prova", "Test riff"), fontSize = 12.sp) }
    }
}

/**
 * Blind A/B of two saved profiles. On the phone it plays both through the preview at the same RMS;
 * on the pedal it loads them levelled against each other. Which is X and which is Y is drawn at
 * random and shown only after a choice, so the ear decides before the name does.
 */
@Composable internal fun BlindAb(s: AmpState, c: AmpedMidiController, a: CustomProfile, b: CustomProfile) {
    var order by remember(a.id, b.id) { mutableStateOf(listOf(a, b).shuffled()) }
    var revealed by remember(a.id, b.id) { mutableStateOf<Int?>(null) }
    var onPedal by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).background(Panel, RoundedCornerShape(8.dp)).padding(10.dp)) {
        Text(T("A/B alla cieca", "Blind A/B").uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        FlowRowCompat {
            Chip(T("Sul telefono", "On the phone"), !onPedal) { onPedal = false }
            Chip(T("Sulla pedaliera, livellato", "On the pedal, levelled"), onPedal) { onPedal = true }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("X", "Y").forEachIndexed { i, label ->
                val p = order[i]; val other = order[1 - i]
                Button(onClick = { if (onPedal) c.audition(p, matchWith = other) else c.previewProfile(p) },
                    enabled = !onPedal || (s.synced && !s.busy), modifier = Modifier.weight(1f)) { Text("▶ $label") }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("X", "Y").forEachIndexed { i, label ->
                OutlinedButton(onClick = { revealed = i }, modifier = Modifier.weight(1f)) { Text(T("Preferisco $label", "I prefer $label"), fontSize = 12.sp) }
            }
        }
        revealed?.let { i ->
            Text(T("Hai scelto: ", "You chose: ") + order[i].name + " · " + T("l'altra era ", "the other was ") + order[1 - i].name, color = Color(0xFF7BD88F), fontSize = 12.sp)
            TextButton(onClick = { order = listOf(a, b).shuffled(); revealed = null }) { Text(T("Rimescola e riprova", "Shuffle and try again"), fontSize = 12.sp) }
        }
    }
}
