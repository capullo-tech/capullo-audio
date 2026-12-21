package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AlignmentMemoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val late = SpeakerRecord(43, 7.25)
    private val steady = SpeakerRecord(-23, 0.0)

    @Test
    fun `what a run remembered is there after a restart`() {
        val file = File(folder.root, "aligned.tsv")
        FileAlignmentMemory(file).apply {
            remember("aa:bb:cc", late)
            remember("dd", steady)
            remember("ee", steady)
            forget("ee")
        }

        val restarted = FileAlignmentMemory(file)
        assertEquals(late, restarted.record("aa:bb:cc"))
        assertEquals(steady, restarted.record("dd"))
        assertNull(restarted.record("ee"))

        restarted.forgetAll()
        assertNull(FileAlignmentMemory(file).record("aa:bb:cc"))
    }

    @Test
    fun `the nine columns of before are read for latency and offset, a line that cannot be read is a speaker without a record`() {
        val file = File(folder.root, "aligned.tsv").apply {
            writeText(
                "old\t7\n" +
                    "bad\t1\tTSIP\t-6\tx\t0\t0.0\t0\t-\n" +
                    "air\t1\tAIR\t-12\t2.5\t10\t2.5\t10\t-0.8\n" +
                    "now\t3\t-1.5\n",
            )
        }
        // The followers of the paired runs, left beside the records by a build from before.
        File(folder.root, "aligned.tsv.tags").writeText("air\n")

        val memory = FileAlignmentMemory(file)
        assertNull(memory.record("old"))
        assertNull(memory.record("bad"))
        assertEquals(SpeakerRecord(1, 2.5), memory.record("air"))
        assertEquals(SpeakerRecord(3, -1.5), memory.record("now"))
    }
}
