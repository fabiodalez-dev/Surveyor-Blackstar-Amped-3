package com.example.amped3controller

/** 64-byte reports to and from the pedal. [UsbHidLink] is the real one; the tests use a simulated pedal. */
interface HidLink {
    fun write(bytes: ByteArray)
    /** One report, or null when none arrived in time. [running] tells a deliberate close from a pulled cable. */
    fun read(running: Boolean): ByteArray?
    fun cancel()
    fun close()
}
