package com.makitian.screenlink

/**
 * Keeps video from piling up when the connection can't carry it. A slightly softer picture now
 * beats a sharp one that arrives late. Fed twice a second for each viewer.
 */
class RateGuard(max: Int) {
    var max = max
        set(v) { field = v; cap = v; ceiling = Double.MAX_VALUE; lateInARow = 0 }
    private var cap = max
    private var ceiling = Double.MAX_VALUE
    private var baseRtt = 0.0
    private var lateInARow = 0
    private var calm = 0

    fun update(queueMs: Double, rttMs: Double, sentBps: Double): Int {
        if (rttMs > 0) baseRtt = if (baseRtt == 0.0 || rttMs < baseRtt) rttMs else baseRtt + (rttMs - baseRtt) * 0.01
        val late = queueMs > 35 || rttMs - baseRtt > 70
        lateInARow = if (late) lateInARow + 1 else 0
        calm = if (late) 0 else calm + 1
        // One late reading is usually just a scene change. Two, or a very late one, is a slow connection.
        if (lateInARow >= 2 || queueMs > 120) {
            val carried = if (sentBps > 0) minOf(cap.toDouble(), sentBps) else cap.toDouble()
            ceiling = carried
            cap = (carried * 0.8).toInt()
            lateInARow = 0
        } else if (calm > 4) {
            // Climb quickly to just under what last failed, then feel the way carefully.
            cap = (cap * if (cap < ceiling * 0.9) 1.05 else 1.015).toInt()
        }
        cap = cap.coerceIn(minOf(FLOOR, max), max)
        return cap
    }

    private companion object { const val FLOOR = 400_000 }
}
