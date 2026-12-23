package com.makitian.screenlink

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Run by GitHub on an emulator as the shell user, the same rights Shizuku gives. See .github/pad-test.sh. */
object PadSelfTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val service = PadService()
        for (slot in 2..3) println("open $slot: " + (service.open(slot, "ScreenLink Player $slot") ?: "ok"))
        Thread.sleep(4000)
        val packet = ByteBuffer.allocate(PadReport.PACKET).order(ByteOrder.LITTLE_ENDIAN)
        packet.put(1).putShort(1).putInt(1 or (1 shl 15)).putShort(32767).putShort(0).putShort(0).putShort(0).put(0).put(0)
        packet.flip()
        repeat(20) {
            service.report(2, PadReport.fromPacket(packet))
            Thread.sleep(100)
            service.report(2, PadReport.NEUTRAL)
            Thread.sleep(100)
        }
        Thread.sleep(3000)
        println("done")
    }
}
