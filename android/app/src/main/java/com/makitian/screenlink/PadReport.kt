package com.makitian.screenlink

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns the 17-byte packet from a viewer's browser into what an Xbox-style gamepad would send. */
object PadReport {
    const val SIZE = 15
    const val PACKET = 17

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    val DESCRIPTOR = bytes(
        0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0xA1, 0x00, // A game pad
        0x09, 0x30, 0x09, 0x31, 0x09, 0x33, 0x09, 0x34, // Left stick X Y, right stick Rx Ry
        0x15, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00, 0x75, 0x10, 0x95, 0x04, 0x81, 0x02,
        0x09, 0x32, 0x09, 0x35, 0x26, 0xFF, 0x7F, 0x95, 0x02, 0x81, 0x02, // Triggers Z Rz
        0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x25, 0x01, 0x95, 0x10, 0x75, 0x01, 0x81, 0x02, // 16 buttons
        0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14, // D-pad
        0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
        0x75, 0x04, 0x95, 0x01, 0x81, 0x03, // Padding
        0xC0, 0xC0,
    )

    // Browser button number -> gamepad button bit. The Home button (16) is left out on purpose:
    // a friend shouldn't be able to leave the game.
    private val BUTTONS = mapOf(0 to 0, 1 to 1, 2 to 3, 3 to 4, 4 to 6, 5 to 7, 8 to 10, 9 to 11, 10 to 13, 11 to 14)

    val NEUTRAL: ByteArray = build(0, 0, 0, 0, 0, 0, 0)

    /** Newer than [last], allowing for the counter wrapping around. */
    fun isNewer(seq: Int, last: Int) = ((seq - last) and 0xFFFF).let { it != 0 && it < 0x8000 }

    fun sequence(packet: ByteBuffer): Int? =
        if (packet.remaining() == PACKET && packet.get(packet.position()).toInt() == 1) {
            packet.duplicate().order(ByteOrder.LITTLE_ENDIAN).getShort(packet.position() + 1).toInt() and 0xFFFF
        } else null

    fun fromPacket(packet: ByteBuffer): ByteArray {
        val p = packet.slice().order(ByteOrder.LITTLE_ENDIAN)
        return build(
            p.getInt(3), p.getShort(7).toInt(), p.getShort(9).toInt(), p.getShort(11).toInt(), p.getShort(13).toInt(),
            p.get(15).toInt() and 0xFF, p.get(16).toInt() and 0xFF,
        )
    }

    private fun build(pressed: Int, lx: Int, ly: Int, rx: Int, ry: Int, lt: Int, rt: Int): ByteArray {
        fun down(n: Int) = pressed ushr n and 1
        val out = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        for (axis in intArrayOf(lx, ly, rx, ry)) out.putShort((axis + 32768).toShort())
        for (trigger in intArrayOf(lt, rt)) out.putShort((trigger * 32767 / 255).toShort())
        out.putShort(BUTTONS.entries.fold(0) { bits, (from, to) -> bits or (down(from) shl to) }.toShort())
        val x = down(15) - down(14)
        val y = down(13) - down(12)
        // Clockwise from up, 0 when centred. Rows: up, middle, down. Columns: left, middle, right.
        out.put(intArrayOf(8, 1, 2, 7, 0, 3, 6, 5, 4)[(y + 1) * 3 + x + 1].toByte())
        return out.array()
    }
}
