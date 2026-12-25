package com.example.amped3controller

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Everything the app keeps on the phone: local presets, converted profiles, the audition recovery
 * snapshot and the slot backups. No USB here; every write goes through [Recovery.write], which is
 * atomic and fsynced, so a crash leaves either the old file or the new one, never half of each.
 */
class LibraryStore(private val dir: File, private val log: (String) -> Unit) {
    private val customFile = File(dir, "custom_profiles.json")
    private val auditionFile = File(dir, "audition.json")
    private val presetsFile = File(dir, "presets.json")

    private val presetsMutable = MutableStateFlow(readPresets())
    val presets = presetsMutable.asStateFlow()
    private val customMutable = MutableStateFlow(readCustom())
    val customProfiles = customMutable.asStateFlow()
    private val recoveryMutable = MutableStateFlow(readRecoveries())
    val recoveries = recoveryMutable.asStateFlow()
    private val ampBackupMutable = MutableStateFlow(readAmpBackups())
    /** AMP memories found in the backups, newest first, each distinct content once per slot. */
    val ampBackups = ampBackupMutable.asStateFlow()

    /** The state captured on the Mac before the first ever write, shipped with the app. */
    fun seedOriginalBackup(text: () -> String) {
        val backup = File(dir, "backup-originale-mac.json")
        if (!backup.exists()) backup.writeText(text())
        refreshRecoveries()
    }

    private fun backupFiles(): List<File> = dir.listFiles().orEmpty()
        .filter { (it.name.startsWith("backup-") || it.name == auditionFile.name) && !it.name.endsWith(".tmp") }

    private fun readRecoveries(): List<LocalPreset> = backupFiles()
        .mapNotNull { file -> runCatching { Recovery.cabPreset(file.name, JSONObject(file.readText())) }.getOrNull() }
        .sortedByDescending { it.id }

    private fun readAmpBackups(): List<AmpBackup> = backupFiles()
        .flatMap { file -> runCatching { Recovery.ampBackups(file.name, file.lastModified(), JSONObject(file.readText())) }.getOrDefault(emptyList()) }
        .sortedByDescending { it.at }.distinctBy { it.memory }

    private var backupsSeen: List<Triple<String, Long, Long>>? = null
    /** Called after every command, so the files are read again only when one appeared, changed or went. */
    @Synchronized fun refreshRecoveries() {
        val now = backupFiles().map { Triple(it.name, it.lastModified(), it.length()) }.sortedBy { it.first }
        if (now == backupsSeen) return
        recoveryMutable.value = readRecoveries()
        ampBackupMutable.value = readAmpBackups()
        backupsSeen = now
    }

    private fun readPresets(): List<LocalPreset> {
        if (!presetsFile.exists()) return emptyList()
        return runCatching {
            val (good, rejected) = Recovery.recoverPresets(presetsFile.readText())
            if (rejected > 0) {
                presetsFile.copyTo(File(dir, "backup-invalid-presets-${System.nanoTime()}.txt"))
                log("Recuperati ${good.size} preset validi; $rejected record non validi conservati nel backup")
            }
            good
        }.getOrElse {
            presetsFile.copyTo(File(dir, "backup-invalid-presets-${System.nanoTime()}.txt"))
            log("Libreria non valida conservata per recupero: ${it.message}")
            emptyList()
        }
    }

    /** Reads a list one record at a time. A record that does not parse is left out, and the file as
     *  it was is kept, because the next save would otherwise erase what could not be read. */
    private fun <R> readRecords(file: File, missing: List<R>, parse: (JSONObject) -> R): List<R> {
        if (!file.exists()) return missing
        val text = file.readText()
        val array = runCatching { JSONArray(text) }.getOrNull()
        val good = if (array == null) emptyList() else (0 until array.length()).mapNotNull { i -> runCatching { parse(array.getJSONObject(i)) }.getOrNull() }
        if (array == null || good.size < array.length()) {
            file.copyTo(File(dir, "backup-invalid-${file.nameWithoutExtension}-${System.nanoTime()}.txt"))
            log("${file.name}: ${good.size} record validi; il file originale è conservato nel backup")
        }
        return good
    }
    private fun readCustom(): List<CustomProfile> = readRecords(customFile, emptyList(), CustomProfile::parse)

