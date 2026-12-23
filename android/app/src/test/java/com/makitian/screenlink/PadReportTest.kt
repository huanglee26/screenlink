package com.makitian.screenlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PadReportTest {
    private fun packet(buttons: Int = 0, axes: List<Int> = listOf(0, 0, 0, 0), lt: Int = 0): ByteBuffer {
        val b = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
        b.put(1).putShort(7).putInt(buttons)
        axes.forEach { b.putShort(it.toShort()) }
        b.put(lt.toByte()).put(0)
        b.flip()
        return b
    }

    private fun fields(r: ByteArray): List<Int> {
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        return List(7) { b.getShort().toInt() and 0xFFFF } + b.get().toInt()
    }

    @Test fun descriptorMatchesReportSize() {
        val d = PadReport.DESCRIPTOR.map { it.toInt() and 0xFF }
        var i = 0
        var size = 0
        var count = 0
        var bits = 0
        while (i < d.size) {
            val n = listOf(0, 1, 2, 4)[d[i] and 3]
            var value = 0
            for (k in 0 until n) value = value or (d[i + 1 + k] shl (8 * k))
            when (d[i] and 0xFC) { 0x74 -> size = value; 0x94 -> count = value; 0x80 -> bits += size * count }
            i += 1 + n
        }
        assertEquals(PadReport.SIZE * 8, bits)
    }

    @Test fun nothingPressedIsNeutral() = assertArrayEquals(PadReport.NEUTRAL, PadReport.fromPacket(packet()))

    @Test fun buttonsSticksAndTriggers() {
        val pressed = (1 shl 0) or (1 shl 2) or (1 shl 5) or (1 shl 9)
        assertEquals(
            listOf(65535, 1, 32768, 32768, 32767, 0, 0x889, 0),
            fields(PadReport.fromPacket(packet(pressed, listOf(32767, -32767, 0, 0), lt = 255))),
        )
    }

    @Test fun dpadDirections() {
        val up = 1 shl 12
        val down = 1 shl 13
        val left = 1 shl 14
        val right = 1 shl 15
        val order = listOf(up, up or right, right, right or down, down, down or left, left, left or up)
        assertEquals((1..8).toList(), order.map { fields(PadReport.fromPacket(packet(it))).last() })
        assertEquals(0, fields(PadReport.fromPacket(packet(left or right))).last())
    }

    @Test fun homeButtonIsIgnored() = assertArrayEquals(PadReport.NEUTRAL, PadReport.fromPacket(packet(1 shl 16)))

    @Test fun oldAndBrokenPacketsAreSpotted() {
        assertEquals(7, PadReport.sequence(packet()))
        assertNull(PadReport.sequence(ByteBuffer.allocate(3)))
        assertNull(PadReport.sequence(ByteBuffer.allocate(17)))
        assertTrue(PadReport.isNewer(2, 65534))
        assertFalse(PadReport.isNewer(65534, 2))
        assertFalse(PadReport.isNewer(5, 5))
    }
}
