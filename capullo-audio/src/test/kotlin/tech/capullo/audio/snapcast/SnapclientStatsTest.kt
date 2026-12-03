package tech.capullo.audio.snapcast

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.capullo.lib_snapcast_android.SyncStats

class SnapclientStatsTest {

    @Test
    fun `converts native SyncStats microseconds to milliseconds`() {
        val native = SyncStats(
            chunkAgeUs = -300L,
            miniMedianUs = -100L,
            shortMedianUs = 0L,
            medianUs = 50L,
            timeDiffUs = 1_500_000L,
            dacLatencyUs = 308_000L,
            bufferSize = 500,
            frameDelta = -3,
            hardSync = false,
        )
        val stats = SnapclientStats.fromNative(native)
        assertEquals(-0.3, stats.chunkErrorMs, 1e-9)
        assertEquals(-0.1, stats.miniMedianErrorMs, 1e-9)
        assertEquals(0.0, stats.shortMedianErrorMs, 1e-9)
        assertEquals(0.05, stats.medianErrorMs, 1e-9)
        assertEquals(500, stats.statsWindowFill)
        assertEquals(308.0, stats.reportedOutputLatencyMs, 1e-9)
        assertEquals(-3, stats.frameDelta)
    }
}
