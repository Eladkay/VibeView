package com.eladkay.vibeview.airplay.internal

/**
 * Places the mirror sender's frame timestamps on the local monotonic clock.
 *
 * Every mirror packet says when the sender means it to be shown, but on the sender's own
 * clock, which this receiver never synchronizes with. The offset between the two clocks
 * is learned from arrivals instead: `arrival - senderTime` is a frame's transit time plus
 * that unknown offset, and its smallest value belongs to a frame that met no queueing on
 * the way. Anchoring to that minimum puts frames back on the cadence they were captured
 * at rather than the clumps the network delivers them in, and it can never place a frame
 * later than it actually arrived.
 *
 * The minimum is kept over a sliding window — two half-windows, so it is never empty —
 * rather than the whole session, so that it follows drift between the two clocks and a
 * path that has genuinely become slower instead of clinging to a stale low.
 *
 * Not thread-safe; feed it from the connection's event loop.
 */
internal class SenderClock(private val halfWindowNanos: Long = DEFAULT_HALF_WINDOW_NANOS) {

    private var currentMin = 0L
    private var previousMin = 0L
    private var windowStart = 0L
    private var started = false

    /**
     * Records a packet that arrived at [arrivalNanos] ([System.nanoTime]) and returns the
     * local time its sender timestamp corresponds to. A packet without a timestamp is
     * placed at its arrival.
     */
    fun localTime(senderMicros: Long, arrivalNanos: Long): Long {
        if (senderMicros <= 0) return arrivalNanos
        val transit = arrivalNanos / 1000 - senderMicros
        val elapsed = arrivalNanos - windowStart
        when {
            !started || elapsed >= 2 * halfWindowNanos -> {
                // First packet, or a silence long enough that both halves are stale.
                currentMin = transit
                previousMin = transit
                windowStart = arrivalNanos
                started = true
            }
            elapsed >= halfWindowNanos -> {
                previousMin = currentMin
                currentMin = transit
                windowStart = arrivalNanos
            }
            transit < currentMin -> currentMin = transit
        }
        return (senderMicros + minOf(currentMin, previousMin)) * 1000
    }

    companion object {
        /** The minimum covers the last 2–4 s: enough frames to find a fast one. */
        const val DEFAULT_HALF_WINDOW_NANOS = 2_000_000_000L
    }
}
