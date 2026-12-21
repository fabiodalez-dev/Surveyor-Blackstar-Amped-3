package com.example.amped3controller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.amped3controller.dsp.CabLab
import com.example.amped3controller.dsp.ToneMatch
import com.example.amped3controller.dsp.ToneWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Two ways to the lab's faders without knowing which one to move: say what is wrong in a
 * rehearsal-room word, or bring a recording whose sound you want. Both only set the shape; the
 * result is built and checked like any other recipe.
 */
@Composable internal fun ToneTools(s: AmpState, c: AmpedMidiController, actions: UiActions, source: String, shape: CabLab.Shape, onShape: (CabLab.Shape) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).background(Panel, RoundedCornerShape(8.dp)).padding(10.dp)) {
        Text(T("Assistente", "Assistant").uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
        var words by remember { mutableStateOf("") }
        OutlinedTextField(value = words, onValueChange = { words = it.take(120) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(T("cosa non va? es. rimbomba, zanzaroso, si perde nel mix", "what is wrong? e.g. boomy, fizzy, buried in the mix")) })
        val suggestions = remember(words) { ToneWords.suggest(words) }
        FlowRowCompat {
            if (words.isBlank()) listOf(T("rimbomba", "boomy"), T("zanzaroso", "fizzy"), T("scatolato", "boxy"), T("duro", "harsh"), T("si perde nel mix", "buried"), T("più grande", "bigger"))
                .forEach { w -> Chip(w, false) { words = w } }
            suggestions.forEach { sug -> Chip(T(sug.labelIt, sug.labelEn), false) { onShape(sug.shape) } }
        }
        if (words.isNotBlank() && suggestions.isEmpty()) Text(T("Non riconosco quella parola: prova con rimbomba, zanzaroso, scatolato, duro, cupo, sottile.", "I don't know that word: try boomy, fizzy, boxy, harsh, dark, thin."), color = Muted, fontSize = 11.sp)

        Text(T("Tone match", "Tone match").uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp, modifier = Modifier.padding(top = 12.dp))
        Text(T("Scegli una registrazione con il suono che cerchi (chitarra sola, meglio se senza basso e batteria). Con la traccia DI della stessa registrazione il confronto è esatto; senza, si confronta solo la forma della curva.",
            "Pick a recording with the sound you want (guitar alone, ideally without bass and drums). With the DI of the same take the comparison is exact; without it only the shape of the curve is compared."), color = Muted, fontSize = 11.sp)
        val ref by c.reference.collectAsState()
        val src by c.referenceSource.collectAsState()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = actions.pickReference, modifier = Modifier.weight(1f)) { Text(ref?.name?.take(18) ?: T("Registrazione…", "Recording…"), fontSize = 12.sp) }
            OutlinedButton(onClick = actions.pickReferenceSource, modifier = Modifier.weight(1f)) { Text(src?.name?.take(18) ?: T("DI (facoltativa)…", "DI (optional)…"), fontSize = 12.sp) }
        }
        val scope = rememberCoroutineScope()
        var working by remember { mutableStateOf(false) }
        var note by remember { mutableStateOf("") }
        Button(onClick = {
            val r = ref ?: return@Button
            working = true
            scope.launch {
                note = runCatching {
                    val shaped = withContext(Dispatchers.Default) {
                        val current = c.sourceCurve(source) ?: error("no curve")
                        ToneMatch.correction(current, ToneMatch.longTermSpectrumDb(r.audio), src?.let { ToneMatch.longTermSpectrumDb(it.audio) })
                    }
                    onShape(shaped)
                    T("Forma impostata: costruisci e controlla per ottenere la cassa.", "Shape set: build and check to get the cabinet.")
                }.getOrElse { it.message ?: "" }
                working = false
            }
        }, enabled = ref != null && !working, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(if (working) T("Analisi…", "Analysing…") else T("Avvicina la cassa A alla registrazione", "Move cabinet A toward the recording"))
        }
        if (note.isNotBlank()) Text(note, color = Muted, fontSize = 11.sp)
    }
}
