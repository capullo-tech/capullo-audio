package tech.capullo.audio.calibration

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** [ProbeMixer] on a pump built here: what reaches the server, and at which frame. */
class ProbeMixerTest {

    private val rate = 48_000
    private var clock = 0L
    private val mixer = ProbeMixer(rate, channels = 2) { clock }

    /** The server's ring: keeps what it takes, at most [takes] bytes a call. */
    private class Sink(private val takes: Int = Int.MAX_VALUE) : ProbeMixer.Out {
        val taken = ArrayList<Short>()
        var lastBuffer: ByteBuffer? = null
        var refuseNext = false

        override fun write(buffer: ByteBuffer, offset: Int, length: Int): Int {
            lastBuffer = buffer
            if (refuseNext) {
                refuseNext = false
                return 0
            }
            val n = minOf(length, takes)
            val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n / 2) taken += view.getShort(offset + i * 2)
            return n
        }

        fun left(frame: Long) = taken[(frame * 2).toInt()]
        fun right(frame: Long) = taken[(frame * 2 + 1).toInt()]
    }

    /** Writes [frames] of stereo PCM, every sample [music], as a player does: buffer by
     *  buffer, coming back with the rest when the sink took a part. */
    private fun pump(sink: Sink, frames: Int, music: Short = 0, bufferFrames: Int = 960) {
        val buffer = ByteBuffer.allocateDirect(bufferFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
        var left = frames
        while (left > 0) {
            val n = minOf(left, bufferFrames)
            buffer.clear()
            repeat(n * 2) { buffer.putShort(music) }
            var offset = 0
            while (offset < n * 4) offset += mixer.write(buffer, offset, n * 4 - offset, sink)
            left -= n
            clock += n * 1_000_000_000L / rate
        }
    }

    private fun expected(tier: ProbeSignal.Tier, levelDbfs: Int, half: ProbeSignal.Half? = null): ShortArray {
        val sweep = ProbeSignal.render(tier, rate, levelDbfs, half)
        return ShortArray(sweep.size) { (sweep[it] * Short.MAX_VALUE).roundToInt().toShort() }
    }

    private fun polled(): List<ProbeMixer.Probe> = generateSequence { mixer.poll() }.toList()

    @Test
    fun `nothing is added and the caller's buffer goes on as it is until a probe is asked for`() {
        val sink = Sink()
        val buffer = ByteBuffer.allocateDirect(400).order(ByteOrder.LITTLE_ENDIAN)
        repeat(200) { buffer.putShort(it * 2, 1234) }
        mixer.start(seed = 1)
        assertEquals(400, mixer.write(buffer, 0, 400, sink))
        assertSame(buffer, sink.lastBuffer)
        assertTrue(sink.taken.all { it == 1234.toShort() })
        assertNull(mixer.poll())
    }

    @Test
    fun `a probe enters both channels at the frame it reports`() {
        val sink = Sink()
        pump(sink, frames = 1000) // the stream is older than the run
        mixer.start(seed = 1)
        mixer.play(ProbeSignal.Tier.AIR, -12)
        val armedAt = clock
        pump(sink, frames = rate)
        val probe = polled().first()
        val sweep = expected(ProbeSignal.Tier.AIR, -12)

        assertEquals(1000L, probe.startFrame)
        assertEquals(armedAt, probe.writtenNanos)
        assertEquals(ProbeSignal.Tier.AIR, probe.tier)
        assertEquals(-12, probe.levelDbfs)
        for (frame in 0 until probe.startFrame) assertEquals(0, sink.left(frame).toInt())
        val left = ShortArray(sweep.size) { sink.left(probe.startFrame + it) }
        val right = ShortArray(sweep.size) { sink.right(probe.startFrame + it) }
        assertArrayEquals(sweep, left)
        assertArrayEquals(sweep, right)
        // 12 dB under full scale, and silence after it until the next.
        assertEquals(8192.0, left.max().toDouble(), 100.0)
        assertEquals(0, sink.left(probe.startFrame + sweep.size + 10).toInt())
    }

    @Test
    fun `a probe is added to the music and clips instead of wrapping`() {
        val sink = Sink()
        mixer.start(seed = 1)
        mixer.play(ProbeSignal.Tier.TSIP, -6)
        pump(sink, frames = rate / 2, music = 30_000)
        val probe = polled().first()
        val sweep = expected(ProbeSignal.Tier.TSIP, -6)
        var clipped = 0
        for (i in sweep.indices) {
            val want = (30_000 + sweep[i]).coerceAtMost(Short.MAX_VALUE.toInt())
            assertEquals(want, sink.left(probe.startFrame + i).toInt())
            if (want == Short.MAX_VALUE.toInt()) clipped++
        }
        assertTrue("the case must clip to prove anything", clipped > 100)
    }

    @Test
    fun `a server that takes a part, or nothing, gets the same stream`() {
        val whole = Sink()
        mixer.start(seed = 9)
        mixer.play(ProbeSignal.Tier.SILENT, -12)
        pump(whole, frames = 3 * rate, music = 500)
        val wholeProbes = polled().map { it.startFrame }

        val other = ProbeMixerTest()
        val pieces = Sink(takes = 1000)
        other.mixer.start(seed = 9)
        other.mixer.play(ProbeSignal.Tier.SILENT, -12)
        repeat(3 * rate / 4800) {
            pieces.refuseNext = it % 7 == 3
            other.pump(pieces, frames = 4800, music = 500, bufferFrames = 4800)
        }

        assertTrue(wholeProbes.size >= 3)
        assertEquals(wholeProbes, other.polled().map { it.startFrame })
        assertEquals(whole.taken, pieces.taken)
    }

    @Test
    fun `probes follow each other at the gaps, and a change takes effect at the next probe`() {
        val sink = Sink()
        mixer.start(seed = 3)
        val first = mixer.play(ProbeSignal.Tier.AIR, -12)
        assertEquals(first, mixer.play(ProbeSignal.Tier.AIR, -12))
        pump(sink, frames = 4 * rate)
        val louder = mixer.play(ProbeSignal.Tier.AIR, -6)
        pump(sink, frames = 2 * rate)
        val next = mixer.play(ProbeSignal.Tier.TSIP, -12)
        pump(sink, frames = 2 * rate)
        mixer.stop()
        pump(sink, frames = 2 * rate)
        val probes = polled()

        assertEquals(listOf(first, louder, next), probes.map { it.generation }.distinct())
        assertEquals(probes.indices.toList(), probes.map { it.seq })
        val length = expected(ProbeSignal.Tier.AIR, -12).size
        for ((a, b) in probes.zipWithNext()) {
            val gapMs = (b.startFrame - a.startFrame - length) * 1000.0 / rate
            assertTrue("gap $gapMs ms", gapMs >= ProbeSignal.MIN_GAP_MS && gapMs <= ProbeSignal.MAX_GAP_MS)
        }
        val gaps = probes.zipWithNext { a, b -> b.startFrame - a.startFrame }
        assertTrue("the gaps must differ", gaps.distinct().size > gaps.size / 2)
        // A probe that began before the change or the stop is played to its end.
        val tsip = expected(ProbeSignal.Tier.TSIP, -12)
        val last = probes.last()
        assertEquals(ProbeSignal.Tier.TSIP, last.tier)
        assertArrayEquals(tsip, ShortArray(tsip.size) { sink.left(last.startFrame + it) })
        assertTrue(last.startFrame < 8L * rate)
        for (frame in last.startFrame + tsip.size until 10L * rate) assertEquals(0, sink.left(frame).toInt())
    }

    @Test
    fun `a pair puts the lower half on the left and the upper half on the right, from the same frame`() {
        val sink = Sink()
        mixer.start(seed = 5)
        val pair = mixer.playPair(ProbeSignal.Tier.TSIP, -6)
        assertEquals(pair, mixer.playPair(ProbeSignal.Tier.TSIP, -6))
        pump(sink, frames = 2 * rate)
        val alone = mixer.play(ProbeSignal.Tier.TSIP, -6)
        pump(sink, frames = 2 * rate)
        val probes = polled()

        val paired = probes.filter { it.generation == pair }
        assertTrue(paired.isNotEmpty() && paired.all { it.pair })
        assertTrue("a sweep alone is not the pair's", alone != pair && probes.filter { it.generation == alone }.none { it.pair })
        val low = expected(ProbeSignal.Tier.TSIP, -6, ProbeSignal.Half.LOW)
        val high = expected(ProbeSignal.Tier.TSIP, -6, ProbeSignal.Half.HIGH)
        val start = paired.first().startFrame
        assertArrayEquals(low, ShortArray(low.size) { sink.left(start + it) })
        assertArrayEquals(high, ShortArray(high.size) { sink.right(start + it) })
        val single = probes.first { it.generation == alone }.startFrame
        val whole = expected(ProbeSignal.Tier.TSIP, -6)
        assertArrayEquals(whole, ShortArray(whole.size) { sink.right(single + it) })
    }
}
