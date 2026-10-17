package com.eladkay.vibeview.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes the Annex-B H.264 mirror stream into a [Surface] using a hardware MediaCodec.
 *
 * Frames may arrive before the UI provides a surface; they are buffered (bounded) and
 * the last parameter-set chunk is cached so decoding can (re)start at any time. After
 * a codec (re)start, delivery is gated on a keyframe to avoid feeding the decoder
 * mid-GOP garbage.
 *
 * Dropping a frame is expensive here: H.264 inter-frames depend on their predecessors,
 * and a mirroring sender may not emit another keyframe for many seconds, so a single
 * discarded frame can freeze the picture until it does. The input path therefore works
 * hard to hand every frame to the decoder rather than giving up after one attempt.
 *
 * Frames are shown on the sender's schedule, not as they arrive. Wi-Fi delivers the
 * stream in clumps, and presenting on arrival turned that straight into judder: frames
 * landing in the same vsync replaced one another before they were seen, then the picture
 * held through the gap that followed. Each frame instead carries its sender timestamp on
 * the local clock and is due on screen [PLAYOUT_DELAY_US] after it, which evens the
 * clumps back out into the cadence the frames were captured at.
 *
 * Catching up is done on the *output* side. A frame that has already missed its slot
 * while newer ones wait behind it is decoded but not presented: that costs nothing
 * (references stay intact) and is what lets the stream return to live after a stall,
 * where showing every late frame would hold the backlog in place.
 *
 * @param trace receives protocol-level notes for the diagnostics overlay and logcat
 */
