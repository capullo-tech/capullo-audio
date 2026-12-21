package tech.capullo.audio.calibration

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.roundToInt

/**
 * Adds the probes of the ultrasound run ([UltrasoundCalibrator]) to the PCM on its way into
 * the server, and says at which frame of the stream each one starts.
 *
 * It sits on the server side of the PCM pump ([tech.capullo.audio.snapcast.Snapserver.writePcm]),
 * so every byte that enters the stream passes it: music and keep-alive silence alike. That is
 * what makes a stream position mean something. A probe that came through a network source
 * would have no position the calibrator knows.
 *
 * Two sides. The calibrator calls [start], [play], [stop] and [poll] from any thread. The
 * writers of PCM call [write], one at a time: [write] holds its own lock, since the app may
 * write from more than one thread (the sink's writer and its keep-alive, an error tone).
 * While nothing is played, [write] hands the caller's buffer on untouched.
 *
 * The music is not ducked and a probe is not cut: [stop] takes effect at the next probe, the
 * one that sounds is played to its end (a cut sweep clicks).
 */
class ProbeMixer(
    val sampleRate: Int,
    private val channels: Int,
    private val nanoTime: () -> Long = System::nanoTime,
) {

    /**
     * One probe in the stream. [startFrame] counts the frames that entered the server since
     * this mixer was made; [writtenNanos] is when the write that holds the first frame was
     * made, which is before it is heard by the server's buffer and the client's latency.
     */
    class Probe(
        val seq: Int,
        val startFrame: Long,
        val writtenNanos: Long,
    )

    /** Where the mixed PCM goes: the server's ring. Returns the bytes it took. */
    fun interface Out {
        fun write(buffer: ByteBuffer, offset: Int, length: Int): Int
    }

    private val frameBytes = channels * 2
    private val samples by lazy {
        val sweep = ProbeSignal.render(sampleRate)
        ShortArray(sweep.size) { (sweep[it] * Short.MAX_VALUE).roundToInt().toShort() }
    }
    private val reports = ConcurrentLinkedQueue<Probe>()

    @Volatile private var gaps: ProbeSignal.Gaps? = null

    @Volatile private var on = false

    // Guarded by writeLock.
    private val writeLock = Any()
    private var position = 0L // bytes the server took
    private var playing = false
    private var playingStart = 0L // frame
    private var nextStart = 0L // frame
    private var seq = 0
    private var scratch: ByteBuffer = ByteBuffer.allocateDirect(0)

    /** Begins a run: probes not yet polled are dropped, the gaps follow [seed]. Nothing
     *  sounds before [play]. */
    @Synchronized
    fun start(seed: Long) {
        on = false
        reports.clear()
        gaps = ProbeSignal.Gaps(seed)
    }

    /** From the next probe on, play the probe ([ProbeSignal]). Again while it plays: nothing
     *  changes. */
    @Synchronized
    fun play() {
        on = true
    }

    /** No probe starts after this. */
    @Synchronized
    fun stop() {
        on = false
    }

    /** The next probe that entered the stream and was not polled yet, oldest first. */
    fun poll(): Probe? = reports.poll()

    /**
     * The writing thread: passes [length] bytes of 16-bit little-endian PCM at [offset] of
     * [buffer] to [out], with the probe that is due added to every channel, and returns what
     * [out] took. [out] may take less than it is given; the caller then comes back with the
     * rest, and gets the same samples for it, since what is added depends on the stream
     * position alone.
     */
    internal fun write(buffer: ByteBuffer, offset: Int, length: Int, out: Out): Int = synchronized(writeLock) {
        val written = if (mix(buffer, offset, length)) {
            out.write(scratch, 0, length)
        } else {
            out.write(buffer, offset, length)
        }
        position += written
        if (playing) {
            val end = playingStart + samples.size
            if (position / frameBytes >= end) {
                playing = false
                nextStart = end + (gaps?.next(sampleRate) ?: 0)
            }
        }
        written
    }

    /** Fills [scratch] with the bytes plus the probe, or returns false if no probe touches
     *  them. At most one probe per call: the next starts after this one has left. */
    private fun mix(buffer: ByteBuffer, offset: Int, length: Int): Boolean {
        if (!playing && (!on || gaps == null)) return false
        // Writes are whole frames, and the server's ring holds whole frames, so it takes whole
        // frames (lib-snapcast-android, `JniPcmStream`): a position is always a frame's start.
        val first = position / frameBytes
        val end = first + length / frameBytes
        if (!playing) {
            val start = maxOf(nextStart, first)
            if (start >= end) return false
            playing = true
            playingStart = start
            reports += Probe(seq++, start, nanoTime())
        }
        val from = maxOf(first, playingStart)
        val until = minOf(end, playingStart + samples.size)
        if (from >= until) return false

        if (scratch.capacity() < length) {
            scratch = ByteBuffer.allocateDirect(maxOf(length, scratch.capacity() * 2))
                .order(ByteOrder.LITTLE_ENDIAN)
        }
        scratch.clear()
        scratch.put(buffer.duplicate().apply { limit(offset + length).position(offset) })
        for (frame in from until until) {
            val sample = samples[(frame - playingStart).toInt()]
            val at = (frame - first).toInt() * frameBytes
            for (channel in 0 until channels) {
                val index = at + channel * 2
                val sum = scratch.getShort(index) + sample
                scratch.putShort(
                    index,
                    sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                )
            }
        }
        return true
    }
}
