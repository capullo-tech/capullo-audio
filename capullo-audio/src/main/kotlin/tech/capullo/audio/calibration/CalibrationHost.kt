package tech.capullo.audio.calibration

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.capullo.audio.snapcast.isLocalClientId

/**
 * Everything an app must assemble to offer the mic calibration, assembled once.
 *
 * **Why this exists.** Every app on this platform shares the same structure and differs only in its
 * audio source, so the ~120 lines of wiring around [SyncCalibrator] are duplicated by construction
 * rather than by accident. The visible symptom: telecloud renders the same control sheet as
 * quantumcast but passes no calibrate callback, so it silently has no calibration — not because
 * anyone decided against it, but because the button is the last one percent of a much larger job.
 * A host that has to be reproduced per app is a host that will not be.
 *
 * The app keeps what is genuinely app-shaped: where its journal files live, how it publishes
 * metadata, and which clients its server reports. Everything else — building the
 * calibrator, ordering the client list so this device is the reference, suppressing audio-focus
 * losses for the duration, mirroring state to the UI, logging the program material, undo, and
 * crash recovery — is identical everywhere and lives here.
 *
 * ## Reference PCM
 *
 * The calibration correlates a room recording against the exact PCM being played, and there are two
 * ways to hold that PCM: a BROADCASTER mirrors the buffers going into its [tech.capullo.audio.player.SnapcastPcmSink],
 * and a CLIENT arms the wait-free native PCM tap on its [tech.capullo.audio.snapcast.Snapclient]
 * ([tech.capullo.audio.snapcast.Snapclient.setPcmTap]). [ReferenceSource] is that choice, and it is
 * the app's to make because only the app knows which role it is in.
 */
