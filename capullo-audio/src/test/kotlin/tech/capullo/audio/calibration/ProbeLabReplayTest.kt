package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Offline replay of the probe lab of 2026-12-09 through [ProbeDetector]: nine rig captures
 * (four speakers, 30 probe sounds, silence and music), against the found counts the lab
 * analysis gave. Like [RigReplayTest] it reads files under ~/capullo-tech and is skipped when
 * they are absent; captures do not go into this repository. `export_replay.py` next to the
 * captures writes the inputs, `replay/CRITERIA.md` holds the pass criteria, written before
 * the first run.
 *
 * It follows the lab analysis step by step: per speaker turn a search of +-0.6 s around each
 * event gives the turn's lag (the median of the accepted arrivals), then every event is read
 * within +-40 ms of that lag.
 *
 * The comparison with the lab tables runs [ProbeDetector] with the lab's arrival rule (6 dB, no
 * cluster gap), so it proves the port. The rule the app ships (10 dB, see [ProbeDetector]) is
 * read at the same places and checked on the three calibration tiers only.
 */
class ProbeLabReplayTest {

    private val lab = File("/home/neo/capullo-tech/session36-evidence-2026-12-08/probelab")
    private val replay = File(lab, "replay")
    private val rate = MicCapture.SAMPLE_RATE
    private val labRule = ProbeDetector(rate, arrivalRatio = LAB_ARRIVAL_RATIO, clusterGapMs = Int.MAX_VALUE)
    private val shippedRule = ProbeDetector(rate)

    private class Event(line: String) {
        private val f = line.split('\t')
        val round = f[0]
        val capture = f[1]
        val speaker = f[2]
        val probe = f[3]
        val condition = f[4]
        val template = f[5].toInt()
        val loHz = f[6].toInt()
        val hiHz = f[7].toInt()
        val seconds = f[8].toDouble()
        val isMap = f[9] == "1"
        val labLagMs = f[10].toDouble()
        val labMarginDb = f[11].toDouble()
        val cell get() = "$round\t$probe\t$condition\t$speaker"
    }

