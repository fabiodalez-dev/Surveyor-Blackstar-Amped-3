package com.example.amped3controller

import com.example.amped3controller.dsp.CabLab
import com.example.amped3controller.dsp.SafetyCheck
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Presets, setlists, guitars, links, footswitch decoding and the overall curve. */
class LiveFeaturesTest {
    private val dir: File = Files.createTempDirectory("amped-live").toFile()
    private fun store() = LibraryStore(dir) {}
    @After fun cleanup() { dir.deleteRecursively() }

    private fun preset(id: String, name: String, folder: String = "") = LocalPreset(id, name, List(52) { 64 }, List(84) { 128 }, 1, null, "both", folder)

    @Test fun olderPresetFilesStillLoadAndFoldersRoundTrip() {
        val old = JSONArray().put(JSONObject().put("id", "1").put("name", "Old").put("amp", JSONArray(List(52) { 0 })).put("cab", JSONArray(List(84) { 0 })))
        val parsed = LocalPreset.parseList(old.toString()).single()
        assertEquals("", parsed.folder); assertEquals("", parsed.notes)
        val p = preset("2", "Lead", "Band").copy(notes = "solo")
        assertEquals(p, LocalPreset.parseList(JSONArray().put(p.json()).toString()).single())
    }

    @Test fun deleteKeepsACopyAndUndoBringsItBack() {
        val s = store()
        s.addPreset(preset("1", "A")); s.addPreset(preset("2", "B"))
        s.deletePreset("1")
        assertEquals(listOf("2"), s.presets.value.map { it.id })
        assertTrue(s.undoChange())
        assertEquals(setOf("1", "2"), s.presets.value.map { it.id }.toSet())
        assertFalse(s.undoChange())
    }

    @Test fun renamingNeverTouchesTheSound() {
        val s = store()
        s.addPreset(preset("1", "A"))
        s.updatePreset("1") { it.copy(name = "Renamed", folder = "Live", amp = List(52) { 0 }) }
        val p = s.presets.value.single()
        assertEquals("Renamed", p.name); assertEquals("Live", p.folder); assertEquals(List(52) { 64 }, p.amp)
    }

    @Test fun setlistsAndGuitarsSurviveARestartAndTheExport() {
        val list = Setlist("s1", "Friday", listOf(Setlist.Song("Intro", "1", "capo 2"), Setlist.Song("Song 2", "2")))
        store().saveSetlists(listOf(list))
        store().saveGuitars(listOf(GuitarProfile("g", "Strat", gain = 5)))
        assertEquals(listOf(list), store().setlists.value)
        assertEquals("Strat", store().guitars.value.single().name)
        val exported = JSONObject(store().export())
        assertEquals(1, exported.getJSONArray("setlists").length())
        assertEquals(1, exported.getJSONArray("guitars").length())
    }

    @Test fun guitarOffsetsAreClampedAndOnlyTouchTheirKnobs() {
        val g = GuitarProfile("x", "x", gain = 30, treble = -200, cabHigh = 40)
        val amp = List(52) { 120 }
        val changes = g.ampChanges(amp)
        assertEquals(mapOf(0 to 127, 6 to 0), changes)
        assertEquals(mapOf(81 to 255), g.cabChanges(List(84) { 250 }))
        assertTrue(GuitarProfile("n", "n").ampChanges(amp).isEmpty())
        // parsed values are bounded even if the file is not
        val wild = GuitarProfile.parseList(JSONArray().put(JSONObject().put("id", "w").put("name", "w").put("gain", 999).put("cabHigh", -999)).toString()).single()
        assertEquals(40, wild.gain); assertEquals(-80, wild.cabHigh)
    }

