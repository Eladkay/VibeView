package com.eladkay.vibeview.airplay.internal

import com.eladkay.vibeview.airplay.RemoteCommand
import com.eladkay.vibeview.airplay.RemotePlayback
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** A sender's remote-control endpoint, as announced on its RTSP requests. */
internal data class RemoteTarget(
    val address: InetAddress,
    /** Names the sender's Bonjour service: `iTunes_Ctrl_<dacpId>._dacp._tcp`. */
    val dacpId: String,
    /** Token the sender expects back on every command. */
    val activeRemote: String,
)

/**
 * Talks back to the sender over DACP, the remote-control protocol Apple senders expose
 * while they stream to a receiver. This is the only channel a receiver has into the
 * sender: it carries media commands and playback status, not keystrokes.
 *
 * All calls block on Bonjour resolution and an HTTP round trip.
 *
 * @param trace receives one line per exchange, for the protocol trace
 */
internal class DacpRemote(
    private val resolvePort: (serviceName: String, address: InetAddress) -> Int?,
    private val knownServices: () -> List<String> = { emptyList() },
    private val trace: (String) -> Unit = {},
) {

    private val ports = ConcurrentHashMap<String, Int>()

    private class Reply(val status: Int, val body: ByteArray)

    /** Returns whether the sender accepted the command. */
    fun send(target: RemoteTarget, command: RemoteCommand): Boolean {
        val reply = get(target, command.wireName)
        trace("   remote ${command.wireName} → ${reply?.status ?: "no answer"}")
        return reply != null && reply.status in 200..299
    }

    /** What the sender is playing, or null if it doesn't report playback status. */
    fun playback(target: RemoteTarget): RemotePlayback? {
        val reply = get(target, "playstatusupdate?revision-number=1")
        val playback = reply?.takeIf { it.status in 200..299 }?.let { parsePlayStatus(it.body) }
        trace(
            "   remote playstatus → ${reply?.status ?: "no answer"}" +
                (reply?.let { ", ${it.body.size} bytes" } ?: "") +
                (playback?.let { ": ${it.positionSeconds.toInt()}s of ${it.durationSeconds.toInt()}s" } ?: "")
        )
        return playback
    }

    private fun get(target: RemoteTarget, path: String): Reply? {
        val cached = ports[target.dacpId]
        if (cached != null) request(target, cached, path)?.let { return it }
        // Nothing cached, or the sender moved its control port since we resolved it.
        val port = resolvePort(SERVICE_PREFIX + target.dacpId, target.address)
        if (port == null) {
            ports.remove(target.dacpId)
            trace("   remote: no control service $SERVICE_PREFIX${target.dacpId} (seen: ${knownServices()})")
            return null
        }
        if (port == cached) return null
        ports[target.dacpId] = port
        return request(target, port, path)
    }

    private fun request(target: RemoteTarget, port: Int, path: String): Reply? = try {
        val host = target.address.hostAddress.orEmpty().substringBefore('%')
            .let { if (target.address is Inet6Address) "[$it]" else it }
        val connection = URL("http://$host:$port/ctrl-int/1/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Active-Remote", target.activeRemote)
            val status = connection.responseCode
            val body = if (status in 200..299) connection.inputStream.use { it.readBytes() } else ByteArray(0)
            Reply(status, body)
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val SERVICE_PREFIX = "iTunes_Ctrl_"
        private const val TIMEOUT_MS = 2_000
        private const val HEADER_SIZE = 8

        /** `caps` value for a player that is playing; 2 is stopped and 3 paused. */
        private const val STATE_PLAYING = 4

        /**
         * Parses a `playstatusupdate` reply: a `cmst` container of DMAP records (4-char
         * tag, 4-byte big-endian length, value). Returns null when it carries neither a
         * track length nor a title, i.e. the sender has nothing to report.
         */
        fun parsePlayStatus(bytes: ByteArray): RemotePlayback? {
            var from = 0
            var to = bytes.size
            if (to >= HEADER_SIZE && String(bytes, 0, 4, Charsets.US_ASCII) == "cmst") {
                from = HEADER_SIZE
                to = minOf(to, HEADER_SIZE + int(bytes, 4, 4).toInt())
            }
            var state = 0
            var remainingMs: Long? = null
            var totalMs: Long? = null
            var title: String? = null
            var artist: String? = null
            var offset = from
            while (offset + HEADER_SIZE <= to) {
                val tag = String(bytes, offset, 4, Charsets.US_ASCII)
                val length = int(bytes, offset + 4, 4).toInt()
                val value = offset + HEADER_SIZE
                if (length < 0 || value + length > to) break
                when (tag) {
                    "caps" -> state = int(bytes, value, length).toInt()
                    "cant" -> remainingMs = int(bytes, value, length)
                    "cast" -> totalMs = int(bytes, value, length)
                    "cann" -> title = String(bytes, value, length, Charsets.UTF_8).ifBlank { null }
                    "cana" -> artist = String(bytes, value, length, Charsets.UTF_8).ifBlank { null }
                }
                offset = value + length
            }
            val total = totalMs?.takeIf { it > 0 }
            if (total == null && title == null) return null
            val position = if (total != null) (total - (remainingMs ?: total)).coerceIn(0, total) else 0
            return RemotePlayback(
                title = title,
                artist = artist,
                positionSeconds = position / 1000.0,
                durationSeconds = (total ?: 0) / 1000.0,
                playing = state == STATE_PLAYING,
            )
        }

        private fun int(bytes: ByteArray, offset: Int, length: Int): Long {
            var value = 0L
            for (i in offset until offset + minOf(length, 8)) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
            return value
        }
    }
}
