package com.example.amped3controller

import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Hands-free control of the stage screen.
 *
 * Bluetooth page turners and most cheap footswitches pair as a keyboard and send arrow, page or
 * media keys, so those need no setup at all. A MIDI footswitch (Bluetooth LE MIDI, or USB MIDI
 * through a hub) sends Program Change, which picks a song directly, or a Control Change on CC 80
 * and 81, which step forward and back, or on CC 82, which flips the boost (key B on a keyboard). The pedal itself stays on its own USB HID link.
 */
object Footswitch {
    /** What the stage screen does with a step or a direct pick; null when no stage screen is open. */
    var onStep: ((Int) -> Unit)? = null
    var onPick: ((Int) -> Unit)? = null
    var onBoost: (() -> Unit)? = null
    /** The last thing heard, shown on the stage screen so a player can check the pedal works. */
    var lastEvent by mutableStateOf("")
        private set

    fun forward(n: Int) { Handler(Looper.getMainLooper()).post { onStep?.invoke(n) } }
    private fun boost() { Handler(Looper.getMainLooper()).post { onBoost?.invoke() } }
    private fun pick(n: Int) { Handler(Looper.getMainLooper()).post { onPick?.invoke(n) } }

    /** Called by the activity for every key, before any view sees it: a focused button would take
     *  the arrows and Enter for itself. True when the stage screen used the key. */
    fun handleKey(event: KeyEvent): Boolean {
        val step = onStep ?: return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_B -> 0
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_N -> 1
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_P -> -1
            else -> return false
        }
        // act on the press only, and only once: a held switch repeats
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            lastEvent = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
            if (direction == 0) onBoost?.invoke() else step(direction)
        }
        return true
    }

    private val open = mutableMapOf<Int, MidiDevice>()
    private var midi: MidiManager? = null
    private var callback: MidiManager.DeviceCallback? = null

    /** Opens every MIDI source present now and any that appears later. Safe to call twice. */
    fun startMidi(context: Context) {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI) || callback != null) return
        val manager = context.applicationContext.getSystemService(Context.MIDI_SERVICE) as? MidiManager ?: return
        val handler = Handler(Looper.getMainLooper())
        fun attach(info: MidiDeviceInfo) {
            if (info.outputPortCount == 0 || info.id in open) return
            manager.openDevice(info, { device ->
                device ?: return@openDevice
                if (callback == null || info.id in open) { runCatching { device.close() }; return@openDevice }
                open[info.id] = device
                val port = device.openOutputPort(0) ?: return@openDevice
                port.connect(object : MidiReceiver() {
                    override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) = parse(msg, offset, count)
                })
            }, handler)
        }
        val added = object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(device: MidiDeviceInfo) = attach(device)
            override fun onDeviceRemoved(device: MidiDeviceInfo) { open.remove(device.id)?.let { runCatching { it.close() } } }
        }
        midi = manager; callback = added
        @Suppress("DEPRECATION") manager.devices.forEach(::attach)
        @Suppress("DEPRECATION") manager.registerDeviceCallback(added, handler)
    }

    fun stopMidi() {
        callback?.let { midi?.unregisterDeviceCallback(it) }
        callback = null; midi = null
        open.values.forEach { runCatching { it.close() } }; open.clear()
    }

    /** What a MIDI message asks for: a step (+1/-1) or a direct pick (song index). */
    sealed class Action { data class Step(val by: Int) : Action(); data class Pick(val index: Int) : Action(); data object Boost : Action() }

    private fun parse(msg: ByteArray, offset: Int, count: Int) {
        for (a in decode(msg, offset, count)) when (a) { is Action.Step -> forward(a.by); is Action.Pick -> pick(a.index); Action.Boost -> boost() }
    }

    /** Program Change n picks song n (0-based); CC 80 > 63 steps forward, CC 81 > 63 back, CC 82 > 63 flips the boost. Running status is not used by footswitches. */
    internal fun decode(msg: ByteArray, offset: Int, count: Int): List<Action> {
        val out = ArrayList<Action>()
        var i = offset
        val end = offset + count
        while (i < end) {
            val status = msg[i].toInt() and 0xff
            when (status and 0xf0) {
                0xc0 -> if (i + 1 < end) { val n = msg[i + 1].toInt() and 0x7f; lastEvent = "PC $n"; out += Action.Pick(n); i += 2 } else i++
                0xb0 -> if (i + 2 < end) {
                    val cc = msg[i + 1].toInt() and 0x7f; val v = msg[i + 2].toInt() and 0x7f
                    lastEvent = "CC $cc $v"
                    if (v > 63 && cc == 80) out += Action.Step(1)
                    if (v > 63 && cc == 81) out += Action.Step(-1)
                    if (v > 63 && cc == 82) out += Action.Boost
                    i += 3
                } else i++
                else -> i++
            }
        }
        return out
    }
}
