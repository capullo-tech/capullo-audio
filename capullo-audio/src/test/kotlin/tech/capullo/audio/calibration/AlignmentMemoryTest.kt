package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AlignmentMemoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val drifting = SpeakerRecord(43, ProbeSignal.Tier.AIR, -12, 7.25, 1_000, 1.0, 500, -0.8)
    private val steady = SpeakerRecord(-23, ProbeSignal.Tier.TSIP, -6, 0.0, 2_000, 0.0, 2_000, null)

    @Test
    fun `what a run remembered is there after a restart`() {
        val file = File(folder.root, "aligned.tsv")
        FileAlignmentMemory(file).apply {
            remember("aa:bb:cc", drifting)
            remember("dd", steady)
            remember("ee", steady)
            forget("ee")
        }

        val restarted = FileAlignmentMemory(file)
        assertEquals(drifting, restarted.record("aa:bb:cc"))
        assertEquals(steady, restarted.record("dd"))
        assertNull(restarted.record("ee"))

        restarted.forgetAll()
        assertNull(FileAlignmentMemory(file).record("aa:bb:cc"))
    }

    @Test
    fun `a line that cannot be read, or the two columns of before, is a speaker without a record`() {
        val file = File(folder.root, "aligned.tsv").apply {
            writeText("old\t7\nbad\t1\tNOPE\t-6\t0.0\t0\t0.0\t0\t-\nok\t1\tTSIP\t-6\t2.5\t10\t2.5\t10\t-\n")
        }

        val memory = FileAlignmentMemory(file)
        assertNull(memory.record("old"))
        assertNull(memory.record("bad"))
        assertEquals(SpeakerRecord(1, ProbeSignal.Tier.TSIP, -6, 2.5, 10, 2.5, 10, null), memory.record("ok"))
    }

    @Test
    fun `a client seen following its tag stays so across a restart, a reconnect and an output change, until start fresh`() {
        val file = File(folder.root, "aligned.tsv")
        FileAlignmentMemory(file).apply {
            remember("neo", steady)
            noteFollowsTags("neo")
            forget("neo")
            forgetAll()
        }

        val restarted = FileAlignmentMemory(file)
        assertTrue(restarted.followsTags("neo"))
        assertFalse(restarted.followsTags("guer"))
        restarted.forgetFollowers()
        assertFalse(FileAlignmentMemory(file).followsTags("neo"))
    }

    @Test
    fun `the drift is read against the first measurement at a latency, and kept across a correction`() {
        fun SpeakerRecord?.then(latencyMs: Int, offsetMs: Double, atMin: Double) = SpeakerRecord.measured(this, latencyMs, ProbeSignal.Tier.TSIP, -6, offsetMs, (atMin * 60_000).toLong())

        val first = null.then(0, 2.0, 0.0)
        assertNull(first.driftMsPerMin)
        // Too soon to say, however far it moved.
        val soon = first.then(0, 9.0, 1.0)
        assertNull(soon.driftMsPerMin)
        assertEquals(0L, soon.sinceAtMs)
        // 6 ms in 3 minutes.
        val moving = soon.then(0, 8.0, 3.0)
        assertEquals(2.0, moving.driftMsPerMin!!, 1e-9)
        assertTrue(moving.drifting)
        // Within the noise of a repeated run over 5 minutes: it held still.
        val still = moving.then(0, 5.0, 5.0)
        assertEquals(0.0, still.driftMsPerMin!!, 1e-9)
        assertFalse(still.drifting)
        // A correction starts a new baseline and keeps what is known of the drift.
        val corrected = moving.then(20, 0.5, 6.0)
        assertEquals(0.5, corrected.sinceOffsetMs, 1e-9)
        assertEquals(360_000L, corrected.sinceAtMs)
        assertEquals(2.0, corrected.driftMsPerMin!!, 1e-9)
        // 15 ms over 8 hours is 0.03 ms a minute: it prints as 0.0, so it held still.
        val slow = null.then(0, 0.0, 0.0).then(0, 15.0, 480.0)
        assertEquals(0.0, slow.driftMsPerMin!!, 1e-9)
        assertFalse(slow.drifting)
    }
}