    @Synchronized fun persistPresets(list: List<LocalPreset>) {
        val json = JSONArray(list.map { it.json() }).toString(2)
        LocalPreset.parseList(json)
        Recovery.write(presetsFile, json)
        presetsMutable.value = list
    }

    @Synchronized fun addPreset(p: LocalPreset) = persistPresets(presetsMutable.value + p)

    private val undoPrefix = "preset-before-change-"
    private fun keepForUndo(p: LocalPreset) =
        Recovery.write(File(dir, "$undoPrefix${System.currentTimeMillis()}-${System.nanoTime()}.json"), JSONArray().put(p.json()).toString())

    /** Deleting a preset keeps a copy of it, so a wrong tap is never final. */
    @Synchronized fun deletePreset(id: String) {
        val p = presetsMutable.value.firstOrNull { it.id == id } ?: return
        keepForUndo(p)
        persistPresets(presetsMutable.value.filterNot { it.id == id })
    }
    /** Replaces the sound a preset holds and keeps the old one for [undoChange]; name, folder and notes stay. */
    @Synchronized fun replaceSound(id: String, sound: LocalPreset) {
        val old = presetsMutable.value.firstOrNull { it.id == id } ?: return
        keepForUndo(old)
        persistPresets(presetsMutable.value.map { if (it.id == id) it.copy(amp = sound.amp, cab = sound.cab, ampSlot = sound.ampSlot, dsp = sound.dsp) else it })
    }
    /** Name, folder and notes; amp and cab values never change here. */
    @Synchronized fun updatePreset(id: String, change: (LocalPreset) -> LocalPreset) =
        persistPresets(presetsMutable.value.map { if (it.id == id) change(it).copy(id = it.id, amp = it.amp, cab = it.cab, dsp = it.dsp) else it })
    /** Puts back the last preset deleted or replaced. The others, saved in the meantime included, are not touched. */
    @Synchronized fun undoChange(): Boolean {
        val last = dir.listFiles().orEmpty().filter { it.name.startsWith(undoPrefix) && !it.name.endsWith(".tmp") }.maxByOrNull { it.name } ?: return false
        val p = LocalPreset.parseList(last.readText()).single()
        persistPresets(if (presetsMutable.value.any { it.id == p.id }) presetsMutable.value.map { if (it.id == p.id) p else it } else presetsMutable.value + p)
        last.delete()
        return true
    }

    // --- setlists and guitars -------------------------------------------------------------

    private val setlistFile = File(dir, "setlists.json")
    private val guitarFile = File(dir, "guitars.json")
    private val setlistMutable = MutableStateFlow(readRecords(setlistFile, emptyList(), Setlist::parse))
    val setlists = setlistMutable.asStateFlow()
    private val guitarMutable = MutableStateFlow(readRecords(guitarFile, GuitarProfile.presets, GuitarProfile::parse))
    val guitars = guitarMutable.asStateFlow()
    private val venueFile = File(dir, "venues.json")
    private val venueMutable = MutableStateFlow(readRecords(venueFile, VenueProfile.presets, VenueProfile::parse))
    val venues = venueMutable.asStateFlow()

    /** The guitar and the room in use, kept across restarts: a crash mid-gig must not change the sound. */
    private val activeFile = File(dir, "active_corrections.json")
    fun readActive(key: String): String? = runCatching { JSONObject(activeFile.readText()).optString(key).ifBlank { null } }.getOrNull()
    @Synchronized fun writeActive(guitar: String?, venue: String?) =
        Recovery.write(activeFile, JSONObject().put("guitar", guitar ?: "").put("venue", venue ?: "").toString())

    @Synchronized fun saveSetlists(list: List<Setlist>) {
        Recovery.write(setlistFile, JSONArray(list.map { it.json() }).toString())
        setlistMutable.value = list
    }
    @Synchronized fun saveGuitars(list: List<GuitarProfile>) {
        Recovery.write(guitarFile, JSONArray(list.map { it.json() }).toString())
        guitarMutable.value = list
    }
    @Synchronized fun saveVenues(list: List<VenueProfile>) {
        Recovery.write(venueFile, JSONArray(list.map { it.json() }).toString())
        venueMutable.value = list
    }

    @Synchronized private fun persistCustom(list: List<CustomProfile>) {
        Recovery.write(customFile, JSONArray(list.map { it.json() }).toString())
        customMutable.value = list
    }

