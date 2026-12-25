package com.example.amped3controller

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import com.example.amped3controller.dsp.CabProfile

/** One owner for USB writes, even while parameter reports arrive. */
class OperationGate {
    private val held = AtomicBoolean(false)
    fun begin() = held.compareAndSet(false, true)
    fun end() { held.set(false) }
    val active get() = held.get()
}

object Recovery {
    fun recoverPresets(text: String): Pair<List<LocalPreset>, Int> {
        val array = org.json.JSONArray(text)
        val good = mutableListOf<LocalPreset>()
        var rejected = 0
        for (i in 0 until array.length()) {
            runCatching { LocalPreset.parseList(org.json.JSONArray().put(array.get(i)).toString()).single() }
                .onSuccess { good.add(it) }.onFailure { rejected++ }
        }
        return good to rejected
    }
    /** First snapshot wins until an acknowledged restore; repeated auditions must not replace it. */
    fun preserve(file: File, text: () -> String) {
        if (!file.exists()) write(file, text())
    }

    fun cabPreset(id: String, data: JSONObject): LocalPreset? = runCatching {
        val dsp = data.optJSONObject("dsp") ?: data.optJSONObject("factory") ?: return null
        validateProfile(dsp)
        val stored = data.optJSONObject("stored")
        val cab = if (stored != null) storedCab(stored.keys().asSequence().associateWith { stored.getString(it) })
            else data.getJSONArray("cab").let { a -> require(a.length() == 84); (0 until 84).map { a.getInt(it) } }
        require(cab.all { it in 0..255 })
        require(cab.take(3) == listOf(dsp.getInt("cab"),dsp.getInt("mic"),dsp.getInt("axis")))
        LocalPreset(id, "Recupero CAB ${data.optInt("slot", 0)} · $id", List(52){0}, cab, dsp=dsp.toString(), scope="cab")
    }.getOrNull()

    fun write(file: File, text: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        check(temp.renameTo(file)) { "Cannot persist ${file.name}" }
    }

    fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            require(out.size() <= limit) { "File troppo grande / File too large" }
        }
    }

    fun validateProfile(p: JSONObject): JSONObject {
        require(p.getInt("cab") in 0..23 && p.getInt("mic") in 0..5 && p.getInt("axis") in 0..1)
        val chunks = p.getJSONArray("chunks")
        require(CabProfile.knownHeaderTail(p.getString("header"))) { "Unknown DSP header metadata" }
        require(CabProfile.decode(p.getString("header"), (0 until chunks.length()).map { chunks.getString(it) }) != null) { "Invalid DSP payload" }
        return p
    }

    fun storedCab(records: Map<String, String>): List<Int> {
        val bytes = AmpedProtocol.decodeHex(records.getValue("5:60") + records.getValue("5:24"))
        require(bytes.size == 84)
        return bytes.map { it.toInt() and 255 }
    }

    /** Every AMP memory inside a backup file, whichever operation wrote it. */
    fun ampBackups(file: String, at: Long, root: JSONObject): List<AmpBackup> {
        val time = root.optLong("created", at)
        fun entry(slot: Int, records: Map<String, String>) = runCatching { AmpBackup(file, time, AmpMemory.of(slot, records)) }.getOrNull()
        fun map(o: JSONObject) = o.keys().asSequence().associateWith { o.getString(it) }
        val out = ArrayList<AmpBackup?>()
        if (root.optString("kind") == "amp") {
            root.optJSONObject("stored")?.let { out += entry(root.optInt("slot"), map(it)) }
            root.optJSONArray("slots")?.let { slots ->
                listOf("storedA", "storedB").forEachIndexed { i, key -> root.optJSONObject(key)?.let { out += entry(slots.optInt(i), map(it)) } }
            }
        }
        // whole reports: the snapshot taken at every connection, and the one shipped with the app
        fun fromReports(slot: Int, reports: List<String>) {
            val records = LinkedHashMap<String, String>()
            for (r in reports) {
                val b = runCatching { AmpedProtocol.decodeHex(r) }.getOrNull()?.takeIf { it.size == 64 } ?: continue
                val n = b[3].toInt() and 255
                if ((b[2].toInt() and 255) == slot && n in 1..60) records["${b[1].toInt() and 255}:$n"] = AmpedProtocol.hex(b.copyOfRange(4, 4 + n))
            }
            out += entry(slot, records)
        }
        root.optJSONObject("reports")?.let { o -> val all = map(o).values.toList(); for (slot in 1..3) fromReports(slot, all) }
        root.optJSONObject("amp")?.let { amps ->
            for (slot in 1..3) amps.optJSONObject("$slot")?.optJSONArray("reports")?.let { a -> fromReports(slot, (0 until a.length()).map { a.optString(it) }) }
        }
        return out.filterNotNull()
    }

    private fun storedName(records: Map<String, String>, kind: Int): String {
        val n = records.entries.first { it.key.startsWith("$kind:") }.value
        return AmpedProtocol.decodeHex(n).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII)
    }

    fun verifyCab(records: Map<String, String>, name: String, expected: List<Int>): Boolean =
        storedName(records, 4) == name && storedCab(records) == expected

    /** Name plus all fifteen stored AMP bytes, each against its live offset ([AmpedProtocol.ampStoredOffsets]). */
    fun verifyAmp(records: Map<String, String>, name: String, expectedLive: List<Int>): Boolean {
        val stored = AmpedProtocol.decodeHex(records.getValue("21:15")).map { it.toInt() and 255 }
        return storedName(records, 0x14) == name && AmpedProtocol.ampStoredMatches(stored, expectedLive)
    }
}

/** What one AMP memory holds: the 15 stored bytes and the name, byte for byte. */
data class AmpMemory(val slot: Int, val values: List<Int>, val name: List<Int>) {
    init { require(slot in 1..3 && values.size == 15 && values.all { it in 0..255 } && name.size in 1..23 && name.all { it in 1..255 }) }
    /** For the screen: bytes that are not printable ASCII are shown as a question mark. */
    val label: String get() = name.joinToString("") { if (it in 32..126) it.toChar().toString() else "?" }
    fun matches(records: Map<String, String>): Boolean = runCatching { of(slot, records) }.getOrNull() == this

    companion object {
        fun of(slot: Int, records: Map<String, String>): AmpMemory {
            fun bytes(hex: String) = AmpedProtocol.decodeHex(hex).map { it.toInt() and 255 }
            val name = bytes(records.entries.first { it.key.startsWith("20:") }.value).takeWhile { it != 0 }
            return AmpMemory(slot, bytes(records.getValue("21:15")), name.take(23).ifEmpty { "AMP $slot".map { it.code } })
        }
    }
}

/** An AMP memory found in a backup file, ready to be put back. */
data class AmpBackup(val file: String, val at: Long, val memory: AmpMemory)
