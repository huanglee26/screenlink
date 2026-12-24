package com.makitian.screenlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RateGuardTest {
    /** A pretend connection that can only carry [link] bits a second and queues the rest. */
    private class Link(var link: Double) {
        var backlog = 0.0
        fun step(rate: Int): Pair<Double, Double> {
            val offered = backlog + rate * 0.5
            val sent = minOf(offered, link * 0.5)
            backlog = offered - sent
            return backlog / link * 1000 to sent * 2
        }
    }

    private fun run(guard: RateGuard, link: Link, start: Int, seconds: Int): List<Pair<Double, Int>> {
        var rate = start
        return List(seconds * 2) {
            val (queue, sent) = link.step(rate)
            rate = guard.update(queue, 40.0, sent)
            queue to rate
        }
    }

    @Test fun goodConnectionKeepsFullQuality() =
        assertTrue(run(RateGuard(5_000_000), Link(20e6), 5_000_000, 60).all { it.second == 5_000_000 })

    @Test fun slowUploadStopsPilingUp() {
        val settled = run(RateGuard(5_000_000), Link(2e6), 5_000_000, 90).drop(30)
        val queue = settled.map { it.first }.average()
        val rate = settled.map { it.second }.average()
        assertTrue("average queue was $queue ms", queue < 40)
        assertTrue("average rate was $rate", rate > 1_300_000)
    }

    @Test fun qualityComesBackWhenTheConnectionImproves() {
        val guard = RateGuard(5_000_000)
        val link = Link(2e6)
        val before = run(guard, link, 5_000_000, 30).last().second
        link.link = 20e6
        assertEquals(5_000_000, run(guard, link, before, 90).last().second)
    }

    @Test fun oneSlowMomentIsIgnored() {
        val guard = RateGuard(5_000_000)
        guard.update(0.0, 40.0, 4e6)
        assertEquals(5_000_000, guard.update(60.0, 40.0, 4e6))
        assertEquals(5_000_000, guard.update(0.0, 40.0, 4e6))
    }
}
