package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The file a failed run is read from days later: what is in it, how large it may grow, and what
 * `--es dbg callog` gets out of it. Plain files in a temporary folder; no Android.
 */
class FileCalibrationLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun current(dir: File) = File(dir, FileCalibrationLog.NAME)
    private fun older(dir: File) = File(dir, FileCalibrationLog.OLDER_NAME)

    @Test
    fun `a second log object appends to what the first one wrote`() {
        // The process that reads the journal at the next start is not the one that died.
        val dir = tmp.newFolder()
        FileCalibrationLog(dir).line("I priming")
        FileCalibrationLog(dir).line("W recovering 2 client(s)")

        val lines = current(dir).readLines()
        assertEquals(2, lines.size)
        val time = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}""")
        assertTrue(lines[0], Regex("$time I priming").matches(lines[0]))
        assertTrue(lines[1], Regex("""$time W recovering 2 client\(s\)""").matches(lines[1]))
    }

    @Test
    fun `a full log is set aside, and only the one set aside last is kept`() {
        val dir = tmp.newFolder()
        val log = FileCalibrationLog(dir)
        val body = "x".repeat(4_000)
        // Three files' worth: the log is set aside at least twice.
        val count = (3 * FileCalibrationLog.MAX_BYTES / body.length).toInt()
        repeat(count) { log.line("I line $it $body") }

        val kept = older(dir).readLines() + current(dir).readLines()
        assertTrue("the newest line is there", kept.last().contains(" I line ${count - 1} "))
        assertFalse("the oldest line is gone", kept.any { it.contains(" I line 0 ") })
        // What is kept has no hole: the lines run on from the older file into the current one.
        val numbers = kept.map { it.substringAfter(" I line ").substringBefore(' ').toInt() }
        assertEquals((numbers.first()..numbers.last()).toList(), numbers)
        val bytes = older(dir).length() + current(dir).length()
        val oneLine = body.length + 100
        assertTrue("$bytes bytes kept", bytes <= 2 * (FileCalibrationLog.MAX_BYTES + oneLine))
        assertTrue("at least one full file is kept", bytes >= FileCalibrationLog.MAX_BYTES)
    }

    @Test
    fun `an export copies both files, the older first, and nothing when nothing was logged`() {
        val dir = tmp.newFolder()
        val out = tmp.newFolder()
        val log = FileCalibrationLog(dir)
        assertEquals(emptyList<File>(), log.exportTo(out))

        log.line("I newer")
        older(dir).writeText("older\n")
        val copies = log.exportTo(out)

        assertEquals(
            listOf(FileCalibrationLog.OLDER_NAME, FileCalibrationLog.NAME),
            copies.map { it.name },
        )
        assertTrue(copies.all { it.parentFile == out })
        assertEquals("older\n", copies[0].readText())
        assertTrue(copies[1].readText().endsWith(" I newer\n"))
        // A second pull after more lines replaces the copy.
        log.line("I newest")
        assertTrue(log.exportTo(out)[1].readText().endsWith(" I newest\n"))
    }
}
