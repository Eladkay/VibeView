package com.eladkay.vibeview.airplay

import com.eladkay.vibeview.airplay.internal.SenderClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SenderClockTest {

    private val ms = 1_000_000L // nanos
    private val sender0 = 3_900_000_000_000_000L // µs; NTP-era seconds, far from the local clock
    private val local0 = 50_000 * ms

    /** A frame captured [atMs] into the stream that took [transitMs] to arrive. */
    private fun SenderClock.frame(atMs: Long, transitMs: Long): Long =
        localTime(sender0 + atMs * 1000, local0 + (atMs + transitMs) * ms)

    @Test
    fun `first frame is placed at its arrival`() {
        val clock = SenderClock()
        assertEquals(local0 + 25 * ms, clock.frame(0, transitMs = 25))
    }

    @Test
    fun `jittered arrivals map back to the capture cadence`() {
        val clock = SenderClock()
        // 30 fps capture, delivered in clumps: transit swings between 5 and 40 ms.
        val transits = longArrayOf(5, 30, 12, 40, 8, 22, 5, 35)
        val placed = transits.mapIndexed { i, transit -> clock.frame(i * 33L, transit) }
        // Once the 5 ms frame has been seen, every frame lands exactly 33 ms after the last.
        for (i in 1 until placed.size) {
            assertEquals(33 * ms, placed[i] - placed[i - 1], "frame $i")
        }
        assertEquals(local0 + 5 * ms, placed[0])
    }

    @Test
    fun `never places a frame after it arrived`() {
        val clock = SenderClock()
        val transits = longArrayOf(40, 35, 60, 10, 90, 15, 10, 200, 12)
        transits.forEachIndexed { i, transit ->
            val arrival = local0 + (i * 16L + transit) * ms
            assertTrue(clock.frame(i * 16L, transit) <= arrival, "frame $i")
        }
    }

    @Test
    fun `follows a path that got faster at once`() {
        val clock = SenderClock()
        clock.frame(0, transitMs = 30)
        assertEquals(local0 + 16 * ms + 10 * ms, clock.frame(16, transitMs = 10))
    }

    @Test
    fun `follows a path that got slower once the window has passed`() {
        val half = 2_000L
        val clock = SenderClock(halfWindowNanos = half * ms)
        clock.frame(0, transitMs = 5)
        // Every later frame takes 50 ms; the early 5 ms sample stays the anchor for a while...
        assertEquals(local0 + 1000 * ms + 5 * ms, clock.frame(1000, transitMs = 50))
        clock.frame(half, transitMs = 50)
        clock.frame(2 * half, transitMs = 50)
        // ...and is forgotten once both halves of the window have rolled past it.
        assertEquals(local0 + (2 * half + 100) * ms + 50 * ms, clock.frame(2 * half + 100, transitMs = 50))
    }

    @Test
    fun `a long silence starts over rather than trusting a stale minimum`() {
        val clock = SenderClock(halfWindowNanos = 2_000 * ms)
        clock.frame(0, transitMs = 5)
        assertEquals(local0 + 10_000 * ms + 40 * ms, clock.frame(10_000, transitMs = 40))
    }

    @Test
    fun `untimed frames are placed at their arrival`() {
        val clock = SenderClock()
        clock.frame(0, transitMs = 5)
        assertEquals(local0 + 123 * ms, clock.localTime(0, local0 + 123 * ms))
    }
}
