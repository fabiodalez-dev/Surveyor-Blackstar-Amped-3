package com.example.amped3controller

import com.example.amped3controller.dsp.CabProfile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The controller against [SimulatedPedal]: what reaches the pedal, what the memories end up holding. */
class ControllerTest {
    private val dir = Files.createTempDirectory("amped-controller").toFile()
    private val pedal = SimulatedPedal()
    private lateinit var c: AmpedMidiController

    private fun controller(link: HidLink = pedal) = AmpedMidiController(null, dir, { File("src/main/assets/$it").readText() }, { link })
    private fun waitFor(what: String, seconds: Int = 15, test: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!test()) { if (System.currentTimeMillis() > end) fail("timeout: $what · ${c.state.value.status}"); Thread.sleep(3) }
    }
    private fun idle() = waitFor("idle") { c.state.value.synced && !c.state.value.busy }
    private fun connect() { c.startWorker {}; waitFor("six memories") { c.state.value.synced && c.state.value.ampStored.size == 3 && c.state.value.cabStored.size == 3 } }
    private fun preset(id: String, gain: Int, slot: Int = 1, cabKey: String = "21:0:0"): LocalPreset {
        val p = c.factory.find(cabKey)!!
        return LocalPreset(id, id, List(52) { if (it == 0) gain else 5 }, List(84) { if (it < 3) p.getInt(listOf("cab", "mic", "axis")[it]) else 30 }, slot, p.toString())
    }

    @Before fun start() { c = controller(); connect() }
    @After fun stop() { c.close(); dir.deleteRecursively() }

    @Test fun savingUsesTheKnobTurnedOnThePanelAfterTheLastSync() {
        pedal.amp[0] = 99   // moved by hand, never reported
        c.saveAmpHardware(1, "Solo"); idle()
        assertEquals(99, pedal.ampSlots.getValue(1).bytes[0])
        assertEquals("Solo", String(pedal.ampSlots.getValue(1).name))
        assertEquals(99, c.state.value.ampStored.getValue(1)[0])
        assertFalse(c.state.value.ampModified)
    }

    @Test fun editsNotSavedAreShown() {
        assertFalse(c.state.value.ampModified)
        c.setParameter(false, 0, 77); idle()
        assertTrue(c.state.value.ampModified)
        assertFalse(c.state.value.cabModified)
        c.setParameter(true, 3, 77); idle()
        assertTrue(c.state.value.cabModified)
    }

    @Test fun swapKeepsNamesThatAreNotAscii() {
        val name = "Solè".toByteArray(Charsets.ISO_8859_1)
        pedal.ampSlots.getValue(1).name = name
        val one = pedal.ampSlots.getValue(1).bytes.copyOf(); val two = pedal.ampSlots.getValue(2).bytes.copyOf()
        c.swapAmpSlots(1, 2); waitFor("start") { c.state.value.busy }; idle()
        assertArrayEquals(one, pedal.ampSlots.getValue(2).bytes); assertArrayEquals(name, pedal.ampSlots.getValue(2).name)
        assertArrayEquals(two, pedal.ampSlots.getValue(1).bytes); assertEquals("Amp 2", String(pedal.ampSlots.getValue(1).name))
        assertEquals(1, pedal.ampSlot)
    }

    @Test fun aSwapThatFailsHalfwayPutsBothMemoriesBack() {
        val before = pedal.ampSlots.mapValues { it.value.bytes.toList() to String(it.value.name) }
        // the second half cannot name slot 1; the undo has to succeed all the same
        pedal.intercept = { it[0] == 2.toByte() && it[1] == 0x12.toByte() && it[2] == 1.toByte() && String(it, 4, 5) == "Amp 2" }
        c.swapAmpSlots(1, 2); waitFor("start") { c.state.value.busy }; idle()
        assertEquals(before, pedal.ampSlots.mapValues { it.value.bytes.toList() to String(it.value.name) })
        assertTrue(c.state.value.status, c.state.value.status.contains("com'erano") || c.state.value.status.contains("put back"))
    }

    @Test fun swapLeavesUnsavedEditsAudible() {
        c.setParameter(false, 0, 88); idle()
        c.swapAmpSlots(2, 3); waitFor("start") { c.state.value.busy }; idle()
        assertEquals(88, pedal.amp[0]); assertEquals(1, pedal.ampSlot)
        assertEquals(10, pedal.ampSlots.getValue(1).bytes[0])
    }

    @Test fun anOverwrittenMemoryComesBackFromItsBackup() {
        val original = pedal.ampSlots.getValue(1).bytes.toList()
        c.setParameter(false, 0, 120); idle()
        c.saveAmpHardware(1, "Mistake"); waitFor("start") { c.state.value.busy }; idle()
        val b = c.ampBackups.value.first { it.memory.slot == 1 && it.memory.label == "Amp 1" }
        c.restoreAmpBackup(b); waitFor("start") { c.state.value.busy }; idle()
        assertEquals(original, pedal.ampSlots.getValue(1).bytes.toList())
        assertEquals("Amp 1", String(pedal.ampSlots.getValue(1).name))
        // and the mistake itself was kept, so even the restore can be undone
        assertTrue(c.ampBackups.value.any { it.memory.label == "Mistake" })
    }

    @Test fun theLastSongAskedForWhileBusyIsTheOneLoaded() {
        pedal.delayMs = 60
        c.applyLocal(preset("a", 40)); c.applyLocal(preset("b", 50)); c.applyLocal(preset("c", 60)); c.toggleBoost()
        waitFor("c loaded") { c.currentPreset.value == "c" && c.state.value.synced && !c.state.value.busy && pedal.amp[32] and 64 != 0 }
        assertEquals(60, pedal.amp[0])
        assertFalse("b was superseded before it started", pedal.received.any { it[0] == 0x16.toByte() && it[1] == 0.toByte() && it[4] == 50.toByte() })
    }

    @Test fun theSameCabinetIsNotSentAgainUnlessAskedForTwice() {
        c.applyLocal(preset("a", 40)); idle(); assertEquals(1, pedal.transfers.size)
        val mark = pedal.received.size
        c.applyLocal(preset("b", 41)); waitFor("b") { c.currentPreset.value == "b" }; idle()
        assertEquals(1, pedal.transfers.size)
        assertEquals("only the gain differs", 1, pedal.writes(mark).size)
        c.applyLocal(preset("b", 41)); waitFor("start") { c.state.value.busy }; idle()
        assertEquals("asked for again: everything goes out", 2, pedal.transfers.size)
        c.applyLocal(preset("d", 41, cabKey = "4:0:0")); waitFor("d") { c.currentPreset.value == "d" }; idle()
        assertEquals(3, pedal.transfers.size)
    }

    @Test fun theRoomAndTheGuitarAddUpAndSurviveARestart() {
        c.saveVenues(listOf(VenueProfile("v", "Club", bass = 7, reverb = -40, cabLow = 10)))
        c.saveGuitars(listOf(GuitarProfile("g", "Strat", gain = 6, bass = -2)))
        c.chooseVenue("v"); c.chooseGuitar("g")
        c.applyLocal(preset("a", 40)); idle()
        assertEquals(46, pedal.amp[0]); assertEquals(10, pedal.amp[4]); assertEquals(0, pedal.amp[3]); assertEquals(40, pedal.cab[70])
        val again = controller(SimulatedPedal())
        assertEquals("v", again.activeVenue.value); assertEquals("g", again.activeGuitar.value)
    }

    @Test fun updatingAPresetTakesTheLiveSoundAndCanBeUndone() {
        c.applyLocal(preset("a", 40)); idle()
        c.saveLocal("Mine"); val id = c.presets.value.single().id
        c.setParameter(false, 0, 90); idle()
        c.chooseVenue("boomy"); assertFalse("a correction would be counted twice", c.updatePresetSound(id)); c.chooseVenue(null)
        assertTrue(c.updatePresetSound(id)); assertEquals(90, c.presets.value.single().amp[0])
        assertTrue(c.undoPresetChange()); assertEquals(40, c.presets.value.single().amp[0])
    }

    @Test fun aDraggedFaderIsHeardAndUndoneAsOneMove() {
        val before = pedal.amp[0]
        for (v in 20..60) { c.previewParameter(false, 0, v); Thread.sleep(1) }
        waitFor("heard before the release") { pedal.amp[0] == 60 }
        assertTrue("throttled", pedal.writes().size < 41)
        c.setParameter(false, 0, 61); idle(); assertEquals(61, pedal.amp[0])
        assertEquals(listOf(AmpedMidiController.Change(false, 0, before, 61)), c.history.value)
        c.undo(); waitFor("undo") { pedal.amp[0] == before }; idle()
    }

    @Test fun movedPolesAreNeverStored() {
        val f = c.factory.find("21:0:0")!!
        val v = c.factory.values("21:0:0").copyOf(); v[4] = v[4] * 0.999f
        val (header, chunks) = CabProfile.encode(f.getString("header"), v)!!
        val moved = CustomProfile("m", "Moved", 1, "x", "21:0:0", 21, 0, 0, header, chunks, 1.0, 0.0)   // freePoles says false
        assertFalse(c.storable(moved.header, moved.chunks))
        assertTrue(c.storable(f.getString("header"), c.factory.chunks("21:0:0")))
        c.confirmFactorySlot(2); idle()
        c.writeCustomToSlot(moved, 2, "Moved"); idle()
        assertEquals("Cab 2", String(pedal.cabSlots.getValue(2).name))
        // the other way in: audition it, then save the live cabinet
        c.chooseCab(21, 0, 0); idle()
        c.audition(moved); waitFor("audition") { c.state.value.customLoaded }; idle()
        assertEquals("it can be listened to", 2, pedal.transfers.size)
        c.saveCabHardware(2, "Moved"); idle()
        assertEquals("Cab 2", String(pedal.cabSlots.getValue(2).name))
    }

    @Test fun aFactoryPoleBankIsStillStored() {
        c.confirmFactorySlot(2); idle()
        c.chooseCab(4, 0, 0); idle()
        c.saveCabHardware(2, "Mine"); idle()
        assertEquals("Mine", String(pedal.cabSlots.getValue(2).name)); assertEquals(4, pedal.cabSlots.getValue(2).bytes[0])
    }

    @Test fun aPulledCableFreesTheControllerAndTheNextConnectionWorks() {
        pedal.delayMs = 50
        c.applyLocal(preset("a", 40)); c.applyLocal(preset("b", 50))
        pedal.unplugged = true
        waitFor("offline") { !c.state.value.connected && !c.state.value.busy }
        assertNull(c.currentPreset.value)
        val mark = pedal.received.size
        c.applyLocal(preset("b", 50))   // said, not swallowed
        assertTrue(c.state.value.status, c.state.value.status.contains("non collegata") || c.state.value.status.contains("not connected"))
        pedal.unplugged = false; pedal.delayMs = 0
        waitFor("worker gone") { runCatching { c.startWorker {} }; c.state.value.connected }; waitFor("sync") { c.state.value.synced }
        Thread.sleep(50); assertTrue("nothing left over from before", pedal.writes(mark).isEmpty())
        c.applyLocal(preset("b", 50)); idle(); assertEquals(50, pedal.amp[0])
    }

    @Test fun aConversionDoesNotLockThePedal() {
        c.design(Recipe("21:0:0"), "copy")
        assertTrue(c.state.value.computing); assertFalse(c.state.value.busy)
        c.setParameter(false, 0, 33); waitFor("written during the conversion") { pedal.amp[0] == 33 }
        waitFor("done") { !c.state.value.computing }; assertNotNull(c.conversion.value)
    }

    @Test fun anUnchangedPedalIsBackedUpOnce() {
        fun copies() = dir.listFiles()!!.count { it.name.startsWith("backup-hardware-") }
        waitFor("first") { copies() == 1 }
        c.disconnect(); connect(); idle(); assertEquals(1, copies())
    }
}