    /** Null on success, otherwise the reason it was not stored. */
    @Synchronized fun addCustom(entry: CustomProfile): String? {
        if (customMutable.value.size >= 200) return "Limite 200 profili raggiunto"
        return runCatching { persistCustom(customMutable.value + entry) }.exceptionOrNull()?.let { it.message ?: "" }
    }

    @Synchronized fun deleteCustom(id: String) {
        runCatching { persistCustom(customMutable.value.filterNot { it.id == id }) }
    }

    /** Changes one profile in place: name, notes, favourite. The payload is never touched here. */
    @Synchronized fun updateCustom(id: String, change: (CustomProfile) -> CustomProfile) {
        runCatching { persistCustom(customMutable.value.map { if (it.id == id) change(it) else it }) }
    }

    @Synchronized fun duplicateCustom(id: String): String? {
        val original = customMutable.value.firstOrNull { it.id == id } ?: return null
        val copy = original.copy(id = System.currentTimeMillis().toString(), name = (original.name + " copy").take(60),
            created = System.currentTimeMillis(), favorite = false)
        return addCustom(copy)
    }

    // --- cabinet preferences: favourites and recents ----------------------------------------

    private val prefsFile = File(dir, "cabinet_prefs.json")
    private val prefsMutable = MutableStateFlow(readPrefs())
    /** Favourite factory keys ("cab:mic:axis") and shipped cabinets ("lib:<id>"), the last ones loaded, most recent first, and
     *  whether loading a cabinet levels its volume (off unless the user turns it on). */
    val cabinetPrefs = prefsMutable.asStateFlow()

    data class CabinetPrefs(val favorites: List<String> = emptyList(), val recents: List<String> = emptyList(),
                            val levelMatch: Boolean = false)

    private fun readPrefs(): CabinetPrefs = runCatching {
        if (!prefsFile.exists()) return CabinetPrefs()
        parsePrefs(JSONObject(prefsFile.readText()))
    }.getOrDefault(CabinetPrefs())

    private fun parsePrefs(o: JSONObject): CabinetPrefs {
        fun list(key: String) = (o.optJSONArray(key) ?: JSONArray()).let { a -> (0 until a.length()).map { a.getString(it) } }
            .filter { Regex("""(1?\d|2[0-3]):[0-5]:[01]|lib:[A-Za-z0-9._-]{1,80}""").matches(it) }
        return CabinetPrefs(list("favorites").take(50), list("recents").take(10), o.optBoolean("levelMatch", false))
    }
    private fun prefsJson(p: CabinetPrefs) = JSONObject().put("favorites", JSONArray(p.favorites)).put("recents", JSONArray(p.recents)).put("levelMatch", p.levelMatch)

    @Synchronized private fun persistPrefs(p: CabinetPrefs) {
        Recovery.write(prefsFile, prefsJson(p).toString())
        prefsMutable.value = p
    }

    fun toggleFavorite(key: String) {
        val p = prefsMutable.value
        persistPrefs(p.copy(favorites = if (key in p.favorites) p.favorites - key else (p.favorites + key).takeLast(50)))
    }

    fun setLevelMatch(on: Boolean) = persistPrefs(prefsMutable.value.copy(levelMatch = on))

    fun noteRecent(key: String) {
        val p = prefsMutable.value
        persistPrefs(p.copy(recents = (listOf(key) + p.recents.filter { it != key }).take(8)))
    }

    /** Writes a backup and reads it back, so a failed disk write stops the caller before the pedal is touched. */
    fun writeBackup(prefix: String, root: JSONObject): File {
        if (!root.has("created")) root.put("created", System.currentTimeMillis())
        val file = File(dir, "$prefix-${System.nanoTime()}.json")
        val text = root.toString(2)
        Recovery.write(file, text)
        check(file.readText() == text) { "Backup non riletto correttamente: ${file.name}" }
        log("Backup persistito: ${file.name}")
        return file
    }

    fun writeHardwareSnapshot(reports: Map<String, String>) {
        // every connection reads the six memories: a copy is worth keeping only when something changed
        val last = dir.listFiles().orEmpty().filter { it.name.startsWith("backup-hardware-") && !it.name.endsWith(".tmp") }.maxByOrNull { it.name }
        val same = last != null && runCatching {
            val o = JSONObject(last.readText()).getJSONObject("reports")
            o.keys().asSequence().associateWith { o.getString(it) } == reports
        }.getOrDefault(false)
        if (same) return
        val root = JSONObject().put("device", "AMPED 3").put("created", System.currentTimeMillis()).put("reports", JSONObject(reports as Map<*, *>))
        val file = File(dir, "backup-hardware-${System.currentTimeMillis()}.json")
        Recovery.write(file, root.toString(2)); log("Backup hardware: ${file.name}")
    }

