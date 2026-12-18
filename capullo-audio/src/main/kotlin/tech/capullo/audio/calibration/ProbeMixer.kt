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
 * The music is not ducked and a probe is not cut: [stop] and a new [play] take effect at the
 * next probe, the one that sounds is played to its end (a cut sweep clicks).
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
     * [generation] is what [play] or [playPair] returned for the probe it was made with.
     * [pair]: the left channel carries the lower half of [tier]'s sweep and the right channel
     * the upper half ([playPair]).
     */
    class Probe(
        val seq: Int,
        val generation: Int,
        val tier: ProbeSignal.Tier,
        val levelDbfs: Int,
        val startFrame: Long,
        val writtenNanos: Long,
        val pair: Boolean = false,
    )

    /** Where the mixed PCM goes: the server's ring. Returns the bytes it took. */
    fun interface Out {
        fun write(buffer: ByteBuffer, offset: Int, length: Int): Int
    }

    private class Program(
        val generation: Int,
        val tier: ProbeSignal.Tier,
        val levelDbfs: Int,
        val samples: ShortArray,
        /** A pair's right channel; [samples] is then its left. Null: every channel gets [samples]. */
        val right: ShortArray? = null,
    )

    private val frameBytes = channels * 2
    private val rendered = HashMap<Triple<ProbeSignal.Tier, Int, ProbeSignal.Half?>, ShortArray>()
    private val reports = ConcurrentLinkedQueue<Probe>()
    private var generations = 0

    @Volatile private var gaps: ProbeSignal.Gaps? = null

    @Volatile private var program: Program? = null

    // Guarded by writeLock.
    private val writeLock = Any()
    private var position = 0L // bytes the server took
    private var playing: Program? = null
    private var playingStart = 0L // frame
    private var nextStart = 0L // frame
    private var seq = 0
    private var scratch: ByteBuffer = ByteBuffer.allocateDirect(0)

    /** Begins a run: probes not yet polled are dropped, the gaps follow [seed]. Nothing
     *  sounds before [play]. */
    @Synchronized
    fun start(seed: Long) {
        program = null
        reports.clear()
        gaps = ProbeSignal.Gaps(seed)
    }

    /**
     * From the next probe on, play [tier] at [levelDbfs]. Returns the generation its probes
     * carry. The same tier and level as before keep their generation: the probes already on
     * their way to the speakers are then of the kind asked for.
     */
    @Synchronized
    fun play(tier: ProbeSignal.Tier, levelDbfs: Int): Int {
        program?.let { if (it.tier == tier && it.levelDbfs == levelDbfs && it.right == null) return it.generation }
        return Program(++generations, tier, levelDbfs, pcm(tier, levelDbfs, null)).also { program = it }.generation
    }

    /**
     * From the next probe on, play two probes at once, one per channel: the lower half of
     * [tier]'s sweep on the left, the upper half on the right ([ProbeSignal.Half]), both at
     * [levelDbfs] and starting at the same frame. A speaker that plays only the left channel
     * then sounds the lower half, one that plays only the right the upper half: two speakers
     * in one turn. Returns the generation, kept as [play] keeps it.
     */
    @Synchronized
    fun playPair(tier: ProbeSignal.Tier, levelDbfs: Int): Int {
        require(channels == 2) { "a pair needs a stereo stream" }
        program?.let { if (it.tier == tier && it.levelDbfs == levelDbfs && it.right != null) return it.generation }
        val left = pcm(tier, levelDbfs, ProbeSignal.Half.LOW)
        val right = pcm(tier, levelDbfs, ProbeSignal.Half.HIGH)
        return Program(++generations, tier, levelDbfs, left, right).also { program = it }.generation
    }

    private fun pcm(tier: ProbeSignal.Tier, levelDbfs: Int, half: ProbeSignal.Half?) = rendered.getOrPut(Triple(tier, levelDbfs, half)) {
        val sweep = ProbeSignal.render(tier, sampleRate, levelDbfs, half)
        ShortArray(sweep.size) { (sweep[it] * Short.MAX_VALUE).roundToInt().toShort() }
    }

    /** No probe starts after this. */
    @Synchronized
    fun stop() {
        program = null
    }

    /** The next probe that entered the stream and was not polled yet, oldest first. */
    fun poll(): Probe? = reports.poll()

    /**
     * The writing thread: passes [length] bytes of 16-bit little-endian PCM at [offset] of
     * [buffer] to [out], with the probe that is due added to every channel (a pair's halves, one
     * to each), and returns what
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
        playing?.let {
            val end = playingStart + it.samples.size
            if (position / frameBytes >= end) {
                playing = null
                nextStart = end + (gaps?.next(sampleRate) ?: 0)
            }
        }
        written
    }

    /** Fills [scratch] with the bytes plus the probe, or returns false if no probe touches
     *  them. At most one probe per call: the next starts after this one has left. */
    private fun mix(buffer: ByteBuffer, offset: Int, length: Int): Boolean {
        var probe = playing
        val next = program
        if (probe == null && (next == null || gaps == null)) return false
        // Writes are whole frames, and the server's ring holds whole frames, so it takes whole
        // frames (lib-snapcast-android, `JniPcmStream`): a position is always a frame's start.
        val first = position / frameBytes
        val end = first + length / frameBytes
        if (probe == null) {
            val start = maxOf(nextStart, first)
            if (start >= end) return false
            probe = next!!
            playing = probe
            playingStart = start
            reports += Probe(seq++, probe.generation, probe.tier, probe.levelDbfs, start, nanoTime(), pair = probe.right != null)
        }
        val from = maxOf(first, playingStart)
        val until = minOf(end, playingStart + probe.samples.size)
        if (from >= until) return false

        if (scratch.capacity() < length) {
            scratch = ByteBuffer.allocateDirect(maxOf(length, scratch.capacity() * 2))
                .order(ByteOrder.LITTLE_ENDIAN)
        }
        scratch.clear()
        scratch.put(buffer.duplicate().apply { limit(offset + length).position(offset) })
        for (frame in from until until) {
            val left = probe.samples[(frame - playingStart).toInt()]
            val right = probe.right?.get((frame - playingStart).toInt()) ?: left
            val at = (frame - first).toInt() * frameBytes
            for (channel in 0 until channels) {
                val index = at + channel * 2
                val sum = scratch.getShort(index) + if (channel == 1) right else left
                scratch.putShort(
                    index,
                    sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                )
            }
        }
        return true
    }
}