class VideoDecoder(
    private val onVideoSize: (width: Int, height: Int) -> Unit,
    private val trace: (String) -> Unit = {},
) {
    /** A piece of the stream and the local time (µs, [System.nanoTime] clock) it is due on screen. */
    private class Chunk(val data: ByteArray, val displayAtUs: Long)

    private val queue = ArrayBlockingQueue<Chunk>(QUEUE_CAPACITY)
    private val running = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val resyncRequested = AtomicBoolean(false)

    @Volatile private var surface: Surface? = null
    @Volatile private var lastConfig: ByteArray? = null
    private var thread: Thread? = null

    /** Only touched by [enqueue], which one mirror connection at a time calls in order. */
    @Volatile private var lastDisplayAtUs = 0L

    // Decode-thread state.
    private var droppedInput = 0L
    private var decodedFrames = 0L
    private var skippedRenders = 0L
    private var resyncs = 0L
    private var framesInDecoder = 0
    private var lastSubmitNanos = 0L

    // When recent frames went into the decoder, keyed by presentation time: the decode
    // latency readout needs it, and the presentation time no longer says.
    private val submittedPts = LongArray(SUBMIT_HISTORY)
    private val submittedAtUs = LongArray(SUBMIT_HISTORY)
    private var submitSlot = 0

    /**
     * @param presentationTimeNanos when the sender means the frame to be shown, on the
     * [System.nanoTime] clock (see [com.eladkay.vibeview.airplay.AirPlayListener.onVideoData])
     */
    fun enqueue(data: ByteArray, presentationTimeNanos: Long) {
        if (released.get()) return
        if (isConfigChunk(data)) {
            lastConfig = data
        }
        Diagnostics.onVideoFrameReceived(data.size)
        // Strictly increasing: this travels through the codec as the frame's presentation
        // time, and some decoders order their output by it.
        val displayAtUs = maxOf(presentationTimeNanos / 1000 + PLAYOUT_DELAY_US, lastDisplayAtUs + 1)
        lastDisplayAtUs = displayAtUs
        val chunk = Chunk(data, displayAtUs)
        if (!queue.offer(chunk)) {
            // The decoder is a full queue behind and skipping presentation has not been
            // enough to catch up. Handing it a stream with a hole in it produces a smear
            // of broken references for as long as the hole is referenced, so drop the
            // whole backlog and re-enter cleanly at the sender's next keyframe.
            val discarded = queue.size
            queue.clear()
            Diagnostics.onVideoFramesDropped(discarded)
            resyncRequested.set(true)
            queue.offer(chunk)
        }
        Diagnostics.setQueueDepth(queue.size)
    }

    @Synchronized
    fun attachSurface(surface: Surface) {
        if (released.get()) return
        this.surface = surface
        if (running.compareAndSet(false, true)) {
            thread = Thread({ decodeLoop() }, "VideoDecoder").apply { start() }
        }
    }

    @Synchronized
    fun detachSurface() {
        surface = null
        stopThread()
    }

    fun release() {
        released.set(true)
        stopThread()
        queue.clear()
    }

    private fun stopThread() {
        running.set(false)
        thread?.interrupt()
        thread = null
    }

    private fun decodeLoop() {
        var codec: MediaCodec? = null
        droppedInput = 0
        decodedFrames = 0
        skippedRenders = 0
        resyncs = 0
        framesInDecoder = 0
        // Feeding and presenting frames is latency-critical; without this the decode
        // thread competes with the network and UI threads at plain default priority.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        try {
            val outputSurface = surface ?: return
            codec = MediaCodec.createDecoderByType(MIME)
            val format = MediaFormat.createVideoFormat(MIME, DEFAULT_WIDTH, DEFAULT_HEIGHT)
            // Prioritize latency over throughput: realtime priority, a realistic
            // operating-rate hint, and (API 30+) the decoder's low-latency mode, which
            // disables frame reordering so frames surface as soon as they are decoded.
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, TARGET_FRAME_RATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            codec.configure(format, outputSurface, null, 0)
            codec.start()
            val codecName = runCatching { codec.name }.getOrDefault("h264")
            Diagnostics.videoCodec = codecName
            trace("   decoder started ($codecName)")

            var configSent = false
            var sawKeyframe = false
            var waitingLogged = false
            val pendingConfig = lastConfig

            if (pendingConfig != null) {
                configSent = submit(
                    codec, pendingConfig, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, System.nanoTime() / 1000
                )
            }

            while (running.get() && !released.get()) {
                if (resyncRequested.compareAndSet(true, false)) {
                    resyncs++
                    sawKeyframe = false
                    waitingLogged = false
                    if (resyncs == 1L) {
                        trace("  !! input backlog overflowed; resyncing at the next keyframe")
                    }
                }
                val chunk = nextChunk()
                if (chunk != null) {
                    val data = chunk.data
                    val isConfig = isConfigChunk(data)
                    if (isConfig) {
                        val sent = submit(codec, data, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, chunk.displayAtUs)
                        if (sent && !configSent) trace("   SPS/PPS accepted by decoder")
                        configSent = sent || configSent
                    } else if (configSent) {
                        if (!sawKeyframe && !containsKeyframe(data)) {
                            if (!waitingLogged) {
                                waitingLogged = true
                                trace("   waiting for a keyframe…")
                            }
                            drainOutputs(codec)
                            continue
                        }
                        if (!sawKeyframe) trace("   keyframe found, decoding")
                        sawKeyframe = true
                        if (submit(codec, data, 0, chunk.displayAtUs)) {
                            framesInDecoder++
                            lastSubmitNanos = System.nanoTime()
                        } else {
                            // The frame never reached the decoder, so everything that
                            // references it would decode into a smear. Wait it out.
                            sawKeyframe = false
                            waitingLogged = false
                        }
                    }
                }
                drainOutputs(codec)
            }
        } catch (_: InterruptedException) {
            // normal shutdown
        } catch (e: MediaCodec.CodecException) {
            Log.e(TAG, "Decoder failed", e)
            trace(
                "  !! decoder CodecException: ${e.message} " +
                    "(recoverable=${e.isRecoverable} transient=${e.isTransient}) ${e.diagnosticInfo}"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Decoder failed", e)
            trace("  !! decoder error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            trace(
                "── decoder stopped after $decodedFrames frames " +
                    "($droppedInput input drops, $skippedRenders skipped, $resyncs resyncs)"
            )
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /**
     * Waits for the next chunk. While frames are inside the decoder the wait is kept
     * short, so each one reaches the display as soon as it is decoded: blocking on the
     * queue instead left it sitting in the codec until the *next* frame arrived — a frame
     * interval late, and then released alongside that one, so one of the two was never
     * seen.
     */
    private fun nextChunk(): Chunk? {
        if (framesInDecoder > 0 && System.nanoTime() - lastSubmitNanos > DECODE_WAIT_LIMIT_NS) {
            // Some decoders hold the last frame until more input arrives, or swallow a bad
            // one outright; stop polling rapidly for an output that is not coming.
            framesInDecoder = 0
        }
        return if (framesInDecoder > 0) {
            queue.poll(OUTPUT_POLL_US, TimeUnit.MICROSECONDS)
        } else {
            queue.poll(IDLE_POLL_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Hands a chunk to the decoder, draining outputs while waiting for an input buffer.
     * Returns false only if the decoder stayed full for [SUBMIT_BUDGET_US], which costs
     * a frame and, with it, everything up to the next keyframe.
     *
     * @param ptsUs presentation time the codec carries through to the decoded frame
     */
    private fun submit(codec: MediaCodec, data: ByteArray, flags: Int, ptsUs: Long): Boolean {
        var waited = 0L
        while (waited < SUBMIT_BUDGET_US && running.get() && !released.get()) {
            val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null) {
                    codec.queueInputBuffer(index, 0, 0, 0, 0)
                    return false
                }
                buffer.clear()
                if (data.size > buffer.remaining()) {
                    Log.w(TAG, "Frame larger than input buffer (${data.size})")
                    trace("  !! frame ${data.size}B exceeds decoder input buffer")
                    codec.queueInputBuffer(index, 0, 0, 0, 0)
                    return false
                }
                buffer.put(data)
                codec.queueInputBuffer(index, 0, data.size, ptsUs, flags)
                recordSubmit(ptsUs)
                return true
            }
            // No input buffer yet: releasing decoded frames is what frees them up.
            drainOutputs(codec)
            waited += INPUT_TIMEOUT_US
        }
        droppedInput++
        if (droppedInput == 1L) {
            trace("  !! decoder input starved; frames will drop until the next keyframe")
        }
        return false
    }

    private fun drainOutputs(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            when (val index = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    val width = cropped(format, MediaFormat.KEY_WIDTH, "crop-left", "crop-right")
                    val height = cropped(format, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom")
                    if (width > 0 && height > 0) {
                        trace("   decoder output format ${width}x$height")
                        onVideoSize(width, height)
                        Diagnostics.videoWidth = width
                        Diagnostics.videoHeight = height
                    }
                }
                else -> if (index >= 0) {
                    val nowUs = System.nanoTime() / 1000
                    val slackUs = info.presentationTimeUs - nowUs
                    // A frame that has missed its slot while newer ones wait behind it would
                    // only hold the backlog in place. Skip straight to the newest picture
                    // instead — the decoder has already done the work and the reference
                    // chain is unaffected.
                    val render = info.size > 0 && (slackUs > -MAX_LATENESS_US || queue.isEmpty())
                    if (info.size > 0) {
                        if (framesInDecoder > 0) framesInDecoder--
                        val submittedAt = submittedAt(info.presentationTimeUs)
                        Diagnostics.onVideoFrameDecoded(if (submittedAt >= 0) nowUs - submittedAt else -1)
                        Diagnostics.onVideoFrameSlack(slackUs)
                        decodedFrames++
                        if (!render) {
                            skippedRenders++
                            Diagnostics.onVideoRenderSkipped()
                            if (skippedRenders == 1L) trace("   behind: showing only the newest frames")
                        }
                        if (decodedFrames == 1L) trace("   first frame rendered")
                        else if (decodedFrames % FRAME_REPORT_INTERVAL == 0L) {
                            trace("   $decodedFrames frames ($skippedRenders skipped, $resyncs resyncs)")
                        }
                    }
                    if (render) {
                        // The display holds it until the vsync at or after this time. A late
                        // frame is stamped "now" rather than its real slot: a timestamp far
                        // in the past is ignored outright, and then frames released together
                        // would each be shown in turn instead of the newest replacing them.
                        codec.releaseOutputBuffer(index, maxOf(info.presentationTimeUs, nowUs) * 1000)
                    } else {
                        codec.releaseOutputBuffer(index, false)
                    }
                    Diagnostics.setQueueDepth(queue.size)
                }
            }
        }
    }

    private fun recordSubmit(ptsUs: Long) {
        submittedPts[submitSlot] = ptsUs
        submittedAtUs[submitSlot] = System.nanoTime() / 1000
        submitSlot = (submitSlot + 1) % SUBMIT_HISTORY
    }

    /** When the frame with this presentation time was submitted, or -1 if it has aged out. */
    private fun submittedAt(ptsUs: Long): Long {
        for (i in 0 until SUBMIT_HISTORY) {
            if (submittedPts[i] == ptsUs) return submittedAtUs[i]
        }
        return -1
    }

    private fun cropped(format: MediaFormat, sizeKey: String, lowKey: String, highKey: String): Int {
        return if (format.containsKey(lowKey) && format.containsKey(highKey)) {
            format.getInteger(highKey) - format.getInteger(lowKey) + 1
        } else {
            runCatching { format.getInteger(sizeKey) }.getOrDefault(0)
        }
    }

    companion object {
        private const val TAG = "VideoDecoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        // Headroom to ride out a network burst without discarding frames, which would
        // break decoding until the sender's next keyframe — but no more than that, since
        // a queued frame the decoder has not reached yet is latency the viewer feels.
        // At 60 fps this bounds the input backlog at ~0.4 s.
        private const val QUEUE_CAPACITY = 24

        /**
         * How long after its sender timestamp a frame is due on screen. This is the jitter
         * the receiver can absorb (less decode time) before frames start arriving too late
         * to keep their spacing, and it is added to the mirror's latency outright — the
         * timestamp is anchored to the fastest delivery, so a frame is never scheduled
         * later than this after it arrived. About four vsyncs at 60 Hz, which also keeps
         * decoded frames waiting at the display no longer than a video player's do.
         */
        private const val PLAYOUT_DELAY_US = 60_000L

        /**
         * How far past its slot a frame may be and still be shown when newer frames are
         * waiting. About a vsync: anything later would only delay the frames behind it.
         */
        private const val MAX_LATENESS_US = 20_000L

        /** Poll interval for decoded output while frames are inside the decoder. */
        private const val OUTPUT_POLL_US = 2_000L
        private const val IDLE_POLL_MS = 100L

        /** Longest a submitted frame is expected to take to decode before we stop polling for it. */
        private const val DECODE_WAIT_LIMIT_NS = 500_000_000L

        private const val SUBMIT_HISTORY = 32

        private const val INPUT_TIMEOUT_US = 5_000L

        /**
         * Total time to wait for a decoder input buffer before giving up on a frame.
         * Long enough to outlast a stall, short enough that the wait itself does not
         * fill the queue behind it.
         */
        private const val SUBMIT_BUDGET_US = 150_000L
        private const val TARGET_FRAME_RATE = 60
        private const val FRAME_REPORT_INTERVAL = 300L
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 1080

        /** True if the chunk starts with an SPS NAL unit (parameter-set/config chunk). */
        private fun isConfigChunk(data: ByteArray): Boolean {
            val offset = startCodeLength(data, 0)
            if (offset <= 0 || offset >= data.size) return false
            return (data[offset].toInt() and 0x1F) == 7
        }

        /** Scans NAL start codes for an IDR slice (type 5). */
        private fun containsKeyframe(data: ByteArray): Boolean {
            var i = 0
            while (i < data.size - 4) {
                val scLen = startCodeLength(data, i)
                if (scLen > 0) {
                    val nalType = data[i + scLen].toInt() and 0x1F
                    if (nalType == 5) return true
                    i += scLen
                } else {
                    i++
                }
            }
            return false
        }

        private fun startCodeLength(data: ByteArray, offset: Int): Int {
            if (offset + 4 <= data.size &&
                data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()
            ) return 4
            if (offset + 3 <= data.size &&
                data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                data[offset + 2] == 1.toByte()
            ) return 3
            return 0
        }
    }
}