    @Test fun aProfileSurvivesTheLinkAndTheLinkIsShort() {
        val p = CustomProfile("id1", "My cab", 1L, "x.wav", "21:0:0", 21, 0, 0, "00".repeat(30), List(5) { "ab".repeat(60) }, 1.5, 0.0, true, null, "note")
        val link = ProfileLink.encode(p.exportJson())
        assertTrue(link.startsWith("surveyor://cab?v=1&d="))
        assertTrue("link is ${link.length} chars", link.length < 1500)
        assertEquals(p, CustomProfile.parseExport(ProfileLink.decode(link)))
        assertThrows(Exception::class.java) { ProfileLink.decode("https://example.com/?d=abc") }
        assertThrows(Exception::class.java) { ProfileLink.decode("surveyor://cab?v=1&d=AAAA") }
    }

    @Test fun footswitchMidiMessages() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }
        assertEquals(listOf(Footswitch.Action.Pick(4)), Footswitch.decode(b(0xc0, 4), 0, 2))
        assertEquals(listOf(Footswitch.Action.Step(1), Footswitch.Action.Step(-1)), Footswitch.decode(b(0xb0, 80, 127, 0xb3, 81, 100), 0, 6))
        assertEquals(listOf(Footswitch.Action.Boost), Footswitch.decode(b(0xb0, 82, 127), 0, 3))
        assertTrue(Footswitch.decode(b(0xb0, 80, 0, 0x90, 60, 100), 0, 6).isEmpty())   // release and a note do nothing
    }

    @Test fun overallCurveIsTheCabinetWhenEqAndCutsAreNeutral() {
        val cab = MutableList(84) { 0 }
        for (band in AmpedProtocol.cabEqBands) cab[band] = 127   // -0.04 dB: as flat as the byte allows
        val flat = DoubleArray(CabLab.GRID_HZ.size) { 0.0 }
        assertTrue(ChainCurve.total(flat, cab).all { kotlin.math.abs(it) < 0.1 })
        cab[AmpedProtocol.CAB_LOW_CUT_ON] = 1; cab[AmpedProtocol.CAB_LOW_CUT_FREQ] = 255   // 400 Hz
        val cut = ChainCurve.total(flat, cab)
        val at50 = cut[CabLab.GRID_HZ.indexOfFirst { it >= 50 }]
        assertTrue("low cut at 400 Hz should take 50 Hz down a lot, got $at50", at50 < -30)
        assertTrue(kotlin.math.abs(cut.last()) < 0.1)
    }

    @Test fun safetyReasonsFollowTheLanguage() {
        val before = lang
        try {
            lang = "it"
            assertEquals("i coefficienti non sono 65 valori finiti", SafetyCheck.verify(FloatArray(3)).summary)
            lang = "en"
            assertEquals("coefficients are not 65 finite values", SafetyCheck.verify(FloatArray(3)).summary)
        } finally { lang = before }
    }

    @Test fun everyBankIsNeverWorseThanTheNearestOnes() {
        val profiles = FactoryProfiles(java.io.File("src/main/assets/cab_profiles.json").readText())
        val recipe = Recipe("21:0:0", b = "4:3:1", ratioA = 0.5)
        val auto = IrConversion.design(recipe.copy(template = IrOptions.AUTO), "x", profiles)
        val every = IrConversion.design(recipe.copy(template = IrOptions.EVERY), "x", profiles)
        assertTrue(auto.verdict.passed && every.verdict.passed)
        assertTrue("${every.errorDb} vs ${auto.errorDb}", every.errorDb <= auto.errorDb)
    }

    @Test fun aRoomIsAddedAfterTheGuitarAndStaysInRange() {
        val p = LocalPreset("p", "P", List(52) { 60 }, List(84) { 250 }, 1, "{}")
        val q = p.corrected(GuitarProfile("g", "G", bass = 5), VenueProfile("v", "V", bass = -10, treble = 40, cabHigh = 80))
        assertEquals(55, q.amp[4]); assertEquals(100, q.amp[6]); assertEquals(255, q.cab[81])
        assertEquals(p, p.corrected(null, null))
        assertEquals(VenueProfile("v", "V", bass = -10), VenueProfile.parse(org.json.JSONObject().put("id", "v").put("name", "V").put("bass", -10)))
    }
}