    private fun readF32(f: File): FloatArray {
        val bytes = f.readBytes()
        val out = FloatArray(bytes.size / 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        return out
    }

    /** 16-bit mono PCM, as the rig's `rawmic` hook wrote it. */
    private fun readWav(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (b.getInt(at) != 0x61746164) at += 8 + b.getInt(at + 4) // "data"
        val n = b.getInt(at + 4) / 2
        return FloatArray(n) { b.getShort(at + 8 + 2 * it) / 32768f }
    }

    private fun median(sorted: List<Double>) = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2

    /** One event read by the lab's rule and, if asked for, by the shipped one at the same place. */
    private class Reading(val event: Event, val lab: ProbeDetector.Detection, val shipped: ProbeDetector.Detection?)

    /** Every event, read as the lab analysis did; [alsoShipped] selects those read twice. */
    private fun readEvents(events: List<Event>, alsoShipped: (Event) -> Boolean = { false }): List<Reading> {
        val templates = HashMap<String, ProbeDetector.Template>()
        fun template(e: Event) = templates.getOrPut("${e.template} ${e.loHz} ${e.hiHz}") {
            ProbeDetector.Template(readF32(File(replay, "tpl-${e.template}.f32")), e.loHz, e.hiHz)
        }
        val readings = ArrayList<Reading>()
        for ((capture, ofCapture) in events.groupBy { it.capture }) {
            val pcm = readWav(File(lab, "rawmic-$capture.wav"))
            for ((_, turn) in ofCapture.groupBy { it.speaker }) {
                val coarse = turn.filter { !it.isMap && !it.probe.startsWith("A6") }.mapNotNull { e ->
                    val c = (e.seconds * rate).toInt()
                    val d = labRule.detect(pcm, template(e), c - COARSE_HALF, c + COARSE_HALF)
                    d?.takeIf { it.marginDb > ProbeDetector.MIN_MARGIN_DB }
                        ?.let { (it.arrival.toDouble() / rate - e.seconds) * 1000 }
                }.sorted()
                val lagMs = if (coarse.isEmpty()) 0.0 else median(coarse)
                for (e in turn) {
                    val c = ((e.seconds + lagMs / 1000) * rate).toInt()
                    readings += Reading(
                        e,
                        labRule.detect(pcm, template(e), c - FINE_HALF, c + FINE_HALF)!!,
                        if (alsoShipped(e)) shippedRule.detect(pcm, template(e), c - FINE_HALF, c + FINE_HALF)!! else null,
                    )
                }
            }
        }
        return readings
    }

    @Test
    fun `the tiers are the layers the lab measured`() {
        assumeTrue(File(replay, "events.tsv").isFile)
        val events = File(replay, "events.tsv").readLines().map(::Event)
        for ((tier, probe) in TIER_PROBES) {
            val e = events.first { it.round == "r2" && it.probe == probe }
            val labLayer = readF32(File(replay, "tpl-${e.template}.f32")) // played at -6 dBFS
            val ours = ProbeSignal.measuredLayer(tier, rate)
            assertEquals(labLayer.size, ours.size)
            assertEquals(e.loHz, tier.bandLoHz)
            assertEquals(e.hiHz, tier.bandHiHz)
            val worst = ours.indices.maxOf { abs(ours[it] * 0.5f - labLayer[it]) }
            assertTrue("$tier differs from the lab's layer by $worst", worst < 1e-4)
        }
    }

    @Test
    fun `the nine captures give the found counts of the lab tables`() {
        assumeTrue(File(replay, "events.tsv").isFile)
        val events = File(replay, "events.tsv").readLines().map(::Event)
        val expected = File(replay, "expected.tsv").readLines().associate { line ->
            val f = line.split('\t')
            "${f[0]}\t${f[1]}\t${f[2]}\t${f[3]}" to (f[4].toInt() to f[5].toInt())
        }
        val found = HashMap<String, Int>()
        val played = HashMap<String, Int>()
        val hardFlips = ArrayList<String>()
        val borderline = ArrayList<String>()
        val flippedCells = HashSet<String>()
        var worstLagMs = 0.0
        var worstMarginDb = 0.0
        var both = 0

        for (r in readEvents(events)) {
            val e = r.event
            val d = r.lab
            val ours = d.marginDb >= ProbeDetector.MIN_MARGIN_DB
            val labs = e.labMarginDb >= ProbeDetector.MIN_MARGIN_DB
            played.merge(e.cell, 1, Int::plus)
            if (ours) found.merge(e.cell, 1, Int::plus)
            val ourLagMs = (d.arrival.toDouble() / rate - e.seconds) * 1000
            if (ours && labs) {
                both++
                worstLagMs = maxOf(worstLagMs, abs(ourLagMs - e.labLagMs))
                worstMarginDb = maxOf(worstMarginDb, abs(d.marginDb - e.labMarginDb))
            }
            if (ours != labs) {
                val line = "${e.capture} ${e.cell.replace('\t', ' ')} at %.3f s: lab %.2f dB, replay %.2f dB"
                    .format(e.seconds, e.labMarginDb, d.marginDb)
                flippedCells += e.cell
                if (abs(e.labMarginDb - ProbeDetector.MIN_MARGIN_DB) <= BORDERLINE_DB) {
                    borderline += line
                } else {
                    hardFlips += line
                }
            }
        }

        val wrongPlayed = expected.filter { (cell, v) -> played[cell] != v.second }.keys +
            played.keys.filter { it !in expected }
        val wrongFound = expected.filter { (cell, v) -> (found[cell] ?: 0) != v.first }
        val report = buildString {
            appendLine("events ${events.size}, cells ${expected.size}")
            appendLine("cells with another played count: ${wrongPlayed.size}")
            wrongPlayed.forEach { appendLine("  ${it.replace('\t', ' ')}: ${played[it]} vs ${expected[it]?.second}") }
            appendLine("cells with another found count: ${wrongFound.size}")
            wrongFound.forEach { (cell, v) ->
                appendLine("  ${cell.replace('\t', ' ')}: replay ${found[cell] ?: 0}, tables ${v.first} of ${v.second}")
            }
            appendLine("events decided differently, lab margin outside 10 +-$BORDERLINE_DB dB: ${hardFlips.size}")
            hardFlips.forEach { appendLine("  $it") }
            appendLine("events decided differently, borderline: ${borderline.size}")
            borderline.forEach { appendLine("  $it") }
            appendLine("accepted by both: $both; largest arrival difference %.4f ms, margin %.3f dB".format(worstLagMs, worstMarginDb))
        }
        println(report)
        File(replay, "REPLAY-report.txt").writeText(report)

        assertTrue("played counts differ: the harness is wrong\n$report", wrongPlayed.isEmpty())
        assertTrue("decided differently from the lab\n$report", hardFlips.isEmpty())
        assertTrue("too many borderline events\n$report", borderline.size <= MAX_BORDERLINE)
        assertTrue("a count differs with no event behind it\n$report", flippedCells.containsAll(wrongFound.keys))
        assertTrue("arrivals differ by $worstLagMs ms", worstLagMs <= MAX_LAG_DIFFERENCE_MS)
    }

    @Test
    fun `the shipped rule moves no tier arrival beyond the calibrator's agreement width`() {
        // What the 10 dB rule changes on the three tiers the calibrator plays. Events it decides
        // differently are listed, not asserted: that is the rule's purpose (the OnePlus 3T's
        // cluster) and its cost. An arrival both accept must not move by more than the width
        // within which the calibrator counts arrivals as agreeing.
        assumeTrue(File(replay, "events.tsv").isFile)
        val events = File(replay, "events.tsv").readLines().map(::Event)
        val tierProbes = TIER_PROBES.map { it.second }.toSet()
        var both = 0
        var worstMoveMs = 0.0
        val decidedDifferently = ArrayList<String>()
        for (r in readEvents(events) { it.probe in tierProbes }) {
            val shipped = r.shipped ?: continue
            val e = r.event
            val byLab = r.lab.marginDb >= ProbeDetector.MIN_MARGIN_DB
            val byShipped = shipped.marginDb >= ProbeDetector.MIN_MARGIN_DB
            val moveMs = (shipped.arrival - r.lab.arrival).toDouble() / rate * 1000
            if (byLab && byShipped) {
                both++
                worstMoveMs = maxOf(worstMoveMs, abs(moveMs))
            }
            if (byLab != byShipped) {
                decidedDifferently += "${e.capture} ${e.cell.replace('\t', ' ')} at %.3f s: 6 dB rule %.2f dB, shipped %.2f dB, arrival moved %+.2f ms"
                    .format(e.seconds, r.lab.marginDb, shipped.marginDb, moveMs)
            }
        }
        val report = buildString {
            appendLine("tier events accepted by both rules: $both; largest arrival move %.3f ms".format(worstMoveMs))
            appendLine("tier events decided differently: ${decidedDifferently.size}")
            decidedDifferently.forEach { appendLine("  $it") }
        }
        println(report)
        File(replay, "SHIPPED-RULE-report.txt").writeText(report)
        assertTrue("arrivals moved by $worstMoveMs ms\n$report", worstMoveMs <= UltrasoundCalibrator.AGREE_MS)
    }

    private companion object {
        /** The lab analysis' arrival: the first sample within 6 dB of the strongest. */
        const val LAB_ARRIVAL_RATIO = 0.5

        /** The calibration tiers and the lab's names for their probes. */
        val TIER_PROBES = listOf(
            ProbeSignal.Tier.SILENT to "H5 ult 18-20 long",
            ProbeSignal.Tier.AIR to "H1 hi 14-17",
            ProbeSignal.Tier.TSIP to "H2 hi 12-16",
        )

        /** The two search widths of the lab analysis, in samples at 48 kHz: 0.6 s and 40 ms. */
        const val COARSE_HALF = 28_800
        const val FINE_HALF = 1_920

        /** From `replay/CRITERIA.md`. */
        const val BORDERLINE_DB = 0.5
        const val MAX_BORDERLINE = 5
        const val MAX_LAG_DIFFERENCE_MS = 0.1
    }
}
