package ru.skachay.app.updates

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressThrottleTest {
    @Test
    fun passesTheFirstTheFinalAndAtMostFourUpdatesASecond() {
        var now = 0L
        val published = mutableListOf<Long>()
        val throttle = ProgressThrottle(clock = { now }) { received, _ -> published.add(received) }

        for (received in 1L..1_000L) {
            now = received
            throttle.report(received * 100, 100_000)
        }

        assertEquals(listOf(100L, 25_100L, 50_100L, 75_100L, 100_000L), published)
    }

    @Test
    fun unknownSizeStillReportsOverTime() {
        var now = 0L
        val published = mutableListOf<Long>()
        val throttle = ProgressThrottle(clock = { now }) { received, _ -> published.add(received) }

        throttle.report(10, null)
        now = 100
        throttle.report(20, null)
        now = 300
        throttle.report(30, null)

        assertEquals(listOf(10L, 30L), published)
    }
}
