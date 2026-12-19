package tech.capullo.audio.calibration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import tech.capullo.audio.calibration.SyncCalibrator.CalClient
import tech.capullo.audio.calibration.SyncCalibrator.State
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * The ultrasound run: aligns the speakers of a broadcast by turns. One speaker at a time (two,
 * below) is unmuted and plays probes the detector knows exactly ([ProbeSignal], [ProbeDetector]), mixed
 * into the stream by the server ([ProbeMixer]) while the music goes on. The probes are high
 * sweeps, not all of them inaudible: the last tier (12-16 kHz) is heard by most people.
 * `DESIGN-turn-calibration.md` has the reasons and the rig numbers behind every constant here.
 *
 * **Time.** The mixer says at which frame of the stream a probe starts; the detector says at
 * which sample of the capture it arrives. Their difference, the LAG, is the same for every
 * probe of one speaker as long as the stream runs without a break, whatever the clocks say.
 * A target's offset is the median of its lags minus the median of the reference's, inside one
 * capture. The reference is this device's own speaker, the first of the clients.
 *
 * **A run.** Reference, every target, reference again. If the reference does not come back
 * where it was, the stream's timeline moved (a pause, a restart) and the round is repeated
 * once. Then the offsets beyond [TOLERANCE_MS] are written as latencies, read back, and
 * verified by a second round of turns; a correction that fails its verify is put back. If the
 * reference is not found, nothing is measured and the run ends: there is no other run behind
 * this one.
 *
 * **Per speaker, from what the runs remember ([AlignmentMemory]).** A speaker with a record at
 * the latency it has now is KNOWN: its turn is a check of [KNOWN_COUNT] probes at its
 * remembered tier where its record puts it. Within [HOLD_MS] it is left as it is; beyond, it is
 * written and verified. Not heard there, it gets a full turn. Every other speaker is NEW: its
 * latency goes to 0 before its turn, and its first probe is the last tier at its loudest, the
 * one every speaker of the rig passed. A record is against the reference as it played, so a
 * new reference makes every speaker new. A known speaker whose arrival moves from run to run
 * is reported "drifting, about N ms a minute" ([SpeakerRecord.driftMsPerMin]).
 *
 * **A turn.** The mixer plays probes all the time, about [ProbeSignal.MIN_GAP_MS] to
 * [ProbeSignal.MAX_GAP_MS] apart. What is heard now entered the stream a second or more ago,
 * so a turn counts the probes that ARRIVE while its speaker is the one unmuted, whenever they
 * were written. It walks the ladder from where it starts (two probes not found: the level goes
 * up, then the next tier) and ends when [AGREE_COUNT] arrivals agree within [AGREE_MS].
 *
 * **Where to look.** The lag is not known before the first turn (the server's buffer, the
 * ring before it, the output path), and the room where it could be holds several probes of
 * the same kind. So a turn first adds up, over its probes, how strongly each lag answers; the
 * gaps are random, so only the true lag answers for every probe. Once [LOCK_COUNT] arrivals
 * agree there, the lag is locked: the rest are looked for at that lag alone, and only a turn
 * with a locked lag has found its speaker.
 *
 * **A second look.** At the end of a round every new target that was found is heard again, at
 * its lag, for [KNOWN_COUNT] probes. A speaker whose arrivals spread more than
 * [UNSTABLE_SPREAD_MS] in its turn, or whose two looks lie that far apart, moves by itself
 * (Guer on the OPPO, rig 2026-12-15: a smooth swing of about 16 ms every 13 s). Within
 * [SWING_MS] over the round it gets the middle of its arrivals, and the summary says that it
 * moves by itself; it keeps no record, so every run measures it in full. Beyond that no
 * latency can hold it within [TOLERANCE_MS] and it gets none.
 *
 * **Two speakers in one turn.** With [setChannel], the targets whose turns play the first
 * contact's probe anyway (new ones, and known ones recorded on it) and that a run has seen
 * follow a channel tag ([AlignmentMemory.followsTags]) go in pairs, in the run's order: for the
 * run, the first of a pair plays only the stream's left channel and the second only the right
 * ([setChannel], their `[L]`/`[R]` tag), and their shared turns play the two halves of the
 * probe, one per channel ([ProbeSignal.Half], [ProbeMixer.playPair]), each looked for in its
 * own band. First turns, second looks and verifies are shared this way; the reference and
 * every other turn stay alone. A side not heard in its pair gets the turn it would have had
 * alone.
 *
 * A speaker whose player ignores its tag plays both halves, and its partner may then be taken
 * at its lag; when the two arrive together nothing in the capture tells that apart from two
 * speakers that are in step. So a speaker is paired only once a run has seen it alone play
 * only its channel: a target not seen yet is tagged to the left for the run, and its second
 * look, alone as before, plays the two halves; heard in the left half and not in the right one,
 * it follows its tag and the memory keeps that. Browsers too: the web client takes the tag the
 * server gives its name and applies it to its player. Every tag is put back at the end, after
 * the unmutes, and kept in the [journal].
 *
 * **Volume.** From the start of the run to its end, every phone (not a browser) is asked to
 * raise its media volume to the ceiling the host gives, with one lease; it is given back at
 * the end. The phone decides ([OsVolumeBoost]): one at volume 0 stays there, and one is never
 * made quieter. The host can switch the raise off.
 *
 * **A phone at volume 0.** A target whose phone says that its media volume is 0
 * ([CalClient.outputVolume]) gets no turn: a turn there costs a settle and a question to find
 * nothing. Its latency and what the memory holds about it stay as they are, and the run ends
 * partly done at best (owner's decision, 2026-12-19). It is muted with the others while the run
 * goes on, because its user may turn it up meanwhile. A phone that says nothing (a browser, a
 * build from before the report) gets its turn as before. With the reference at 0 nothing can
 * be measured, and the run does not start.
 *
 * Volume is not balanced here: a probe above 12 kHz says nothing about how loud a speaker is
 * to people.
 */
class UltrasoundCalibrator(
    private val mixer: ProbeMixer,
    /** Opens the microphone for the length of the run, or null if it cannot. */
    private val openCapture: () -> CaptureStream?,
    private val control: CalibrationControl,
    /** The server's latency per client id. Null skips the read-back of every write. */
    private val readLatencies: (suspend () -> Map<String, Int>)? = null,
    /** Holds the latencies and mutes of before the run while it goes on: see
     *  [CalibrationJournal]. A run mutes all speakers but one, all the time. */
    private val journal: CalibrationJournal? = null,
    /** What the runs learned per speaker: see the class comment. */
    private val memory: AlignmentMemory? = null,
    /** Gets each correction that passed its verify. */
    private val history: CalibrationHistory? = null,
    private val runLog: CalibrationLog? = null,
    /**
     * Asks the phones named (client id to percent) to raise their media volume for the lease
     * in ms; an empty map puts it back. See [OsVolumeBoost], which never raises a phone its
     * user has at 0. Null: no volume is raised.
     */
    private val publishOsBoost: (suspend (targets: Map<String, Int>, leaseMs: Long) -> Unit)? = null,
    /** The switch: false leaves every phone's volume as it is. */
    private val raiseVolumes: Boolean = true,
    /** The media volume every phone is asked for during the run, in percent. */
    private val boostCeilingPercent: Int = DEFAULT_BOOST_CEILING_PERCENT,
    /**
     * Sets a speaker to play only the stream's "left" or "right" channel, or "stereo": its
     * name's `[L]`/`[R]`/`[S]` tag, as the app's channel control sets it, sent in order with
     * the run's other writes. Null: no two speakers share a turn.
     */
    private val setChannel: (suspend (clientId: String, channel: String) -> Unit)? = null,
    /** Wall clock ms, for the time of a record and the drift. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Of the gaps between the probes. Logged, so that a run can be replayed. */
    private val seed: Long = System.nanoTime(),
) {

    enum class Outcome {
        /** Every target is aligned or was corrected. */
        CALIBRATED,

        /** At least one target is aligned or was corrected, and the rest were left out with
         *  nothing kept: unstable, not found, lost, one whose phone is at volume 0, or one that
         *  moves by itself and was not where the middle of its round put it at the verify.
         *  [state] names them. */
        PARTLY,

        /** No target is aligned, a latency that was written did not hold, or the reference
         *  was not found. [state] says why. */
        FAILED,
    }

    /** What a run found for one target. */
    sealed class Verdict {
        /**
         * Within [TOLERANCE_MS] of the reference; nothing written. Or [held]: a known speaker
         * beyond it and within [HOLD_MS], left as it is. [checked]: a known speaker, heard
         * with [KNOWN_COUNT] probes where its record put it. [swingMs]: it moves by itself by
         * that much in one round, and [offsetMs] is the middle of it.
         */
        data class Aligned(
            val offsetMs: Double,
            val held: Boolean = false,
            val checked: Boolean = false,
            val swingMs: Double? = null,
        ) : Verdict()

        /** [latencyMs] was written, read back, and verified to [residualMs]. [swingMs]: it
         *  moves by itself by that much in one round, and [latencyMs] is for the middle of it. */
        data class Corrected(val latencyMs: Int, val residualMs: Double, val swingMs: Double? = null) : Verdict()

        /** No latency can hold it: its turn found no lag where its arrivals agree, or they
         *  spread more than [SWING_MS] in the turn or ([betweenLooks]) over the turn and its
         *  second look. Nothing written. */
        data class Unstable(val spreadMs: Double, val betweenLooks: Boolean = false) : Verdict()

        /** No tier gave enough accepted arrivals: the speaker or the microphone passes
         *  nothing above 12 kHz, or it is too quiet or too far. Nothing written. */
        data object NotFound : Verdict()

        /** Found in its turn and not heard again at the end of the round. Nothing written. */
        data object Lost : Verdict()

        /** Its phone says that its media volume is 0: no turn, nothing written, and what the
         *  memory holds about it is kept. The run counts it as left out. */
        data object VolumeZero : Verdict()

        /** A latency was written and did not hold or did not verify; it was put back.
         *  [unsteady]: a speaker that moves by itself, set to the middle of its round, and not
         *  found there at the verify: the speaker failed, not the write, so the run counts it
         *  as left out, not as a failure. */
        data class Failed(val reason: String, val unsteady: Boolean = false) : Verdict()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state = _state.asStateFlow()

    private val _verdicts = LinkedHashMap<String, Verdict>()

    /** The last run's verdict per target id, in the order of the turns. */
    val verdicts: Map<String, Verdict> get() = _verdicts

    private val _drifts = LinkedHashMap<String, Double>()

    /** The targets of the last run that drift, in ms a minute (later positive). */
    val drifts: Map<String, Double> get() = _drifts

    /** Latencies this run wrote and has neither kept nor put back: client id to the value of
     *  before the run. Whatever ends the run puts these back. */
    private val unsettled = LinkedHashMap<String, Int>()

    private data class Program(val tier: ProbeSignal.Tier, val levelDbfs: Int) {
        /** The next step down the ladder, or null after the last. */
        fun next(): Program? = if (levelDbfs < tier.maxLevelDbfs) {
            Program(tier, tier.maxLevelDbfs)
        } else {
            tier.next()?.let { Program(it, it.startLevelDbfs) }
        }
    }

    /**
     * The accepted arrivals of one turn, as lags in samples, and what was playing last.
     * Not [steady]: the arrivals never gave [LOCK_COUNT] that agree, so they say that the
     * speaker is there and moves, and no more. Not [any]: no probe of the turn was accepted.
     * [checked]: a known speaker's check, [KNOWN_COUNT] arrivals that agree. [levelDb]: the
     * median strength of the accepted arrivals against the probe as played, as the
     * microphone heard them (logged, nothing decided on it).
     */
    private class Heard(
        val lags: List<Int>,
        val program: Program,
        val steady: Boolean = true,
        val any: Boolean = true,
        val checked: Boolean = false,
        /** It moves by itself: [center] is the middle of its arrivals, not their median. */
        val swing: Boolean = false,
        val levelDb: Double? = null,
        /** Heard in a shared turn, on this half of the probe. */
        val half: ProbeSignal.Half? = null,
    ) {
        val median: Double get() = median(lags)
        val spread: Int get() = lags.max() - lags.min()

        /** Where it is taken to be. */
        val center: Double get() = if (swing) (lags.max() + lags.min()) / 2.0 else median
    }

    /** One side of a shared turn: who, where its lags are looked for, and how many must agree. */
    private class Spec(val client: CalClient, val lagFrom: Int, val lagUntil: Int, val lock: Int?, val needed: Int)

    private class CaptureEnded : Exception()

    private class Run(
        val capture: CaptureStream,
        /** As the run measures them: a new speaker's latency is 0 once it was written. */
        var clients: List<CalClient>,
        /** The targets whose phones say that their media volume is 0: muted with the others
         *  for the run, and never given a turn. */
        val silent: List<CalClient>,
        /** Client id to its record, for the known speakers. */
        val known: Map<String, SpeakerRecord>,
        /** The targets that share their turns, left first. */
        val pairs: List<Pair<CalClient, CalClient>>,
        /** The targets whose second look shows whether they follow their tag. */
        val trials: Set<String>,
    ) {
        val rate = capture.sampleRate
        val detector = ProbeDetector(rate)
        val probes = ArrayList<ProbeMixer.Probe>()
        val muted = (clients + silent).associate { it.id to false }.toMutableMap()

        /** The latency of each client before the run. */
        val before = (clients + silent).associate { it.id to it.latencyMs }

        /** Each paired target's half of the probe and its partner. */
        val halves = pairs.flatMap { (l, r) -> listOf(l.id to ProbeSignal.Half.LOW, r.id to ProbeSignal.Half.HIGH) }.toMap()
        private val partners = pairs.flatMap { (l, r) -> listOf(l.id to r.id, r.id to l.id) }.toMap()

        /** The channel tags this run wrote, client id to the channel of before, and the
         *  capture index from which they are heard. */
        val retagged = LinkedHashMap<String, String>()
        var tagsHeardFrom = 0

        /** The id of [id]'s partner for a shared turn, or null. */
        fun partnerOf(id: String) = partners[id]

        /** The new speakers whose latency was written to 0, and the capture index from which
         *  that is heard. */
        var zeroed = emptySet<String>()
        var zeroHeardFrom = 0

        /** The phones asked to raise their volume, the capture index of the last lease, and
         *  from where the louder volume is heard. */
        var raised = emptyMap<String, Int>()
        var leasedAt = 0
        var raisedFrom = 0

        /** Capture index of stream frame 0, as the clocks have it; exact enough to say where
         *  a lag can be, and the same for every probe, which is all a lag needs. */
        var anchor = 0L

        fun ms(ms: Int) = ms * rate / 1000

        fun ms(ms: Double) = (ms * rate / 1000).roundToInt()

        fun toMs(samples: Double) = samples * 1000 / rate

        /** Capture index at which [probe] would arrive with a lag of 0. */
        fun zero(probe: ProbeMixer.Probe) = (anchor + probe.startFrame).toInt()

        fun probe(seq: Int) = probes[seq - probes[0].seq]
    }

    /** What one turn knows about the probes of one generation, looked for in [half] of their
     *  band (null: all of it). */
    private class Evidence(val generation: Int, val program: Program, var lock: Int?, val half: ProbeSignal.Half? = null) {
        /** Probe seq to the strength of its accepted arrival, in dB against the probe as played. */
        val levels = HashMap<Int, Double>()

        /** Probe seq to how strongly each lag bin answers, before a lag is locked. */
        val profiles = LinkedHashMap<Int, FloatArray>()

        /** Probe seq to its accepted lag, or null if it was looked for and not accepted. */
        val lags = TreeMap<Int, Int?>()
        var center = -1

        fun accepted() = lags.values.filterNotNull()
    }

    init {
        require(mixer.sampleRate == MicCapture.SAMPLE_RATE) {
            "the probes are detected at the capture's rate, ${MicCapture.SAMPLE_RATE} Hz"
        }
    }

    /**
     * Calibrates [connectedClients]: the first is the reference, whose latency is changed only
     * to 0 when it is new. Muted targets are left alone, and one whose phone says that its media
     * volume is 0 gets no turn. On every way out, the mutes and the phones' volumes are as before.
     */
    suspend fun calibrate(connectedClients: List<CalClient>): Outcome {
        val present = connectedClients.filterNot { it.id.startsWith(SyncCalibrator.REFERENCE_TAP_PREFIX) }
        val reference = present.firstOrNull() ?: return refuse("no connected client")
        if (reference.muted) {
            return refuse(
                "the reference speaker ${reference.name} is muted: everything is measured " +
                    "against it, so unmute it and run again",
            )
        }
        if (reference.outputVolume == 0) {
            return refuse(
                "the media volume of ${reference.name}, the reference speaker, is 0: everything " +
                    "is measured against it, so turn it up and run again",
            )
        }
        val skipped = present.drop(1).filter { it.muted }
        val (silent, targets) = present.drop(1).filterNot { it.muted }.partition { it.outputVolume == 0 }
        val note = if (skipped.isEmpty()) "" else "; skipped (muted): " + skipped.joinToString { it.name }
        if (targets.isEmpty()) {
            return refuse(
                if (silent.isEmpty()) {
                    "no unmuted speaker to calibrate against ${reference.name}$note"
                } else {
                    "no speaker to calibrate against ${reference.name}: the media volume of " +
                        "${silent.joinToString { it.name }} is 0, so turn it up and run again$note"
                },
            )
        }
        val clients = listOf(reference) + targets

        // A record holds at the latency it was made with. Each is against the reference as it
        // played, so without the reference's own every speaker is new.
        fun record(client: CalClient) = memory?.record(client.id)?.takeIf { it.latencyMs == client.latencyMs }
        val known = if (record(reference) == null) {
            emptyMap()
        } else {
            clients.mapNotNull { client -> record(client)?.let { client.id to it } }.toMap()
        }
        val (pairs, trials) = plan(targets, known)
        runLog.i(
            TAG,
            "ultrasound run starts (seed $seed), reference first: " +
                clients.joinToString { "${it.name} ${it.latencyMs}ms ${if (it.id in known) "known" else "new"}" } +
                (if (silent.isEmpty()) "" else "; no turn (media volume 0): " + silent.joinToString { it.name }) +
                note,
        )
        _verdicts.clear()
        _drifts.clear()
        unsettled.clear()
        // The first write of a run is a mute. Without the journal, a process death in a turn
        // would leave the room muted but for one speaker, and a pair tagged to one channel.
        val tagged = pairs.flatMap { it.toList() }.map { it.id }.toSet() + trials
        if (journal != null && !journal.save(
                (clients + silent).associate {
                    it.id to ClientSnapshot(it.latencyMs, it.volumePercent, it.muted, channelOf(it.name).takeIf { _ -> it.id in tagged })
                },
            )
        ) {
            return refuse("could not journal the state before the run: not started, to stay crash-safe")
        }
        val capture = openCapture()
        if (capture == null) {
            journal?.clear()
            return refuse("the microphone could not be opened")
        }
        val run = Run(capture, clients, silent, known, pairs, trials)
        var outcome = Outcome.FAILED
        var cancelled = false
        try {
            mixer.start(seed)
            raise(run)
            zero(run, clients.filter { it.id !in known && it.latencyMs != 0 })
            tag(run)
            outcome = measure(run, note)
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (_: CaptureEnded) {
            fail("the microphone stopped during the run; latencies are as before it")
        } finally {
            mixer.stop()
            capture.close()
            withContext(NonCancellable) {
                // Down before the unmutes: never every speaker at once at the raised volume. A
                // phone applies the lease's end about 0.1 s after it is published (rig,
                // 2026-12-10); an unmute is heard 0.3 s or more after it is sent.
                if (run.raised.isNotEmpty()) {
                    publishOsBoost?.invoke(emptyMap(), 0)
                    delay(BOOST_RELEASE_MS)
                }
                if (cancelled) {
                    // As [SyncCalibrator]'s cancelled run: a write that has to wait is where a
                    // cancelled coroutine stops, so every client is written back blindly.
                    runLog.w(TAG, "run cancelled: ${clients.size + silent.size} client(s) go back to their pre-run state")
                    clients.forEach {
                        control.sendSetLatency(it.id, it.latencyMs)
                        control.sendSetVolume(it.id, muted = false, percent = it.volumePercent)
                    }
                    silent.forEach { control.sendSetVolume(it.id, muted = false, percent = it.volumePercent) }
                    untag(run)
                    journal?.clear()
                    fail("stopped; latencies and volumes are as before the run")
                } else {
                    unsettled.forEach { (id, before) -> control.sendSetLatency(id, before) }
                    solo(run, null)
                    untag(run)
                    journal?.clear()
                }
            }
        }
        return outcome
    }

    /** Asks every phone of the run for the ceiling, unless the switch is off. */
    private suspend fun raise(run: Run) {
        val publish = publishOsBoost?.takeIf { raiseVolumes } ?: return
        val phones = run.clients.filterNot { it.id.startsWith(SyncCalibrator.WEB_CLIENT_PREFIX) }
            .associate { it.id to boostCeilingPercent }
        if (phones.isEmpty()) return
        progress("every phone's volume goes up to $boostCeilingPercent % for the run (a phone at 0 stays at 0)")
        // Recorded before the publish: whatever the publish does, the run's end takes it back.
        run.raised = phones
        run.leasedAt = run.capture.available()
        run.raisedFrom = run.leasedAt + run.ms(BOOST_SETTLE_MS)
        publish(phones, BOOST_LEASE_MS)
    }

    /** Renews the lease once it is [BOOST_RENEW_MS] old. Called while the run waits and
     *  listens, so no stretch of the run outlives a lease. */
    private suspend fun renew(run: Run) {
        if (run.raised.isEmpty()) return
        val now = run.capture.available()
        if (now - run.leasedAt < run.ms(BOOST_RENEW_MS)) return
        publishOsBoost?.invoke(run.raised, BOOST_LEASE_MS)
        run.leasedAt = now
    }

    /**
     * The targets that share their turns: those whose turns play [PAIR] anyway (a new one's
     * first contact, or a known one recorded on it) and that follow their tags, two by two in
     * the run's order; an odd one stays alone. And the trials: the others of those that have
     * not shown yet whether they follow their tags. None without [setChannel].
     */
    private fun plan(targets: List<CalClient>, known: Map<String, SpeakerRecord>): Pair<List<Pair<CalClient, CalClient>>, Set<String>> {
        if (setChannel == null) return emptyList<Pair<CalClient, CalClient>>() to emptySet()
        val candidates = targets.filter { target ->
            (known[target.id]?.let { Program(it.tier, it.levelDbfs) } ?: FIRST_CONTACT) == PAIR
        }
        val (proven, unproven) = candidates.partition { memory?.followsTags(it.id) == true }
        return proven.chunked(2).filter { it.size == 2 }.map { it[0] to it[1] } to unproven.map { it.id }.toSet()
    }

    /** Tags each pair's first speaker to the left channel and its second to the right, and
     *  each trial to the left, for the run. A tag is noted before it is written: whatever ends
     *  the run puts it back. */
    private suspend fun tag(run: Run) {
        val set = setChannel ?: return
        val wanted = run.pairs.flatMap { (l, r) -> listOf(l to LEFT, r to RIGHT) } +
            run.clients.filter { it.id in run.trials }.map { it to LEFT }
        if (wanted.isEmpty()) return
        if (run.pairs.isNotEmpty()) {
            progress("in pairs, one half of the probe each: " + run.pairs.joinToString { (l, r) -> "${l.name} left with ${r.name} right" })
        }
        for ((client, channel) in wanted) {
            val before = channelOf(client.name)
            if (before == channel) continue
            run.retagged[client.id] = before
            set(client.id, channel)
        }
        run.tagsHeardFrom = run.capture.available() + run.ms(CHANNEL_SETTLE_MS)
    }

    /** Puts back every tag [tag] wrote. */
    private suspend fun untag(run: Run) {
        val set = setChannel ?: return
        run.retagged.forEach { (id, before) -> set(id, before) }
    }

    /**
     * Writes latency 0 for [fresh], the new speakers that have another, and reads it back. They
     * are measured from there; one that gets no latency of its own goes back to its value of
     * before the run at the end.
     */
    private suspend fun zero(run: Run, fresh: List<CalClient>) {
        if (fresh.isEmpty()) return
        fresh.forEach { unsettled[it.id] = it.latencyMs }
        progress("new, so from latency 0: " + fresh.joinToString { "${it.name} ${it.latencyMs} -> 0 ms" })
        val stuck = settle(fresh.associate { it.id to 0 })
        run.zeroed = fresh.map { it.id }.toSet() - stuck
        run.zeroHeardFrom = run.capture.available() + run.ms(LATENCY_SETTLE_MS.toInt())
        run.clients = run.clients.map { if (it.id in run.zeroed) it.copy(latencyMs = 0) else it }
    }

    private suspend fun measure(run: Run, note: String): Outcome {
        while (run.capture.available() == 0) {
            if (run.capture.ended) throw CaptureEnded()
            delay(POLL_MS)
        }
        val reference = run.clients.first()
        val targets = run.clients.drop(1)
        val half = run.ms(SEARCH_HALF_MS)
        var referenceHeard: Heard? = null
        var targetsHeard = emptyList<Pair<CalClient, Heard>>()
        var looks = emptyMap<String, Heard>()
        for (attempt in 1..ROUNDS) {
            val first = find(run, reference, 0, run.ms(FIRST_LAG_MS))
            if (first.lags.size < MIN_ARRIVALS) {
                fail(
                    when {
                        attempt > 1 ->
                            "${reference.name}, the reference, was found in the first round and not in the second"

                        run.probes.isEmpty() ->
                            "no probe entered the stream: the broadcast is not running; nothing written"

                        else ->
                            "no probe of ${reference.name}, the reference, was found (${first.lags.size} " +
                                "arrival(s) on ${first.program.tier} at ${first.program.levelDbfs} dBFS): " +
                                "this phone's speaker or its microphone passes nothing above 12 kHz, or it " +
                                "is too quiet; nothing written"
                    },
                )
                return Outcome.FAILED
            }
            if (!first.steady || run.toMs(first.spread.toDouble()) > UNSTABLE_SPREAD_MS) {
                fail(
                    "${reference.name}, the reference, is unstable: its arrivals spread " +
                        "${fmt(run.toMs(first.spread.toDouble()))} ms; nothing written",
                )
                return Outcome.FAILED
            }
            val center = first.median.roundToInt()
            targetsHeard = firstTurns(run, targets, center)
            looks = looks(run, targetsHeard.filter { !it.second.checked && found(run, it.second) })
            val again = turn(run, reference, first.program, false, center - half, center + half, center, KNOWN_COUNT)
            if (again.lags.size >= KNOWN_COUNT && abs(again.median - first.median) <= run.ms(TIMELINE_MS)) {
                referenceHeard = Heard(first.lags + again.lags, first.program)
                break
            }
            runLog.w(
                TAG,
                "round $attempt: ${reference.name} did not come back where it was " +
                    "(${again.lags.size} arrival(s)): the stream's timeline moved",
            )
        }
        if (referenceHeard == null) {
            fail(
                "the stream's timeline moved in both rounds (a pause, a seek or a restart of " +
                    "the broadcast?); nothing written",
            )
            return Outcome.FAILED
        }

        val corrections = LinkedHashMap<String, Int>()
        val toCorrect = ArrayList<Pair<CalClient, Heard>>()
        val offsets = HashMap<String, Double>()
        for ((target, heard) in targetsHeard) {
            if (heard.checked) {
                val offsetMs = run.toMs(heard.median - referenceHeard.median)
                offsets[target.id] = offsetMs
                runLog.i(
                    TAG,
                    "${target.name}: checked, ${heard.lags.size} arrival(s) on ${heard.program.tier} " +
                        "where its record put it, offset ${fmt(offsetMs)} ms" + level(heard),
                )
                when {
                    abs(offsetMs) <= TOLERANCE_MS -> _verdicts[target.id] = Verdict.Aligned(offsetMs, checked = true)

                    abs(offsetMs) <= HOLD_MS ->
                        _verdicts[target.id] = Verdict.Aligned(offsetMs, held = true, checked = true)

                    else -> {
                        corrections[target.id] = target.latencyMs + offsetMs.roundToInt()
                        toCorrect += target to heard
                    }
                }
                continue
            }
            if (heard.lags.size < MIN_ARRIVALS) {
                _verdicts[target.id] = Verdict.NotFound
                continue
            }
            val spreadMs = run.toMs(heard.spread.toDouble())
            val again = looks[target.id]
            val both = if (again != null && again.lags.size >= KNOWN_COUNT) Heard(heard.lags + again.lags, heard.program) else heard
            val movedMs = if (both === heard) null else run.toMs(abs(again!!.median - heard.median))
            val swinging = spreadMs > UNSTABLE_SPREAD_MS || (movedMs ?: 0.0) > UNSTABLE_SPREAD_MS
            val measured = if (swinging) Heard(both.lags, both.program, swing = true) else both
            val swingMs = run.toMs(measured.spread.toDouble())
            val swing = swingMs.takeIf { swinging && movedMs != null && found(run, heard) && it <= SWING_MS }
            val offsetMs = run.toMs(measured.center - referenceHeard.median)
            offsets[target.id] = offsetMs
            runLog.i(
                TAG,
                "${target.name}: ${heard.lags.size} arrival(s) on ${heard.program.tier}, offset " +
                    "${fmt(offsetMs)} ms, spread ${fmt(spreadMs)} ms" +
                    (movedMs?.let { ", second look ${fmt(it)} ms away" } ?: "") +
                    (swing?.let { ", moves ${fmt(it)} ms in the round: its middle" } ?: "") + level(heard),
            )
            when {
                !found(run, heard) -> _verdicts[target.id] = Verdict.Unstable(spreadMs)

                movedMs == null -> _verdicts[target.id] = Verdict.Lost

                swinging && swing == null -> _verdicts[target.id] = Verdict.Unstable(swingMs, betweenLooks = true)

                abs(offsetMs) <= TOLERANCE_MS -> _verdicts[target.id] = Verdict.Aligned(offsetMs, swingMs = swing)

                else -> {
                    // A later arrival is made earlier by a larger latency.
                    corrections[target.id] = target.latencyMs + offsetMs.roundToInt()
                    toCorrect += target to measured
                }
            }
        }
        if (corrections.isNotEmpty()) correct(run, reference, referenceHeard, toCorrect, corrections)
        run.silent.forEach { _verdicts[it.id] = Verdict.VolumeZero }

        val good = _verdicts.values.count { it is Verdict.Aligned || it is Verdict.Corrected }
        // A new reference keeps its 0 when a target was aligned against it.
        if (good > 0) unsettled -= reference.id
        remember(run, reference, referenceHeard, targetsHeard, offsets)
        val outcome = when {
            good == _verdicts.size -> Outcome.CALIBRATED
            good > 0 && _verdicts.values.none { it is Verdict.Failed && !it.unsteady } -> Outcome.PARTLY
            else -> Outcome.FAILED
        }
        val summary = (targets + run.silent).joinToString("; ") { describe(run, it, _verdicts.getValue(it.id)) } + note
        when (outcome) {
            Outcome.CALIBRATED -> {
                runLog.i(TAG, "done: $summary")
                _state.value = State.Done(summary)
            }

            Outcome.PARTLY -> {
                runLog.i(TAG, "partly: $summary")
                _state.value = State.Partly(summary)
            }

            Outcome.FAILED -> {
                runLog.i(TAG, "failed: $summary")
                _state.value = State.Failed(summary)
            }
        }
        return outcome
    }

    /**
     * What this run leaves in the memory. The reference and every target aligned or corrected
     * get a record at the latency they keep, which also says whether they drift; a target that
     * moved, was lost or whose write failed loses its record; one not found keeps it. One that
     * moves by itself keeps none: a check of two probes cannot tell where its middle is.
     */
    private fun remember(
        run: Run,
        reference: CalClient,
        referenceHeard: Heard,
        targetsHeard: List<Pair<CalClient, Heard>>,
        offsets: Map<String, Double>,
    ) {
        val now = clock()
        val memory = memory
        if (memory != null && reference.id !in unsettled) {
            val program = referenceHeard.program
            memory.remember(
                reference.id,
                SpeakerRecord.measured(run.known[reference.id], reference.latencyMs, program.tier, program.levelDbfs, 0.0, now),
            )
        }
        for ((target, heard) in targetsHeard) {
            val verdict = _verdicts.getValue(target.id)
            if (verdict is Verdict.Aligned) unsettled -= target.id // a new speaker aligned at latency 0 keeps it
            val kept = when (verdict) {
                is Verdict.Aligned -> (target.latencyMs to offsets.getValue(target.id)).takeIf { verdict.swingMs == null }

                is Verdict.Corrected -> (verdict.latencyMs to verdict.residualMs).takeIf { verdict.swingMs == null }

                Verdict.NotFound -> continue

                else -> null
            }
            if (kept == null) {
                memory?.forget(target.id)
                continue
            }
            val (latency, offsetMs) = kept
            val record = SpeakerRecord.measured(
                run.known[target.id],
                latency,
                heard.program.tier,
                heard.program.levelDbfs,
                offsetMs,
                now,
            )
            memory?.remember(target.id, record)
            record.driftMsPerMin?.takeIf { record.drifting }?.let { _drifts[target.id] = it }
        }
    }

    /** True for a turn that found its speaker: enough arrivals, a locked lag, and a spread
     *  within [SWING_MS] (over [UNSTABLE_SPREAD_MS] it moves by itself: the class comment). */
    private fun found(run: Run, heard: Heard) = heard.lags.size >= MIN_ARRIVALS &&
        heard.steady &&
        run.toMs(heard.spread.toDouble()) <= SWING_MS

    /** The turn that looks for [client] down its ladder, from its remembered program or, for a
     *  new speaker, from the first contact's. */
    private suspend fun find(run: Run, client: CalClient, lagFrom: Int, lagUntil: Int): Heard {
        val start = run.known[client.id]?.let { Program(it.tier, it.levelDbfs) } ?: FIRST_CONTACT
        return turn(run, client, start, true, lagFrom, lagUntil, null, AGREE_COUNT)
    }

    /**
     * A known speaker's check: [KNOWN_COUNT] probes of its remembered program, looked for where
     * its record puts it against the reference's lag [center]. Null for a new speaker, and for
     * one not heard there, which then gets a full turn.
     */
    private suspend fun check(run: Run, target: CalClient, center: Int): Heard? {
        val record = run.known[target.id] ?: return null
        val lag = center + run.ms(record.offsetMs)
        val half = run.ms(SEARCH_HALF_MS)
        val program = Program(record.tier, record.levelDbfs)
        val heard = turn(run, target, program, false, lag - half, lag + half, lag, KNOWN_COUNT)
        agreeing(heard.lags, KNOWN_COUNT, run.ms(AGREE_MS))?.let { return Heard(it, program, checked = true) }
        progress("${target.name}: not where its record puts it, so a full turn")
        return null
    }

    /** Each target's first turn: a known one's check, then a full turn if it is not there; a
     *  new one's full turn. Partners share theirs; a side not settled there gets its own. */
    private suspend fun firstTurns(run: Run, targets: List<CalClient>, center: Int): List<Pair<CalClient, Heard>> {
        val byId = targets.associateBy { it.id }
        val half = run.ms(SEARCH_HALF_MS)
        fun spec(target: CalClient) = run.known[target.id]?.let {
            val lag = center + run.ms(it.offsetMs)
            Spec(target, lag - half, lag + half, lag, KNOWN_COUNT)
        } ?: Spec(target, maxOf(center - run.ms(TARGET_EARLY_MS), 0), center + run.ms(TARGET_LATE_MS), null, AGREE_COUNT)

        suspend fun alone(target: CalClient) = check(run, target, center)
            ?: find(run, target, maxOf(center - run.ms(TARGET_EARLY_MS), 0), center + run.ms(TARGET_LATE_MS))

        val heard = HashMap<String, Heard>()
        for (target in targets) {
            if (target.id in heard) continue
            val partner = run.partnerOf(target.id)?.let { byId[it] }
            if (partner == null) {
                heard[target.id] = alone(target)
                continue
            }
            val shared = pairTurn(run, spec(target), spec(partner))
            for (side in listOf(target, partner)) {
                val got = shared[side.id]
                val checked = got?.takeIf { side.id in run.known }?.let { g ->
                    agreeing(g.lags, KNOWN_COUNT, run.ms(AGREE_MS))?.let { Heard(it, g.program, checked = true, levelDb = g.levelDb, half = g.half) }
                }
                heard[side.id] = when {
                    checked != null -> checked

                    got == null || side.id in run.known -> {
                        progress("${side.name}: not settled in its pair, so a turn alone")
                        alone(side)
                    }

                    else -> got
                }
            }
        }
        return targets.map { it to heard.getValue(it.id) }
    }

    /** The second look at each target found in its first turn, at its lag; partners share it,
     *  and a trial plays the halves to show whether it follows its tag ([trialLook]). */
    private suspend fun looks(run: Run, found: List<Pair<CalClient, Heard>>): Map<String, Heard> {
        val half = run.ms(SEARCH_HALF_MS)
        val byId = found.associate { it.first.id to it }
        val looks = HashMap<String, Heard>()
        for ((target, heard) in found) {
            if (target.id in looks) continue
            val lag = heard.median.roundToInt()
            suspend fun alone(client: CalClient, at: Heard): Heard {
                if (client.id in run.trials && at.program == PAIR) return trialLook(run, client, at)
                val l = at.median.roundToInt()
                return turn(run, client, at.program, false, l - half, l + half, l, KNOWN_COUNT)
            }
            val other = run.partnerOf(target.id)?.let { byId[it] }?.takeIf { heard.program == PAIR && it.second.program == PAIR }
            if (other == null) {
                looks[target.id] = alone(target, heard)
                continue
            }
            val (partner, partnerHeard) = other
            val otherLag = partnerHeard.median.roundToInt()
            val shared = pairTurn(
                run,
                Spec(target, lag - half, lag + half, lag, KNOWN_COUNT),
                Spec(partner, otherLag - half, otherLag + half, otherLag, KNOWN_COUNT),
            )
            looks[target.id] = shared[target.id] ?: alone(target, heard)
            looks[partner.id] = shared[partner.id] ?: alone(partner, partnerHeard)
        }
        return looks
    }

    /** Writes [corrections] (client id to new latency), reads them back, verifies them by a
     *  round of turns at the lags they should now have, and puts back what failed. */
    private suspend fun correct(
        run: Run,
        reference: CalClient,
        referenceHeard: Heard,
        targetsHeard: List<Pair<CalClient, Heard>>,
        corrections: Map<String, Int>,
    ) {
        val corrected = targetsHeard.filter { it.first.id in corrections }
        corrected.forEach { (target, _) -> unsettled.putIfAbsent(target.id, target.latencyMs) }
        progress("writing: " + corrected.joinToString { "${it.first.name} ${corrections[it.first.id]}ms" })
        val lost = settle(corrections)
        val failed = LinkedHashMap<CalClient, String>()
        // Of them, the ones that move by themselves and were not where the middle of their round put them.
        val unsteady = HashSet<String>()
        corrected.filter { it.first.id in lost }.forEach { (target, _) ->
            failed[target] = "its latency write did not hold (not connected?)"
        }
        val toVerify = corrected.filterNot { it.first.id in lost }
        if (toVerify.isNotEmpty()) {
            progress("waiting ${LATENCY_SETTLE_MS / 1000}s for the new latencies to be heard")
            delay(LATENCY_SETTLE_MS)
            val half = run.ms(SEARCH_HALF_MS)
            suspend fun at(client: CalClient, program: Program, lag: Int) = turn(run, client, program, false, lag - half, lag + half, lag, KNOWN_COUNT)

            val swings = toVerify.associate { (target, heard) -> target.id to heard.takeIf { it.swing }?.let { run.toMs(it.spread.toDouble()) } }
            val center = referenceHeard.median.roundToInt()
            val before = at(reference, referenceHeard.program, center)
            val expected = toVerify.associate { (target, heard) ->
                target.id to heard.center.roundToInt() - run.ms(corrections.getValue(target.id) - target.latencyMs)
            }
            val byId = toVerify.associateBy { it.first.id }
            val verified = HashMap<String, Heard>()
            for ((target, heard) in toVerify) {
                if (target.id in verified) continue
                val lag = expected.getValue(target.id)
                val other = run.partnerOf(target.id)?.let { byId[it] }?.takeIf { heard.program == PAIR && it.second.program == PAIR }
                if (other == null) {
                    verified[target.id] = at(target, heard.program, lag)
                    continue
                }
                val (partner, partnerHeard) = other
                val otherLag = expected.getValue(partner.id)
                val shared = pairTurn(
                    run,
                    Spec(target, lag - half, lag + half, lag, KNOWN_COUNT),
                    Spec(partner, otherLag - half, otherLag + half, otherLag, KNOWN_COUNT),
                )
                verified[target.id] = shared[target.id] ?: at(target, heard.program, lag)
                verified[partner.id] = shared[partner.id] ?: at(partner, partnerHeard.program, otherLag)
            }
            val seen = toVerify.map { (target, _) -> target to verified.getValue(target.id) }
            val after = at(reference, referenceHeard.program, center)
            val referenceHeld = before.lags.size >= KNOWN_COUNT &&
                after.lags.size >= KNOWN_COUNT &&
                abs(before.median - after.median) <= run.ms(TIMELINE_MS)
            for ((target, heard) in seen) {
                val swing = swings[target.id]
                if (!referenceHeld) {
                    failed[target] = "the verify round did not find the reference twice at one place"
                } else if (heard.lags.size < KNOWN_COUNT) {
                    failed[target] = if (swing != null) {
                        "it moves by itself: the verify did not find it where the middle of its round (${fmt(swing)} ms) puts it"
                    } else {
                        "the verify round did not find it where its new latency puts it"
                    }
                    if (swing != null) unsteady += target.id
                } else {
                    val residualMs = run.toMs(heard.median - median(before.lags + after.lags))
                    if (abs(residualMs) <= TOLERANCE_MS) {
                        val latency = corrections.getValue(target.id)
                        _verdicts[target.id] = Verdict.Corrected(latency, residualMs, swing)
                        unsettled -= target.id
                        history?.record(target.id, latency - run.before.getValue(target.id), latency)
                    } else if (swing != null) {
                        failed[target] = "it moves by itself: set to the middle of its round (${fmt(swing)} ms), it was " +
                            "still ${fmt(residualMs)} ms off at the verify"
                        unsteady += target.id
                    } else {
                        failed[target] = "after the write it was still ${fmt(residualMs)} ms off"
                    }
                }
            }
        }
        if (failed.isEmpty()) return
        runLog.w(TAG, "putting back: " + failed.entries.joinToString { "${it.key.name} (${it.value})" })
        val stuck = settle(failed.keys.associate { it.id to run.before.getValue(it.id) })
        for ((target, reason) in failed) {
            unsettled -= target.id
            val before = run.before.getValue(target.id)
            _verdicts[target.id] = Verdict.Failed(
                if (target.id in stuck) {
                    "$reason; and the latency of before, $before ms, did not read back"
                } else {
                    "$reason; its latency is $before ms as before"
                },
                unsteady = target.id in unsteady && target.id !in stuck,
            )
        }
    }

    /**
     * One turn: [active] alone is unmuted and its arrivals are collected until [needed] agree,
     * the ladder ends, or the time is up. Lags are looked for from [lagFrom] until [lagUntil]
     * (samples); [lock] is the lag itself where it is known. A turn begins once the raised
     * volumes, and a new speaker's latency 0, can be heard.
     */
    private suspend fun turn(
        run: Run,
        active: CalClient,
        start: Program,
        ladder: Boolean,
        lagFrom: Int,
        lagUntil: Int,
        lock: Int?,
        needed: Int,
    ): Heard {
        val wasMuted = run.muted.getValue(active.id)
        solo(run, setOf(active.id))
        val ready = if (active.id in run.zeroed) maxOf(run.raisedFrom, run.zeroHeardFrom) else run.raisedFrom
        await(run, ready, active.name)
        return collect(run, active, wasMuted, start, ladder, lagFrom, lagUntil, lock, needed)
    }

    /** Waits until the capture reaches [ready], renewing the lease meanwhile. */
    private suspend fun await(run: Run, ready: Int, who: String) {
        val wait = ready - run.capture.available()
        if (wait <= 0) return
        progress("$who: waiting ${fmt(run.toMs(wait.toDouble()) / 1000)} s for the new volume, latency or channel to be heard")
        while (run.capture.available() < ready) {
            if (run.capture.ended) throw CaptureEnded()
            renew(run)
            delay(POLL_MS)
        }
    }

    /** Takes in the probes the mixer reports; the first one anchors the stream's frames to the
     *  capture. */
    private fun take(run: Run) {
        while (true) {
            val probe = mixer.poll() ?: break
            if (run.probes.isEmpty()) {
                val written = (probe.writtenNanos - run.capture.firstSampleNanos) * run.rate / 1_000_000_000
                run.anchor = written - probe.startFrame
            }
            run.probes += probe
        }
    }

    /** What [e] heard, as a turn's result: steady with a locked lag, or not, or nothing. */
    private fun heardOf(e: Evidence, any: Boolean): Heard {
        val accepted = e.accepted()
        val level = e.levels.values.takeIf { it.isNotEmpty() }?.sorted()?.let { it[it.size / 2] }
        return when {
            e.lock != null -> Heard(accepted, e.program, levelDb = level, half = e.half)
            accepted.size >= MIN_ARRIVALS -> Heard(accepted, e.program, steady = false, levelDb = level, half = e.half)
            else -> Heard(emptyList(), e.program, any = any, half = e.half)
        }
    }

    /** One band of a shared turn: whose arrivals it looks for, and in which half. A side that
     *  is not [required] is only listened to while the others settle. */
    private class Side(val spec: Spec, val half: ProbeSignal.Half, val required: Boolean = true)

    /**
     * A turn that plays the two halves of [PAIR], one per channel, with [unmute] alone unmuted,
     * and looks for each of [sides] in its own band, as a turn alone would, without a ladder. A
     * side is settled once [Spec.needed] of its arrivals agree, or, without a locked lag, there
     * are enough to call it unstable; it is given up once its probes go missing at its lag
     * ([stepDue]). The turn ends when every required side is settled or given up, or the time
     * is up. Returns each side's evidence, and which settled.
     */
    private suspend fun shared(run: Run, unmute: Set<String>, sides: List<Side>): Pair<List<Evidence>, BooleanArray> {
        val wasMuted = sides.map { run.muted.getValue(it.spec.client.id) }
        solo(run, unmute)
        val zeroed = unmute.any { it in run.zeroed }
        val who = run.clients.filter { it.id in unmute }.joinToString(" and ") { it.name }
        await(run, maxOf(run.raisedFrom, run.tagsHeardFrom, if (zeroed) run.zeroHeardFrom else 0), who)

        val turnStart = run.capture.available()
        run.capture.forget(turnStart)
        val settled = turnStart + run.ms(TURN_SETTLE_MS)
        val graced = wasMuted.map { turnStart + run.ms(if (it) UNMUTE_GRACE_MS else TURN_SETTLE_MS) }
        val limit = run.ms(TURN_MS) + sides.maxOf { it.spec.lagUntil - it.spec.lagFrom }
        val generation = mixer.playPair(PAIR.tier, PAIR.levelDbfs)
        val evidence = sides.map { Evidence(generation, PAIR, it.spec.lock, it.half) }
        val done = BooleanArray(sides.size)
        val over = BooleanArray(sides.size)
        progress(
            sides.filter { it.required }.joinToString(" and ") {
                "${it.spec.client.name} (${if (it.half == ProbeSignal.Half.LOW) "lower" else "upper"} half)"
            } + ": listening for the halves of ${PAIR.tier} at ${PAIR.levelDbfs} dBFS",
        )
        while (true) {
            delay(POLL_MS)
            if (run.capture.ended) throw CaptureEnded()
            renew(run)
            take(run)
            for (i in sides.indices) {
                if (done[i] || over[i]) continue
                val e = evidence[i]
                val spec = sides[i].spec
                evaluate(run, e, turnStart, settled, spec.lagFrom, spec.lagUntil)
                val accepted = e.accepted()
                if (agree(accepted, spec.needed, run.ms(AGREE_MS)) || e.lock == null && accepted.size >= UNSTEADY_COUNT) {
                    done[i] = true
                } else if (stepDue(run, e, graced[i], spec.lagFrom)) {
                    over[i] = true
                }
            }
            if (sides.indices.all { !sides[it].required || done[it] || over[it] }) break
            if (run.capture.available() - turnStart > limit) break
        }
        return evidence to done
    }

    /** [a] and [b] in one turn, each on its half. Returns, per client id, the result of each
     *  side that settled; one that did not is left out. */
    private suspend fun pairTurn(run: Run, a: Spec, b: Spec): Map<String, Heard> {
        val sides = listOf(a, b).map { Side(it, run.halves.getValue(it.client.id)) }
        val (evidence, done) = shared(run, setOf(a.client.id, b.client.id), sides)
        return sides.indices.filter { done[it] }.associate { sides[it].spec.client.id to heardOf(evidence[it], true) }
    }

    /**
     * A trial's second look: [target] alone, tagged to the left, at the lag of [heard] with
     * the two halves playing. Heard in the lower half and not in the upper one at its own
     * arrivals, it follows its tag, and the memory keeps that; heard in both
     * ([BOTH_CHANNELS_COUNT] arrivals or more), its player ignores the tag and it stays alone.
     * Not settled in the lower half: the look alone it would have had.
     */
    private suspend fun trialLook(run: Run, target: CalClient, heard: Heard): Heard {
        val half = run.ms(SEARCH_HALF_MS)
        val lag = heard.median.roundToInt()
        val spec = Spec(target, lag - half, lag + half, lag, KNOWN_COUNT)
        val (evidence, done) = shared(
            run,
            setOf(target.id),
            listOf(Side(spec, ProbeSignal.Half.LOW), Side(spec, ProbeSignal.Half.HIGH, required = false)),
        )
        val (low, high) = evidence
        val near = run.ms(BOTH_CHANNELS_MS)
        val both = high.lags.count { (seq, at) -> at != null && low.lags[seq]?.let { abs(it - at) <= near } == true }
        when {
            both >= BOTH_CHANNELS_COUNT -> runLog.w(
                TAG,
                "${target.name} plays both channels: heard in the upper half too at $both of its arrivals, so its " +
                    "player does not follow its channel tag; it is measured alone",
            )

            done[0] && both == 0 -> {
                memory?.noteFollowsTags(target.id)
                runLog.i(TAG, "${target.name} follows its channel tag: from the next run on it may share its turns")
            }
        }
        return if (done[0]) heardOf(low, true) else turn(run, target, heard.program, false, lag - half, lag + half, lag, KNOWN_COUNT)
    }

    private suspend fun collect(
        run: Run,
        active: CalClient,
        wasMuted: Boolean,
        start: Program,
        ladder: Boolean,
        lagFrom: Int,
        lagUntil: Int,
        lock: Int?,
        needed: Int,
    ): Heard {
        val turnStart = run.capture.available()
        run.capture.forget(turnStart)
        // The speaker of the last turn is silent within 0.3 s of its mute; this one is heard
        // 0.3 to 1.5 s after its unmute (rig, 2026-12-09). Nothing before `settled` is this
        // speaker for certain, and a probe that is missing before `graced` may only be early.
        val settled = turnStart + run.ms(TURN_SETTLE_MS)
        val graced = turnStart + run.ms(if (wasMuted) UNMUTE_GRACE_MS else TURN_SETTLE_MS)
        val limit = run.ms(TURN_MS) + lagUntil - lagFrom
        // While `resume` is set, the turn is asking whether the speaker is there at all, with
        // the probe that is heard most widely; `resume` is where the ladder goes on if it is.
        val ask = FIRST_CONTACT
        var resume: Program? = null
        var asked = false
        var any = false
        var evidence = Evidence(mixer.play(start.tier, start.levelDbfs), start, lock)
        var stepStart = turnStart
        progress("${active.name}: listening for ${start.tier} at ${start.levelDbfs} dBFS")
        while (true) {
            delay(POLL_MS)
            if (run.capture.ended) throw CaptureEnded()
            renew(run)
            take(run)
            evaluate(run, evidence, turnStart, settled, lagFrom, lagUntil)
            val accepted = evidence.accepted()
            if (accepted.isNotEmpty()) any = true
            if (agree(accepted, needed, run.ms(AGREE_MS))) break
            if (evidence.lock == null && accepted.size >= UNSTEADY_COUNT) break
            val now = run.capture.available()
            val back = resume
            if (back != null && accepted.isNotEmpty()) {
                resume = null
                progress("${active.name}: it is there, trying ${back.tier} at ${back.levelDbfs} dBFS")
                evidence = Evidence(mixer.play(back.tier, back.levelDbfs), back, lock)
                stepStart = now
            } else if (ladder && stepDue(run, evidence, graced, lagFrom)) {
                if (back != null) break // silent on the probe every speaker passes
                val next = evidence.program.next() ?: break
                // The first tier at both levels heard nothing at all: a speaker that is
                // silent (a phone at volume 0) would cost the whole ladder. Ask once.
                if (!any && !asked && next.tier != start.tier) {
                    asked = true
                    resume = next
                    progress("${active.name}: nothing heard, asking with ${ask.tier} at ${ask.levelDbfs} dBFS")
                    evidence = Evidence(mixer.play(ask.tier, ask.levelDbfs), ask, lock)
                } else {
                    progress("${active.name}: not found, trying ${next.tier} at ${next.levelDbfs} dBFS")
                    evidence = Evidence(mixer.play(next.tier, next.levelDbfs), next, lock)
                }
                stepStart = now
            } else if (now - stepStart > limit) {
                break
            }
        }
        return heardOf(evidence, any)
    }

    /** Looks for the probes of [e] that the capture now covers. */
    private fun evaluate(run: Run, e: Evidence, turnStart: Int, settled: Int, lagFrom: Int, lagUntil: Int) {
        val template = run.detector.template(e.program.tier, e.half)
        val reach = template.samples.size + run.ms(ProbeDetector.FILTER_EDGE_MS)
        val half = run.ms(SEARCH_HALF_MS)
        val available = run.capture.available()
        val mine = run.probes.filter { it.generation == e.generation }
        if (e.lock == null) {
            var grew = false
            for (probe in mine) {
                if (probe.seq in e.profiles) continue
                val zero = run.zero(probe)
                if (zero + lagUntil <= settled) continue // heard before the turn
                if (zero + lagUntil + reach > available) break
                e.profiles[probe.seq] = profile(run, template, zero, lagFrom, lagUntil, turnStart, settled)
                grew = true
            }
            if (!grew) return
            val center = lagFrom + strongestBin(e.profiles.values) * run.ms(BIN_MS) + run.ms(BIN_MS) / 2
            if (center != e.center) {
                e.center = center
                e.lags.clear()
                e.levels.clear()
            }
            for (seq in e.profiles.keys) {
                if (seq !in e.lags) e.lags[seq] = listen(run, e, run.probe(seq), template, center, settled)
            }
            val hits = agreeing(e.accepted(), LOCK_COUNT, run.ms(AGREE_MS)) ?: return
            e.lock = median(hits).roundToInt()
        }
        val lock = e.lock ?: return
        for (probe in mine) {
            if (probe.seq in e.lags) continue
            val zero = run.zero(probe)
            if (zero + lock + half <= settled) continue
            if (zero + lock + half + reach > available) break
            e.lags[probe.seq] = listen(run, e, probe, template, lock, settled)
        }
    }

    /**
     * How strongly each lag from [lagFrom] until [lagUntil] answers for the probe whose lag 0
     * is at [zero]: the matched filter's envelope, its highest value per bin of [BIN_MS],
     * against the probe's highest. What arrived before [settled] counts as nothing.
     */
    private fun profile(
        run: Run,
        template: ProbeDetector.Template,
        zero: Int,
        lagFrom: Int,
        lagUntil: Int,
        turnStart: Int,
        settled: Int,
    ): FloatArray {
        val bin = run.ms(BIN_MS)
        val bins = FloatArray((lagUntil - lagFrom + bin - 1) / bin)
        val edge = run.ms(ProbeDetector.FILTER_EDGE_MS)
        val first = maxOf(zero + lagFrom, settled)
        val last = zero + lagUntil
        if (first >= last) return bins
        val regionFrom = maxOf(first - edge, turnStart)
        val region = run.capture.read(regionFrom, last + template.samples.size + edge)
        val envelope = run.detector.envelope(region, 0, region.size, template, last - regionFrom)
        var top = 0f
        for (index in first until last) {
            val value = envelope[index - regionFrom].toFloat()
            val at = (index - zero - lagFrom) / bin
            if (value > bins[at]) bins[at] = value
            if (value > top) top = value
        }
        if (top > 0f) for (i in bins.indices) bins[i] /= top
        return bins
    }

    /** The bin most probes answer in. A probe counts for a bin and its two neighbours, so
     *  that arrivals a few ms apart (a speaker that does not hold still) still add up. */
    private fun strongestBin(profiles: Collection<FloatArray>): Int {
        val size = profiles.first().size
        var best = 0
        var bestSum = -1f
        for (bin in 0 until size) {
            var sum = 0f
            for (profile in profiles) {
                var value = profile[bin]
                if (bin > 0 && profile[bin - 1] > value) value = profile[bin - 1]
                if (bin < size - 1 && profile[bin + 1] > value) value = profile[bin + 1]
                sum += value
            }
            if (sum > bestSum) {
                bestSum = sum
                best = bin
            }
        }
        return best
    }

    /** The accepted lag of [probe] within [SEARCH_HALF_MS] of [center], or null; its strength
     *  goes to [e]. One log line per probe: its tier, level and margin are what a question
     *  about a run needs. */
    private fun listen(
        run: Run,
        e: Evidence,
        probe: ProbeMixer.Probe,
        template: ProbeDetector.Template,
        center: Int,
        settled: Int,
    ): Int? {
        val (lag, found) = detectNear(run, probe, template, center, run.ms(SEARCH_HALF_MS), settled)
        val level = found?.let { 20 * log10(it.gain) - probe.levelDbfs }
        if (lag != null && level != null) e.levels[probe.seq] = level
        val what = when {
            found == null -> "nothing there"
            lag == null -> "not accepted, margin ${fmt(found.marginDb)} dB"
            else -> "lag ${fmt(run.toMs(lag.toDouble()))} ms, margin ${fmt(found.marginDb)} dB, level ${fmt(level!!)} dB"
        }
        val half = e.half?.let { if (it == ProbeSignal.Half.LOW) " lower half" else " upper half" } ?: ""
        runLog.i(
            TAG,
            "probe ${probe.seq} ${probe.tier}$half ${probe.levelDbfs}dBFS frame ${probe.startFrame} near " +
                "${fmt(run.toMs(center.toDouble()))} ms: $what",
        )
        return lag
    }

    /** The arrival of [probe] within [half] of [center] (a lag, in samples), as the detector
     *  sees it with [template]: its lag if accepted, and what was found there. */
    private fun detectNear(
        run: Run,
        probe: ProbeMixer.Probe,
        template: ProbeDetector.Template,
        center: Int,
        half: Int,
        settled: Int,
    ): Pair<Int?, ProbeDetector.Detection?> {
        val zero = run.zero(probe)
        val from = maxOf(zero + center - half, settled)
        val until = zero + center + half
        val regionFrom =
            maxOf(from - run.ms(ProbeDetector.PRE_ARRIVAL_MS + ProbeDetector.FILTER_EDGE_MS), 0)
        val regionUntil = minOf(
            until + template.samples.size + run.ms(ProbeDetector.FILTER_EDGE_MS),
            run.capture.available(),
        )
        val found = if (from < until && regionFrom < regionUntil) {
            run.detector.detect(
                run.capture.read(regionFrom, regionUntil),
                template,
                from - regionFrom,
                until - regionFrom,
            )
        } else {
            null
        }
        return found?.takeIf { it.accepted }?.let { it.arrival + regionFrom - zero } to found
    }

    /**
     * True when the ladder should move on. With a locked lag: the latest [LADDER_MISSES]
     * probes in a row were not accepted there. Without one: [LOCK_COUNT] probes were heard in
     * full, no lag has that many arrivals that agree, and fewer than half of them were
     * accepted at all. A speaker whose probes are accepted and do not agree is heard on this
     * tier and moves (the HTC over Bluetooth, rig 2026-12-09): the next tier would say the
     * same. A probe that would have arrived before [graced] is not counted either way.
     */
    private fun stepDue(run: Run, e: Evidence, graced: Int, lagFrom: Int): Boolean {
        val lock = e.lock ?: run {
            val heard = e.profiles.keys.count { run.zero(run.probe(it)) + lagFrom >= graced }
            return heard >= LOCK_COUNT && e.accepted().size * 2 < heard
        }
        var misses = 0
        for ((seq, lag) in e.lags.descendingMap()) {
            if (lag != null) break
            if (run.zero(run.probe(seq)) + lock >= graced) misses++
        }
        return misses >= LADDER_MISSES
    }

    /** Unmutes [active] (one speaker, or a pair) and mutes every other client of the run, the
     *  silent ones included; with null, unmutes all. The mutes go first, so that no speaker is
     *  unmuted beside them. */
    private suspend fun solo(run: Run, active: Set<String>?) {
        for (client in (run.clients + run.silent).sortedBy { active == null || it.id in active }) {
            val mute = active != null && client.id !in active
            if (run.muted[client.id] == mute) continue
            control.sendSetVolume(client.id, muted = mute, percent = client.volumePercent)
            run.muted[client.id] = mute
        }
    }

    /**
     * Writes [latencies] and reads each back from the server's status: a write to a client
     * that is not connected answered OK and did not hold (rig, 2026-12-09). One retry.
     * Returns the ids that still read otherwise; none if the host gave no reader.
     */
    private suspend fun settle(latencies: Map<String, Int>): Set<String> {
        latencies.forEach { (id, ms) -> control.sendSetLatency(id, ms) }
        val read = readLatencies ?: return emptySet()
        suspend fun wrong(): Map<String, Int> {
            control.sendGetStatus()
            delay(READBACK_MS)
            val actual = read()
            return latencies.filterNot { (id, ms) -> actual[id] == ms }
        }
        val first = wrong()
        if (first.isEmpty()) return emptySet()
        runLog.w(TAG, "read-back mismatch, retrying: ${first.keys}")
        first.forEach { (id, ms) -> control.sendSetLatency(id, ms) }
        val still = wrong().keys
        if (still.isNotEmpty()) runLog.e(TAG, "read-back FAILED after retry: $still")
        return still
    }

    private fun describe(run: Run, target: CalClient, verdict: Verdict): String {
        val before = run.before.getValue(target.id)
        val text = when (verdict) {
            is Verdict.Aligned -> when {
                verdict.held ->
                    "left alone (${fmt(verdict.offsetMs)} ms, within the $HOLD_MS ms of a speaker the last run aligned)"

                verdict.checked -> "checked, aligned (${fmt(verdict.offsetMs)} ms)"

                target.latencyMs != before ->
                    "aligned (${fmt(verdict.offsetMs)} ms) at latency ${target.latencyMs}, was $before ms"

                else -> "aligned (${fmt(verdict.offsetMs)} ms)"
            }

            is Verdict.Corrected ->
                "latency $before -> ${verdict.latencyMs} ms, verified to ${fmt(verdict.residualMs)} ms"

            is Verdict.Unstable -> if (verdict.betweenLooks) {
                "unstable, it moves by itself, ${fmt(verdict.spreadMs)} ms over its two looks of one round: " +
                    "more than $SWING_MS ms, so no latency can hold it within $TOLERANCE_MS ms; nothing written"
            } else {
                "unstable, its arrivals spread ${fmt(verdict.spreadMs)} ms: no latency can align " +
                    "it; nothing written"
            }

            Verdict.NotFound ->
                "not found: it or the microphone passes nothing above 12 kHz, or it is too quiet " +
                    "or too far; nothing written"

            Verdict.Lost -> "found in its turn and not heard again at the end of the round; nothing written"

            Verdict.VolumeZero -> "skipped: its media volume is 0"

            is Verdict.Failed -> verdict.reason
        }
        val swing = when (verdict) {
            is Verdict.Aligned -> verdict.swingMs
            is Verdict.Corrected -> verdict.swingMs
            else -> null
        }?.let { "; it moves by itself, ${fmt(it)} ms in one round, so this is the middle of it" } ?: ""
        val drift = _drifts[target.id]?.let {
            ", drifting, about ${fmt(abs(it))} ms a minute (it arrives ${if (it > 0) "later" else "earlier"} and " +
                "${if (it > 0) "later" else "earlier"})"
        } ?: ""
        return target.name + ": " + text + swing + drift
    }

    private fun progress(message: String) {
        runLog.i(TAG, message)
        _state.value = State.Running(message)
    }

    private fun fail(reason: String) {
        runLog.w(TAG, "failed: $reason")
        _state.value = State.Failed(reason)
    }

    private fun refuse(reason: String): Outcome {
        fail(reason)
        return Outcome.FAILED
    }

    companion object {
        private const val TAG = "UltrasoundCalibrator"

        /** An offset within this is left alone, and a correction must verify to within it.
         *  The budget inside it: up to 6 ms of path difference between bands for a speaker
         *  out of the line of sight, and 2.9 ms per metre of distance. */
        const val TOLERANCE_MS = 12

        /** A speaker whose arrivals spread more than this in its turn, or whose two looks lie
         *  this far apart, moves by itself; see [SWING_MS]. */
        const val UNSTABLE_SPREAD_MS = 8

        /** One that moves by itself up to this over a round gets the middle of its arrivals, and
         *  then stays within [TOLERANCE_MS] of the latency it gets: Guer on the OPPO swings
         *  16 ms peak to peak, and a replay of the run on it put the middle within 5 ms of the
         *  true one (rig, 2026-12-15). More, as the HTC on OpenSL ES (58 to 77 ms), gets none. */
        const val SWING_MS = 2 * TOLERANCE_MS

        /** A known speaker is corrected only beyond this (owner's decision, 2026-12-10). */
        const val HOLD_MS = 18

        /** The media volume a run asks every phone for, unless the host says otherwise
         *  (owner's decision, 2026-12-10, evening: 50, was 60). */
        const val DEFAULT_BOOST_CEILING_PERCENT = 50

        /** A new speaker's first probe: the last tier at its loudest, found on every speaker
         *  of the rig (owner's decision, 2026-12-10). */
        private val FIRST_CONTACT = ProbeSignal.Tier.entries.last().let { Program(it, it.maxLevelDbfs) }

        /** What a shared turn plays, as two halves: the first contact's probe, the one the
         *  half-band spike measured (rig, 2026-12-17). */
        private val PAIR = FIRST_CONTACT

        /** The channels of [setChannel]: the tags `[L]`, `[R]` and `[S]`. */
        private const val LEFT = "left"
        private const val RIGHT = "right"
        private const val STEREO = "stereo"

        /** The channel a client's name says it plays: its tag, stereo without one. */
        private fun channelOf(name: String) = when (Regex("\\[([LRS])]$").find(name.trim())?.groupValues?.get(1)) {
            "L" -> LEFT
            "R" -> RIGHT
            else -> STEREO
        }

        /** From the tags' writes to a shared turn. A phone's app applies a tag to its player
         *  when the server tells it of the rename; how long that takes was not measured (rig,
         *  2026-12-15: the switch itself leaves no break). The first shared turn comes after
         *  the reference's, so this rarely waits. */
        private const val CHANNEL_SETTLE_MS = 2_000

        /** A trial's arrivals heard in the upper half too, within [BOTH_CHANNELS_MS] of its own
         *  in the lower, that say its player plays both channels. The half-band spike found a
         *  speaker's sweep in the other half's band at its own arrival in no run (rig,
         *  2026-12-15 to 17); a speaker that plays both halves is found in both. */
        private const val BOTH_CHANNELS_COUNT = 2
        private const val BOTH_CHANNELS_MS = 6

        /** The phones put their volume back by themselves when a lease ends; the run renews
         *  it once it is [BOOST_RENEW_MS] old, checked every [POLL_MS] while it waits or
         *  listens. */
        private const val BOOST_LEASE_MS = 90_000L
        private const val BOOST_RENEW_MS = 30_000

        /** After the lease's end is published and before everybody is unmuted. */
        private const val BOOST_RELEASE_MS = 500L

        /** From the lease's publish to the louder speaker. A phone applied it about 0.1 s after
         *  the publish (rig, 2026-12-10); when the louder sound reaches the mic over Bluetooth
         *  was not measured. */
        private const val BOOST_SETTLE_MS = 2_000

        /** A turn ends when this many arrivals lie within [AGREE_MS]. */
        const val AGREE_COUNT = 5
        const val AGREE_MS = 3

        /** Fewer accepted arrivals than this in a whole turn is "not found". */
        const val MIN_ARRIVALS = 3

        /** Probes per speaker where the lag is known: a known speaker's check, the second
         *  look, the reference again, and the verify. */
        private const val KNOWN_COUNT = 2

        /** The reference at the end of a round must be within this of the start. */
        private const val TIMELINE_MS = 3
        private const val ROUNDS = 2

        /** Probes in a row that are not found at a locked lag before the ladder moves on. */
        private const val LADDER_MISSES = 2

        /** A turn without a locked lag ends with this many accepted arrivals: enough to say
         *  how far a speaker moves, and more than [AGREE_COUNT], so that a speaker that only
         *  wanders a few ms gets the time to agree. */
        private const val UNSTEADY_COUNT = 8

        /** Arrivals in the first part of a turn are ignored: the mute of the last speaker
         *  takes up to 0.3 s. */
        private const val TURN_SETTLE_MS = 400

        /** An unmute takes up to 1.5 s to be heard: a probe missing before that says nothing. */
        private const val UNMUTE_GRACE_MS = 1_500

        /** A turn (a step of the ladder) with no agreement ends after this, plus the width of
         *  the lags it has to wait for. */
        private const val TURN_MS = 6_000

        /** Where the reference's lag can be when nothing is known: the server's buffer is 1 s,
         *  the ring before it and the output path come on top. An assumption, not measured. */
        private const val FIRST_LAG_MS = 2_500

        /** Where a target's lag can be, around the reference's. The largest seen on the rig
         *  was the HTC's 338 ms late; the test plan sets latencies wrong by 100 ms. */
        private const val TARGET_EARLY_MS = 500
        private const val TARGET_LATE_MS = 700

        /** Half the window an arrival is looked for in once the lag is known. Narrower than
         *  the shortest gap between probes, wider than the HTC's wander. */
        private const val SEARCH_HALF_MS = 60
        private const val BIN_MS = 4

        /**
         * Arrivals that must agree within [AGREE_MS] before a lag is believed. Not 2: a probe
         * whose own arrival was not heard (its speaker still muted) answers at the lag of its
         * neighbour's arrival, one random gap away, and two such lags within one search window
         * of each other locked two of three target turns wrongly in the unit test's slowest
         * room. Three that agree within 3 ms by chance: about 1 in 1000 [estimate].
         */
        private const val LOCK_COUNT = 3

        /** After a latency write and its read-back, before it is measured. A client played a
         *  write 0.1 to 2.4 s after it was sent: over 50 ms it resyncs within 0.3 s of getting
         *  it, 13 to 20 ms waits for its short buffer, 0.9 to 1.9 s (rig, 2026-12-14; three
         *  phones, the HTC not measured). */
        private const val LATENCY_SETTLE_MS = 3_000L
        private const val READBACK_MS = 600L
        private const val POLL_MS = 100L

        private fun fmt(value: Double) = String.format(Locale.US, "%.1f", value)

        /** The end of a target's line: in which half of a shared turn it was heard, and how
         *  strongly. */
        private fun level(heard: Heard) = (heard.half?.let { ", in its pair (${if (it == ProbeSignal.Half.LOW) "lower" else "upper"} half)" } ?: "") +
            (heard.levelDb?.let { ", level ${fmt(it)} dB" } ?: "")

        private fun median(values: List<Int>): Double {
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid].toDouble() else (sorted[mid - 1] + sorted[mid]) / 2.0
        }

        /** [needed] of [lags] that lie within [span] of each other, or null if there are none. */
        private fun agreeing(lags: List<Int>, needed: Int, span: Int): List<Int>? {
            val sorted = lags.sorted()
            val from = (0..sorted.size - needed).firstOrNull { sorted[it + needed - 1] - sorted[it] <= span }
            return from?.let { sorted.subList(it, it + needed) }
        }

        private fun agree(lags: List<Int>, needed: Int, span: Int) = agreeing(lags, needed, span) != null
    }
}
