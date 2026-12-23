package com.makitian.screenlink

import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.exitProcess

/**
 * Runs outside the app, started by Shizuku with the same rights as a USB-connected computer.
 * Only that lets it create gamepads through /dev/uhid that every game sees as real ones.
 * They disappear by themselves when this process ends.
 */
class PadService : IPads.Stub() {
    private val pads = HashMap<Int, FileDescriptor>()

    @Synchronized
    override fun open(slot: Int, name: String): String? {
        if (slot in pads) return null
        return try {
            val fd = Os.open("/dev/uhid", OsConstants.O_RDWR, 0)
            try {
                write(fd, create(name, "screenlink-$slot"))
                write(fd, input(PadReport.NEUTRAL))
            } catch (e: Exception) {
                Os.close(fd)
                throw e
            }
            pads[slot] = fd
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }

    @Synchronized
    override fun report(slot: Int, report: ByteArray) {
        val fd = pads[slot] ?: return
        if (report.size != PadReport.SIZE) return
        try { write(fd, input(report)) } catch (e: Exception) { close(slot) }
    }

    @Synchronized
    override fun close(slot: Int) {
        try { pads.remove(slot)?.let { Os.close(it) } } catch (_: Exception) {}
    }

    override fun destroy() { exitProcess(0) }

    private fun write(fd: FileDescriptor, event: ByteArray) { Os.write(fd, event, 0, event.size) }

    // Layouts below are struct uhid_event from the Linux kernel's uhid.h.
    private fun create(name: String, unique: String): ByteArray {
        val d = PadReport.DESCRIPTOR
        val b = ByteBuffer.allocate(280 + d.size).order(ByteOrder.nativeOrder())
        fun text(at: Int, s: String, max: Int) {
            val raw = s.toByteArray()
            b.position(at)
            b.put(raw, 0, minOf(raw.size, max - 1))
        }
        b.putInt(11) // UHID_CREATE2
        text(4, name, 128)
        text(196, unique, 64)
        b.position(260)
        b.putShort(d.size.toShort()).putShort(6) // BUS_VIRTUAL
        // An Xbox 360 pad's numbers, so Android and games use a button layout they already know.
        b.putInt(0x045E).putInt(0x028E).putInt(0).putInt(0)
        b.put(d)
        return b.array()
    }

    private fun input(report: ByteArray): ByteArray =
        ByteBuffer.allocate(6 + report.size).order(ByteOrder.nativeOrder()).putInt(12).putShort(report.size.toShort()).put(report).array()
}
