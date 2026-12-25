package com.example.amped3controller

import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The stage screen: one song at a time, in letters readable from a metre away, two buttons the
 * size of a hand, and a footswitch if one is paired. Loading goes through the ordinary preset
 * path, with the same checks and the same guitar offsets.
 */
@Composable internal fun StageScreen(s: AmpState, c: AmpedMidiController, setlistId: String?, onClose: () -> Unit) {
    val presets by c.presets.collectAsState()
    val setlists by c.setlists.collectAsState()
    val guitars by c.guitars.collectAsState(); val guitar by c.activeGuitar.collectAsState()
    val venues by c.venues.collectAsState(); val venue by c.activeVenue.collectAsState()
    val list = setlists.firstOrNull { it.id == setlistId }
    // without a setlist the stage walks every preset, folder by folder
    val songs = list?.songs ?: presets.sortedWith(compareBy({ it.folder.lowercase() }, { it.name.lowercase() })).map { Setlist.Song(it.name, it.id, it.folder) }
    var index by rememberSaveable(setlistId) { mutableIntStateOf(0) }
    var grid by rememberSaveable { mutableStateOf(false) }
    // a song was asked for on this screen: only then is it loaded again after the cable comes back
    var started by rememberSaveable(setlistId) { mutableStateOf(false) }
    val locked = AppPrefs.stageLocked
    fun presetOf(song: Setlist.Song?) = presets.firstOrNull { it.id == song?.presetId }
    fun go(i: Int) {
        if (songs.isEmpty()) return
        index = i.coerceIn(0, songs.size - 1)
        started = true
        presetOf(songs[index])?.let(c::applyLocal)
    }
    // Back never leaves a locked stage: a palm on the screen edge is not a decision
    BackHandler { if (!locked) onClose() }
    val view = LocalView.current
    DisposableEffect(AppPrefs.keepScreenOn) {
        view.keepScreenOn = AppPrefs.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(songs, presets) {
        Footswitch.onStep = { d -> go(index + d) }
        Footswitch.onPick = { n -> go(n) }
        Footswitch.onBoost = { c.toggleBoost() }
        onDispose { Footswitch.onStep = null; Footswitch.onPick = null; Footswitch.onBoost = null }
    }
    // After a touch Android spends the next arrow, page key, space or Enter on finding something to
    // focus, unless a plain view already holds it: without this the first press of the pedal is lost.
    AndroidView(factory = { ctx ->
        android.view.View(ctx).apply {
            isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            post { requestFocus() }
        }
    }, modifier = Modifier.size(1.dp))
    val song = songs.getOrNull(index)
    val current by c.currentPreset.collectAsState()
    val missing = song != null && presetOf(song) == null
    val loaded = song != null && !missing && current == song.presetId
    val offline = !s.connected
    var lost by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(offline, s.synced) {
        if (offline) lost = true
        // back in sync after a pulled cable or a power cut: the pedal woke up with its own sound
        else if (s.synced && lost) { lost = false; if (started && !s.demo) presetOf(songs.getOrNull(index))?.let(c::applyLocal) }
    }
    val boost = s.synced && s.amp[AmpedProtocol.AMP_STATUS] and AmpedProtocol.AMP_BOOST_BIT != 0
    Column(Modifier.fillMaxSize().background(Coal).systemBarsPadding().padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((list?.name ?: T("Tutti i preset", "All presets")).uppercase(), color = Red, fontSize = 12.sp, letterSpacing = 1.6.sp, modifier = Modifier.weight(1f))
            Text(if (s.demo) "DEMO" else if (s.synced) "● LIVE" else "○ USB", color = if (s.synced && !s.demo) Red else Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = { grid = !grid }, modifier = Modifier.testTag("stage-grid")) { Text(if (grid) T("Brano", "Song") else T("Griglia", "Grid")) }
            TextButton(onClick = { AppPrefs.changeStageLocked(!locked) }, modifier = Modifier.testTag("stage-lock")
                .semantics { contentDescription = if (locked) T("Sblocca il palco", "Unlock the stage") else T("Blocca il palco", "Lock the stage") }) { Text(if (locked) "🔒" else "🔓") }
            // the slot stays when locked, so the lock never moves under a finger that then lands on Exit
            TextButton(onClick = onClose, enabled = !locked, modifier = Modifier.alpha(if (locked) 0f else 1f)) { Text(T("Esci", "Exit")) }
        }
        val corrections = listOfNotNull(guitars.firstOrNull { it.id == guitar }?.name, venues.firstOrNull { it.id == venue }?.name)
        if (corrections.isNotEmpty()) Text(T("Correzioni: ", "Corrections: ") + corrections.joinToString(" + "), color = Muted, fontSize = 12.sp)
        if (offline) Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).background(Color(0xFF7A0A00), RoundedCornerShape(12.dp)).padding(14.dp)) {
            Text(T("PEDALIERA SCOLLEGATA", "PEDAL DISCONNECTED"), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Black)
            Text(if (started) T("Controlla il cavo USB. Al ricollegamento ricarico questo brano.", "Check the USB cable. This song is loaded again when it reconnects.")
                else T("Controlla il cavo USB.", "Check the USB cable."), color = Color.White, fontSize = 15.sp)
            OutlinedButton(onClick = { c.connectToAmp() }, modifier = Modifier.padding(top = 6.dp)) { Text(T("Riprova", "Retry"), color = Color.White) }
        }
        if (grid) {
            LazyVerticalGrid(GridCells.Adaptive(140.dp), Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(songs) { i, x ->
                    val on = i == index && loaded
                    val gone = presetOf(x) == null
                    Box(Modifier.height(104.dp).background(if (on) Red else Panel, RoundedCornerShape(14.dp))
                        .selectable(selected = on, enabled = !gone, role = Role.Button) { go(i) }.padding(10.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(x.title, color = if (gone) Muted else Paper, fontSize = 18.sp, fontWeight = FontWeight.Black, maxLines = 2, textAlign = TextAlign.Center)
                            if (gone) Text(T("preset mancante", "missing preset"), color = Red, fontSize = 12.sp)
                            else if (i == index && s.busy) Text(T("carico…", "loading…"), color = Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text("${if (songs.isEmpty()) 0 else index + 1} / ${songs.size}", color = Muted, fontSize = 16.sp)
            Spacer(Modifier.height(12.dp))
            Text(song?.title ?: T("Nessun brano", "No songs"), color = Paper, fontSize = 44.sp, fontWeight = FontWeight.Black, lineHeight = 48.sp)
            presetOf(song)?.let { p ->
                Text(p.name + (if (loaded) "" else if (s.busy) T("  · carico…", "  · loading…") else T("  · da caricare", "  · not loaded")), color = if (loaded) Muted else Red, fontSize = 18.sp)
            }
            if (missing) Text(T("Il preset di questo brano è stato eliminato: il suono resta quello di prima.", "This song's preset was deleted: the sound stays as it was."), color = Red, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (!song?.notes.isNullOrBlank()) Text(song?.notes.orEmpty(), color = Color(0xFFE8B84A), fontSize = 22.sp, modifier = Modifier.padding(top = 10.dp))
            songs.getOrNull(index + 1)?.let { Text(T("Dopo: ", "Next: ") + it.title, color = Muted, fontSize = 16.sp, modifier = Modifier.padding(top = 18.dp)) }
        }
        if (Footswitch.lastEvent.isNotBlank()) Text(T("Pedale: ", "Footswitch: ") + Footswitch.lastEvent, color = Muted, fontSize = 11.sp)
        if (s.status.isNotBlank()) Text(s.status, color = Muted, fontSize = 12.sp, maxLines = 2)
        Box(Modifier.fillMaxWidth().padding(top = 8.dp).height(64.dp).testTag("stage-boost")
            .background(if (boost) Color(0xFFE8B84A) else Panel, RoundedCornerShape(18.dp))
            .toggleable(value = boost, enabled = s.connected, role = Role.Switch) { c.toggleBoost() }, contentAlignment = Alignment.Center) {
            Text(if (boost) "BOOST ON" else "BOOST", color = if (boost) Coal else if (s.connected) Paper else Muted, fontSize = 22.sp, fontWeight = FontWeight.Black, letterSpacing = 1.4.sp)
        }
        // never disabled while the pedal is busy: a press then is queued by the controller, not lost
        if (!grid) Row(Modifier.fillMaxWidth().height(150.dp).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigButton("◀", T("Prima", "Back"), Modifier.weight(1f), enabled = index > 0) { go(index - 1) }
            val forward = loaded || missing || s.busy
            // two songs cannot be asked for in half a second on purpose: that is a finger bouncing
            var pressed by remember { mutableLongStateOf(0L) }
            BigButton(if (forward) "▶" else "●", if (forward) T("Avanti", "Next") else T("Carica", "Load"), Modifier.weight(1.4f).testTag("stage-main"), primary = true,
                enabled = song != null && !(forward && index == songs.size - 1)) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - pressed > 500) { pressed = now; if (forward) go(index + 1) else go(index) }
            }
        }
        if (!grid && !locked && songs.size > 1) LazyRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(songs) { i, _ ->
                Box(Modifier.size(48.dp).background(if (i == index) Red else Panel, RoundedCornerShape(8.dp)).clickable { go(i) }, contentAlignment = Alignment.Center) {
                    Text("${i + 1}", color = if (i == index) Color.White else Muted, fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable private fun BigButton(glyph: String, label: String, modifier: Modifier, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Box(modifier.fillMaxHeight().background(if (!enabled) Panel.copy(alpha = 0.4f) else if (primary) Red else Panel, RoundedCornerShape(18.dp))
        .clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(glyph, color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Black)
            Text(label.uppercase(), color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, letterSpacing = 1.4.sp)
        }
    }
}

/** Undo and two snapshots, above the knobs, where a player compares while tweaking. */
@Composable internal fun QuickBar(s: AmpState, c: AmpedMidiController) {
    val history by c.history.collectAsState()
    val snaps by c.snapshots.collectAsState()
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { c.undo() }, enabled = history.isNotEmpty() && s.synced && !s.busy, contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text("↶ " + T("Annulla", "Undo") + if (history.isNotEmpty()) " (${history.size})" else "", fontSize = 12.sp)
        }
        Spacer(Modifier.weight(1f))
        listOf("A", "B").forEach { label ->
            val has = label in snaps
            OutlinedButton(onClick = { if (has) c.recallSnapshot(label) else c.takeSnapshot(label) }, enabled = s.synced && !s.busy, contentPadding = PaddingValues(horizontal = 10.dp)) {
                Text(if (has) "▶ $label" else "＋$label", fontSize = 12.sp, color = if (has) Red else Muted)
            }
        }
        if (snaps.isNotEmpty()) TextButton(onClick = { c.snapshots.value = emptyMap() }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("✕", color = Muted) }
    }
}

/** First run: cable, permission, what can be tried without a pedal, language. */
@Composable internal fun Onboarding(c: AmpedMidiController, onDone: () -> Unit) {
    var page by remember { mutableIntStateOf(0) }
    val pages = listOf(
        T("Benvenuto in Surveyor", "Welcome to Surveyor") to T("Controlla la tua AMPED 3 dal telefono: canali, CabRig, casse, preset e IR personalizzate.",
            "Control your AMPED 3 from the phone: channels, CabRig, cabinets, presets and your own impulse responses."),
        T("Il cavo", "The cable") to T("Serve un cavo USB dati (non solo ricarica) dal telefono alla porta USB-C della pedaliera. Su alcuni telefoni va attivato l'OTG nelle impostazioni. Quando Android chiede il permesso USB, tocca Consenti.",
            "You need a USB data cable (not charge-only) from the phone to the pedal's USB-C port. Some phones need OTG turned on in their settings. When Android asks for USB permission, tap Allow."),
        T("Prima di scrivere", "Before anything is written") to T("Ogni memoria della pedaliera viene salvata sul telefono prima di essere sovrascritta, e ogni cassa nuova si ascolta prima al livello minimo. Esporta i backup dalla pagina Preset.",
            "Every pedal memory is saved on the phone before it is overwritten, and every new cabinet is first heard at the minimum level. Export the backups from the Presets page."),
        T("Senza pedaliera", "Without the pedal") to T("Puoi esplorare l'app con la modalità dimostrativa, convertire IR, costruire casse nel laboratorio e ascoltarle in anteprima dal telefono.",
            "You can explore with the demo mode, convert impulse responses, build cabinets in the lab and preview them on the phone."),
    )
    AlertDialog(onDismissRequest = {}, title = { Text(pages[page].first) },
        text = {
            Column {
                Text(pages[page].second)
                if (page == 0) Row(Modifier.padding(top = 14.dp)) { SegmentedButton(listOf("Italiano" to "it", "English" to "en"), lang) { AppPrefs.setLanguage(it) } }
                Text("${page + 1} / ${pages.size}", color = Muted, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
            }
        },
        confirmButton = {
            if (page < pages.size - 1) TextButton(onClick = { page++ }) { Text(T("Avanti", "Next")) }
            else TextButton(onClick = onDone) { Text(T("Inizia", "Start")) }
        },
        dismissButton = {
            if (page == pages.size - 1) TextButton(onClick = { c.enableDemo(); onDone() }) { Text(T("Prova la demo", "Try the demo")) }
            else TextButton(onClick = onDone) { Text(T("Salta", "Skip"), color = Muted) }
        })
}
