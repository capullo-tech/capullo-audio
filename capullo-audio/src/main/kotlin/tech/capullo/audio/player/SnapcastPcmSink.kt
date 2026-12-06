package tech.capullo.audio.player

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import tech.capullo.audio.calibration.ReferencePcmRing
import tech.capullo.audio.snapcast.Snapserver
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Receives decoded PCM from a [TeeAudioProcessor] (forced to [SnapcastPcmFormat] by
 * [SnapcastPcmFormat.stage]) and writes it directly into an in-process [Snapserver]'s JNI PCM
 * ring buffer.
 *
 * @param serverProvider supplies the active [Snapserver], or null when not broadcasting (allows a
 *   long-lived player sink to survive broadcast stop/restart cycles across listen-in sessions).
 * @param enableKeepAlive when true (default), a background thread writes silence during gaps so
 *   the Snapserver stream never blips idle (no startup flicker; late web/LAN joiners get audio
 *   immediately). Suitable for a continuous single source (e.g. internet radio). Set **false** for
 *   a player whose sink delivers PCM in bursts paced by AudioTrack backpressure (extra processors,
 *   local-file decode).
 */
@UnstableApi
class SnapcastPcmSink(
    private val serverProvider: () -> Snapserver?,
    private val enableKeepAlive: Boolean = true,
) : TeeAudioProcessor.AudioBufferSink {

    /** Convenience constructor bound to a single [Snapserver] instance. */
    constructor(
        server: Snapserver,
        enableKeepAlive: Boolean = true,
    ) : this({ server }, enableKeepAlive)

    // Writes stay disabled until the player reports playing so preroll PCM is dropped cleanly.
    @Volatile private var writeEnabled = false

    // A released ExoPlayer flushes its sink asynchronously; this prevents stale buffers from
    // being written after close().
    @Volatile private var closed = false

    // Armed by SyncCalibrator for the duration of a calibration run: mirrors everything that
    // enters the stream (real PCM and keep-alive silence, keeping the timeline gap-free).
    @Volatile var pcmTap: ReferencePcmRing? = null

    private val writeLock = Any()

    @Volatile private var lastRealWriteNs = 0L

    @Volatile private var priming = false
    private var silenceThread: Thread? = null

    // The keep-alive's whole target level of guaranteed SnapcastPcmFormat silence, zero-initialized:
    // one pass never owes more than that.
    private val silenceBuf: ByteBuffer = ByteBuffer.allocateDirect(KEEP_ALIVE_LEVEL_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)

    // What the server's ring holds, by the writes that went in (see PcmRingLevel). Guarded by
    // writeLock, as is the server it belongs to.
    private val ringLevel = PcmRingLevel(
        bytesPerSecond = SnapcastPcmFormat.SAMPLE_RATE_HZ * SnapcastPcmFormat.BYTES_PER_FRAME,
        frameBytes = SnapcastPcmFormat.BYTES_PER_FRAME,
        targetBytes = KEEP_ALIVE_LEVEL_BYTES,
    )
    private var ringServer: Snapserver? = null

    // Reusable direct staging buffer for heap-backed inputs (such as PcmPauseGate or CrossfadeMixer).
    // Guarded by writeLock.
    private var stagingBuf: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_STAGING_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    fun enableWrites() {
        writeEnabled = true
        startPriming()
    }

    private fun startPriming() {
        if (!enableKeepAlive || priming || closed) return
        priming = true
        lastRealWriteNs = 0L
        silenceThread = Thread {
            while (priming && !closed) {
                try {
                    if (writeEnabled && gapExceeded()) {
                        synchronized(writeLock) {
                            if (writeEnabled && !closed && gapExceeded()) {
                                val srv = serverProvider()
                                if (srv != null && srv.isRunning) {
                                    val owed = levelOf(srv).silenceOwed(System.nanoTime())
                                    if (owed > 0) {
                                        silenceBuf.clear().limit(owed)
                                        pcmTap?.write(silenceBuf)
                                        writeDirect(srv, silenceBuf, 0, owed)
                                    }
                                }
                            }
                        }
                    }
                    Thread.sleep(KEEP_ALIVE_PASS_MS)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (!closed) Log.w(TAG, "Silence keep-alive write failed: ${e.message}")
                }
            }
        }.apply {
            name = "SnapcastSilenceKeepAlive"
            isDaemon = true
            start()
        }
    }

    private fun gapExceeded(): Boolean {
        val last = lastRealWriteNs
        return last == 0L || (System.nanoTime() - last) / 1_000_000 > GAP_THRESHOLD_MS
    }

    fun close() {
        closed = true
        writeEnabled = false
        priming = false
        silenceThread?.interrupt()
        silenceThread = null
    }

    // --- Pause gate (see PcmPauseGate) ---
    // Guarded by writeLock. 2 s of SnapcastPcmFormat PCM.
    private val pauseGate = PcmPauseGate(
        capacityBytes = SnapcastPcmFormat.SAMPLE_RATE_HZ * SnapcastPcmFormat.BYTES_PER_FRAME * 2,
        fadeBytes = SnapcastPcmFormat.SAMPLE_RATE_HZ * SnapcastPcmFormat.BYTES_PER_FRAME * FADE_MS / 1000,
    )

    @Volatile private var paused = false

    @Volatile private var releaseHeld = false

    /**
     * Call when the user pauses. Audio the player still pushes afterwards is held instead of
     * broadcast (after a short fade-out), so listeners hear one clean stop rather than blips.
     */
    fun pauseOutput() {
        releaseHeld = false
        paused = true
    }

    /**
     * Call when playback resumes. The held audio is written, faded in, just before the next buffer
     * on the playback thread.
     */
    fun resumeOutput() {
        paused = false
        releaseHeld = true
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        synchronized(writeLock) {
            pauseGate.discard()
            releaseHeld = false
            if (paused) pauseGate.pause()
        }
        Log.d(TAG, "PCM sink format: ${sampleRateHz}Hz ${channelCount}ch enc=$encoding")
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!writeEnabled || closed) return
        synchronized(writeLock) {
            val srv = serverProvider() ?: return
            if (!srv.isRunning) return
            try {
                if (paused && !pauseGate.holding) pauseGate.pause()
                if (releaseHeld) {
                    releaseHeld = false
                    val dropped = pauseGate.droppedBytes
                    pauseGate.resume()?.let { write(srv, it) }
                    if (dropped > 0) Log.w(TAG, "pause gate overflowed, dropped $dropped bytes in total")
                }
                if (pauseGate.holding) {
                    pauseGate.offer(buffer, fadeOutAllowed = !gapExceeded())?.let { write(srv, it) }
                    return
                }
                write(srv, buffer)
            } catch (e: Exception) {
                if (!closed) Log.w(TAG, "PCM write failed: ${e.message}")
            }
        }
    }

    private fun write(srv: Snapserver, buffer: ByteBuffer) {
        val len = buffer.remaining()
        if (len <= 0) return
        lastRealWriteNs = System.nanoTime()
        pcmTap?.write(buffer)
        if (buffer.isDirect) {
            val start = buffer.position()
            writeDirect(srv, buffer, start, len)
            buffer.position(start + len)
        } else {
            val direct = stagingFor(len)
            direct.put(buffer)
            direct.flip()
            writeDirect(srv, direct, 0, len)
        }
    }

    private fun writeDirect(srv: Snapserver, direct: ByteBuffer, offset: Int, length: Int) {
        val level = levelOf(srv)
        var pos = offset
        var remaining = length
        while (remaining > 0 && !closed && writeEnabled && srv.isRunning) {
            val written = srv.writePcm(direct, pos, remaining)
            if (written > 0) {
                level.wrote(written, System.nanoTime())
                pos += written
                remaining -= written
            } else {
                // Ring buffer temporarily full: back-pressure briefly like a bounded pipe.
                try {
                    Thread.sleep(BACKPRESSURE_SLEEP_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    // A new server starts with an empty ring.
    private fun levelOf(srv: Snapserver): PcmRingLevel {
        if (srv !== ringServer) {
            ringLevel.reset()
            ringServer = srv
        }
        return ringLevel
    }

    private fun stagingFor(bytes: Int): ByteBuffer {
        if (stagingBuf.capacity() < bytes) {
            stagingBuf = ByteBuffer.allocateDirect(maxOf(bytes, stagingBuf.capacity() * 2))
                .order(ByteOrder.LITTLE_ENDIAN)
        }
        stagingBuf.clear()
        return stagingBuf
    }

    companion object {
        private const val TAG = "SnapcastPcmSink"
        private const val FADE_MS = 20

        // How often the keep-alive looks at the ring while no real PCM arrives (the sleep of one
        // pass). Each pass writes what the ring is short of, so a pass that oversleeps costs
        // nothing as long as the level covers it.
        private const val KEEP_ALIVE_PASS_MS = 40L

        // The level the keep-alive holds in the server's ring, in ms of PCM. It must cover the
        // longest pass plus one server chunk (20 ms, snapserver's default chunk_ms): if the ring
        // runs dry the reader falls behind its schedule and resyncs on the next chunk. Passes of
        // 80 to 105 ms are inferred from the resyncs of the old fixed 40 ms keep-alive (40 to 65 ms
        // each, OnePlus 3T, 2026-12-06); by inference that is Android's 50 ms timer slack for a
        // process that is not in front. The cost: real PCM after a gap enters behind up to this
        // much silence, so the broadcast resumes up to this much later after a pause.
        private const val KEEP_ALIVE_LEVEL_MS = 200
        private const val KEEP_ALIVE_LEVEL_BYTES = SnapcastPcmFormat.SAMPLE_RATE_HZ / 1000 *
            KEEP_ALIVE_LEVEL_MS * SnapcastPcmFormat.BYTES_PER_FRAME

        private const val GAP_THRESHOLD_MS = 80L
        private const val BACKPRESSURE_SLEEP_MS = 5L
        private const val INITIAL_STAGING_BYTES = 64 * 1024
    }
}

/**
 * DefaultRenderersFactory whose audio sink chain is:
 *   [SnapcastPcmFormat.stage → 48000:16:2] → [Tee → SnapcastPcmSink] → AudioTrack
 *
 * The AudioTrack output stays (it paces playback and provides the position clock) while the host
 * sets player volume to 0 — local audio comes from [Snapclient], and volume is applied after the
 * tee so [SnapcastPcmSink] always receives full-scale PCM.
 */
@UnstableApi
class SnapcastRenderersFactory(
    context: Context,
    private val pcmSink: SnapcastPcmSink,
) : DefaultRenderersFactory(context) {

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(false)
        .setAudioProcessorChain(
            DefaultAudioSink.DefaultAudioProcessorChain(*SnapcastPcmFormat.stage(), TeeAudioProcessor(pcmSink)),
        )
        .build()
}
