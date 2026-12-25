package com.example.amped3controller

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The pedal's protocol: synchronisation, parameter writes, slot saves, DSP transfers and the
 * audition recovery. The USB pipe lives in [UsbHidLink], everything kept on the phone in
 * [LibraryStore], the IR fit in [IrConversion]. Historical class name retained; the transport
 * is vendor HID, not MIDI.
 */
class AmpedMidiController internal constructor(
    /** Null only in the unit tests, which have no Android and bring a simulated pedal. */
    private val androidContext: Context?, filesDir: File, asset: (String) -> String, openLink: (log: (String) -> Unit) -> HidLink) {
    constructor(context: Context) : this(context, context.filesDir,
        { name -> context.assets.open(name).bufferedReader().use { it.readText() } },
        { log -> UsbHidLink(context.getSystemService(Context.USB_SERVICE) as UsbManager, log) })

    private val context: Context get() = androidContext!!
    private val manager by lazy { context.getSystemService(Context.USB_SERVICE) as UsbManager }
    private val permissionAction by lazy { "${context.packageName}.USB_PERMISSION" }
    private val mutable = MutableStateFlow(AmpState())
    val state = mutable.asStateFlow()
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var deviceId: Int? = null
    private val commands = LinkedBlockingQueue<() -> Unit>()
    private val link = openLink(::log)
    private val profiles = FactoryProfiles(asset("cab_profiles.json"))
    private val operation = OperationGate()
    /** Conversions run on the phone only, so they never hold the pedal's gate. */
    private val computing = OperationGate()
    /** Guards the hand-over of [operation]: a command is accepted only by a live connection, and a
     *  closing one frees the gate and empties the queue in the same step. */
    private val queueLock = Any()
    @Volatile private var liveProfile: JSONObject? = null
    private val slotProfiles = mutableMapOf<Int, JSONObject>() // valid only in this uninterrupted USB session
    /** Cabinet Level steps the app took off for the loaded cabinet (see [LevelMatch]); zero
     *  whenever the level came from somewhere else: a slot, a preset, an audition, a reconnect. */
    @Volatile private var levelApplied = 0
    private var syncDeadline = 0L
    private val savedReports = linkedMapOf<String, String>()
    private val store = LibraryStore(filesDir, ::log)
    val presets = store.presets
    val customProfiles = store.customProfiles
    val recoveries = store.recoveries
    val cabinetPrefs = store.cabinetPrefs
    val setlists = store.setlists
    val guitars = store.guitars
    val venues = store.venues
    /** AMP memories found in the backups on the phone. */
    val ampBackups = store.ampBackups
    private val activeGuitarMutable = MutableStateFlow(store.readActive("guitar"))
    private val activeVenueMutable = MutableStateFlow(store.readActive("venue"))
    /** The guitar and the room whose offsets go on top of every preset loaded; null for none. */
    val activeGuitar = activeGuitarMutable.asStateFlow()
    val activeVenue = activeVenueMutable.asStateFlow()
    fun chooseGuitar(id: String?) { activeGuitarMutable.value = id; runCatching { store.writeActive(id, activeVenue.value) } }
    fun chooseVenue(id: String?) { activeVenueMutable.value = id; runCatching { store.writeActive(activeGuitar.value, id) } }
    /** The factory library, for curves and the lab. */
    val factory: FactoryProfiles get() = profiles
    /** Cabinets shipped with the app beyond the factory ones, fitted from licensed IRs or designed. */
    val builtin: List<LibraryCab> by lazy {
        runCatching { LibraryCab.parseList(asset("cab_library.json")) }
            .getOrElse { log("Libreria casse non leggibile: ${it.message}"); emptyList() }
    }

    private val conversionMutable = MutableStateFlow<Conversion?>(null)
    val conversion = conversionMutable.asStateFlow()
    private var registered = androidContext != null
    private val receiver by lazy { object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val d = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                permissionAction -> if (d != null && d.vendorId == AmpedProtocol.VID && d.productId == AmpedProtocol.PID) {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) open(d)
                    else mutable.update { it.copy(status = T("Permesso USB negato. Tocca Connetti per riprovare.", "USB permission denied. Tap Connect to retry.")) }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> connectToAmp()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (d?.deviceId == deviceId) disconnect()
            }
        }
    } }
    /** A value the pedal read back differently from what was written. The state is still in
     *  sync, it just is not the requested one, so this must not mark the pedal as unsynced. */
    private class NotAccepted(message: String) : IllegalStateException(message)

    init {
        // a profile left in the live DSP by a previous run must still be revertible after a
        // restart, which is the whole point of writing the snapshot to disk before sending
        if (store.auditionOutstanding()) mutable.update { it.copy(customLoaded = true, customName = store.auditionName()) }
        if (androidContext != null) {
            val filter = IntentFilter(permissionAction).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        store.seedOriginalBackup { asset("original_backup.json") }
    }
    private fun log(s: String) { mutable.update { it.copy(logs = (s + "\n" + it.logs).take(12000)) } }

    fun connectToAmp() {
        if (running.get()) { refresh(); return }
        val d = manager.deviceList.values.firstOrNull { it.vendorId == AmpedProtocol.VID && it.productId == AmpedProtocol.PID }
        if (d == null) {
            // in the demo there is nothing to sync: keep the demo instead of half-leaving it
            if (state.value.demo) { mutable.update { it.copy(status = T("DEMO · nessuna AMPED 3 collegata", "DEMO · no AMPED 3 connected")) }; return }
            val other = manager.deviceList.values.firstOrNull { it.vendorId == AmpedProtocol.VID }
            if (other != null) {
                // AMPED 1 and 2 share the vendor but not the protocol: say so and keep what is needed to add them
                log("Blackstar non supportata: PID %04x, %s, %d interfacce".format(other.productId, other.productName ?: "?", other.interfaceCount))
                mutable.update { it.copy(status = T("Pedaliera Blackstar riconosciuta (PID %04x) ma non ancora supportata: esporta la diagnostica e inviala".format(other.productId),
                    "Blackstar unit found (PID %04x) but not supported yet: export the diagnostics and send them".format(other.productId))) }
                return
            }
            mutable.update { it.copy(status = T("AMPED 3 non collegata · serve un cavo dati OTG", "AMPED 3 not connected · needs a USB data cable")) }; return
        }
        deviceId = d.deviceId
        if (manager.hasPermission(d)) open(d) else {
            mutable.update { it.copy(status = T("Autorizza l’accesso USB ad AMPED 3", "Allow USB access to AMPED 3")) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            manager.requestPermission(d, PendingIntent.getBroadcast(context, 0, Intent(permissionAction).setPackage(context.packageName), flags))
        }
    }
    private fun open(d: UsbDevice) = startWorker { (link as UsbHidLink).open(d) }
    /** Runs the pedal's thread on a link that [connect] opens; every exchange with the pedal happens there. */
    @Synchronized internal fun startWorker(connect: () -> Unit) {
        if (worker?.isAlive == true || !running.compareAndSet(false, true)) return
        worker = Thread({
            try {
                connect()
                savedReports.clear()
                liveProfile = null
                levelApplied = 0
                slotProfiles.clear()
                mutable.update { AmpState(connected = true, status = T("Lettura della pedaliera…", "Reading the pedal…"), logs = it.logs, customLoaded = store.auditionOutstanding(), customName = it.customName, computing = it.computing) }
                startSync()
                for (slot in 1..3) for (kind in listOf(0x14,0x15,4,5)) write(AmpedProtocol.packet(2,kind,slot,0))
                while (running.get()) {
                    commands.poll()?.invoke()
                    sendLive()
                    readReport()?.let(::receive)
                    val now = System.currentTimeMillis()
                    if (syncDeadline > 0 && now > syncDeadline) {
                        syncDeadline = 0
                        mutable.update { it.copy(synced = false, busy = false, status = T("Nessuna risposta completa. Tocca Sincronizza.", "No complete response. Tap Sync.")) }
                    }
                }
            } catch (e: Exception) {
                if (running.get()) { log("Errore: ${e.message}"); mutable.update { it.copy(connected = false, synced = false, busy = false, status = e.message ?: T("Errore USB", "USB error")) } }
            } finally {
                synchronized(queueLock) {
                    running.set(false)
                    commands.clear()
                    pendingPreset = null; pendingBoost = false; loadingPreset = null
                    live.clear(); dragStart.clear()
                    liveProfile = null
                    currentPreset.value = null
                    operation.end()
                }
                link.close()
            }
        }, "AMPED-HID").also { it.start() }
    }
    private fun write(bytes: ByteArray) = link.write(bytes)
    private fun readReport(): ByteArray? = link.read(running.get())
    private fun startSync() {
        syncDeadline = System.currentTimeMillis() + 4000
        mutable.update { it.copy(synced = false, amp = List(52){-1}, cab = List(84){-1}, status = T("Sincronizzazione…", "Syncing…")) }
        write(AmpedProtocol.packet(7))
        write(AmpedProtocol.packet(2,0x16,0,0)); write(AmpedProtocol.packet(2,6,0,0))
    }
    private fun receive(b: ByteArray) {
        val cmd = b[0].toInt() and 255
        log("← " + AmpedProtocol.hex(b).take(32))
        AmpedProtocol.chunk(b)?.let { chunk ->
            mutable.update { s ->
                val values = (if (chunk.cab) s.cab else s.amp).toMutableList()
                chunk.values.forEachIndexed { i, v -> values[chunk.offset+i] = v }
                val updated = if (chunk.cab) s.copy(cab = values) else s.copy(amp = values)
                val complete = updated.amp.none { it < 0 } && updated.cab.none { it < 0 }
                if (complete) { syncDeadline = 0; updated.copy(synced = true, status = T("AMPED 3 sincronizzata", "AMPED 3 in sync")) } else updated
            }
        }
        if (cmd == 2) {
            val kind = b[1].toInt() and 255; val slot = b[2].toInt() and 255; val len = b[3].toInt() and 255
            if (kind == 0x16 && slot in 1..3) mutable.update { it.copy(ampSlot = slot) }
            if (kind == 6 && slot in 1..3) {
                if (state.value.cabSlot != slot) { liveProfile = slotProfiles[slot]; levelApplied = 0 }
                mutable.update { it.copy(cabSlot = slot) }
            }
            if (slot in 1..3 && len in 1..60 && kind in listOf(4,5,0x14,0x15)) {
                savedReports["$kind:$slot:$len"] = AmpedProtocol.hex(b)
                if (kind == 0x15 && len == 15) noteStored(false, slot, mapOf("21:15" to AmpedProtocol.hex(b.copyOfRange(4, 19))))
                if (kind == 5) {
                    fun part(n: Int) = savedReports["5:$slot:$n"]?.substring(8, 8 + 2 * n)
                    val first = part(60); val rest = part(24)
                    if (first != null && rest != null) noteStored(true, slot, mapOf("5:60" to first, "5:24" to rest))
                }
                if (kind == 4 || kind == 0x14) {
                    val name = b.copyOfRange(4,4+len).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII)
                    mutable.update { if (kind == 4) it.copy(cabNames = it.cabNames + (slot to name)) else it.copy(ampNames = it.ampNames + (slot to name)) }
                }
                if (savedReports.size == 15) store.writeHardwareSnapshot(savedReports)
            }
        }
    }
    /** Remembers what a memory holds, so the screen can say whether the live sound was saved. */
    private fun noteStored(cab: Boolean, slot: Int, records: Map<String, String>) = mutable.update {
        if (cab) it.copy(cabStored = it.cabStored + (slot to Recovery.storedCab(records)))
        else it.copy(ampStored = it.ampStored + (slot to AmpedProtocol.decodeHex(records.getValue("21:15")).map { b -> b.toInt() and 255 }))
    }
    /** Reservation happens on the caller thread; unsolicited reports cannot release it.
     *  [afterSync] runs on the state read back after [action], to check what the pedal accepted.
     *  Returns whether the command was taken; when it was not, the status line says why. */
    private fun enqueue(label: String, requireSync: Boolean = true, afterSync: () -> Unit = {}, action: () -> Unit): Boolean = synchronized(queueLock) {
        val refusal = when {
            state.value.demo && !running.get() -> T("DEMO · nessuna pedaliera: niente inviato", "DEMO · no pedal: nothing sent")
            !running.get() -> T("AMPED 3 non collegata: niente inviato", "AMPED 3 not connected: nothing sent")
            requireSync && !state.value.synced -> if (operation.active) return false else T("Non sincronizzata: tocca Sincronizza", "Not in sync: tap Sync")
            !operation.begin() -> return false
            else -> null
        }
        if (refusal != null) { mutable.update { it.copy(status = refusal) }; return false }
        mutable.update { it.copy(busy = true, status = label) }
        commands.offer {
            try {
                action()
                syncNow()
                afterSync()
            } catch (e: NotAccepted) {
                log("Valore non accettato: ${e.message}")
                mutable.update { it.copy(status = e.message ?: "") }
            } catch (e: Exception) {
                log("Operazione non confermata: ${e.message}")
                currentPreset.value = null
                mutable.update { it.copy(synced = false, status = e.message ?: "USB error") }
            } finally {
                runCatching { store.refreshRecoveries() }
                val (preset, boost) = synchronized(queueLock) {
                    val waiting = pendingPreset to pendingBoost
                    pendingPreset = null; pendingBoost = false; loadingPreset = null
                    operation.end()
                    mutable.update { it.copy(busy = false) }
                    waiting
                }
                // what was asked on stage while this ran: the last song only, then the boost on top of it
                if (preset != null && preset.id != currentPreset.value) { applyLocal(preset); if (boost) toggleBoost() }
                else if (boost) toggleBoost()
            }
        }
    }
    private fun syncNow() {
        startSync()
        val end = System.currentTimeMillis() + 4000
        while (running.get() && !state.value.synced && System.currentTimeMillis() < end) {
            readReport()?.let(::receive)
        }
        check(running.get() && state.value.synced) { "Sincronizzazione non confermata" }
    }
    /** Compares the resynchronised state with what was written. A write the pedal ignores, or
     *  answers with a value of its own, is reported instead of being taken as done. */
    private fun requireAccepted(amp: Map<Int, Int>, cab: Map<Int, Int>) {
        val s = state.value
        val refused = amp.filter { (o, v) -> !AmpedProtocol.accepted(false, o, v, s.amp[o]) }.map { (o, v) -> "AMP $o: $v → ${s.amp[o]}" } +
            cab.filter { (o, v) -> !AmpedProtocol.accepted(true, o, v, s.cab[o]) }.map { (o, v) -> "CAB $o: $v → ${s.cab[o]}" }
        if (refused.isNotEmpty()) throw NotAccepted(T("La pedaliera non ha accettato ${refused.joinToString()}", "The pedal did not accept ${refused.joinToString()}"))
    }
    fun refresh() = enqueue("Sincronizzazione…", false) { }

    // --- a fader heard while it moves -----------------------------------------------------

    private val live = ConcurrentHashMap<Pair<Boolean, Int>, Int>()
    private val dragStart = ConcurrentHashMap<Pair<Boolean, Int>, Int>()

    /** A value on its way while a fader is being dragged. Only the newest per parameter is kept and
     *  the pedal's thread sends at most one round per read, so a fast drag cannot flood the link.
     *  Nothing is confirmed here: [setParameter], at the end of the drag, writes and reads back. */
    fun previewParameter(cab: Boolean, offset: Int, value: Int) {
        if (!running.get() || !state.value.synced || operation.active) return
        val key = cab to offset
        (if (cab) state.value.cab else state.value.amp).getOrNull(offset)?.takeIf { it in 0..255 }?.let { dragStart.putIfAbsent(key, it) }
        live[key] = value
    }
    private fun sendLive() {
        for (key in live.keys.toList()) live.remove(key)?.let { write(AmpedProtocol.parameter(key.first, key.second, it)) }
    }

    fun setParameter(cab: Boolean, offset: Int, value: Int) {
        live.remove(cab to offset)
        val before = dragStart.remove(cab to offset) ?: (if (cab) state.value.cab else state.value.amp).getOrNull(offset) ?: -1
        enqueue("Aggiornamento…",
            afterSync = { if (cab) requireAccepted(emptyMap(), mapOf(offset to value)) else requireAccepted(mapOf(offset to value), emptyMap()) }) {
            write(AmpedProtocol.parameter(cab, offset, value))
            if (before in 0..255 && before != value) history.update { (it + Change(cab, offset, before, value)).takeLast(50) }
        }
    }

    // --- undo and snapshots ---------------------------------------------------------------

    /** One knob move, with the value it replaced. */
    data class Change(val cab: Boolean, val offset: Int, val before: Int, val after: Int)
    /** Knob moves made in this session, oldest first; cleared when a whole sound is loaded. */
    val history = MutableStateFlow<List<Change>>(emptyList())

    /** Puts back the value the last knob move replaced. Only knobs: a cabinet or preset load
     *  clears the history, because its coefficients cannot be read back to be undone. */
    fun undo() {
        val last = history.value.lastOrNull() ?: return
        enqueue(T("Annulla…", "Undo…"), afterSync = {
            if (last.cab) requireAccepted(emptyMap(), mapOf(last.offset to last.before)) else requireAccepted(mapOf(last.offset to last.before), emptyMap())
        }) {
            write(AmpedProtocol.parameter(last.cab, last.offset, last.before))
            history.update { it.dropLast(1) }
        }
    }

    /** Two quick memories of the whole sound, A and B, to compare while tweaking. In memory only. */
    val snapshots = MutableStateFlow<Map<String, LocalPreset>>(emptyMap())

    fun takeSnapshot(label: String) {
        val s = state.value
        if (!s.synced) return
        val dsp = liveProfile?.takeIf { listOf(it.getInt("cab"), it.getInt("mic"), it.getInt("axis")) == s.cab.take(3) }
        snapshots.update { it + (label to LocalPreset("snap-$label", label, s.amp, s.cab, 0, dsp?.toString())) }
    }

    /**
     * Writes the snapshot's knobs back. Its coefficients are sent only when they are known and differ
     * from what is loaded: a snapshot of an unknown custom cabinet restores the knobs and leaves the
     * cabinet alone rather than replacing it with the factory one of the same index.
     */
    fun recallSnapshot(label: String) {
        val p = snapshots.value[label] ?: return
        val ampOffsets = listOf(0,1,2,3,4,5,6,7,8,22,24,25,26,27,28,33)
        val dsp = p.dsp?.let { JSONObject(it) }
        if (dsp != null && refusesPayload(dsp)) return
        enqueue(T("Richiamo istantanea $label…", "Recalling snapshot $label…"), afterSync = {
            requireAccepted(ampOffsets.associateWith { p.amp[it] }, AmpedProtocol.cabPresetOffsets.associateWith { p.cab[it] })
        }) {
            for (i in ampOffsets) write(AmpedProtocol.parameter(false, i, p.amp[i]))
            val status = (state.value.amp[AmpedProtocol.AMP_STATUS] and AmpedProtocol.AMP_BOOST_BIT.inv()) or (p.amp[AmpedProtocol.AMP_STATUS] and AmpedProtocol.AMP_BOOST_BIT)
            write(AmpedProtocol.parameter(false, AmpedProtocol.AMP_STATUS, status))
            if (dsp != null && liveProfile?.toString() != dsp.toString()) {
                write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, 0))
                transfer(dsp)
            }
            for (i in AmpedProtocol.cabPresetOffsets) write(AmpedProtocol.parameter(true, i, p.cab[i]))
            levelApplied = 0
            history.value = emptyList()
            currentPreset.value = null
        }
    }
    fun recallCab(slot: Int) = enqueue("Cambio CabRig…") {
        require(slot in 1..3)
        write(AmpedProtocol.packet(2, 1, slot, 0))
        liveProfile = slotProfiles[slot]
        levelApplied = 0
        currentPreset.value = null
    }
    fun recallAmp(slot: Int) = enqueue("Cambio canale…") {
        require(slot in 1..3)
        write(AmpedProtocol.packet(2, 0x11, slot, 0))
        currentPreset.value = null
    }
    fun chooseCab(cab: Int, mic: Int, axis: Int) {
        val p = profiles.find(cab,mic,axis) ?: return
        val key = FactoryProfiles.key(cab, mic, axis)
        val target = if (levelMatch) LevelMatch.steps(profiles.correctionDb(key)) else 0
        var plan: LevelMatch.Plan? = null
        enqueue("Caricamento CabRig…", afterSync = { plan?.let(::settleLevel) }) {
            currentPreset.value = null
            plan = loadLevelled(p, target)
            store.noteRecent(key)
        }
    }

    /**
     * Sends a profile with the cabinet level its loudness correction asks for. The level goes
     * down before a louder cabinet is sent and up only after a quieter one is in place, so the
     * louder of the two never plays at the higher level, not even for the length of a transfer.
     * Returns the plan, for [settleLevel]. Until that runs the applied correction counts as
     * zero, so a failure halfway can only make the next level lower.
     */
    private fun loadLevelled(p: JSONObject, target: Int): LevelMatch.Plan {
        val now = state.value.cab[AmpedProtocol.CAB_CABINET_LEVEL]
        val plan = LevelMatch.plan(now, levelApplied, target)
        levelApplied = 0
        if (plan.level < now) write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, plan.level))
        transfer(p)
        if (plan.level > now) write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, plan.level))
        return plan
    }

    /** Records the correction from the level the pedal reports, not the one written, and says
     *  so if the pedal did not take it. */
    private fun settleLevel(plan: LevelMatch.Plan) {
        val actual = state.value.cab[AmpedProtocol.CAB_CABINET_LEVEL]
        levelApplied = minOf(0, actual - plan.own)
        requireAccepted(emptyMap(), mapOf(AmpedProtocol.CAB_CABINET_LEVEL to plan.level))
    }

    fun toggleFavoriteCabinet(key: String) = store.toggleFavorite(key)

    /** Whether loading a cabinet levels its volume against the quietest factory cabinet. */
    val levelMatch: Boolean get() = store.cabinetPrefs.value.levelMatch
    /** Takes effect at the next cabinet loaded; nothing is written to the pedal here. */
    fun setLevelMatch(on: Boolean) = store.setLevelMatch(on)
    /** The correction levelling would apply to a profile, in dB; zero when unreadable. */
    fun correctionDb(custom: CustomProfile): Double =
        com.example.amped3controller.dsp.CabProfile.decode(custom.header, custom.chunks)?.let { profiles.correctionDb(it) } ?: 0.0
    fun applyEqPreset(name: String) {
        val preset = AmpedProtocol.eqPresets[name] ?: return
        enqueue("Equalizzazione…", afterSync = { requireAccepted(emptyMap(), preset) }) {
            preset.forEach { (offset, value) -> write(AmpedProtocol.parameter(true, offset, value)) }
        }
    }
    fun saveAmpHardware(slot: Int, name: String) {
        saveHardware(false, slot, name)
    }
    fun saveCabHardware(slot: Int, name: String) {
        saveHardware(true, slot, name)
    }
    private fun awaitReport(timeout: Long = 3500, matches: (ByteArray) -> Boolean): ByteArray {
        val deadline = System.currentTimeMillis() + timeout
        while (running.get() && System.currentTimeMillis() < deadline) {
            val report = readReport() ?: continue
            if (matches(report)) return report
            receive(report)
        }
        error(T("Timeout risposta USB: salvataggio non confermato", "USB response timed out: save not confirmed"))
    }
    private fun readStored(cab: Boolean, slot: Int): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (kind in if (cab) listOf(4, 5) else listOf(0x14, 0x15)) {
            write(AmpedProtocol.packet(2, kind, slot, 0))
            repeat(if (kind == 5) 2 else 1) {
                val b = awaitReport { it[0] == 2.toByte() && (it[1].toInt() and 255) == kind && (it[2].toInt() and 255) == slot && (it[3].toInt() and 255) in 1..60 }
                val count = b[3].toInt() and 255
                result["$kind:$count"] = AmpedProtocol.hex(b.copyOfRange(4, 4 + count))
                savedReports["$kind:$slot:$count"] = AmpedProtocol.hex(b)
            }
        }
        check(result.size == if (cab) 3 else 2) { T("Backup slot incompleto", "Incomplete slot backup") }
        noteStored(cab, slot, result)
        return result
    }
    private fun saveHardware(cab: Boolean, slot: Int, name: String) {
        if (!state.value.synced || state.value.busy || slot !in 1..3) return
        val encodedName = try { AmpedProtocol.saveNamePacket(cab, slot, name) } catch (e: IllegalArgumentException) {
            mutable.update { it.copy(status = e.message ?: T("Nome non valido", "Invalid name")) }; return
        }
        enqueue(T("Backup prima del salvataggio…", "Backing up before saving…")) {
            // the pedal stores its live state, and a panel knob does not always report its move: read it now
            syncNow()
            val snapshot = state.value
            if (cab) {
                val dsp = liveProfile
                if (dsp == null || triple(dsp) != snapshot.cab.take(3)) throw NotAccepted(T("Applica prima una cassa nota: il DSP attuale è sconosciuto", "Load a known cabinet first: the live DSP is unknown"))
                requireFactoryPoles(dsp)
            }
            val previous = readStored(cab, slot)
            val oldDsp = if (cab) requireSlotDsp(slot, previous) else null
            store.writeBackup("backup-before-save", JSONObject().put("kind", if (cab) "cab" else "amp").put("slot", slot)
                .put("stored", JSONObject(previous as Map<*, *>)).put("dsp", oldDsp)
                .put("liveAmp", JSONArray(snapshot.amp)).put("liveCab", JSONArray(snapshot.cab)))
            if (cab) write(AmpedProtocol.packet(0xaf, slot - 1, 0, 0))
            else write(AmpedProtocol.saveAmpPacket(slot, snapshot.amp))
            write(encodedName)
            if (cab) awaitReport { (it[0].toInt() and 255) == 0xaf && (it[1].toInt() and 255) == slot - 1 }
            val verified = rereadUntil(cab, slot) { if (cab) Recovery.verifyCab(it, name, snapshot.cab) else Recovery.verifyAmp(it, name, snapshot.amp) }
            check(verified) { "Lo slot riletto non coincide: conserva il backup, non ripetere il salvataggio" }
            log("Slot $slot verificato: nome e ${if (cab) "84 parametri CabRig" else "tutti i 15 byte AMP memorizzati"}")
            mutable.update { if (cab) it.copy(cabNames = it.cabNames + (slot to name)) else it.copy(ampNames = it.ampNames + (slot to name)) }
            if (cab) slotProfiles[slot] = liveProfile!!
        }
    }
    /** Rereads a slot until it matches, for up to four seconds: right after a save the pedal can still answer with the old content. */
    private fun rereadUntil(cab: Boolean, slot: Int, matches: (Map<String, String>) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 4000
        while (running.get()) {
            if (matches(readStored(cab, slot))) return true
            if (System.currentTimeMillis() >= deadline) return false
        }
        return false
    }
    private fun triple(p: JSONObject) = listOf(p.getInt("cab"), p.getInt("mic"), p.getInt("axis"))
    /** Selectors, header and chunks: what actually goes to the pedal, whatever else the JSON carries. */
    private fun sameProfile(a: JSONObject?, b: JSONObject): Boolean = a != null && triple(a) == triple(b) &&
        a.getString("header") == b.getString("header") && a.getJSONArray("chunks").toString() == b.getJSONArray("chunks").toString()

    /**
     * A memory is recalled at power-on with nobody near the volume, so it only takes a filter bank
     * Blackstar ships. Moved poles have never been tried on the pedal: they can be auditioned, not
     * stored. The bank is compared here because a flag in an imported file proves nothing.
     */
    fun storable(header: String, chunks: List<String>): Boolean {
        val v = com.example.amped3controller.dsp.CabProfile.decode(header, chunks) ?: return false
        return profiles.keys.any { com.example.amped3controller.dsp.CabProfile.samePoleBank(v, profiles.values(it)) }
    }
    private fun unprovenPoles() = T("Profilo ad alta fedeltà: si può solo ascoltare. I suoi filtri non sono mai stati provati sulla pedaliera, quindi non lo scrivo in memoria.",
        "High fidelity profile: listening only. Its filters have never been tried on the pedal, so it is not written to a memory.")
    private fun requireFactoryPoles(dsp: JSONObject) {
        val chunks = dsp.getJSONArray("chunks")
        if (!storable(dsp.getString("header"), (0 until chunks.length()).map { chunks.getString(it) })) throw NotAccepted(unprovenPoles())
    }

    /** User explicitly identifies a factory slot. This reads only; custom slots must not use it,
     *  because selector indices alone cannot recover custom coefficients. */
    fun confirmFactorySlot(slot: Int) = enqueue("Backup della cassa originale nel banco $slot…") {
        require(slot in 1..3)
        val records = readStored(true, slot)
        val cab = Recovery.storedCab(records)
        val dsp = profiles.find(cab[0], cab[1], cab[2]) ?: error("Profilo originale sconosciuto")
        store.writeBackup("backup-factory", JSONObject().put("kind", "cab").put("slot", slot)
            .put("stored", JSONObject(records as Map<*, *>)).put("dsp", dsp)
            .put("provenance", "factory-confirmed-by-user"))
        slotProfiles[slot] = dsp
        log("Backup parametri e profilo originale banco $slot salvato; nessuna scrittura USB")
    }
    fun confirmCustomSlot(custom: CustomProfile, slot: Int) = enqueue("Backup del custom già presente nel banco $slot…") {
        require(slot in 1..3)
        val records = readStored(true, slot)
        val values = Recovery.storedCab(records)
        check(values.take(3) == listOf(custom.cab, custom.mic, custom.axis)) { "Il template del banco non coincide con quello del custom" }
        val dsp = Recovery.validateProfile(custom.transferJson())
        store.writeBackup("backup-custom-confirmed", JSONObject().put("kind", "cab").put("slot", slot)
            .put("stored", JSONObject(records as Map<*, *>)).put("dsp", dsp).put("provenance", "custom-identity-confirmed-by-user"))
        slotProfiles[slot] = dsp
    }
    private fun requireSlotDsp(slot: Int, stored: Map<String, String>): JSONObject {
        val known = slotProfiles[slot]
            ?: error("Backup DSP dello slot assente: impossibile sovrascrivere garantendo il ripristino. Se è una cassa originale, confermala nella pagina Preset; per un custom occorre identificarne il profilo esatto.")
        val values = Recovery.storedCab(stored)
        check(values.take(3) == listOf(known.getInt("cab"), known.getInt("mic"), known.getInt("axis"))) { "Slot modificato esternamente: backup DSP non valido" }
        return known
    }
    private fun transfer(p: JSONObject) {
        Recovery.validateProfile(p)
        liveProfile = null
        write(AmpedProtocol.parameter(true,0,p.getInt("cab")))
        write(AmpedProtocol.parameter(true,1,p.getInt("mic")))
        write(AmpedProtocol.parameter(true,2,p.getInt("axis")))
        write(AmpedProtocol.decodeHex(p.getString("header")))
        val chunks = p.getJSONArray("chunks")
        DspTransfer.run((0 until chunks.length()).map { AmpedProtocol.decodeHex(chunks.getString(it)) },
            ::write, ::readReport, ::receive, { running.get() })
        liveProfile = JSONObject(p.toString())
    }
    @Synchronized fun saveLocal(name: String, folder: String = "") {
        val s = state.value
        if (!s.synced || s.busy || name.isBlank()) return
        val dsp = liveProfile?.takeIf { listOf(it.getInt("cab"),it.getInt("mic"),it.getInt("axis")) == s.cab.take(3) } ?: run {
            mutable.update { it.copy(status = "Profilo DSP attuale sconosciuto: applica una cassa o un custom prima di salvare il preset locale") }; return
        }
        val preset = LocalPreset(System.currentTimeMillis().toString(), name.trim().take(60), s.amp, s.cab, s.ampSlot, dsp.toString(), folder = folder.trim().take(40))
        runCatching { store.addPreset(preset) }.onFailure { e -> mutable.update { it.copy(status = "Salvataggio locale fallito: ${e.message}") } }
    }
    fun applyLocal(original: LocalPreset) {
        val p = original.corrected(guitars.value.firstOrNull { it.id == activeGuitar.value }, venues.value.firstOrNull { it.id == activeVenue.value })
        val coeff = p.dsp?.let { JSONObject(it) } ?: profiles.find(p.cab[0],p.cab[1],p.cab[2]) ?: return
        if (p.scope != "amp" && refusesPayload(coeff)) return
        val ampOffsets = listOf(0,1,2,3,4,5,6,7,8,22,24,25,26,27,28,33)
        val expectedAmp = if (p.scope != "cab") ampOffsets.associateWith { p.amp[it] } + (AmpedProtocol.AMP_STATUS to p.amp[AmpedProtocol.AMP_STATUS]) else emptyMap()
        val expectedCab = if (p.scope != "amp") AmpedProtocol.cabPresetOffsets.associateWith { p.cab[it] } else emptyMap()
        if (state.value.demo) {
            // no pedal: show the preset on screen so the stage view can be tried, and say nothing was sent
            mutable.update { it.copy(amp = if (p.scope != "cab") p.amp else it.amp, cab = if (p.scope != "amp") p.cab else it.cab,
                status = T("DEMO · ${p.name}: mostrato, niente inviato", "DEMO · ${p.name}: shown, nothing sent")) }
            currentPreset.value = original.id
            return
        }
        synchronized(queueLock) {
            // a second press while the pedal is busy: the last song asked for wins, nothing is lost
            if (running.get() && operation.active) {
                if (pendingPreset != null || loadingPreset != original.id) pendingPreset = original
                mutable.update { it.copy(status = T("In coda: ${original.name}", "Next up: ${original.name}")) }
                return
            }
            // asking again for the preset already loaded sends everything, in case the pedal lost it
            val everything = currentPreset.value == original.id
            // not in sync is not a reason to refuse a song: the command starts by reading the pedal
            val taken = enqueue(T("Caricamento ${p.name}…", "Loading ${p.name}…"), requireSync = false, afterSync = { requireAccepted(expectedAmp, expectedCab) }) {
                currentPreset.value = null
                syncNow()
                /** Writes only what differs from the state just read, unless [all]. */
                fun put(cab: Boolean, values: Map<Int, Int>, all: Boolean = everything) {
                    val now = if (cab) state.value.cab else state.value.amp
                    values.forEach { (o, v) -> if (all || now[o] != v) write(AmpedProtocol.parameter(cab, o, v)) }
                }
                if (p.scope != "cab") {
                    val before = state.value.amp
                    if (p.ampSlot in 1..3 && (everything || state.value.ampSlot != p.ampSlot)) {
                        write(AmpedProtocol.packet(2,0x11,p.ampSlot,0))
                        syncNow()
                        put(false, listOf(9, AmpedProtocol.AMP_POWER).associateWith { before[it] })
                    }
                    put(false, ampOffsets.associateWith { p.amp[it] })
                    put(false, mapOf(AmpedProtocol.AMP_STATUS to withBoost(state.value.amp[AmpedProtocol.AMP_STATUS], p.amp[AmpedProtocol.AMP_STATUS])))
                }
                if (p.scope != "amp") {
                    val same = !everything && sameProfile(liveProfile, coeff) && triple(coeff) == state.value.cab.take(3)
                    if (!same) transfer(coeff)
                    put(true, AmpedProtocol.cabPresetOffsets.associateWith { p.cab[it] }, all = !same)
                    levelApplied = 0
                }
                history.value = emptyList()
                currentPreset.value = original.id
            }
            if (taken) loadingPreset = original.id
        }
    }
    /** [status] with only the boost bit taken from [other]; the pedal sets the rest itself. */
    private fun withBoost(status: Int, other: Int) = (status and AmpedProtocol.AMP_BOOST_BIT.inv()) or (other and AmpedProtocol.AMP_BOOST_BIT)

    /** The preset being loaded, and what was asked for in the meantime; guarded by [queueLock]. */
    private var loadingPreset: String? = null
    private var pendingPreset: LocalPreset? = null
    private var pendingBoost = false
    /** The local preset loaded last, for the stage screen; null when something else replaced it. */
    val currentPreset = MutableStateFlow<String?>(null)

    /** The solo switch: flips the boost of the live sound, whatever the song. Pressed while a song
     *  is loading it acts on that song, once loaded. */
    fun toggleBoost() {
        if (state.value.demo) {
            mutable.update { it.copy(amp = it.amp.mapIndexed { i, v -> if (i == AmpedProtocol.AMP_STATUS) v xor AmpedProtocol.AMP_BOOST_BIT else v }) }
            return
        }
        synchronized(queueLock) {
            if (running.get() && operation.active) { pendingBoost = !pendingBoost; return }
            var wanted = 0
            enqueue("Boost…", requireSync = false, afterSync = { requireAccepted(mapOf(AmpedProtocol.AMP_STATUS to wanted), emptyMap()) }) {
                syncNow()
                wanted = state.value.amp[AmpedProtocol.AMP_STATUS] xor AmpedProtocol.AMP_BOOST_BIT
                write(AmpedProtocol.parameter(false, AmpedProtocol.AMP_STATUS, wanted))
            }
        }
    }

    /** Stores the live sound in a preset that already exists; the old one can be put back. */
    fun updatePresetSound(id: String): Boolean {
        val s = state.value
        fun refuse(why: String): Boolean { mutable.update { it.copy(status = why) }; return false }
        val old = presets.value.firstOrNull { it.id == id } ?: return false
        if (!s.synced || s.busy) return false
        // the corrections are added again at every load: stored in the preset they would count twice
        if (activeGuitar.value != null || activeVenue.value != null)
            return refuse(T("Togli prima la correzione di chitarra e sala, poi ricarica il preset e aggiornalo", "Turn the guitar and room corrections off first, then reload the preset and update it"))
        val dsp = liveProfile?.takeIf { triple(it) == s.cab.take(3) }
        if (dsp == null && old.scope != "amp") return refuse(T("Profilo DSP attuale sconosciuto: applica prima una cassa", "The live DSP profile is unknown: load a cabinet first"))
        return runCatching {
            store.replaceSound(id, old.copy(amp = s.amp, cab = s.cab, ampSlot = s.ampSlot, dsp = dsp?.toString() ?: old.dsp))
            currentPreset.value = id
            mutable.update { it.copy(status = T("${old.name} aggiornato con il suono attuale", "${old.name} updated with the current sound")) }
        }.onFailure { e -> refuse(e.message ?: "") }.isSuccess
    }

    fun deletePreset(id: String) = runCatching { store.deletePreset(id) }.onFailure { e -> mutable.update { it.copy(status = e.message ?: "") } }
    fun undoPresetChange() = runCatching { store.undoChange() }.getOrDefault(false)
    fun updatePreset(id: String, name: String, folder: String, notes: String) = runCatching {
        store.updatePreset(id) { it.copy(name = name.trim().take(60).ifBlank { it.name }, folder = folder.trim().take(40), notes = notes.take(500)) }
    }.onFailure { e -> mutable.update { it.copy(status = e.message ?: "") } }
    fun saveSetlists(list: List<Setlist>) = runCatching { store.saveSetlists(list) }
    fun saveGuitars(list: List<GuitarProfile>) = runCatching { store.saveGuitars(list) }
    fun saveVenues(list: List<VenueProfile>) = runCatching { store.saveVenues(list) }

    /**
     * Exchanges two AMP slots. The pedal stores its live state, so each half loads one slot's stored
     * values live and saves them into the other, with the usual backup read first and the readback
     * check after. Both originals are on disk before the first write, and if either half fails the
     * memories already rewritten get their original content back.
     */
    fun swapAmpSlots(a: Int, b: Int) {
        if (a == b || a !in 1..3 || b !in 1..3) return
        enqueue(T("Scambio AMP $a ↔ $b…", "Swapping AMP $a ↔ $b…")) {
            syncNow()
            val storedA = readStored(false, a); val storedB = readStored(false, b)
            val memoryA = AmpMemory.of(a, storedA); val memoryB = AmpMemory.of(b, storedB)
            store.writeBackup("backup-before-swap", JSONObject().put("kind", "amp").put("slots", JSONArray(listOf(a, b)))
                .put("storedA", JSONObject(storedA as Map<*, *>)).put("storedB", JSONObject(storedB as Map<*, *>)))
            rewriteAmp(listOf(memoryA.copy(slot = b), memoryB.copy(slot = a)), listOf(memoryB, memoryA))
            log("AMP $a e $b scambiati e verificati")
        }
    }

    /** Writes back an AMP memory found in a backup, into the slot it came from. */
    fun restoreAmpBackup(backup: AmpBackup) {
        val slot = backup.memory.slot
        enqueue(T("Ripristino AMP $slot…", "Restoring AMP $slot…")) {
            syncNow()
            val stored = readStored(false, slot)
            store.writeBackup("backup-before-save", JSONObject().put("kind", "amp").put("slot", slot)
                .put("stored", JSONObject(stored as Map<*, *>)).put("replacedBy", backup.file))
            rewriteAmp(listOf(backup.memory), listOf(AmpMemory.of(slot, stored)))
            log("AMP $slot ripristinato e verificato")
        }
    }

    /**
     * Rewrites AMP memories; [originals] holds the current content of each, in the same order. Saving
     * goes through the live sound, so afterwards the slot in use is recalled, with the edits that had
     * not been saved, the Master and the power put back on top.
     */
    private fun rewriteAmp(wanted: List<AmpMemory>, originals: List<AmpMemory>) {
        val before = state.value
        val edited = before.ampModified
        val touched = ArrayList<AmpMemory>()
        fun restoreLive() {
            if (before.ampSlot in 1..3) { write(AmpedProtocol.packet(2, 0x11, before.ampSlot, 0)); syncNow() }
            val offsets = listOf(9, AmpedProtocol.AMP_POWER, AmpedProtocol.AMP_REVERB_ON) + if (edited) AmpedProtocol.ampStoredOffsets.values else emptyList()
            for (o in offsets) if (state.value.amp[o] != before.amp[o]) write(AmpedProtocol.parameter(false, o, before.amp[o]))
            val status = withBoost(state.value.amp[AmpedProtocol.AMP_STATUS], before.amp[AmpedProtocol.AMP_STATUS])
            if (status != state.value.amp[AmpedProtocol.AMP_STATUS]) write(AmpedProtocol.parameter(false, AmpedProtocol.AMP_STATUS, status))
            currentPreset.value = null
        }
        try {
            wanted.forEachIndexed { i, m -> touched += originals[i]; writeAmpMemory(m) }
        } catch (e: Exception) {
            log("Scrittura AMP non riuscita: ${e.message}")
            val back = runCatching { touched.forEach { if (!it.matches(readStored(false, it.slot))) writeAmpMemory(it) }; restoreLive() }
            if (back.isSuccess) throw NotAccepted(T("Scrittura non riuscita: le memorie AMP sono state riportate com'erano", "The write failed: the AMP memories were put back as they were"))
            error(T("Scrittura AMP non riuscita e non annullata. Il contenuto originale è nei backup: ripristinalo dalla pagina Preset.", "The AMP write failed and could not be undone. The original content is in the backups: restore it from the Presets page."))
        }
        restoreLive()
    }
    /** One memory: load its values live, check they are live, save, name, reread. */
    private fun writeAmpMemory(m: AmpMemory) {
        write(AmpedProtocol.packet(2, 0x11, m.slot, 0)); syncNow()
        AmpedProtocol.ampStoredOffsets.forEach { (byte, o) -> if (state.value.amp[o] != m.values[byte]) write(AmpedProtocol.parameter(false, o, m.values[byte])) }
        syncNow()
        check(AmpedProtocol.ampStoredMatches(m.values, state.value.amp)) { "AMP ${m.slot}: valori live non accettati, nulla salvato" }
        write(AmpedProtocol.saveAmpPacket(m.slot, state.value.amp))
        write(AmpedProtocol.restoreAmpNamePacket(m.slot, m.name))
        check(rereadUntil(false, m.slot) { m.matches(it) }) { "AMP ${m.slot}: riletto diverso" }
        mutable.update { it.copy(ampNames = it.ampNames + (m.slot to m.label)) }
    }
    /** Stato dimostrativo per ispezionare l'interfaccia senza pedaliera, ad esempio su emulatore.
     *  Non e' inventato: sono i byte letti dall'AMPED 3 il 21 settembre 2026, cassa 4x12 Classic UK
     *  con microfono a nastro 160 fuori asse. Nessun comando parte: senza USB aperta enqueue non fa nulla. */
    fun enableDemo() {
        if (running.get()) return
        val amp = listOf(104, 60, 58, 43, 81, 51, 76, 55, 65, 110, 102, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 2, 0, 1, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 13, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val cab = listOf(20, 5, 1, 77, 31, 0, 0, 45, 127, 0, 1, 98, 0, 127, 156, 0, 0, 143, 0, 0, 24, 176, 30, 0, 0, 133, 1, 134, 17, 0, 0, 88, 93, 0, 0, 78, 127, 0, 1, 113, 0, 127, 122, 0, 127, 161, 0, 0, 0, 161, 127, 0, 0, 140, 1, 109, 1, 71, 0, 0, 1, 0, 0, 0, 0, 105, 1, 96, 0, 0, 89, 0, 0, 123, 0, 0, 0, 155, 0, 0, 0, 157, 1, 95)
        mutable.update {
            AmpState(connected = true, synced = true, status = "DEMO · 4x12 Classic UK",
                amp = amp, cab = cab, ampSlot = 1, cabSlot = 3,
                ampNames = mapOf(1 to "Clean", 2 to "New American Jesus", 3 to "New American Jesus"),
                cabNames = mapOf(1 to "Balanced 4x12", 2 to "Modern USA", 3 to "USA Combo"),
                logs = it.logs, demo = true)
        }
        // the demo cabinet is a factory one, so its DSP profile is known: presets, setlists and the stage view work too
        liveProfile = profiles.find(cab[0], cab[1], cab[2])?.let { JSONObject(it.toString()) }
    }

    // --- impulse response conversion -----------------------------------------------------

    /** The last WAV picked, kept so it can be fitted again with other options without the picker. */
    private var lastIr: Pair<ByteArray, String>? = null
    val lastIrName: String? get() = lastIr?.second

    /** Options the next WAV will be fitted with; the picker in MainActivity reads them. */
    val irOptions = MutableStateFlow(IrOptions())
    /** A recipe the user asked to edit again, picked up by the lab. */
    val labRecipe = MutableStateFlow<Recipe?>(null)

    private val batchMutable = MutableStateFlow<List<String>>(emptyList())
    /** One line per file of the last batch conversion. */
    val batchReport = batchMutable.asStateFlow()

    /** Runs the arithmetic off the USB queue: it must not wait behind hardware commands, and it
     *  has to work with no pedal attached. The result is never sent anywhere until the user asks. */
    private fun compute(label: String, work: () -> Conversion) {
        if (!computing.begin()) return
        mutable.update { it.copy(computing = true, status = label) }
        Thread {
            val outcome = runCatching(work)
            computing.end()
            outcome.onSuccess { c ->
                conversionMutable.value = c
                mutable.update { it.copy(computing = false, status =
                    if (c.verdict.passed) T("Conversione pronta", "Conversion ready")
                    else T("Conversione rifiutata dai controlli", "Conversion refused by the checks")) }
            }.onFailure { e ->
                conversionMutable.value = null
                mutable.update { it.copy(computing = false, status = e.message ?: T("Conversione fallita", "Conversion failed")) }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun convertIr(bytes: ByteArray, source: String, options: IrOptions = IrOptions()) {
        lastIr = bytes to source
        compute(T("Conversione della risposta…", "Converting the impulse response…")) {
            IrConversion.convert(bytes, source, state.value.cab, profiles, options)
        }
    }

    /** The same WAV again with different options: channel, length, pole bank. */
    fun reconvertIr(options: IrOptions) {
        val (bytes, source) = lastIr ?: return
        convertIr(bytes, source, options)
    }

    /** A cabinet from the lab: blend, shape, or both. */
    fun design(recipe: Recipe, name: String) {
        compute(T("Costruzione della cassa…", "Building the cabinet…")) { IrConversion.design(recipe, name, profiles, ::sourceValues) }
    }

    // --- every cabinet the app knows, under one key -----------------------------------------

    /** Coefficients for a factory key, "lib:<id>" or "custom:<id>". */
    fun sourceValues(key: String): FloatArray = when {
        key.startsWith("lib:") -> builtin.firstOrNull { "lib:${it.id}" == key }?.let { com.example.amped3controller.dsp.CabProfile.decode(it.header, it.chunks) }
        key.startsWith("custom:") -> customProfiles.value.firstOrNull { "custom:${it.id}" == key }?.let { com.example.amped3controller.dsp.CabProfile.decode(it.header, it.chunks) }
        else -> profiles.values(key)
    } ?: error(T("Cassa non trovata: $key", "Cabinet not found: $key"))

    fun sourceName(key: String): String = when {
        key.startsWith("lib:") -> builtin.firstOrNull { "lib:${it.id}" == key }?.name ?: key
        key.startsWith("custom:") -> customProfiles.value.firstOrNull { "custom:${it.id}" == key }?.name ?: key
        else -> FactoryProfiles.name(key)
    }

    private val curveCache = java.util.concurrent.ConcurrentHashMap<String, DoubleArray>()
    fun sourceCurve(key: String): DoubleArray? = if (!key.startsWith("lib:") && !key.startsWith("custom:")) profiles.curve(key)
        else curveCache[key] ?: runCatching { com.example.amped3controller.dsp.CabLab.curveDb(sourceValues(key)) }.getOrNull()?.also { curveCache[key] = it }

    /** The closest cabinets to [target] among the 288 factory profiles, the shipped library and
     *  the user's own, nearest first. Factory ones are compared on-axis and off, every microphone. */
    fun similarEverywhere(target: DoubleArray, count: Int = 8, exclude: String? = null): List<Pair<String, Double>> {
        val keys = profiles.keys.filter { it !in profiles.marginal } + builtin.map { "lib:${it.id}" } + customProfiles.value.map { "custom:${it.id}" }
        return keys.asSequence().filter { it != exclude }.mapNotNull { k -> sourceCurve(k)?.let { k to com.example.amped3controller.dsp.CabLab.distanceDb(it, target) } }
            .filter { it.second.isFinite() }.sortedBy { it.second }.take(count).toList()
    }

    /** Several WAVs in one go, each saved under its file name when it passes. Nothing is sent. */
    fun convertBatch(files: List<Pair<ByteArray, String>>, options: IrOptions = IrOptions()) {
        if (files.isEmpty() || !computing.begin()) return
        mutable.update { it.copy(computing = true, status = T("Conversione di ${files.size} file…", "Converting ${files.size} files…")) }
        batchMutable.value = emptyList()
        Thread {
            val report = ArrayList<String>()
            for ((bytes, source) in files) {
                val line = runCatching { IrConversion.convert(bytes, source, state.value.cab, profiles, options) }.fold({ c ->
                    if (!c.verdict.passed) "✗ $source: ${c.verdict.summary}"
                    else {
                        val entry = CustomProfile(System.currentTimeMillis().toString() + report.size, source.removeSuffix(".wav").take(60),
                            System.currentTimeMillis(), source, c.templateKey, c.cab, c.mic, c.axis, c.header, c.chunks,
                            c.errorDb, c.attenuatedDb, true, freePoles = c.freePoles)
                        store.addCustom(entry)?.let { "✗ $source: $it" } ?: "✓ $source · %.2f dB · ${qualityLabel(c.quality)} · ${c.templateKey}".format(java.util.Locale.US, c.errorDb)
                    }
                }, { e -> "✗ $source: ${e.message}" })
                report += line
                batchMutable.value = report.toList()
            }
            computing.end()
            mutable.update { it.copy(computing = false, status = T("Lotto concluso: ${report.count { it.startsWith("✓") }}/${files.size} salvati",
                "Batch done: ${report.count { it.startsWith("✓") }}/${files.size} saved")) }
        }.also { it.isDaemon = true; it.start() }
    }

    fun discardConversion() { conversionMutable.value = null }

    /**
     * Re-runs the checks on the bytes that are about to leave, rather than trusting a flag written
     * when the profile was made. A stored verdict says what was true of some earlier version of
     * the code; this says what is true of these coefficients now.
     */
    private fun refuses(custom: CustomProfile): Boolean = refuses(custom.header, custom.chunks)

    /**
     * A payload from a local preset or an imported recovery file. Byte-identical to a factory
     * profile it goes out as it is; anything else has to pass the same checks as a custom profile,
     * so an imported archive is not a way around them.
     */
    private fun refusesPayload(dsp: JSONObject): Boolean {
        val header = dsp.optString("header")
        val array = dsp.optJSONArray("chunks") ?: return refuses(header, emptyList())
        val factory = profiles.find(dsp.optInt("cab", -1), dsp.optInt("mic", -1), dsp.optInt("axis", -1))
        if (factory != null && factory.getString("header") == header &&
            factory.getJSONArray("chunks").toString() == array.toString()) return false
        return refuses(header, (0 until array.length()).map { array.getString(it) })
    }

    private fun refuses(header: String, chunks: List<String>): Boolean {
        val known = com.example.amped3controller.dsp.CabProfile.knownHeaderTail(header)
        val values = com.example.amped3controller.dsp.CabProfile.decode(header, chunks)
        val verdict = if (values == null) null else com.example.amped3controller.dsp.SafetyCheck.verify(values)
        if (known && verdict != null && verdict.passed) return false
        val reason = if (!known) T("intestazione con metadati sconosciuti", "header carries unknown metadata")
            else verdict?.summary ?: T("profilo illeggibile", "unreadable profile")
        mutable.update { it.copy(status =
            T("Non inviato, i controlli lo rifiutano: $reason", "Not sent, the checks refuse it: $reason")) }
        return true
    }

    fun saveConversion(name: String) {
        val c = conversionMutable.value ?: return
        if (name.isBlank()) return
        val entry = CustomProfile(System.currentTimeMillis().toString(), name.trim().take(60),
            System.currentTimeMillis(), c.source, c.templateKey, c.cab, c.mic, c.axis,
            c.header, c.chunks, c.errorDb, c.attenuatedDb, c.verdict.passed, c.recipe, freePoles = c.freePoles)
        store.addCustom(entry)?.let { reason -> mutable.update { it.copy(status = reason) } }
    }

    fun deleteCustom(id: String) = store.deleteCustom(id)
    fun renameCustom(id: String, name: String) { if (name.isNotBlank()) store.updateCustom(id) { it.copy(name = name.trim().take(60)) } }
    fun annotateCustom(id: String, notes: String) = store.updateCustom(id) { it.copy(notes = notes.take(500)) }
    fun toggleFavoriteCustom(id: String) = store.updateCustom(id) { it.copy(favorite = !it.favorite) }
    fun duplicateCustom(id: String) { store.duplicateCustom(id)?.let { reason -> mutable.update { it.copy(status = reason) } } }
    /** A shipped cabinet copied into the user's own list, where it can be renamed, noted and edited. */
    fun adoptBuiltin(cab: LibraryCab) { store.importCustom(cab.toCustomProfile())?.let { reason -> mutable.update { it.copy(status = reason) } } }
    fun exportCustom(id: String): String? = (customProfiles.value.firstOrNull { it.id == id } ?: builtin.firstOrNull { "lib:${it.id}" == id }?.toCustomProfile())?.exportJson()

    /**
     * Loads a profile into the live DSP for listening. Before anything goes out, the current live
     * state and the factory payload for the cabinet in use are written to disk, so a crash in the
     * middle still leaves a way back; then the cabinet level is dropped to its minimum, because
     * the first time you hear something new it should not be at gig volume.
     */
    private fun preserveAudition(s: AmpState, name: String) {
        if (store.auditionOutstanding()) return // keep the first pre-audition state across A/B tests
        val back = liveProfile?.takeIf { listOf(it.getInt("cab"),it.getInt("mic"),it.getInt("axis")) == s.cab.take(3) } ?: error("DSP attuale sconosciuto: applica prima una cassa nota; nessuna prova inviata")
        store.preserveAudition { JSONObject().put("cab", JSONArray(s.cab))
            .put("factory", back).put("level", s.cab[AmpedProtocol.CAB_CABINET_LEVEL])
            .put("name", name).put("at", System.currentTimeMillis()).toString() }
        mutable.update { it.copy(customLoaded = true, customName = name) }
    }
    /**
     * Loads a profile into the live DSP for listening, at the minimum cabinet level. With [matchWith]
     * the pair is levelled for a fair A/B: the louder of the two stays at the minimum and the
     * quieter one is raised by the loudness difference, never more than that, so neither plays
     * louder than the first listen would.
     */
    fun audition(custom: CustomProfile, matchWith: CustomProfile? = null) {
        if (!state.value.synced || state.value.busy || refuses(custom)) return
        val level = if (matchWith == null) 0 else {
            val own = LevelMatch.steps(correctionDb(custom)); val other = LevelMatch.steps(correctionDb(matchWith))
            (own - minOf(own, other)).coerceIn(0, 40)
        }
        enqueue("Prova del profilo…") {
            currentPreset.value = null
            preserveAudition(state.value, custom.name)
            write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, 0))
            levelApplied = 0
            transfer(custom.transferJson())
            if (level > 0) write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, level))
            history.value = emptyList()
            mutable.update { it.copy(customLoaded = true, customName = custom.name) }
        }
    }
    fun revertAudition() {
        enqueue("Ripristino del profilo precedente…") {
            val saved = store.readAudition()
            currentPreset.value = null
            write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, 0))
            transfer(saved.getJSONObject("factory"))
            val old = saved.getJSONArray("cab")
            for (i in AmpedProtocol.cabPresetOffsets) if (i != AmpedProtocol.CAB_CABINET_LEVEL)
                write(AmpedProtocol.parameter(true, i, old.getInt(i)))
            syncNow()
            write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, saved.getInt("level")))
            syncNow()
            check(state.value.cab[AmpedProtocol.CAB_CABINET_LEVEL] == saved.getInt("level"))
            levelApplied = 0
            store.clearAudition()
            mutable.update { it.copy(customLoaded = false, customName = "") }
        }
    }
    fun writeCustomToSlot(custom: CustomProfile, slot: Int, name: String) {
        if (!state.value.synced || state.value.busy || slot !in 1..3 || refuses(custom)) return
        val encodedName = try { AmpedProtocol.saveNamePacket(true, slot, name) } catch (e: IllegalArgumentException) {
            mutable.update { it.copy(status = e.message ?: "Nome non valido") }; return
        }
        if (!storable(custom.header, custom.chunks)) { mutable.update { it.copy(status = unprovenPoles()) }; return }
        val target = if (levelMatch) LevelMatch.steps(correctionDb(custom)) else 0
        enqueue("Scrittura nel banco $slot…") {
            syncNow()
            currentPreset.value = null
            val s = state.value
            val level = LevelMatch.plan(s.cab[AmpedProtocol.CAB_CABINET_LEVEL], levelApplied, target)
            val previous = readStored(true, slot)
            val oldDsp = requireSlotDsp(slot, previous)
            store.writeBackup("backup-before-save", JSONObject().put("kind", "cab").put("slot", slot)
                .put("stored", JSONObject(previous as Map<*, *>)).put("dsp", oldDsp)
                .put("liveCab", JSONArray(s.cab)).put("replacedBy", custom.name))
            preserveAudition(s, custom.name)
            write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, 0))
            levelApplied = 0
            transfer(custom.transferJson())
            // Save the user's level, levelled when that is on, not the temporary audition attenuation.
            write(AmpedProtocol.parameter(true, AmpedProtocol.CAB_CABINET_LEVEL, level.level))
            syncNow()
            val expected = state.value.cab
            write(AmpedProtocol.packet(0xaf, slot-1, 0, 0))
            write(encodedName)
            awaitReport { (it[0].toInt() and 255) == 0xaf && (it[1].toInt() and 255) == slot-1 }
            check(rereadUntil(true, slot) { Recovery.verifyCab(it, name, expected) }) { "Nome o parametri del banco non coincidono: conserva il backup" }
            levelApplied = minOf(0, expected[AmpedProtocol.CAB_CABINET_LEVEL] - level.own)
            slotProfiles[slot] = custom.transferJson()
            log("Nome e 84 parametri verificati. Coefficienti inviati con ACK, non rileggibili dal dispositivo.")
            // Retain the audition recovery until an explicit, acknowledged restore.
        }
    }

    // --- files and links from outside -----------------------------------------------------

    /** Anything a picker or another app hands over: a library or profile file, an Architect
     *  preset, or audio to convert. Returns a message, or null when the work went to the background. */
    fun importAny(bytes: ByteArray, name: String): String? {
        val head = bytes.take(64).toByteArray().toString(Charsets.UTF_8).trimStart()
        return when {
            bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() -> importZip(bytes)
            head.startsWith("{") || head.startsWith("[") || head.startsWith("<") -> importData(bytes.toString(Charsets.UTF_8))
            head.startsWith("surveyor://") -> importLink(bytes.toString(Charsets.UTF_8).trim())
            else -> { convertIr(bytes, name, irOptions.value); null }
        }
    }

    private fun importZip(bytes: ByteArray): String {
        val files = runCatching { IrInput.unzip(bytes) }.getOrElse { return T("ZIP non leggibile: ${it.message}", "Cannot read that ZIP: ${it.message}") }
        if (files.isEmpty()) return T("Nessuna IR nel file ZIP", "No impulse responses in that ZIP")
        convertBatch(files, irOptions.value)
        return T("${files.size} IR dal pacchetto in conversione", "Converting ${files.size} IRs from the pack")
    }

    /** A profile packed in a link, short enough for a QR code (see [ProfileLink]). */
    fun shareLink(profile: CustomProfile): String = ProfileLink.encode(profile.exportJson())

    /** The cabinet profile inside a link, or null. Links come from outside the app (a web page, a
     *  QR code), so they may carry one profile and nothing else: no archives, presets or backups. */
    fun profileInLink(link: String): CustomProfile? = runCatching {
        CustomProfile.parseExport(ProfileLink.decode(link))?.also { Recovery.validateProfile(it.transferJson()) }
    }.getOrNull()

    fun importLink(link: String): String {
        val p = profileInLink(link) ?: return T("Link non valido o che non contiene un profilo cassa", "Invalid link, or not a cabinet profile")
        if (operation.active) return T("Attendi la fine dell'operazione in corso", "Wait for the current operation to finish")
        return store.importCustom(p)?.let { T("Importazione fallita: $it", "Import failed: $it") }
            ?: T("Importato profilo cassa: ${p.name}; nessuna scrittura sulla pedaliera", "Imported cabinet profile: ${p.name}; nothing written to the pedal")
    }

    // --- audio the user brings: a reference for tone match, a dry track for the preview ---

    class NamedAudio(val name: String, val audio: com.example.amped3controller.dsp.Audio)
    val reference = MutableStateFlow<NamedAudio?>(null)
    val referenceSource = MutableStateFlow<NamedAudio?>(null)
    val dryTrack = MutableStateFlow<NamedAudio?>(null)

    fun loadReference(bytes: ByteArray, name: String) { reference.value = NamedAudio(name, IrInput.decode(bytes)) }
    fun loadReferenceSource(bytes: ByteArray, name: String) { referenceSource.value = NamedAudio(name, IrInput.decode(bytes)) }
    fun loadDryTrack(bytes: ByteArray, name: String) { dryTrack.value = NamedAudio(name, IrInput.decode(bytes)) }

    // --- preview on the phone ------------------------------------------------------------

    val player = PreviewPlayer()
    /** Sweep measurements: a real cabinet, or the pedal's line output against the model. */
    val measure by lazy { Measure(context) }
    private val amped by lazy { AudioPreview.amp(AudioPreview.riff()) }
    /** Through the rough amp: the user's DI track when one is loaded, otherwise the built-in riff. */
    private fun dryInput(): FloatArray = dryTrack.value?.let { AudioPreview.amp(AudioPreview.dry(it.audio)) } ?: amped

    private fun renderAndPlay(label: String, ir: () -> DoubleArray) {
        Thread {
            runCatching { player.play(label, AudioPreview.fade(AudioPreview.render(dryInput(), ir()))) }
                .onFailure { e -> mutable.update { it.copy(status = T("Anteprima non riuscita: ${e.message}", "Preview failed: ${e.message}")) } }
        }.also { it.isDaemon = true; it.start() }
    }

    /** Any cabinet the app knows, by key (factory, "lib:", "custom:"). */
    fun previewSource(key: String) = renderAndPlay(key) { AudioPreview.impulse(sourceValues(key)) }
    fun previewProfile(p: CustomProfile) = renderAndPlay("custom:${p.id}") {
        AudioPreview.impulse(com.example.amped3controller.dsp.CabProfile.decode(p.header, p.chunks) ?: error("unreadable profile"))
    }
    /** The candidate in the conversion card, as the pedal would model it. */
    fun previewConversion() {
        val k = conversion.value ?: return
        renderAndPlay("conversion") { AudioPreview.impulse(com.example.amped3controller.dsp.CabProfile.decode(k.header, k.chunks) ?: error("unreadable profile")) }
    }
    /** The WAV it came from, minimum phase and trimmed like the fit saw it, for an honest A/B. */
    fun previewOriginalIr() {
        val (bytes, _) = lastIr ?: return
        val options = irOptions.value
        renderAndPlay("original") {
            val audio = IrInput.decode(bytes, options.channel)
            AudioPreview.resample(com.example.amped3controller.dsp.Fit.minimumPhase(com.example.amped3controller.dsp.Fit.prepare(audio, options.lengthMs)), audio.rate)
        }
    }
    fun stopPreview() = player.stop()

    fun exportData(): String = store.export()
    fun importData(data: String): String = runCatching {
        check(!operation.active) { "Attendi la fine dell’operazione in corso" }
        require(data.length <= 32_000_000) { "File troppo grande" }
        if (data.trim().startsWith("<")) {
            var p = ArchitectPreset.parse(data)
            if (p.scope == "cab") p = p.copy(dsp = profiles.find(p.cab[0],p.cab[1],p.cab[2])!!.toString())
            store.importPreset(p)
            return "Importato preset Architect ${p.scope}: ${p.name} (casse originali)"
        }
        CustomProfile.parseExport(data)?.let { p ->
            Recovery.validateProfile(p.transferJson())
            return store.importCustom(p)?.let { "Importazione fallita: $it" } ?: "Importato profilo custom: ${p.name}; nessuna scrittura USB"
        }
        store.importArchive(data)
    }.getOrElse { "Importazione fallita: ${it.message}" }
    fun disconnect() {
        running.set(false)
        link.cancel()
        worker?.join(1500)
        mutable.update { it.copy(connected=false,synced=false,busy=false,status=T("AMPED 3 scollegata", "AMPED 3 disconnected")) }
    }
    fun close() { player.stop(); disconnect(); if (registered) { context.unregisterReceiver(receiver); registered=false } }
}
