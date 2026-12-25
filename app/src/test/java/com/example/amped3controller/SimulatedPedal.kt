package com.example.amped3controller

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * An AMPED 3 made of memory: it answers the reports the app sends the way docs/PROTOCOL_VERIFICATION.md
 * says the hardware does. It models what was observed (a save stores the live state, not the packet's
 * payload; the 15-byte AMP format; the DSP handshake) and proves nothing beyond that.
 */
class SimulatedPedal : HidLink {
    class Slot(var name: ByteArray, var bytes: IntArray)

    val amp = IntArray(52) { 10 }.also { it[21] = 1; it[32] = 0 }
    val cab = IntArray(84) { 20 }.also { it[0] = 20; it[1] = 5; it[2] = 1 }
    var ampSlot = 1
    var cabSlot = 1
    val ampSlots = (1..3).associateWith { n -> Slot("Amp $n".toByteArray(), IntArray(15) { n * 10 + it }) }
    val cabSlots = (1..3).associateWith { n -> Slot("Cab $n".toByteArray(), cab.copyOf().also { it[3] = n }) }
    /** Every report received, oldest first. */
    val received = CopyOnWriteArrayList<ByteArray>()
    /** Completed DSP transfers: the chunks of each. */
    val transfers = CopyOnWriteArrayList<List<String>>()
    @Volatile var unplugged = false
    /** Lets a test refuse or alter a write: return true to swallow the report. */
    @Volatile var intercept: (ByteArray) -> Boolean = { false }
    /** Holds back the first answer to each sync, to keep a command busy. */
    @Volatile var delayMs = 0L

    private val out = LinkedBlockingQueue<ByteArray>()
    private val chunks = ArrayList<String>()

    init { recallAmp(1); cabSlots.getValue(1).bytes.copyInto(cab) }
    private fun recallAmp(slot: Int) { ampSlot = slot; AmpedProtocol.ampStoredOffsets.forEach { (byte, o) -> amp[o] = ampSlots.getValue(slot).bytes[byte] } }

    private fun reply(vararg head: Int, data: List<Int> = emptyList()) { out += AmpedProtocol.packet(*head, *data.toIntArray()) }

    override fun write(bytes: ByteArray) {
        check(!unplugged) { "unplugged" }
        check(bytes.size == 64)
        received += bytes
        if (intercept(bytes)) return
        val b = IntArray(64) { bytes[it].toInt() and 255 }
        when (b[0]) {
            0x16 -> repeat(b[3]) { amp[b[1] + it] = b[4 + it] }
            0xa9 -> repeat(b[3]) { cab[b[1] + it] = b[4 + it] }
            0xaa -> { chunks.clear(); reply(0xab, 0) }
            0xac -> { chunks += AmpedProtocol.hex(bytes); if (chunks.size == 5) { transfers += chunks.toList(); reply(0xad) } else reply(0xab, chunks.size) }
            0xaf -> { cabSlots.getValue(b[1] + 1).bytes = cab.copyOf(); reply(0xaf, b[1]) }
            2 -> two(b)
        }
    }
    private fun two(b: IntArray) {
        val slot = b[2]
        when (b[1]) {
            0x16 -> { if (delayMs > 0) Thread.sleep(delayMs); reply(2, 0x16, ampSlot, 0); reply(0x16, 0, 0, 52, data = amp.toList()) }
            6 -> { reply(2, 6, cabSlot, 0); reply(0xa9, 0, 0, 60, data = cab.take(60)); reply(0xa9, 60, 0, 24, data = cab.drop(60)) }
            0x14 -> ampSlots.getValue(slot).name.let { n -> reply(2, 0x14, slot, n.size, data = n.map { it.toInt() and 255 }) }
            0x15 -> reply(2, 0x15, slot, 15, data = ampSlots.getValue(slot).bytes.toList())
            4 -> cabSlots.getValue(slot).name.let { n -> reply(2, 4, slot, n.size, data = n.map { it.toInt() and 255 }) }
            5 -> { val v = cabSlots.getValue(slot).bytes.toList(); reply(2, 5, slot, 60, data = v.take(60)); reply(2, 5, slot, 24, data = v.drop(60)) }
            0x11 -> recallAmp(slot)
            1 -> { cabSlot = slot; cabSlots.getValue(slot).bytes.copyInto(cab) }
            0x13 -> { val s = ampSlots.getValue(slot); s.bytes = IntArray(15) { amp[AmpedProtocol.ampStoredOffsets.getValue(it)] } }
            0x12 -> ampSlots.getValue(slot).name = ByteArray(b[3]) { b[4 + it].toByte() }
            2 -> cabSlots.getValue(slot).name = ByteArray(b[3]) { b[4 + it].toByte() }
        }
    }
    override fun read(running: Boolean): ByteArray? {
        if (unplugged) { if (!running) return null; error("unplugged") }
        return out.poll(5, TimeUnit.MILLISECONDS)
    }
    override fun cancel() {}
    override fun close() { out.clear() }

    /** Reports that change the pedal or its memories, not the ones that ask for something. */
    fun writes(from: Int = 0) = received.drop(from).filter { r -> r[0] != 7.toByte() && !(r[0] == 2.toByte() && r[1].toInt() in listOf(0x16, 6, 4, 5, 0x14, 0x15)) }
}