    // --- audition recovery ---------------------------------------------------------------

    fun auditionOutstanding() = auditionFile.exists()
    fun auditionName(): String = runCatching { JSONObject(auditionFile.readText()).optString("name") }.getOrDefault("")
    fun readAudition() = JSONObject(auditionFile.readText())
    /** First snapshot wins until an acknowledged restore; repeated auditions must not replace it. */
    fun preserveAudition(text: () -> String) = Recovery.preserve(auditionFile, text)
    fun clearAudition() = check(auditionFile.delete()) { "Impossibile eliminare il recupero confermato" }

    // --- export and import ---------------------------------------------------------------

    @Synchronized fun export(): String {
        val backups = JSONArray()
        dir.listFiles()?.filter { it.name.startsWith("backup-") && !it.name.endsWith(".tmp") }?.forEach {
            backups.put(JSONObject().put("name", it.name).put("contents", it.readText()))
        }
        val root = JSONObject().put("format", "amped-usb-library-v2")
            .put("presets", JSONArray(presetsMutable.value.map { it.json() }))
            .put("customProfiles", JSONArray(customMutable.value.map { it.json() }))
            .put("setlists", JSONArray(setlistMutable.value.map { it.json() }))
            .put("guitars", JSONArray(guitarMutable.value.map { it.json() }))
            .put("venues", JSONArray(venueMutable.value.map { it.json() }))
            .put("cabinetPrefs", prefsJson(prefsMutable.value))
            .put("hardwareBackups", backups)
        if (auditionFile.exists()) root.put("audition", JSONObject(auditionFile.readText()))
        return root.toString(2)
    }

    @Synchronized fun importPreset(p: LocalPreset) = persistPresets((presetsMutable.value + p).distinctBy { it.id })

    /** A single shared profile. A new id is given, so the same file can be imported twice. */
    @Synchronized fun importCustom(p: CustomProfile): String? =
        addCustom(p.copy(id = System.currentTimeMillis().toString(), favorite = false))

    @Synchronized fun importArchive(data: String): String {
        val archive = LibraryArchive.parse(data)
        val list = (presetsMutable.value + archive.presets).distinctBy { it.id }
        val customs = (customMutable.value + archive.custom).distinctBy { it.id }
        require(list.size <= 1000 && customs.size <= 200) { "Library capacity exceeded" }
        // First persist the original import. A failure later never destroys its recovery data.
        Recovery.write(File(dir, "library-import-source-${System.nanoTime()}.json"), data)
        archive.backups.forEach { Recovery.write(File(dir, "backup-imported-${System.nanoTime()}.txt"), it) }
        archive.audition?.let {
            // An imported recovery may belong to another device: never activate it automatically.
            Recovery.write(File(dir, "backup-imported-audition-${System.nanoTime()}.json"), it.toString())
        }
        persistCustom(customs)
        persistPresets(list)
        runCatching { org.json.JSONObject(data).optJSONArray("setlists")?.let { saveSetlists((setlistMutable.value + Setlist.parseList(it.toString())).distinctBy { s -> s.id }) } }
        runCatching { org.json.JSONObject(data).optJSONArray("guitars")?.let { saveGuitars((guitarMutable.value + GuitarProfile.parseList(it.toString())).distinctBy { g -> g.id }) } }
        runCatching { JSONObject(data).optJSONArray("venues")?.let { a -> saveVenues((venueMutable.value + (0 until minOf(a.length(), 50)).map { VenueProfile.parse(a.getJSONObject(it)) }).distinctBy { v -> v.id }) } }
        runCatching { JSONObject(data).optJSONObject("cabinetPrefs")?.let { o ->
            val p = parsePrefs(o); val now = prefsMutable.value
            persistPrefs(now.copy(favorites = (now.favorites + p.favorites).distinct().take(50), recents = (now.recents + p.recents).distinct().take(8)))
        } }
        refreshRecoveries()
        return "Importati ${archive.presets.size} preset, ${archive.custom.size} profili custom e ${archive.backups.size} backup; nessuna scrittura USB"
    }
}
