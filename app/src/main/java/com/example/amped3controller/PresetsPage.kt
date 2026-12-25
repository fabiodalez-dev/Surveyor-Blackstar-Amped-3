package com.example.amped3controller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun PresetsPage(s:AmpState,c:AmpedMidiController,presets:List<LocalPreset>,onExport:()->Unit,onImport:()->Unit,onStage:(String?)->Unit = {}){
    var saveDest by rememberSaveable {mutableIntStateOf(0)} // 0=Phone, 1-3=Amp, 4-6=CabRig
    Heading(T("La tua libreria", "Your library"), T("Gestione preset", "Preset management"))
    val correcting = c.activeGuitar.collectAsState().value != null || c.activeVenue.collectAsState().value != null
    if (correcting) Text(T("Una correzione di chitarra o sala è attiva: il suono che salvi la contiene già. Toglila prima, o verrà sommata due volte.",
        "A guitar or room correction is active: the sound you save already contains it. Turn it off first, or it will be added twice."), color=Color(0xFFE8B84A), fontSize=13.sp)
    var overwrite by remember {mutableStateOf<Pair<Int,String>?>(null)}
    overwrite?.let { (dest, wanted) ->
        val slot = if (dest <= 3) dest else dest - 3
        OverwriteDialog(if (dest <= 3) "AMP $slot" else "CAB $slot", (if (dest <= 3) s.ampNames else s.cabNames)[slot], wanted, { overwrite = null }) {
            if (dest <= 3) c.saveAmpHardware(slot, wanted) else c.saveCabHardware(slot, wanted)
        }
    }
    var name by rememberSaveable {mutableStateOf("")}
    var folder by rememberSaveable {mutableStateOf("")}
    OutlinedTextField(value=name,onValueChange={name=it.take(60)},label={Text(T("Nome del suono", "Sound name"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    Choices(T("Destinazione di salvataggio", "Save destination"), saveDest, listOf(T("Telefono", "Phone") to 0, "Amp 1" to 1, "Amp 2" to 2, "Amp 3" to 3, "Cab 1" to 4, "Cab 2" to 5, "Cab 3" to 6), true) { saveDest = it }
    if (saveDest == 0) OutlinedTextField(value=folder,onValueChange={folder=it.take(40)},label={Text(T("Cartella (facoltativa)", "Folder (optional)"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    Button(onClick={
        if (saveDest == 0) { c.saveLocal(name, folder); name="" } else overwrite = saveDest to name
    },enabled=s.synced&&!s.busy&&name.isNotBlank(),modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Red,contentColor=Color.White)){Text(if (saveDest==0) T("Salva sul telefono", "Save to the phone") else T("Scrivi nella memoria della pedaliera", "Write to the pedal memory"),color=Color.White)}

    // --- the list: search, folders, edit, delete with undo ---------------------------------
    Section(T("Preset sul telefono", "Presets on the phone"))
    var query by remember { mutableStateOf("") }
    var inFolder by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    var undoable by remember { mutableStateOf(false) }
    val folders = presets.map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()
    if (presets.size > 4) OutlinedTextField(value=query,onValueChange={query=it.take(30)},placeholder={Text(T("cerca per nome, cartella o note…", "search by name, folder or notes…"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    if (folders.isNotEmpty()) FlowRowCompat {
        Chip(T("Tutti", "All"), inFolder == null) { inFolder = null }
        folders.forEach { f -> Chip("▸ $f", inFolder == f) { inFolder = if (inFolder == f) null else f } }
    }
    val shown = presets.filter { inFolder == null || it.folder == inFolder }
        .filter { query.isBlank() || it.name.contains(query, true) || it.folder.contains(query, true) || it.notes.contains(query, true) }
        .sortedWith(compareBy({ it.folder.lowercase() }, { it.name.lowercase() }))
    if(presets.isEmpty())Text(T("La libreria locale è vuota.", "Your library is empty."),Modifier.padding(vertical=20.dp),color=Muted)
    if (undoable) TextButton(onClick={ c.undoPresetChange(); undoable = false }) { Text(T("↶ Annulla l'ultima modifica ai preset", "↶ Undo the last preset change")) }
    val loadedPreset by c.currentPreset.collectAsState()
    var replacing by remember { mutableStateOf<LocalPreset?>(null) }
    replacing?.let { p -> ConfirmDialog(T("Aggiornare \"${p.name}\"?", "Update \"${p.name}\"?"),
        T("Il preset prende il suono che senti adesso. Nome, cartella e note restano; puoi annullare subito dopo.", "The preset takes the sound you hear now. Name, folder and notes stay; you can undo right after."),
        T("Aggiorna", "Update"), { replacing = null }) { if (c.updatePresetSound(p.id)) undoable = true } }
    shown.forEach { p ->
        Column(Modifier.fillMaxWidth().padding(vertical=6.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1f)){
                    Text((if (loadedPreset == p.id) "● " else "") + p.name,fontWeight=FontWeight.Bold,color=if (loadedPreset == p.id) Red else Paper)
                    Text(listOfNotNull(p.folder.takeIf { it.isNotBlank() }?.let { "▸ $it" }, AmpedProtocol.cabinetNames.getOrNull(p.cab[0])?:"CabRig", p.scope.takeIf { it != "both" }).joinToString(" · "),fontSize=12.sp,color=Muted)
                    if (p.notes.isNotBlank()) Text(p.notes, fontSize=11.sp, color=Muted)
                }
                TextButton(onClick={ editing = if (editing == p.id) null else p.id }) { Text("✎", color=Muted) }
                OutlinedButton(onClick={c.applyLocal(p)},enabled=s.synced&&!s.busy){Text(T("Carica", "Load"))}
            }
            if (editing == p.id) PresetEditor(p, onSave = { n, f, notes -> c.updatePreset(p.id, n, f, notes); editing = null },
                onDelete = { c.deletePreset(p.id); undoable = true; editing = null }, onCancel = { editing = null },
                onReplace = if (s.synced && !s.busy) {{ replacing = p }} else null)
        }
    }

    SetlistSection(s, c, presets, onStage)
    GuitarSection(c)
    VenueSection(c)
    SlotManager(s, c)
    AmpBackupSection(s, c)

    val recoveries by c.recoveries.collectAsState()
    if (recoveries.isNotEmpty()) {
        Section(T("Recuperi CabRig disponibili", "Available CabRig recoveries"))
        Text(T("Carica il suono in memoria attiva, senza sovrascrivere banchi. Master e potenza restano invariati.", "Load the sound into live memory without overwriting slots. Master and power stay unchanged."),color=Muted,fontSize=12.sp)
        recoveries.forEach { p ->
            Text(p.name,color=Muted,fontSize=12.sp)
            OutlinedButton(onClick={c.applyLocal(p)},enabled=s.synced&&!s.busy){Text(T("Carica recupero live", "Load live recovery"))}
        }
    }
    Section(T("Backup dei banchi CabRig", "CabRig slot backups"))
    Text(T("Per un banco con una cassa originale Blackstar, conferma qui sotto: ne salvo parametri e profilo DSP. Non usarlo per una IR custom: gli indici da soli non la identificano.",
        "For a slot containing a stock Blackstar cabinet, confirm below to back up parameters and DSP. Do not use this for custom IRs: selector indices cannot identify them."),color=Muted,fontSize=12.sp)
    var confirming by remember { mutableIntStateOf(0) }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        (1..3).forEach { slot -> OutlinedButton(onClick={confirming=slot},enabled=s.synced&&!s.busy,modifier=Modifier.weight(1f)){Text("CAB $slot")} }
    }
    if(confirming != 0) AlertDialog(onDismissRequest={confirming=0},
        title={Text("CAB $confirming · ${s.cabNames[confirming] ?: ""}")},
        text={Text(T("Confermi che questo banco contiene una cassa originale e non coefficienti custom? Il banco viene letto e copiato in locale, senza sovrascriverlo.", "Does this slot contain a stock cabinet, not custom coefficients? This reads the slot and saves a local backup without overwriting it."))},
        confirmButton={TextButton(onClick={c.confirmFactorySlot(confirming);confirming=0}){Text(T("Confermo cassa originale", "Confirm stock cabinet"))}},
        dismissButton={TextButton(onClick={confirming=0}){Text(T("Annulla", "Cancel"))}})
    Section(T("Backup e ripristino", "Backup and restore"))
    Row(horizontalArrangement=Arrangement.spacedBy(12.dp)){OutlinedButton(onClick=onExport,modifier=Modifier.weight(1f)){Text(T("Esporta", "Export"))};OutlinedButton(onClick=onImport,modifier=Modifier.weight(1f)){Text(T("Importa", "Import"))}}
}

@Composable private fun PresetEditor(p: LocalPreset, onSave: (String, String, String) -> Unit, onDelete: () -> Unit, onCancel: () -> Unit, onReplace: (() -> Unit)?) {
    var n by remember(p.id) { mutableStateOf(p.name) }
    var f by remember(p.id) { mutableStateOf(p.folder) }
    var notes by remember(p.id) { mutableStateOf(p.notes) }
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top=6.dp).background(Panel, RoundedCornerShape(8.dp)).padding(10.dp)) {
        OutlinedTextField(value=n,onValueChange={n=it.take(60)},label={Text(T("Nome", "Name"))},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=f,onValueChange={f=it.take(40)},label={Text(T("Cartella", "Folder"))},singleLine=true,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(value=notes,onValueChange={notes=it.take(500)},label={Text(T("Note", "Notes"))},modifier=Modifier.fillMaxWidth())
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(onClick={ onSave(n, f, notes) }) { Text(T("Salva", "Save")) }
            TextButton(onClick={ confirmDelete = true }) { Text(T("Elimina", "Delete"), color=Red) }
            TextButton(onClick=onCancel) { Text(T("Annulla", "Cancel"), color=Muted) }
        }
        OutlinedButton(onClick={ onReplace?.invoke() }, enabled=onReplace != null, modifier=Modifier.fillMaxWidth()) { Text(T("Aggiorna con il suono attuale", "Update with the current sound")) }
    }
    if (confirmDelete) AlertDialog(onDismissRequest={confirmDelete=false}, title={Text(p.name)},
        text={Text(T("Eliminare il preset dal telefono? Una copia della lista resta salvata e puoi ripristinarlo subito.", "Delete the preset from the phone? A copy of the list is kept and you can restore it right away."))},
        confirmButton={TextButton(onClick={ confirmDelete=false; onDelete() }){Text(T("Elimina", "Delete"), color=Red)}},
        dismissButton={TextButton(onClick={confirmDelete=false}){Text(T("Annulla", "Cancel"))}})
}

/** Songs in order, each with a preset; opens the stage screen. */
@Composable private fun SetlistSection(s: AmpState, c: AmpedMidiController, presets: List<LocalPreset>, onStage: (String?) -> Unit) {
    val setlists by c.setlists.collectAsState()
    Section(T("Scalette", "Setlists"))
    Text(T("Brani in ordine, ciascuno con il suo preset e una nota. Dal palco si scorrono con pulsanti grandi o con un pedale Bluetooth/MIDI.",
        "Songs in order, each with its preset and a note. On stage you step through them with big buttons or a Bluetooth/MIDI footswitch."), color=Muted, fontSize=12.sp)
    var open by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf("") }
    Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value=newName,onValueChange={newName=it.take(60)},label={Text(T("Nuova scaletta", "New setlist"))},singleLine=true,modifier=Modifier.weight(1f))
        OutlinedButton(onClick={ c.saveSetlists(setlists + Setlist(System.currentTimeMillis().toString(), newName.trim(), emptyList())); newName = "" }, enabled=newName.isNotBlank()) { Text("+") }
    }
    OutlinedButton(onClick={ onStage(null) }, enabled=presets.isNotEmpty(), modifier=Modifier.fillMaxWidth()) { Text(T("Palco con tutti i preset", "Stage with all presets")) }
    setlists.forEach { list ->
        Column(Modifier.fillMaxWidth().padding(top=8.dp).background(Panel, RoundedCornerShape(8.dp)).padding(10.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(list.name, fontWeight=FontWeight.Bold)
                    Text(if (list.songs.size == 1) T("1 brano", "1 song") else T("${list.songs.size} brani", "${list.songs.size} songs"), color=Muted, fontSize=12.sp)
                }
                TextButton(onClick={ open = if (open == list.id) null else list.id }) { Text(if (open == list.id) T("Chiudi", "Close") else T("Modifica", "Edit")) }
                Button(onClick={ onStage(list.id) }, enabled=list.songs.isNotEmpty(), modifier=Modifier.testTag("stage-${list.id}"), colors=ButtonDefaults.buttonColors(containerColor=Red, contentColor=Color.White)) { Text(T("Palco", "Stage")) }
            }
            if (open == list.id) SetlistEditor(list, presets, onChange = { changed -> c.saveSetlists(setlists.map { if (it.id == list.id) changed else it }) },
                onDelete = { c.saveSetlists(setlists.filterNot { it.id == list.id }); open = null })
        }
    }
}

@Composable private fun SetlistEditor(list: Setlist, presets: List<LocalPreset>, onChange: (Setlist) -> Unit, onDelete: () -> Unit) {
    var removing by remember(list.id) { mutableStateOf<Int?>(null) }
    var deleting by remember(list.id) { mutableStateOf(false) }
    removing?.let { i -> list.songs.getOrNull(i)?.let { song ->
        ConfirmDialog(song.title, T("Togliere il brano dalla scaletta? Il preset resta nella libreria.", "Remove the song from the setlist? Its preset stays in the library."), T("Togli", "Remove"), { removing = null }) {
            onChange(list.copy(songs = list.songs.filterIndexed { j, _ -> j != i }))
        } } }
    if (deleting) ConfirmDialog(list.name, T("Eliminare la scaletta? I preset restano nella libreria.", "Delete the setlist? Its presets stay in the library."), T("Elimina", "Delete"), { deleting = false }, onDelete)
    list.songs.forEachIndexed { i, song ->
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("${i + 1}.", color=Muted, modifier=Modifier.width(26.dp))
            Column(Modifier.weight(1f)) {
                Text(song.title, color=Paper)
                Text((presets.firstOrNull { it.id == song.presetId }?.name ?: T("preset mancante", "missing preset")) + (if (song.notes.isNotBlank()) " · ${song.notes}" else ""), color=Muted, fontSize=11.sp)
            }
            TextButton(onClick={ if (i > 0) onChange(list.copy(songs = list.songs.toMutableList().also { java.util.Collections.swap(it, i, i - 1) })) }, enabled=i > 0) { Text("↑") }
            TextButton(onClick={ removing = i }) { Text("✕", color=Red) }
        }
    }
    var title by remember(list.id) { mutableStateOf("") }
    var notes by remember(list.id) { mutableStateOf("") }
    var preset by remember(list.id) { mutableStateOf(presets.firstOrNull()?.id) }
    var picking by remember { mutableStateOf(false) }
    OutlinedTextField(value=title,onValueChange={title=it.take(60)},label={Text(T("Brano", "Song"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    OutlinedTextField(value=notes,onValueChange={notes=it.take(300)},label={Text(T("Nota (capo, accordatura, solo…)", "Note (capo, tuning, solo…)"))},singleLine=true,modifier=Modifier.fillMaxWidth())
    Box {
        TextButton(onClick={ picking = true }) { Text(T("Preset: ", "Preset: ") + (presets.firstOrNull { it.id == preset }?.name ?: "—")) }
        DropdownMenu(expanded=picking, onDismissRequest={ picking = false }) {
            presets.forEach { p -> DropdownMenuItem(text={ Text(if (p.folder.isBlank()) p.name else "${p.folder} ▸ ${p.name}") }, onClick={ preset = p.id; picking = false }) }
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick={ onChange(list.copy(songs = list.songs + Setlist.Song(title.trim(), preset!!, notes.trim()))); title = ""; notes = "" },
            enabled=title.isNotBlank() && preset != null) { Text(T("Aggiungi brano", "Add song")) }
        TextButton(onClick={ deleting = true }) { Text(T("Elimina scaletta", "Delete setlist"), color=Red) }
    }
}

/** Offsets per guitar, applied on top of every preset loaded while the guitar is active. */
@Composable private fun GuitarSection(c: AmpedMidiController) {
    val guitars by c.guitars.collectAsState()
    val active by c.activeGuitar.collectAsState()
    Section(T("Profili chitarra", "Guitar profiles"))
    Text(T("Correzioni che si sommano a ogni preset caricato: un single coil chiede più gain e meno acuti di un humbucker. Il preset salvato non cambia.",
        "Corrections added to every preset you load: a single coil wants more gain and less top than a humbucker. The saved preset does not change."), color=Muted, fontSize=12.sp)
    FlowRowCompat {
        Chip(T("Nessuno", "None"), active == null) { c.chooseGuitar(null) }
        guitars.forEach { g -> Chip(g.name, active == g.id) { c.chooseGuitar(g.id) } }
    }
    val g = guitars.firstOrNull { it.id == active } ?: return
    fun change(x: GuitarProfile) { c.saveGuitars(guitars.map { if (it.id == g.id) x else it }) }
    OffsetSlider("Gain", g.gain, -40..40, ::knobSteps) { change(g.copy(gain = it)) }
    OffsetSlider("Bass", g.bass, -40..40, ::knobSteps) { change(g.copy(bass = it)) }
    OffsetSlider("Middle", g.middle, -40..40, ::knobSteps) { change(g.copy(middle = it)) }
    OffsetSlider("Treble", g.treble, -40..40, ::knobSteps) { change(g.copy(treble = it)) }
    OffsetSlider("Presence", g.presence, -40..40, ::knobSteps) { change(g.copy(presence = it)) }
    OffsetSlider(T("Acuti CabRig", "CabRig highs"), g.cabHigh, -80..80, ::cabDb) { change(g.copy(cabHigh = it)) }
}

private fun knobSteps(v: Int) = "%+.1f".format(java.util.Locale.US, v * 10f / 127)
private fun cabDb(v: Int) = "%+.1f dB".format(java.util.Locale.US, v / 12.75)
@Composable private fun OffsetSlider(label: String, value: Int, range: IntRange, unit: (Int) -> String, set: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween) {
        Text(label, color=Muted, fontSize=12.sp); Text(unit(value), color=Paper, fontSize=12.sp, fontWeight=FontWeight.Bold)
    }
    Slider(value=value.toFloat(), onValueChange={ set(it.toInt()) }, valueRange=range.first.toFloat()..range.last.toFloat(),
        colors=SliderDefaults.colors(thumbColor=Red, activeTrackColor=Red))
}

/** Offsets for tonight's room, added after the guitar's to every preset loaded. */
@Composable private fun VenueSection(c: AmpedMidiController) {
    val venues by c.venues.collectAsState()
    val active by c.activeVenue.collectAsState()
    var newName by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    Section(T("Profili sala", "Room profiles"))
    Text(T("Correzioni per il locale di stasera, sommate a ogni preset dopo quelle della chitarra. Valgono dal prossimo preset caricato e non cambiano quelli salvati.",
        "Corrections for tonight's room, added to every preset after the guitar's. They apply from the next preset you load and never change the saved ones."), color=Muted, fontSize=12.sp)
    FlowRowCompat {
        Chip(T("Nessuno", "None"), active == null) { c.chooseVenue(null) }
        venues.forEach { v -> Chip(v.name, active == v.id) { c.chooseVenue(v.id) } }
    }
    Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value=newName,onValueChange={newName=it.take(40)},label={Text(T("Nuova sala", "New room"))},singleLine=true,modifier=Modifier.weight(1f))
        OutlinedButton(onClick={ val id = System.currentTimeMillis().toString(); c.saveVenues(venues + VenueProfile(id, newName.trim())); c.chooseVenue(id); newName = "" },
            enabled=newName.isNotBlank() && venues.size < 50) { Text("+") }
    }
    val v = venues.firstOrNull { it.id == active } ?: return
    fun change(x: VenueProfile) { c.saveVenues(venues.map { if (it.id == v.id) x else it }) }
    OffsetSlider("Bass", v.bass, -40..40, ::knobSteps) { change(v.copy(bass = it)) }
    OffsetSlider("Treble", v.treble, -40..40, ::knobSteps) { change(v.copy(treble = it)) }
    OffsetSlider("Presence", v.presence, -40..40, ::knobSteps) { change(v.copy(presence = it)) }
    OffsetSlider(T("Riverbero", "Reverb"), v.reverb, -40..40, ::knobSteps) { change(v.copy(reverb = it)) }
    OffsetSlider(T("Bassi CabRig", "CabRig lows"), v.cabLow, -80..80, ::cabDb) { change(v.copy(cabLow = it)) }
    OffsetSlider(T("Acuti CabRig", "CabRig highs"), v.cabHigh, -80..80, ::cabDb) { change(v.copy(cabHigh = it)) }
    TextButton(onClick={ deleting = true }) { Text(T("Elimina sala", "Delete room"), color=Red) }
    if (deleting) ConfirmDialog(v.name, T("Eliminare questo profilo sala?", "Delete this room profile?"), T("Elimina", "Delete"), { deleting = false }) { c.chooseVenue(null); c.saveVenues(venues.filterNot { it.id == v.id }) }
}

/** AMP memories saved in the backups, each going back to the slot it came from. */
@Composable private fun AmpBackupSection(s: AmpState, c: AmpedMidiController) {
    val all by c.ampBackups.collectAsState()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<AmpBackup?>(null) }
    // what the slot holds right now is not something to go back to
    val useful = all.filterNot { s.ampStored[it.memory.slot] == it.memory.values && s.ampNames[it.memory.slot] == it.memory.label }
    if (useful.isEmpty()) return
    Section(T("Ripristino memorie AMP", "AMP memory restore"))
    Text(T("Contenuti precedenti degli slot AMP, letti prima di ogni scrittura. Il ripristino riscrive lo slot da cui vengono.", "Earlier contents of the AMP slots, read before every write. Restoring rewrites the slot they came from."), color=Muted, fontSize=12.sp)
    val date = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT) }
    (if (expanded) useful else useful.take(6)).forEach { b ->
        Row(verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("AMP ${b.memory.slot} · ${b.memory.label}", color=Paper)
                Text(if (b.file.startsWith("backup-originale")) T("copia originale inclusa nell'app", "original copy shipped with the app") else date.format(java.util.Date(b.at)), color=Muted, fontSize=11.sp)
            }
            OutlinedButton(onClick={ chosen = b }, enabled=s.synced && !s.busy) { Text(T("Ripristina", "Restore")) }
        }
    }
    if (useful.size > 6) TextButton(onClick={ expanded = !expanded }) { Text(if (expanded) T("Mostra meno", "Show fewer") else T("Mostra tutti (${useful.size})", "Show all (${useful.size})")) }
    chosen?.let { b -> OverwriteDialog("AMP ${b.memory.slot}", s.ampNames[b.memory.slot], b.memory.label, { chosen = null }) { c.restoreAmpBackup(b) } }
}

