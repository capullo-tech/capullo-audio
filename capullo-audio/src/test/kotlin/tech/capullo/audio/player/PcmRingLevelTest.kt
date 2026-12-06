package tech.capullo.audio.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmRingLevelTest {

    private val frame = SnapcastPcmFormat.BYTES_PER_FRAME
    private val bps = SnapcastPcmFormat.SAMPLE_RATE_HZ * frame
    private fun ms(n: Long) = n * 1_000_000L
    private fun bytesOf(ms: Int) = SnapcastPcmFormat.SAMPLE_RATE_HZ / 1000 * ms * frame
    private val target = bytesOf(200)

    /**
     * lib-snapcast-android's `JniPcmStream::onTick` as the reader sees it: a 20 ms chunk on
     * schedule while the ring has one, a poll every 5 ms while it has not, and a resync when a
     * chunk is taken after its tick has passed. A 1 s ring.
     */
    private inner class ServerRing {
        var available = 0L
        var resyncs = 0
        var maxAvailable = 0L
        private val chunk = bytesOf(20).toLong()
        private var first = true
        private var nextTick = 0L
        private var due = 0L

        fun write(bytes: Int): Int {
            val n = minOf(bytes.toLong(), bps - available).toInt()
            available += n
            maxAvailable = maxOf(maxAvailable, available)
            return n
        }

        fun runUntil(now: Long) {
            while (due <= now) tick(due)
        }

        private fun tick(t: Long) {
            if (available < chunk) {
                due = t + ms(5)
                return
            }
            available -= chunk
            if (first) {
                first = false
                nextTick = t
            }
            nextTick += ms(20)
            if (nextTick >= t) {
                due = nextTick
            } else {
                resyncs++
                first = true
                due = t
            }
        }
    }

    /** The sink's keep-alive pass: write what the ring is short of, as far as it takes it. */
    private fun keepAlivePass(ring: ServerRing, level: PcmRingLevel, now: Long) {
        ring.runUntil(now)
        val owed = level.silenceOwed(now)
        if (owed > 0) level.wrote(ring.write(owed), now)
    }

    // Passes of 40 ms that oversleep by up to 65 ms: the longest inferred from the OnePlus 3T's
    // resyncs of 2026-12-06.
    private val oversleep = longArrayOf(50, 0, 35, 10, 65, 20, 45, 5)

    @Test
    fun `the level drains at real time and stops at zero`() {
        val level = PcmRingLevel(bps, frame, target)
        level.wrote(bytesOf(100), ms(1_000))
        assertEquals(bytesOf(70).toLong(), level.level(ms(1_030)))
        level.wrote(bytesOf(10), ms(1_050))
        assertEquals(bytesOf(60).toLong(), level.level(ms(1_050)))
        assertEquals(0L, level.level(ms(5_000)))
        level.wrote(bytesOf(20), ms(5_000))
        assertEquals(bytesOf(20).toLong(), level.level(ms(5_000)))
    }

    @Test
    fun `silence owed tops the level up to the target in whole frames`() {
        val level = PcmRingLevel(bps, frame, target)
        assertEquals(target, level.silenceOwed(ms(1)))
        level.wrote(target, ms(1))
        assertEquals(0, level.silenceOwed(ms(1)))
        val owed = level.silenceOwed(ms(1) + 1_234_567L)
        assertEquals(0, owed % frame)
        assertTrue(owed in bytesOf(1)..bytesOf(2))
        level.reset()
        assertEquals(target, level.silenceOwed(ms(2)))
    }

    @Test
    fun `a paused keep-alive with oversleeping passes keeps the reader on schedule`() {
        val ring = ServerRing()
        val level = PcmRingLevel(bps, frame, target)
        var now = 0L
        var i = 0
        while (now < ms(240_000)) {
            keepAlivePass(ring, level, now)
            now += ms(40 + oversleep[i++ % oversleep.size])
        }
        assertEquals(0, ring.resyncs)
        assertTrue("ring held ${ring.maxAvailable} B", ring.maxAvailable <= target)
    }

    @Test
    fun `pause after pause the ring does not grow`() {
        val ring = ServerRing()
        val level = PcmRingLevel(bps, frame, target)
        val burst = bytesOf(300) // a player fills its output buffer when it resumes
        val perCycleMax = mutableListOf<Long>()
        var now = 0L
        var i = 0
        repeat(10) {
            ring.maxAvailable = 0L
            // Play 5 s: the burst, then 10 ms every 10 ms.
            ring.runUntil(now)
            level.wrote(ring.write(burst), now)
            var lastReal = now
            val playEnd = now + ms(5_000)
            while (now < playEnd) {
                now += ms(10)
                ring.runUntil(now)
                level.wrote(ring.write(bytesOf(10)), now)
                lastReal = now
            }
            // Pause 5 s: the keep-alive runs once 80 ms have passed without real PCM.
            val pauseEnd = now + ms(5_000)
            while (now < pauseEnd) {
                now += ms(40 + oversleep[i++ % oversleep.size])
                if (now - lastReal > ms(80)) keepAlivePass(ring, level, now)
            }
            perCycleMax += ring.maxAvailable
        }
        assertEquals(0, ring.resyncs)
        // The first play starts from an empty ring; every later one from the keep-alive's level.
        val later = perCycleMax.drop(1)
        assertTrue("per cycle: $perCycleMax", later.max() - later.min() <= bytesOf(20))
        assertTrue("per cycle: $perCycleMax", later.max() <= target + burst + bytesOf(10))
    }
}
