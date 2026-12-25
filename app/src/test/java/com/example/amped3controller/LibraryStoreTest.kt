package com.example.amped3controller

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

class LibraryStoreTest {
    private val dir: File = Files.createTempDirectory("amped-store").toFile()
    private val logs = mutableListOf<String>()
    private fun store() = LibraryStore(dir) { logs += it }
    @After fun cleanup() { dir.deleteRecursively() }

    private fun fixture(name: String) = javaClass.getResource("/architect/$name")!!.readText()

    @Test fun presetsSurviveARestart() {
        val p = ArchitectPreset.parse(fixture("real.amped"))
        store().addPreset(p)
        assertEquals(listOf(p), store().presets.value)
    }

    @Test fun oneBadRecordDoesNotEmptyTheLibrary() {
        val p = ArchitectPreset.parse(fixture("real.amped"))
        store().addPreset(p)
        val file = File(dir, "presets.json")
        file.writeText(file.readText().trimEnd().removeSuffix("]") + ",{\"id\":\"x\"}]")
        assertEquals(listOf(p), store().presets.value)
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("backup-invalid-presets-") })
    }

    @Test fun exportThenImportRestoresPresetsAndBackups() {
        val source = store()
        source.importPreset(ArchitectPreset.parse(fixture("real.amped")))
        source.writeBackup("backup-before-save", JSONObject().put("kind", "amp").put("slot", 1))
        val exported = source.export()

        val other = Files.createTempDirectory("amped-store-2").toFile()
        try {
            val target = LibraryStore(other) {}
            val message = target.importArchive(exported)
            assertTrue(message, message.contains("1 preset"))
            assertEquals(source.presets.value, target.presets.value)
            assertTrue(other.listFiles()!!.any { it.name.startsWith("backup-imported-") })
        } finally { other.deleteRecursively() }
    }

    @Test fun backupIsReadBackBeforeReturning() {
        val file = store().writeBackup("backup-factory", JSONObject().put("slot", 2))
        assertTrue(file.name.startsWith("backup-factory-"))
        assertEquals(2, JSONObject(file.readText()).getInt("slot"))
    }

    @Test fun firstAuditionSnapshotWinsUntilCleared() {
        val s = store()
        s.preserveAudition { JSONObject().put("name", "A").toString() }
        s.preserveAudition { JSONObject().put("name", "B").toString() }
        assertEquals("A", store().auditionName())
        s.clearAudition()
        assertFalse(s.auditionOutstanding())
    }

    @Test fun originalBackupIsSeededOnce() {
        store().seedOriginalBackup { "first" }
        store().seedOriginalBackup { "second" }
        assertEquals("first", File(dir, "backup-originale-mac.json").readText())
    }

    private fun profile(id: String) = CustomProfile(id, id, 1L, "x.wav", "21:0:0", 21, 0, 0, "00", List(5) { "ab" }, 1.0, 0.0)

    @Test fun undoingADeleteKeepsWhatWasSavedAfterIt() {
        val p = ArchitectPreset.parse(fixture("real.amped"))
        val s = store()
        s.addPreset(p.copy(id = "a")); s.addPreset(p.copy(id = "b"))
        s.deletePreset("b"); s.addPreset(p.copy(id = "c"))
        assertTrue(s.undoChange())
        assertEquals(setOf("a", "b", "c"), s.presets.value.map { it.id }.toSet())
    }

    @Test fun oneBadProfileDoesNotEmptyTheOthers() {
        store().addCustom(profile("good"))
        val file = File(dir, "custom_profiles.json")
        file.writeText(file.readText().trimEnd().removeSuffix("]") + ",{\"id\":\"x\"}]")
        val again = store()
        assertEquals(listOf("good"), again.customProfiles.value.map { it.id })
        again.addCustom(profile("new"))
        assertEquals(listOf("good", "new"), store().customProfiles.value.map { it.id })
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("backup-invalid-custom_profiles-") && "\"x\"" in it.readText() })
    }

    @Test fun aProfileWithoutItsErrorCanBeStored() {
        assertNull(store().addCustom(profile("n").copy(errorDb = Double.NaN)))
        assertTrue(store().customProfiles.value.single().errorDb.isNaN())
    }

    @Test fun favouritesAndRoomsTravelWithTheExport() {
        val s = store(); s.toggleFavorite("21:0:0"); s.saveVenues(listOf(VenueProfile("v", "Club", bass = 3)))
        val other = Files.createTempDirectory("amped-store-3").toFile()
        try {
            val t = LibraryStore(other) {}; t.importArchive(s.export())
            assertEquals(listOf("21:0:0"), t.cabinetPrefs.value.favorites)
            assertTrue(t.venues.value.any { it.name == "Club" && it.bass == 3 })
        } finally { other.deleteRecursively() }
    }

    @Test fun theShippedBackupOffersThreeAmpMemories() {
        val s = store(); s.seedOriginalBackup { File("src/main/assets/original_backup.json").readText() }
        assertEquals(mapOf(1 to "Clean", 2 to "New American Jesus", 3 to "New American Jesus"), s.ampBackups.value.associate { it.memory.slot to it.memory.label })
    }
}
