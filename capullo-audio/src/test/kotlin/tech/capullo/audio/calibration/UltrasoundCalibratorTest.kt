package tech.capullo.audio.calibration

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.audio.calibration.SyncCalibrator.CalClient
import tech.capullo.audio.calibration.UltrasoundCalibrator.Outcome
import tech.capullo.audio.calibration.UltrasoundCalibrator.Verdict
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.Duration.Companion.minutes

/**
 * [UltrasoundCalibrator] against a room built here: the real [ProbeMixer] is pumped at the pace of
 * the test's clock, each speaker plays the stream after its own delay unless it is muted, and
 * the capture is their sum in noise, found by the real [ProbeDetector]. Time is virtual.
 *
 * This proves the run's logic on a room whose answer is known. It says nothing about real
 * speakers, mute latencies or clocks: that is the rig's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UltrasoundCalibratorTest {

    private class Speaker(
        val id: String,
        /** From a frame entering the stream to its arrival at the mic, at latency 0. */
        var lagMs: Double,
        val gain: Float = 0.05f,
        /** Passes nothing above this, as the HK Neo above 16 to 17 kHz. */
        val cutoffHz: Int? = null,
        /** Its lag moves through these, one value per [wanderBlockMs]: a client that does
         *  not hold still. */
        val wanderMs: List<Double> = listOf(0.0),
        val wanderBlockMs: Int = WANDER_BLOCK_MS,
        /** False: the server answers a latency write and does not keep it. */
        val holdsWrites: Boolean = true,
        /** False: the server keeps a latency and the speaker plays as before. */
        val followsLatency: Boolean = true,
        val initiallyMuted: Boolean = false,
        /** Its gain while its phone holds a volume boost. Null: the phone takes none, as
         *  one whose media volume is 0. */
        val boostedGain: Float? = null,
        val initialLatencyMs: Int = 0,
        /** False: its player ignores a channel tag and plays both channels. */
        val followsChannel: Boolean = true,
        /** Its name's tag before the run, "left", "right" or "stereo". */
        val initialChannel: String = "stereo",
        /** The media volume its phone reports, in percent. Null: it reports none. */
        val reportsVolume: Int? = null,
    ) {
        var latencyMs = initialLatencyMs
        var muted = initiallyMuted
        var audible = !initiallyMuted
        val pending = ArrayDeque<Pair<Int, Boolean>>()
        var heard: FloatArray? = null
        var filtered = 0
        var raised = false

        /** The tag the server holds, and the channel the player plays (it follows the tag
         *  [Room.channelMs] later). */
        var tag = initialChannel
        var plays = initialChannel
        val channelPending = ArrayDeque<Pair<Int, String>>()
        val name get() = id + when (tag) {
            "left" -> " [L]"
            "right" -> " [R]"
            else -> " [S]"
        }
    }

    /** The room, the server's control and the microphone in one, on the test's clock. */
    private class Room(
        private val scheduler: TestCoroutineScheduler,
        val speakers: List<Speaker>,
        /** At this ms of the capture, every speaker's lag grows by that many ms: the stream's
         *  timeline moved. */
        private val jumps: Map<Int, Int> = emptyMap(),
        private val micDiesAtMs: Int? = null,
        /** A mute is heard within 0.3 s, an unmute after 0.3 to 1.5 s (rig, 2026-12-09). */
        private val muteMs: Int = 250,
        private val unmuteMs: Int = 900,
        /** From a tag's write to the player that plays that channel. */
        private val channelMs: Int = 600,
        /** Keeps each channel apart, for speakers that play one: only where tags are set. */
        stereo: Boolean = false,
        seconds: Int = 200,
    ) : CaptureStream,
        CalibrationControl {
        override val sampleRate = RATE
        override var firstSampleNanos = 0L
        override val ended get() = closed || micDiesAtMs != null && nowMs() >= micDiesAtMs

        var opened = false
        var closed = false
        val volumeCalls = ArrayList<Pair<String, Boolean>>()
        val latencyCalls = ArrayList<Pair<String, Int>>()
        val boosts = ArrayList<Map<String, Int>>()

        /** Mutes, unmutes and leases in the order they came. */
        val order = ArrayList<String>()
        val channelCalls = ArrayList<Pair<String, String>>()

        /** The lease the phones hold, and when it ends on their clock; a lease that ends while
         *  the run still holds it is a lapse: the phones put their volume back mid-run. */
        private var leased = emptySet<String>()
        private var leaseUntilMs = 0L
        val lapses = ArrayList<Long>()

        private var pumpNanos = 0L
        val mixer = ProbeMixer(RATE, channels = 2) { pumpNanos }
        private var startMs = 0L
        private val stream = FloatArray(RATE * seconds)
        private val left = FloatArray(if (stereo) RATE * seconds else 0)
        private val right = FloatArray(if (stereo) RATE * seconds else 0)
        private val capture = FloatArray(RATE * seconds)
        private var rendered = 0
        private var lastLoud = -1
        private val noise = Random(7)
        private val silence = ByteBuffer.allocateDirect(STEP * 4).order(ByteOrder.LITTLE_ENDIAN)
        private val server = ProbeMixer.Out { buffer, offset, length ->
            val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until length / 4) {
                val l = view.getShort(offset + i * 4)
                val r = view.getShort(offset + i * 4 + 2)
                if (l.toInt() != 0 || r.toInt() != 0) lastLoud = rendered + i
                if (left.isNotEmpty()) {
                    left[rendered + i] = l / 32768f
                    right[rendered + i] = r / 32768f
                }
                stream[rendered + i] = (l + r) / 65536f
            }
            length
        }

        init {
            for (speaker in speakers) if (speaker.cutoffHz != null) speaker.heard = FloatArray(stream.size)
        }

        /** A capture from now on. Opened again, it is a new run in the same room. */
        fun open(): CaptureStream {
            opened = true
            closed = false
            startMs = scheduler.currentTime
            firstSampleNanos = startMs * 1_000_000
            rendered = 0
            lastLoud = -1
            for (speaker in speakers) {
                speaker.filtered = 0
                speaker.heard?.fill(0f)
                speaker.pending.clear()
                speaker.audible = !speaker.muted
                speaker.channelPending.clear()
                speaker.plays = if (speaker.followsChannel) speaker.tag else "stereo"
            }
            return this
        }

        fun speaker(id: String) = speakers.first { it.id == id }

        fun latencies() = speakers.associate { it.id to it.latencyMs }

        private fun nowMs() = (scheduler.currentTime - startMs).toInt()

        /** Brings the stream and the capture up to the test's clock. */
        private fun advance() {
            val now = (nowMs().toLong() * RATE / 1000).toInt()
            if (leased.isNotEmpty() && scheduler.currentTime > leaseUntilMs) {
                lapses += scheduler.currentTime
                leased = emptySet()
                for (speaker in speakers) speaker.raised = false
            }
            while (rendered < now) {
                val n = minOf(STEP, now - rendered)
                pumpNanos = firstSampleNanos + rendered * 1_000_000_000L / RATE
                mixer.write(silence, 0, n * 4, server)
                for (speaker in speakers) filter(speaker, rendered + n)
                val ms = (rendered * 1000L / RATE).toInt()
                val jump = jumps.filterKeys { it <= ms }.values.sum()
                for (speaker in speakers) {
                    while (speaker.pending.isNotEmpty() && speaker.pending.first().first <= rendered) {
                        speaker.audible = speaker.pending.removeFirst().second
                    }
                    while (speaker.channelPending.isNotEmpty() && speaker.channelPending.first().first <= rendered) {
                        speaker.plays = speaker.channelPending.removeFirst().second
                    }
                }
                val lags = speakers.map {
                    val wander = it.wanderMs[ms / it.wanderBlockMs % it.wanderMs.size]
                    val latency = if (it.followsLatency) it.latencyMs else 0
                    ((it.lagMs + wander + jump - latency) * RATE / 1000).toInt()
                }
                for (i in rendered until rendered + n) {
                    var value = (noise.nextGaussian() * NOISE_RMS).toFloat()
                    speakers.forEachIndexed { s, speaker ->
                        val from = i - lags[s]
                        val gain = if (speaker.raised) speaker.boostedGain!! else speaker.gain
                        val source = speaker.heard ?: when (speaker.plays) {
                            "left" -> left
                            "right" -> right
                            else -> stream
                        }
                        if (speaker.audible && from >= 0) value += gain * source[from]
                    }
                    capture[i] = value
                }
                rendered += n
            }
        }

        /** The stream as [speaker] plays it: low-passed at its cutoff, without a delay of its
         *  own. Worked out only where the stream is not silent. */
        private fun filter(speaker: Speaker, streamEnd: Int) {
            val heard = speaker.heard ?: return
            val taps = lowPass(speaker.cutoffHz!!)
            val half = taps.size / 2
            while (speaker.filtered < streamEnd - half) {
                val at = speaker.filtered++
                if (at - half > lastLoud) continue
                var sum = 0.0
                for (k in taps.indices) {
                    val from = at + half - k
                    if (from >= 0) sum += taps[k] * stream[from]
                }
                heard[at] = sum.toFloat()
            }
        }

        override fun available(): Int {
            advance()
            return rendered
        }

        override fun read(from: Int, until: Int): FloatArray {
            require(until <= rendered)
            return capture.copyOfRange(from, until)
        }

        override fun forget(before: Int) {}

        override fun close() {
            closed = true
        }

        override suspend fun sendSetLatency(clientId: String, latencyMs: Int): Int? {
            advance()
            latencyCalls += clientId to latencyMs
            speaker(clientId).let { if (it.holdsWrites) it.latencyMs = latencyMs }
            return 1
        }

        override suspend fun sendSetVolume(clientId: String, muted: Boolean, percent: Int) {
            advance()
            assertEquals(100, percent)
            volumeCalls += clientId to muted
            order += "$clientId ${if (muted) "mute" else "unmute"}"
            val speaker = speaker(clientId)
            speaker.muted = muted
            val heardAfterMs = if (muted) muteMs else unmuteMs
            speaker.pending += (rendered + heardAfterMs * RATE / 1000) to !muted
        }

        override suspend fun sendGetStatus() {}

        /** The app's channel control: the tag at once, the player [channelMs] later. */
        suspend fun setChannel(clientId: String, channel: String) {
            advance()
            channelCalls += clientId to channel
            order += "$clientId $channel"
            val speaker = speaker(clientId)
            speaker.tag = channel
            if (speaker.followsChannel) speaker.channelPending += (rendered + channelMs * RATE / 1000) to channel
        }

        /** The boost lease as the phones take it: an empty map ends it everywhere. */
        fun boost(targets: Map<String, Int>, leaseMs: Long) {
            advance()
            boosts += targets
            order += if (targets.isEmpty()) "lease end" else "lease ${targets.keys.sorted()}"
            leased = targets.keys
            leaseUntilMs = scheduler.currentTime + leaseMs
            for (speaker in speakers) speaker.raised = speaker.id in targets && speaker.boostedGain != null
        }
    }

    private class Journal(private val saves: Boolean = true) : CalibrationJournal {
        var stored: Map<String, ClientSnapshot>? = null
        var last: Map<String, ClientSnapshot>? = null
        var saved = 0
        override fun save(originals: Map<String, ClientSnapshot>): Boolean {
            if (saves) {
                stored = originals
                last = originals
                saved++
            }
            return saves
        }
        override fun load() = stored
        override fun clear() {
            stored = null
        }
    }

    private class Memory : AlignmentMemory {
        val known = HashMap<String, SpeakerRecord>()
        val following = HashSet<String>()
        override fun record(clientId: String) = known[clientId]
        override fun remember(clientId: String, record: SpeakerRecord) {
            known[clientId] = record
        }
        override fun forget(clientId: String) {
            known -= clientId
        }
        override fun forgetAll() = known.clear()
        override fun forgetFollowers() = following.clear()
        override fun followsTags(clientId: String) = clientId in following
        override fun noteFollowsTags(clientId: String) {
            following += clientId
        }
    }

    private class Scene(
        scope: TestScope,
        vararg speakers: Speaker,
        jumps: Map<Int, Int> = emptyMap(),
        micDiesAtMs: Int? = null,
        muteMs: Int = 250,
        unmuteMs: Int = 900,
        raiseVolumes: Boolean = true,
        /** The app's channel control is given: two speakers may share a turn. */
        pairs: Boolean = false,
        channelMs: Int = 600,
    ) {
        val room = Room(scope.testScheduler, speakers.toList(), jumps, micDiesAtMs, muteMs, unmuteMs, channelMs, stereo = pairs)
        val journal = Journal()
        val memory = Memory()
        val log = ArrayList<String>()
        val calibrator = UltrasoundCalibrator(
            mixer = room.mixer,
            openCapture = { room.open() },
            control = room,
            readLatencies = { room.latencies() },
            journal = journal,
            memory = memory,
            publishOsBoost = { targets, leaseMs -> room.boost(targets, leaseMs) },
            raiseVolumes = raiseVolumes,
            setChannel = if (pairs) room::setChannel else null,
            clock = { scope.testScheduler.currentTime },
            runLog = { log += it },
            seed = 42,
        )
        val clients = speakers.map {
            CalClient(
                it.id,
                if (it.initialChannel == "stereo") it.id else it.name,
                latencyMs = it.initialLatencyMs,
                volumePercent = 100,
                muted = it.initiallyMuted,
                outputVolume = it.reportsVolume,
            )
        }
        suspend fun run() = calibrator.calibrate(clients)

        fun verdict(id: String) = calibrator.verdicts[id]

        /** The ids in the order they were unmuted. */
        fun unmutes() = room.volumeCalls.filterNot { it.second }.map { it.first }

        fun assertRoomAsBefore(vararg corrected: String) {
            assertTrue("the capture was not closed", room.closed)
            assertNull("the journal was not cleared", journal.stored)
            assertTrue("the volume lease lapsed during the run at ${room.lapses} ms", room.lapses.isEmpty())
            for (speaker in room.speakers) {
                assertEquals("${speaker.id} muted", speaker.initiallyMuted, speaker.muted)
                assertFalse("${speaker.id} volume still raised", speaker.raised)
                if (speaker.id !in corrected) assertEquals("${speaker.id} latency", speaker.initialLatencyMs, speaker.latencyMs)
                assertEquals("${speaker.id} channel tag", speaker.initialChannel, speaker.tag)
            }
        }
    }

    private fun scene(vararg speakers: Speaker, test: suspend Scene.(TestScope) -> Unit) = runTest(timeout = 5.minutes) {
        Scene(this, *speakers).test(this)
    }

    private val box = Speaker("box", lagMs = 1200.0)

    /** A record as a run leaves it, made at time 0 with no drift known yet. */
    private fun record(latencyMs: Int, tier: ProbeSignal.Tier, levelDbfs: Int, offsetMs: Double) = SpeakerRecord(latencyMs, tier, levelDbfs, offsetMs, 0, offsetMs, 0, null)

    @Test
    fun `a target in place is left, a late one gets its latency, and one speaker plays at a time`() = scene(box, Speaker("near", lagMs = 1205.0), Speaker("late", lagMs = 1260.0)) {
        assertEquals(Outcome.CALIBRATED, run())

        assertEquals(5.0, (verdict("near") as Verdict.Aligned).offsetMs, 1.0)
        val late = verdict("late") as Verdict.Corrected
        assertEquals(60.0, late.latencyMs.toDouble(), 1.0)
        assertEquals(0.0, late.residualMs, 1.5)
        assertEquals(late.latencyMs, room.speaker("late").latencyMs)
        assertEquals(listOf("late" to late.latencyMs), room.latencyCalls)
        assertTrue(calibrator.state.value is SyncCalibrator.State.Done)
        assertRoomAsBefore("late")
        assertEquals(1, journal.saved)

        // Round: box (as found), near, late, each target once more, box. Verify: box (still
        // on), late, box. Then all.
        assertEquals(listOf("near", "late", "near", "late", "box", "late", "box", "near", "late"), unmutes())
        val on = room.speakers.map { it.id }.toMutableSet()
        var most = 0
        for ((index, call) in room.volumeCalls.withIndex()) {
            if (call.second) on -= call.first else on += call.first
            if (index >= 2 && index < room.volumeCalls.size - 2) most = maxOf(most, on.size)
        }
        assertEquals("speakers unmuted at once during the turns", 1, most)
        // All new: first contact on the last tier at its loudest, and every speaker is
        // remembered with it, where it arrived and the latency it keeps.
        val listening = log.filter { "listening for" in it }
        assertTrue(listening.toString(), listening.all { it.endsWith("TSIP at -6 dBFS") })
        assertEquals(setOf("box", "near", "late"), memory.known.keys)
        assertEquals(setOf(ProbeSignal.Tier.TSIP), memory.known.values.map { it.tier }.toSet())
        assertEquals(0, memory.known.getValue("near").latencyMs)
        assertEquals(5.0, memory.known.getValue("near").offsetMs, 1.0)
        assertEquals(late.latencyMs, memory.known.getValue("late").latencyMs)
    }

    @Test
    fun `the slowest mutes of the rig neither lend a speaker the last one's probes nor step its ladder`() = runTest(timeout = 5.minutes) {
        // b and c are 30 ms apart: what b still plays after its mute lies where c is looked for.
        // The short probes of the first contact follow each other fast enough for two to fall
        // into one unmute.
        val scene = Scene(
            this,
            box,
            Speaker("a", lagMs = 1260.0),
            Speaker("b", lagMs = 1140.0),
            Speaker("c", lagMs = 1170.0),
            muteMs = 390,
            unmuteMs = 1_450,
        )
        assertEquals(Outcome.CALIBRATED, scene.run())

        val written = listOf("a", "b", "c").map { (scene.verdict(it) as Verdict.Corrected).latencyMs }
        assertEquals(listOf(60, -60, -30), written)
        assertFalse(scene.log.any { "not found, trying" in it })
    }

    @Test
    fun `a known speaker is checked with two probes at its tier and left as it is`() = scene(box, Speaker("neo", lagMs = 1203.0, cutoffHz = 17_300)) {
        memory.known["box"] = record(0, ProbeSignal.Tier.TSIP, -6, 0.0)
        memory.known["neo"] = record(0, ProbeSignal.Tier.AIR, -12, 1.0)
        assertEquals(Outcome.CALIBRATED, run())

        val neo = verdict("neo") as Verdict.Aligned
        assertTrue(neo.toString(), neo.checked && !neo.held)
        assertEquals(3.0, neo.offsetMs, 1.0)
        // One turn, on its tier, and no second look.
        assertEquals(log.toString(), 1, log.count { "neo: listening" in it })
        assertEquals(1, log.count { "neo: listening for AIR at -12 dBFS" in it })
        assertTrue(room.latencyCalls.isEmpty())
        assertTrue((calibrator.state.value as SyncCalibrator.State.Done).summary.startsWith("neo: checked, aligned ("))
        assertEquals(3.0, memory.known.getValue("neo").offsetMs, 1.0)
    }

    @Test
    fun `a known speaker not heard where its record puts it gets a full turn down the ladder from its tier`() = scene(box, Speaker("neo", lagMs = 1230.0, cutoffHz = 17_300)) {
        memory.known["box"] = record(0, ProbeSignal.Tier.TSIP, -6, 0.0)
        memory.known["neo"] = record(0, ProbeSignal.Tier.SILENT, -12, 0.0)
        assertEquals(Outcome.CALIBRATED, run())

        assertEquals(30.0, (verdict("neo") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertTrue(log.any { it.endsWith("neo: not where its record puts it, so a full turn") })
        // The ladder went through the louder level of its tier before it changed tier.
        assertTrue(log.any { it.endsWith("neo: not found, trying SILENT at -6 dBFS") })
        assertEquals(ProbeSignal.Tier.AIR, memory.known.getValue("neo").tier)
        assertRoomAsBefore("neo")
    }

    @Test
    fun `a known speaker is left alone up to 18 ms, and one whose latency was changed since is new`() = scene(
        box,
        Speaker("edge", lagMs = 1215.0),
        Speaker("far", lagMs = 1220.0),
        Speaker("hand", lagMs = 1215.0),
    ) {
        memory.known["box"] = record(0, ProbeSignal.Tier.TSIP, -6, 0.0)
        memory.known["edge"] = record(0, ProbeSignal.Tier.TSIP, -6, 13.0)
        memory.known["far"] = record(0, ProbeSignal.Tier.TSIP, -6, 13.0)
        memory.known["hand"] = record(5, ProbeSignal.Tier.TSIP, -6, 0.0) // aligned at 5 ms, and somebody has set 0 since
        assertEquals(Outcome.CALIBRATED, run())

        val edge = verdict("edge") as Verdict.Aligned
        assertTrue(edge.toString(), edge.held && edge.checked)
        assertEquals(15.0, edge.offsetMs, 1.0)
        assertEquals(20.0, (verdict("far") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertEquals(15.0, (verdict("hand") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        // Only the new speaker gets a second look; the known one beyond 18 ms is written and verified.
        assertTrue(log.any { "hand: " in it && "second look" in it })
        assertFalse(log.any { "far: " in it && "second look" in it })
        assertEquals(setOf("far", "hand"), room.latencyCalls.map { it.first }.toSet())
        assertEquals(
            mapOf("box" to 0, "edge" to 0, "far" to room.speaker("far").latencyMs, "hand" to room.speaker("hand").latencyMs),
            memory.known.mapValues { it.value.latencyMs },
        )
        assertRoomAsBefore("far", "hand")
    }

    @Test
    fun `without the reference's record every speaker is new`() = scene(box, Speaker("near", lagMs = 1205.0)) {
        memory.known["near"] = record(0, ProbeSignal.Tier.TSIP, -6, 5.0)
        assertEquals(Outcome.CALIBRATED, run())

        assertFalse((verdict("near") as Verdict.Aligned).checked)
        assertTrue(log.any { "near: " in it && "second look" in it })
    }

    @Test
    fun `new speakers are measured from latency 0, and one that gets none goes back to its own`() = scene(
        box,
        Speaker("near", lagMs = 1205.0, initialLatencyMs = 30),
        Speaker("late", lagMs = 1260.0, initialLatencyMs = 40),
        Speaker("gone", lagMs = 1250.0, gain = 0f, initialLatencyMs = 25),
    ) {
        assertEquals(Outcome.PARTLY, run())

        assertEquals(listOf("near" to 0, "late" to 0, "gone" to 0), room.latencyCalls.take(3))
        assertEquals(5.0, (verdict("near") as Verdict.Aligned).offsetMs, 1.0)
        assertEquals(0, room.speaker("near").latencyMs)
        assertEquals(60.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertEquals(Verdict.NotFound, verdict("gone"))
        assertEquals(25, room.speaker("gone").latencyMs)
        val summary = (calibrator.state.value as SyncCalibrator.State.Partly).summary
        assertTrue(summary, "near: aligned (" in summary && "at latency 0, was 30 ms" in summary)
        assertTrue(summary, "late: latency 40 -> " in summary)
        assertEquals(
            mapOf("box" to 0, "near" to 0, "late" to room.speaker("late").latencyMs),
            memory.known.mapValues { it.value.latencyMs },
        )
        assertRoomAsBefore("near", "late")
    }

    @Test
    fun `a known speaker whose arrival moves from run to run is reported drifting`() = runTest(timeout = 10.minutes) {
        val near = Speaker("near", lagMs = 1205.0)
        val scene = Scene(this, box, near)
        assertEquals(Outcome.CALIBRATED, scene.run())
        assertTrue(scene.calibrator.drifts.isEmpty())

        near.lagMs += 6.0
        delay(180_000)
        assertEquals(Outcome.CALIBRATED, scene.run())

        val verdict = scene.verdict("near") as Verdict.Aligned
        assertTrue(verdict.toString(), verdict.checked)
        // 6 ms later, measured about three and a half minutes apart.
        val drift = scene.calibrator.drifts.getValue("near")
        assertTrue(drift.toString(), drift in 1.0..2.5)
        val summary = (scene.calibrator.state.value as SyncCalibrator.State.Done).summary
        assertTrue(summary, "near: checked, aligned (" in summary && ", drifting, about " in summary && "later and later" in summary)
        assertTrue(scene.room.latencyCalls.isEmpty())
    }

    @Test
    fun `a speaker that jumps by itself more than its round showed is put back after its verify, and the run is partly done`() = scene(
        box,
        // 3 s at each place, up to 38 ms apart: its round sees 24 ms of it, the verify more.
        Speaker("htc", lagMs = 1300.0, wanderMs = listOf(0.0, 18.0, -15.0, 9.0, -20.0)),
        Speaker("late", lagMs = 1160.0),
    ) {
        assertEquals(Outcome.PARTLY, run())

        val htc = verdict("htc") as Verdict.Failed
        assertTrue(htc.toString(), htc.unsteady)
        assertEquals(-40.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertNull(memory.known["htc"])
        val partly = (calibrator.state.value as SyncCalibrator.State.Partly).summary
        assertTrue(partly, "htc: it moves by itself" in partly && "its latency is 0 ms as before" in partly)
        assertTrue(partly, "late: latency 0 -> " in partly)
        assertRoomAsBefore("late")
    }

    @Test
    fun `a speaker that moves from probe to probe is unstable, not missing`() = scene(
        box,
        // The HTC over Bluetooth (rig, 2026-12-09): every probe accepted, 9 ms from one to the
        // next, never three within 3 ms.
        Speaker(
            "htc",
            lagMs = 1300.0,
            wanderMs = listOf(0.0, 9.0, -8.0, 14.0, -12.0, 5.0, -17.0, 11.0, -4.0, 16.0, -10.0, 7.0, -14.0),
            wanderBlockMs = 700,
        ),
        Speaker("late", lagMs = 1160.0),
    ) {
        assertEquals(Outcome.PARTLY, run())

        assertTrue(verdict("htc").toString(), verdict("htc") is Verdict.Unstable)
        assertNull(memory.known["htc"])
        assertTrue(room.latencyCalls.none { it.first == "htc" })
        assertEquals(-40.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertRoomAsBefore("late")
    }

    @Test
    fun `a speaker the first contact does not hear is not found after one step, and the others are still done`() = scene(box, Speaker("mute", lagMs = 1250.0, gain = 0f), Speaker("late", lagMs = 1250.0)) {
        assertEquals(Outcome.PARTLY, run())

        assertEquals(Verdict.NotFound, verdict("mute"))
        assertTrue(verdict("late") is Verdict.Corrected)
        assertTrue(room.latencyCalls.none { it.first == "mute" })
        val steps = log.filter { "mute: " in it && ("listening" in it || "trying" in it || "asking" in it) }
        assertEquals(steps.toString(), listOf("mute: listening for TSIP at -6 dBFS"), steps.map { it.substring(it.indexOf("mute: ")) })
        assertNull(memory.known["mute"])
        assertRoomAsBefore("late")
    }

    @Test
    fun `a reference the first contact does not hear ends the run with nothing written`() = scene(Speaker("box", lagMs = 1200.0, gain = 0f), Speaker("late", lagMs = 1260.0)) { scope ->
        assertEquals(Outcome.FAILED, run())

        val reason = (calibrator.state.value as SyncCalibrator.State.Failed).reason
        assertTrue(reason, reason.startsWith("no probe of box, the reference, was found") && reason.endsWith("nothing written"))
        assertTrue(calibrator.verdicts.isEmpty())
        assertTrue(room.latencyCalls.isEmpty())
        assertTrue(memory.known.isEmpty())
        assertRoomAsBefore()
        assertNull(scope.mixerPlaysAfter(room))
    }

    @Test
    fun `a latency the server does not keep is reported and nothing else is lost`() = scene(box, Speaker("gone", lagMs = 1260.0, holdsWrites = false), Speaker("late", lagMs = 1250.0)) {
        assertEquals(Outcome.FAILED, run())

        assertTrue((verdict("gone") as Verdict.Failed).reason, "did not hold" in (verdict("gone") as Verdict.Failed).reason)
        assertEquals(50.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertNull(memory.known["gone"])
        assertRoomAsBefore("late")
    }

    @Test
    fun `a correction the speaker does not follow fails its verify and is put back`() = scene(box, Speaker("deaf", lagMs = 1300.0, followsLatency = false)) {
        assertEquals(Outcome.FAILED, run())

        val reason = (verdict("deaf") as Verdict.Failed).reason
        assertTrue(reason, "did not find it where its new latency puts it" in reason && "0 ms as before" in reason)
        assertEquals(listOf(100, 0), room.latencyCalls.map { it.second })
        assertRoomAsBefore()
    }

    @Test
    fun `a timeline that moves during the round is seen at the reference and the round repeated`() = runTest(timeout = 5.minutes) {
        // 40 ms more for everybody from 9 s on: in the middle of the first round.
        val scene = Scene(this, box, Speaker("late", lagMs = 1260.0), jumps = mapOf(9_000 to 40))
        assertEquals(Outcome.CALIBRATED, scene.run())

        assertEquals(1, scene.log.count { "the stream's timeline moved" in it })
        assertEquals(60.0, (scene.verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        scene.assertRoomAsBefore("late")
    }

    @Test
    fun `a timeline that moves in both rounds fails the run with nothing written`() = runTest(timeout = 5.minutes) {
        // Once in each round.
        val scene = Scene(this, box, Speaker("late", lagMs = 1260.0), jumps = mapOf(9_000 to 40, 22_000 to 40))
        assertEquals(Outcome.FAILED, scene.run())

        val failed = scene.calibrator.state.value as SyncCalibrator.State.Failed
        assertTrue(failed.reason, "timeline moved in both rounds" in failed.reason)
        assertTrue(scene.room.latencyCalls.isEmpty())
        scene.assertRoomAsBefore()
    }

    @Test
    fun `a run that is stopped in a turn leaves latencies, mutes and volumes as before`() = scene(
        box,
        Speaker("near", lagMs = 1205.0),
        Speaker("late", lagMs = 1260.0, boostedGain = 0.05f),
    ) { scope ->
        val job = scope.launch { run() }
        scope.advanceTimeBy(9_000)
        assertTrue("the run must be in a target's turn", room.speaker("box").muted)
        assertTrue("the volumes must be raised", room.speaker("late").raised)
        job.cancelAndJoin()

        val failed = calibrator.state.value as SyncCalibrator.State.Failed
        assertTrue(failed.reason, failed.reason.startsWith("stopped"))
        assertRoomAsBefore()
    }

    @Test
    fun `a microphone that stops ends the run with the room as before`() = runTest(timeout = 5.minutes) {
        val scene = Scene(this, box, Speaker("late", lagMs = 1260.0), micDiesAtMs = 8_000)
        assertEquals(Outcome.FAILED, scene.run())

        assertTrue(scene.room.latencyCalls.isEmpty())
        scene.assertRoomAsBefore()
    }

    @Test
    fun `nothing is touched when the journal cannot be written, or the reference is muted`() = runTest {
        val unsaved = Room(testScheduler, listOf(box, Speaker("late", lagMs = 1260.0)))
        val clients = unsaved.speakers.map { CalClient(it.id, it.id, 0, 100, muted = false) }
        val calibrator = UltrasoundCalibrator(unsaved.mixer, { unsaved.open() }, unsaved, journal = Journal(saves = false))
        assertEquals(Outcome.FAILED, calibrator.calibrate(clients))
        assertFalse(unsaved.opened)
        assertTrue(unsaved.volumeCalls.isEmpty())

        val muted = Scene(this, Speaker("box", lagMs = 1200.0, initiallyMuted = true), Speaker("late", lagMs = 1260.0))
        assertEquals(Outcome.FAILED, muted.run())
        assertFalse(muted.room.opened)
        assertTrue(muted.room.volumeCalls.isEmpty())
    }

    @Test
    fun `a muted target stays muted and is not measured`() = scene(box, Speaker("off", lagMs = 1400.0, initiallyMuted = true), Speaker("late", lagMs = 1260.0)) {
        assertEquals(Outcome.CALIBRATED, run())

        assertNull(verdict("off"))
        assertTrue(room.volumeCalls.none { it.first == "off" })
        assertTrue((calibrator.state.value as SyncCalibrator.State.Done).summary.endsWith("skipped (muted): off"))
        assertRoomAsBefore("late")
    }

    @Test
    fun `a target whose phone says its volume is 0 gets no turn, keeps its latency and its record, and the run is partly done`() = scene(
        box,
        // It plays all the same: its user may turn it up while the run goes on.
        Speaker("zero", lagMs = 1400.0, initialLatencyMs = 40, reportsVolume = 0),
        Speaker("late", lagMs = 1260.0),
    ) {
        val tier = ProbeSignal.Tier.entries.last()
        val kept = record(40, tier, tier.maxLevelDbfs, 3.0)
        memory.known["zero"] = kept

        assertEquals(Outcome.PARTLY, run())

        assertEquals(Verdict.VolumeZero, verdict("zero"))
        assertTrue(verdict("late") is Verdict.Corrected)
        // Muted with the others for the run and unmuted with them at its end, no turn between.
        assertEquals(listOf(true, false), room.volumeCalls.filter { it.first == "zero" }.map { it.second })
        assertTrue("its mute must be in the journal", "zero" in journal.last!!)
        assertTrue(room.latencyCalls.none { it.first == "zero" })
        assertTrue(room.boosts.none { "zero" in it })
        assertEquals(kept, memory.known["zero"])
        val summary = (calibrator.state.value as SyncCalibrator.State.Partly).summary
        assertTrue(summary, summary.endsWith("zero: skipped: its media volume is 0"))
        assertRoomAsBefore("late")
    }

    @Test
    fun `nothing is touched when every target, or the reference, says its volume is 0`() = runTest {
        val targets = Scene(this, box, Speaker("zero", lagMs = 1260.0, reportsVolume = 0), Speaker("off", lagMs = 1300.0, initiallyMuted = true))
        assertEquals(Outcome.FAILED, targets.run())
        assertFalse(targets.room.opened)
        assertTrue(targets.room.volumeCalls.isEmpty())
        assertNull(targets.journal.last)
        val noTarget = (targets.calibrator.state.value as SyncCalibrator.State.Failed).reason
        assertTrue(noTarget, "the media volume of zero is 0" in noTarget && noTarget.endsWith("skipped (muted): off"))

        val reference = Scene(this, Speaker("box", lagMs = 1200.0, reportsVolume = 0), Speaker("late", lagMs = 1260.0))
        assertEquals(Outcome.FAILED, reference.run())
        assertFalse(reference.room.opened)
        assertTrue(reference.room.volumeCalls.isEmpty())
        val noReference = (reference.calibrator.state.value as SyncCalibrator.State.Failed).reason
        assertTrue(noReference, "the media volume of box, the reference speaker, is 0" in noReference)
    }

    @Test
    fun `a speaker that moved between its two looks of one round gets the middle of them, and the summary says so`() = scene(
        box,
        // Still inside a turn, 10 ms elsewhere at the end of the round.
        Speaker("guer", lagMs = 1250.0, wanderMs = listOf(0.0, 10.0), wanderBlockMs = DRIFT_BLOCK_MS),
        Speaker("late", lagMs = 1260.0),
    ) {
        assertEquals(Outcome.CALIBRATED, run())

        val guer = verdict("guer") as Verdict.Corrected
        assertEquals(55.0, guer.latencyMs.toDouble(), 1.0)
        assertEquals(10.0, guer.swingMs!!, 1.0)
        assertTrue(guer.toString(), abs(guer.residualMs) <= UltrasoundCalibrator.TOLERANCE_MS)
        assertEquals(guer.latencyMs, room.speaker("guer").latencyMs)
        // A check of two probes cannot tell its middle: no record, the next run measures it in full.
        assertNull(memory.known["guer"])
        val done = (calibrator.state.value as SyncCalibrator.State.Done).summary
        assertTrue(done, "guer: latency 0 -> ${guer.latencyMs} ms" in done && "it moves by itself, " in done)
        assertEquals(60.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertNull((verdict("late") as Verdict.Corrected).swingMs)
        assertRoomAsBefore("guer", "late")
    }

    @Test
    fun `a speaker that swings smoothly by itself is set to the middle of its swing`() = scene(
        box,
        // Guer on the OPPO (rig, 2026-12-15): about 16 ms peak to peak, one cycle in 13 s.
        Speaker("guer", lagMs = 1250.0, wanderMs = GUER_SWING, wanderBlockMs = 650),
    ) {
        assertEquals(Outcome.CALIBRATED, run())

        val guer = verdict("guer") as Verdict.Corrected
        assertEquals(50.0, guer.latencyMs.toDouble(), 5.0)
        assertTrue(guer.toString(), guer.swingMs!! > UltrasoundCalibrator.UNSTABLE_SPREAD_MS)
        assertTrue(guer.toString(), abs(guer.residualMs) <= UltrasoundCalibrator.TOLERANCE_MS)
        assertNull(memory.known["guer"])
        assertRoomAsBefore("guer")
    }

    @Test
    fun `a speaker that moves more than the swing a latency can hold is unstable and not written`() = scene(
        box,
        Speaker("guer", lagMs = 1250.0, wanderMs = listOf(0.0, 30.0), wanderBlockMs = DRIFT_BLOCK_MS),
        Speaker("late", lagMs = 1260.0),
    ) {
        assertEquals(Outcome.PARTLY, run())

        val guer = verdict("guer") as Verdict.Unstable
        assertTrue(guer.toString(), guer.betweenLooks)
        assertEquals(30.0, guer.spreadMs, 1.5)
        assertTrue(room.latencyCalls.none { it.first == "guer" })
        assertNull(memory.known["guer"])
        val partly = (calibrator.state.value as SyncCalibrator.State.Partly).summary
        assertTrue(partly, "guer: unstable, it moves by itself" in partly)
        assertEquals(60.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertRoomAsBefore("late")
    }

    @Test
    fun `every phone's volume is raised once for the whole run, and lowered before the unmutes`() = scene(
        box,
        Speaker("quiet", lagMs = 1240.0, gain = 0f, boostedGain = 0.05f),
        Speaker("zero", lagMs = 1260.0, gain = 0f),
        Speaker("${SyncCalibrator.WEB_CLIENT_PREFIX}page", lagMs = 1205.0),
    ) {
        assertEquals(Outcome.PARTLY, run())

        assertEquals(40.0, (verdict("quiet") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertEquals(Verdict.NotFound, verdict("zero"))
        // One lease for every phone at the ceiling, renewed while the run lasts and ended once.
        // A browser is not asked.
        val lease = mapOf("box" to 50, "quiet" to 50, "zero" to 50)
        assertEquals(room.boosts.toString(), lease, room.boosts.first())
        assertTrue(room.boosts.toString(), room.boosts.dropLast(1).all { it == lease })
        assertEquals(room.boosts.toString(), emptyMap<String, Int>(), room.boosts.last())
        assertTrue(room.order.toString(), room.order.indexOf("lease end") < room.order.indexOfLast { it.endsWith(" unmute") })
        assertTrue(room.order.toString(), room.order.indexOf("lease end") > room.order.indexOfLast { it.endsWith(" mute") })
        assertRoomAsBefore("quiet")
    }

    @Test
    fun `with the raise switched off no phone is asked for its volume`() = runTest(timeout = 5.minutes) {
        val scene = Scene(
            this,
            box,
            Speaker("quiet", lagMs = 1240.0, gain = 0f, boostedGain = 0.05f),
            Speaker("late", lagMs = 1260.0),
            raiseVolumes = false,
        )
        assertEquals(Outcome.PARTLY, scene.run())

        assertTrue(scene.room.boosts.isEmpty())
        assertEquals(Verdict.NotFound, scene.verdict("quiet"))
        scene.assertRoomAsBefore("late")
    }

    @Test
    fun `a target found in its turn and not heard at its second look is lost, and nothing is written`() = scene(
        box,
        // 200 ms elsewhere at the end of the round: far outside where its second look listens.
        Speaker("gone", lagMs = 1250.0, wanderMs = listOf(0.0, 200.0), wanderBlockMs = DRIFT_BLOCK_MS),
        Speaker("late", lagMs = 1260.0),
    ) {
        assertEquals(Outcome.PARTLY, run())

        assertEquals(Verdict.Lost, verdict("gone"))
        assertTrue(room.latencyCalls.none { it.first == "gone" })
        assertNull(memory.known["gone"])
        assertEquals(60.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertRoomAsBefore("late")
    }

    @Test
    fun `a new reference set to 0 goes back to its own latency when no target is aligned against it`() = scene(
        Speaker("box", lagMs = 1200.0, initialLatencyMs = 20),
        Speaker("mute", lagMs = 1250.0, gain = 0f),
    ) {
        assertEquals(Outcome.FAILED, run())

        assertEquals(Verdict.NotFound, verdict("mute"))
        assertEquals(listOf("box" to 0, "box" to 20), room.latencyCalls)
        assertTrue(memory.known.toString(), memory.known.isEmpty())
        assertRoomAsBefore()
    }

    @Test
    fun `a new speaker whose write to 0 does not hold is measured where it is, and keeps its latency`() = scene(
        box,
        Speaker("stuck", lagMs = 1205.0, holdsWrites = false, initialLatencyMs = 30),
    ) {
        assertEquals(Outcome.FAILED, run())

        assertTrue(log.any { "read-back FAILED" in it })
        val reason = (verdict("stuck") as Verdict.Failed).reason
        assertTrue(reason, "did not hold" in reason && "30 ms as before" in reason)
        assertNull(memory.known["stuck"])
        assertRoomAsBefore()
    }

    /** A scene with the app's channel control, where [following] were seen to follow their
     *  tags by an earlier run. */
    private fun pairScene(vararg speakers: Speaker, following: Set<String> = emptySet(), test: suspend Scene.(TestScope) -> Unit) = runTest(timeout = 5.minutes) {
        Scene(this, *speakers, pairs = true).apply { memory.following += following }.test(this)
    }

    /** Every set of speakers unmuted at the start of a turn (after an unmute), up to the
     *  lease's end: the run's own unmute of everybody follows it. */
    private fun Scene.together(): Set<Set<String>> {
        val on = room.speakers.filterNot { it.initiallyMuted }.map { it.id }.toMutableSet()
        val sets = HashSet<Set<String>>()
        for (entry in room.order.takeWhile { it != "lease end" }) {
            val (id, what) = entry.split(" ").let { it[0] to it.getOrElse(1) { "" } }
            when (what) {
                "mute" -> on -= id
                "unmute" -> {
                    on += id
                    sets += on.toSet()
                }
            }
        }
        return sets
    }

    @Test
    fun `two new targets that follow their tags share their turns, each on its half, and get their tags back`() = pairScene(
        box,
        Speaker("near", lagMs = 1205.0),
        Speaker("late", lagMs = 1260.0),
        following = setOf("near", "late"),
    ) {
        assertEquals(Outcome.CALIBRATED, run())

        assertEquals(5.0, (verdict("near") as Verdict.Aligned).offsetMs, 1.0)
        val late = verdict("late") as Verdict.Corrected
        assertEquals(60.0, late.latencyMs.toDouble(), 1.0)
        assertEquals(0.0, late.residualMs, 1.5)
        assertRoomAsBefore("late")
        // Left and right for the run, journaled first, put back after the last unmute.
        assertEquals(listOf("near" to "left", "late" to "right", "near" to "stereo", "late" to "stereo"), room.channelCalls)
        assertTrue(room.order.indexOf("near stereo") > room.order.indexOfLast { it.endsWith(" unmute") })
        assertEquals("stereo", journal.last!!.getValue("near").channel)
        assertNull(journal.last!!.getValue("box").channel)
        // The pair plays together, never with the reference; one speaker or the pair at a time.
        val sets = together()
        assertTrue(sets.toString(), setOf("near", "late") in sets)
        assertTrue(sets.toString(), sets.all { it.size == 1 || it == setOf("near", "late") })
        assertTrue(log.any { "near (lower half) and late (upper half): listening for the halves of TSIP" in it })
        assertTrue(log.any { it.contains("near: ") && "in its pair (lower half), level " in it })
        assertTrue(log.any { it.contains("late: ") && "in its pair (upper half), level " in it })
    }

    @Test
    fun `a pair measures each speaker where its turn alone does`() = runTest(timeout = 10.minutes) {
        fun room() = arrayOf(Speaker("box", lagMs = 1200.0), Speaker("near", lagMs = 1207.5), Speaker("late", lagMs = 1243.0))
        val alone = Scene(this, *room())
        alone.run()
        val paired = Scene(this, *room(), pairs = true).apply { memory.following += setOf("near", "late") }
        paired.run()

        assertTrue(paired.log.any { "(lower half) and late (upper half)" in it })
        assertEquals(
            (alone.verdict("near") as Verdict.Aligned).offsetMs,
            (paired.verdict("near") as Verdict.Aligned).offsetMs,
            0.5,
        )
        assertEquals(
            (alone.verdict("late") as Verdict.Corrected).latencyMs.toDouble(),
            (paired.verdict("late") as Verdict.Corrected).latencyMs.toDouble(),
            1.0,
        )
    }

    @Test
    fun `a new speaker's second look shows whether it follows its tag, and only one that does is paired later`() = pairScene(
        box,
        Speaker("near", lagMs = 1205.0),
        Speaker("deaf", lagMs = 1180.0, gain = 0.2f, followsChannel = false),
        Speaker("late", lagMs = 1260.0),
    ) {
        assertEquals(Outcome.CALIBRATED, run())

        // Alone all through; each tagged to the left and tried in its second look.
        assertTrue(log.none { "(upper half)" in it })
        assertEquals(setOf("near", "late"), memory.following)
        assertTrue(log.filter { "deaf" in it && "both" in it }.toString(), log.any { "deaf plays both channels" in it })
        assertEquals(5.0, (verdict("near") as Verdict.Aligned).offsetMs, 1.0)
        assertEquals(-20.0, (verdict("deaf") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertEquals(60.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertRoomAsBefore("deaf", "late")

        // The next run pairs the two that follow their tags; the one that does not stays alone.
        room.order.clear()
        assertEquals(Outcome.CALIBRATED, calibrator.calibrate(clients.map { it.copy(latencyMs = room.speaker(it.id).latencyMs) }))
        assertTrue(log.any { "near (lower half) and late (upper half): listening" in it })
        assertTrue(together().toString(), together().none { "deaf" in it && it.size > 1 })
        assertRoomAsBefore("deaf", "late")
    }

    @Test
    fun `a side not settled in its pair gets the turn it would have had alone`() = pairScene(
        box,
        Speaker("mute", lagMs = 1250.0, gain = 0f),
        Speaker("late", lagMs = 1250.0),
        following = setOf("mute", "late"),
    ) {
        assertEquals(Outcome.PARTLY, run())

        assertTrue(log.any { it.endsWith("mute: not settled in its pair, so a turn alone") })
        assertEquals(Verdict.NotFound, verdict("mute"))
        assertEquals(50.0, (verdict("late") as Verdict.Corrected).latencyMs.toDouble(), 1.0)
        assertRoomAsBefore("late")
    }

    @Test
    fun `a browser pairs as a phone does, a speaker on another tier and an odd one out keep their turns alone`() = pairScene(
        box,
        Speaker("qcweb-a", lagMs = 1205.0),
        Speaker("qcweb-b", lagMs = 1215.0),
        Speaker("neo", lagMs = 1203.0, cutoffHz = 17_300),
        Speaker("near", lagMs = 1208.0),
        following = setOf("qcweb-a", "qcweb-b", "neo", "near"),
    ) {
        memory.known["box"] = record(0, ProbeSignal.Tier.TSIP, -6, 0.0)
        memory.known["neo"] = record(0, ProbeSignal.Tier.AIR, -12, 3.0)
        assertEquals(Outcome.CALIBRATED, run())

        assertTrue(log.any { "qcweb-a (lower half) and qcweb-b (upper half): listening" in it })
        assertEquals(setOf("qcweb-a", "qcweb-b"), room.channelCalls.map { it.first }.toSet())
        val sets = together()
        assertTrue(sets.toString(), sets.none { it.size > 1 && ("neo" in it || "near" in it) })
        assertEquals(listOf("stereo", "stereo"), room.channelCalls.takeLast(2).map { it.second })
    }

    @Test
    fun `known speakers that follow their tags are checked together`() = pairScene(
        box,
        Speaker("near", lagMs = 1205.0),
        Speaker("late", lagMs = 1260.0),
        following = setOf("near", "late"),
    ) {
        assertEquals(Outcome.CALIBRATED, run())
        // As the server now has them: late got its latency in the first run.
        assertEquals(Outcome.CALIBRATED, calibrator.calibrate(clients.map { it.copy(latencyMs = room.speaker(it.id).latencyMs) }))

        assertTrue((verdict("near") as Verdict.Aligned).checked)
        assertTrue((verdict("late") as Verdict.Aligned).checked)
        assertTrue(log.count { "near (lower half) and late (upper half): listening" in it } >= 3)
        assertRoomAsBefore("late")
    }

    @Test
    fun `a run stopped in a shared turn puts the tags back with everything else`() = pairScene(
        box,
        Speaker("near", lagMs = 1205.0),
        Speaker("late", lagMs = 1260.0),
        following = setOf("near", "late"),
    ) { scope ->
        val job = scope.launch { run() }
        scope.advanceTimeBy(9_000)
        assertTrue("the run must be in the pair's turn", room.speaker("box").muted && !room.speaker("near").muted)
        job.cancelAndJoin()

        assertTrue((calibrator.state.value as SyncCalibrator.State.Failed).reason.startsWith("stopped"))
        assertEquals(listOf("near" to "stereo", "late" to "stereo"), room.channelCalls.takeLast(2))
        assertRoomAsBefore()
    }

    /** The first probe that enters the stream in the two seconds after the run, or null. */
    private fun TestScope.mixerPlaysAfter(room: Room): ProbeMixer.Probe? {
        while (room.mixer.poll() != null) Unit
        advanceTimeBy(1_000) // the probe that was playing ends
        room.available()
        while (room.mixer.poll() != null) Unit
        advanceTimeBy(2_000)
        room.available()
        return room.mixer.poll()
    }

    private companion object {
        const val RATE = 48_000
        const val STEP = RATE / 50
        const val NOISE_RMS = 0.002

        const val WANDER_BLOCK_MS = 3_000

        /** Longer than the first target's turn, shorter than the way to its second look. */
        const val DRIFT_BLOCK_MS = 11_000

        /** A triangle of ±8 ms in 20 steps: with 650 ms a step, one cycle in 13 s. */
        val GUER_SWING = (0 until 20).map { -8.0 + 1.6 * if (it <= 10) it else 20 - it }

        private val filters = HashMap<Int, DoubleArray>()

        /** A Blackman-windowed sinc: 74 dB down 0.7 kHz above [cutoffHz]. */
        fun lowPass(cutoffHz: Int): DoubleArray = filters.getOrPut(cutoffHz) {
            val n = 383
            val fc = cutoffHz.toDouble() / RATE
            DoubleArray(n) { k ->
                val x = k - n / 2
                val sinc = if (x == 0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
                sinc * (0.42 - 0.5 * cos(2 * PI * k / (n - 1)) + 0.08 * cos(4 * PI * k / (n - 1)))
            }
        }
    }
}