/** The three AMP and three CAB memories in one place: what is in them, swap, backups. */
@Composable private fun SlotManager(s: AmpState, c: AmpedMidiController) {
    Section(T("Memorie della pedaliera", "Pedal memories"))
    for (i in 1..3) Row(verticalAlignment=Alignment.CenterVertically) {
        Text("AMP $i", fontWeight=FontWeight.Bold, modifier=Modifier.width(56.dp))
        Text(s.ampNames[i] ?: T("da leggere", "not read yet"), color=Muted, modifier=Modifier.weight(1f))
        TextButton(onClick={ c.recallAmp(i) }, enabled=s.synced && !s.busy) { Text(T("Richiama", "Recall")) }
    }
    for (i in 1..3) Row(verticalAlignment=Alignment.CenterVertically) {
        Text("CAB $i", fontWeight=FontWeight.Bold, modifier=Modifier.width(56.dp))
        Text(s.cabNames[i] ?: T("da leggere", "not read yet"), color=Muted, modifier=Modifier.weight(1f))
        TextButton(onClick={ c.recallCab(i) }, enabled=s.synced && !s.busy) { Text(T("Richiama", "Recall")) }
    }
    var swap by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    Text(T("Scambia due canali AMP: ciascuno viene letto e salvato su disco prima, poi riscritto e riletto.", "Swap two AMP channels: each is read and saved to disk first, then written and read back."), color=Muted, fontSize=12.sp)
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf(1 to 2, 2 to 3, 1 to 3).forEach { (a, b) -> OutlinedButton(onClick={ swap = a to b }, enabled=s.synced && !s.busy, modifier=Modifier.weight(1f)) { Text("$a ↔ $b") } }
    }
    swap?.let { (a, b) -> AlertDialog(onDismissRequest={ swap = null }, title={ Text("AMP $a ↔ AMP $b") },
        text={ Text(T("Le due memorie vengono riscritte. Prima di scrivere salvo una copia di entrambe sul telefono.", "Both memories are rewritten. Before writing I save a copy of both on the phone.")) },
        confirmButton={ TextButton(onClick={ c.swapAmpSlots(a, b); swap = null }) { Text(T("Scambia", "Swap")) } },
        dismissButton={ TextButton(onClick={ swap = null }) { Text(T("Annulla", "Cancel")) } }) }
}