class CalibrationHost(
    private val context: Context,
    /** Live server control. Null when no connection is up, which fails the run with a clear reason
     *  rather than throwing. */
    private val control: () -> CalibrationControl?,
    /** The connected clients as the server currently reports them, in any order. */
    private val connectedClients: () -> List<SyncCalibrator.CalClient>,
    /**
     * Every client's latency the server knows about, INCLUDING disconnected ones.
     *
     * Deliberately not derived from [connectedClients]. This feeds the run's read-back, which
     * confirms each latency write actually landed, and the ids it checks are whatever the run
     * wrote to. A client that drops mid-run is still in that set, so filtering to connected
     * clients would make its entry read as null, and a normal disconnect would be reported as
     * "read-back FAILED" — a fault where there was none. Snapcast keeps disconnected clients in
     * its status with their last known values, which is exactly what is wanted here.
     */
    private val clientLatencies: () -> Map<String, Int>,
    /** This device's own snapclient id. The reference speaker is always this device, because its
     *  sink is the one co-located with the microphone. */
    private val localClientId: () -> String,
    /** Arms a reference PCM source for the ring and returns the disarm action, or null when this
     *  device has none. See [ReferenceSource]. */
    private val reference: ReferenceSource,
    /** Broadcasts an OS-volume boost lease. The knob for targets already at full SW gain; null
     *  simply leaves such a target unboostable. */
    private val publishOsBoost: (suspend (Map<String, Int>, Long) -> Unit)? = null,
    /** Called with true for the duration of a run. ColorOS signals a focus loss when this app's own
     *  recorder opens, which would stop the local snapclient — the reference speaker — mid
     *  measurement. */
    private val suppressAudioFocusLosses: (Boolean) -> Unit = {},
    /** A one-line description of what is playing, polled during a run. The correlation is a matched
     *  filter against the broadcast PCM, so program material is a real variable: sustained or tonal
     *  music self-correlates and throws ghosts at fixed lags. Without it, run-to-run spread cannot
     *  be separated into "the room" versus "the song that happened to be playing". */
    private val nowPlaying: (() -> String)? = null,
    /** Asks the server for fresh status once a run has written its latencies, so the UI stops
     *  showing stale values. */
    private val refreshStatus: (suspend () -> Unit)? = null,
    private val journal: CalibrationJournal? = null,
    private val history: CalibrationHistory? = null,
    private val volumeUndo: VolumeUndo? = null,
    /** Gets what the host and the calibrator log, as a record that outlives logcat: refusals,
     *  the track that played, every line of the run. See [CalibrationLog]. */
    private val runLog: CalibrationLog? = null,
    /** What the ultrasound runs learned per speaker. The app reports through [forgetSpeaker]
     *  when a client connects again (this device's own is ignored there) and [forgetAllSpeakers]
     *  when this device's output changes. See [AlignmentMemory] and [startFresh]. */
    private val alignment: AlignmentMemory? = null,
    /** The app's switch: false leaves every phone's volume as it is during an ultrasound run.
     *  Read at the start of each run. */
    private val raiseVolumes: () -> Boolean = { true },
    /** The media volume an ultrasound run asks every phone for, in percent: the app's setting.
     *  Read at the start of each run. */
    private val boostCeilingPercent: () -> Int = { UltrasoundCalibrator.DEFAULT_BOOST_CEILING_PERCENT },
    /**
     * Sets a client to play only the stream's "left" or "right" channel, or "stereo", as the
     * app's own channel control does (its name's `[L]`/`[R]`/`[S]` tag, and this device's player
     * directly for its own client), sent in order on the control connection. With it, an
     * ultrasound run measures two speakers per turn ([UltrasoundCalibrator]); a crash recovery
     * puts their tags back. Null: one speaker per turn.
     */
    private val setChannel: (suspend (clientId: String, channel: String) -> Unit)? = null,
) {

    /** Arms a reference PCM source, returning the action that disarms it, or null when this device
     *  cannot produce one. Implementations are trivial; the decision is not, which is why it stays
     *  with the app. */
    fun interface ReferenceSource {
        fun arm(ring: ReferencePcmRing): (() -> Unit)?
    }

    private val _state = MutableStateFlow<SyncCalibrator.State>(SyncCalibrator.State.Idle)

    /** Mirrors the running calibration for the UI. Idle between runs. */
    val state: StateFlow<SyncCalibrator.State> = _state.asStateFlow()

    private var job: Job? = null

    /** The writes of [startFresh]; apart from [job], so that [stop] never cuts them half-way. */
    private var freshJob: Job? = null

    /** True while a run is in progress; a second [start] is ignored rather than queued. */
    val isRunning: Boolean get() = job?.isActive == true

    /** Why [stop] ended the run in progress; null for a run that nobody stopped. */
    @Volatile private var stopReason: String? = null

    /** Speakers the app asked to forget while a run went on: the run's end would remember them
     *  again from what it measured before, so they are forgotten once more after it. */
    private val forgottenDuringRun: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile private var allForgottenDuringRun = false

    /**
     * Stops the run in progress and publishes [reason] as its failure, in words the user can act
     * on. No-op without a run.
     *
     * For an event that makes the measurement worthless while it runs: this phone's earphones or
     * speaker disconnect, and this phone is the reference speaker. The run is cancelled, so what
     * it wrote is put back by the calibrator's own `finally` blocks, and [state] shows the last
     * step until they are through and then [reason].
     */
    fun stop(reason: String) {
        val running = job?.takeIf { it.isActive } ?: return
        runLog.w(TAG, "calibrate stopped: $reason")
        stopReason = reason
        running.cancel()
    }

    /**
     * Publish a refusal the HOST decided on, so app-level guards share one state flow with the
     * run itself.
     *
     * Some reasons a calibration cannot start are the app's knowledge, not this class's: whether
     * RECORD_AUDIO was granted, and whether this device is in a role that can produce reference
     * PCM at all. Without this they would have to publish through a second channel, and the UI
     * would show "idle" while the app believed it had reported a failure.
     *
     * Refusals are logged as well as published, because they fire BEFORE any calibrator exists —
     * a silent return produces a run with no log output whatsoever, indistinguishable from a lost
     * intent, and that has cost real debugging time on the rig.
     */
    fun refuse(reason: String) {
        runLog.w(TAG, "calibrate refused: $reason")
        _state.value = SyncCalibrator.State.Failed(reason)
    }

    /**
     * Start a calibration in [scope], or publish a [SyncCalibrator.State.Failed] naming the reason
     * it cannot start.
     *
     * With [probes], the mixer of this device's broadcast server, the run is the ultrasound one
     * ([UltrasoundCalibrator]): each speaker in turn plays probes mixed into the stream. Nothing
     * follows it: when the microphone finds no probe of this device's own speaker, the run says
     * so and ends. Without [probes] (this device does not broadcast) it is the run that
     * correlates the room against the music ([SyncCalibrator]).
     *
     * The guards fail LOUDLY on purpose. They run before the calibrator exists, so a silent return
     * produces a run with no log output at all — indistinguishable from a lost intent, and it has
     * cost real debugging time on the rig.
     */
    fun start(scope: CoroutineScope, probes: ProbeMixer? = null) {
        if (isRunning) {
            runLog.w(TAG, "calibrate ignored: a run is already in progress")
            return
        }
        if (freshJob?.isActive == true) {
            runLog.w(TAG, "calibrate ignored: start fresh is still writing")
            return
        }
        fun fail(reason: String) {
            runLog.w(TAG, "calibrate refused: $reason")
            _state.value = SyncCalibrator.State.Failed(reason)
        }
        val ctl = control() ?: return fail("no server control connection")
        val localId = localClientId().takeIf { it.isNotEmpty() }
            ?: return fail("local snapclient id unknown")
        val connected = connectedClients()
        // The reference is THIS DEVICE: its sink is the one co-located with the microphone, so its
        // arrival is the fixed point everything else is measured against.
        val self = connected.firstOrNull { isLocalClientId(it.id, localId) }
            ?: return fail("local snapclient not connected")
        val ordered = listOf(self) + connected.filter { it.id != self.id }
        if (ordered.size < 2) return fail("need a second connected client to calibrate against")

        var disarm: (() -> Unit)? = null
        val runState: StateFlow<SyncCalibrator.State>
        val calibrate: suspend () -> Unit
        if (probes != null) {
            val ultrasound = UltrasoundCalibrator(
                mixer = probes,
                openCapture = { MicCapture(context).open() },
                control = ctl,
                readLatencies = { clientLatencies() },
                journal = journal,
                memory = alignment,
                history = history,
                publishOsBoost = publishOsBoost,
                raiseVolumes = raiseVolumes(),
                boostCeilingPercent = boostCeilingPercent(),
                runLog = runLog,
                setChannel = setChannel,
            )
            runState = ultrasound.state
            calibrate = { ultrasound.calibrate(ordered) }
        } else {
            val music = SyncCalibrator(
                tapArm = { ring ->
                    disarm?.invoke()
                    disarm = if (ring != null) {
                        // A null here means the app cannot produce reference PCM after all. Say
                        // so rather than letting the run continue against a ring nothing feeds,
                        // which surfaces minutes later as "baseline measurement failed" and sends
                        // the reader looking at the microphone instead of at the missing reference.
                        reference.arm(ring)
                            ?: run {
                                runLog.w(TAG, "no reference source armed — the run will find silence")
                                null
                            }
                    } else {
                        null
                    }
                },
                mic = MicCapture(context),
                control = ctl,
                readLatencies = { clientLatencies() },
                journal = journal,
                history = history,
                volumeUndo = volumeUndo,
                publishOsBoost = publishOsBoost,
                runLog = runLog,
            )
            runState = music.state
            calibrate = { music.calibrate(ordered) }
        }
        stopReason = null
        job = scope.launch {
            val mirror = launch { runState.collect { _state.value = it } }
            val trackLog = nowPlaying?.let { now ->
                launch {
                    var last = ""
                    while (true) {
                        val s = now()
                        if (s != last) {
                            runLog.i(TAG, "track: $s")
                            last = s
                        }
                        delay(TRACK_POLL_MS)
                    }
                }
            }
            suppressAudioFocusLosses(true)
            try {
                calibrate()
            } finally {
                // Every way out, a stop included: the app's view of the clients is then the
                // server's, mutes and tags as the run left them.
                withContext(NonCancellable) { refreshStatus?.invoke() }
                suppressAudioFocusLosses(false)
                // Belt and braces: tapArm(null) already disarmed, but a death between arming and
                // the calibrator's own finally would otherwise leave a client-side reference tap
                // connected to the server for the lifetime of the process — and a stray tap is a
                // phantom client that disables the balance on the NEXT run rather than this one.
                disarm?.invoke()
                disarm = null
                mirror.cancel()
                trackLog?.cancel()
                stopReason?.let { _state.value = SyncCalibrator.State.Failed(it) }
                if (allForgottenDuringRun) alignment?.forgetAll() else forgottenDuringRun.forEach { alignment?.forget(it) }
                allForgottenDuringRun = false
                forgottenDuringRun.clear()
            }
        }
    }

    /**
     * A speaker's client connected again: it may play through another output now, so what the
     * ultrasound runs learned about it no longer holds. Not for this device's own client: it
     * leaves the server when the broadcast pauses and says hello again on play, and a change of
     * its output comes through [forgetAllSpeakers]. Forgotten there, the reference's record would
     * go with every pause, and the next run would take every speaker as new (rig, 2026-12-15).
     * File I/O: call off the main thread.
     */
    fun forgetSpeaker(clientId: String) {
        if (clientId == localClientId()) return
        alignment?.forget(clientId)
        if (isRunning) forgottenDuringRun += clientId
    }

    /** This device's own output changed: every speaker was measured against it. Which speakers
     *  follow their channel tags does not depend on it and is kept. File I/O: call off the main
     *  thread. */
    fun forgetAllSpeakers() {
        alignment?.forgetAll()
        if (isRunning) allForgottenDuringRun = true
    }

    /**
     * Start fresh: forgets what the ultrasound runs learned about every speaker, the speakers
     * seen to follow their channel tags included, and sets the latency of every connected
     * speaker to 0, this device's own included, so that the next run measures each of them as
     * new. Only on the device that broadcasts ([broadcasting]): the memory lives there, and a
     * device listening to another's broadcast would reset that device's room. Not while a run
     * is in progress. Returns true when it was started; a refusal is published on [state].
     */
    fun startFresh(scope: CoroutineScope, broadcasting: Boolean): Boolean {
        if (isRunning || freshJob?.isActive == true) {
            runLog.w(TAG, "start fresh ignored: a run is in progress")
            return false
        }
        if (!broadcasting) {
            refuse("start fresh works on the phone that broadcasts")
            return false
        }
        val ctl = control() ?: run {
            refuse("start fresh: no server control connection")
            return false
        }
        val ids = connectedClients().map { it.id }.filterNot { it.startsWith(SyncCalibrator.REFERENCE_TAP_PREFIX) }
        alignment?.forgetAll()
        alignment?.forgetFollowers()
        runLog.i(TAG, "start fresh: every speaker forgotten, latency 0 for ${ids.size} speaker(s)")
        _state.value = SyncCalibrator.State.Idle
        freshJob = scope.launch {
            // All or none: a half-reset room is worse than either.
            withContext(NonCancellable) { ids.forEach { ctl.sendSetLatency(it, 0) } }
            refreshStatus?.invoke()
        }
        return true
    }

    /** True when [undoBalance] has volumes to put back. */
    fun canUndoBalance(): Boolean = volumeUndo?.load() != null

    /** Put back the volumes the last balance overwrote; returns the clients restored. */
    suspend fun undoBalance(): List<String> {
        val ctl = control() ?: return emptyList()
        val previous = volumeUndo?.load() ?: return emptyList()
        runLog.i(TAG, "undoing balance for ${previous.size} client(s): $previous")
        previous.forEach { (id, pct) -> ctl.sendSetVolume(id, muted = false, percent = pct) }
        volumeUndo.clear()
        return previous.keys.toList()
    }

    /**
     * Undo a run that a process death interrupted. Call once at host startup, after the control
     * connection is up and BEFORE any new run — a killed pair round can leave a client muted or
     * sitting at latency−probe, and only the journal knows what it was before.
     */
    suspend fun recoverInterrupted(): List<String> {
        val j = journal ?: return emptyList()
        val ctl = control() ?: return emptyList()
        return SyncCalibrator.recover(
            j,
            { id, latencyMs -> ctl.sendSetLatency(id, latencyMs) },
            { id, muted, percent -> ctl.sendSetVolume(id, muted, percent) },
            runLog,
            setChannel,
        )
    }

    companion object {
        private const val TAG = "SyncCalibrator"
        private const val TRACK_POLL_MS = 5_000L
    }
}
