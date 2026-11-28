package com.eladkay.vibeview.airplay

import com.eladkay.vibeview.airplay.internal.DacpRemote

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DacpRemoteTest {

    private fun record(tag: String, value: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(tag.toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).putInt(value.size).array())
            write(value)
        }.toByteArray()

    private fun int(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

    @Test
    fun `reads position, length and title from a play status reply`() {
        val reply = record(
            "cmst",
            record("mstt", int(200)) +
                record("caps", byteArrayOf(4)) +
                record("cann", "Blue Monday".toByteArray()) +
                record("cana", "New Order".toByteArray()) +
                record("cant", int(200_000)) +
                record("cast", int(450_000)),
        )

        val playback = DacpRemote.parsePlayStatus(reply)!!

        assertEquals("Blue Monday", playback.title)
        assertEquals("New Order", playback.artist)
        assertEquals(250.0, playback.positionSeconds, 0.0)
        assertEquals(450.0, playback.durationSeconds, 0.0)
        assertTrue(playback.playing)
    }

    @Test
    fun `a reply with nothing playing is no playback`() {
        val reply = record("cmst", record("mstt", int(200)) + record("caps", byteArrayOf(2)))

        assertNull(DacpRemote.parsePlayStatus(reply))
        assertNull(DacpRemote.parsePlayStatus(ByteArray(0)))
    }

    @Test
    fun `a truncated reply does not read past its end`() {
        val reply = record("cmst", record("cast", int(450_000))).copyOf(14)

        assertNull(DacpRemote.parsePlayStatus(reply))
    }
}
