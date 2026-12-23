package tech.capullo.audio.calibration

/**
 * A client's pre-run state the calibrator may mutate: server-persisted latency AND volume
 * (percent + mute flag). Volume is part of the snapshot because a run mutes every speaker but
 * the one whose turn it is; without journaling it, a process death in a turn would strand a
 * whole room MUTED (snapserver persists client volume server-side, across restarts) with no
 * record of the originals.
 */
data class ClientSnapshot(
    val latencyMs: Int,
    val volumePercent: Int,
    val volumeMuted: Boolean,
)

/**
 * Durable record of the client state a calibration run is about to change, so a process death
 * mid-run (e.g. ColorOS killing the app when its own mic opens) can be undone. Both
 * `Client.SetLatency` and `Client.SetVolume` are server-persisted and survive server restarts,
 * so a run killed in a turn would otherwise leave a speaker muted, or at a latency the run had
 * not verified yet, forever with no record of the original.
 *
 * Contract: [save] the originals before the first mutating write; [clear] once the run has
 * finished (success or handled failure, both of which already restored/committed). If a journal
 * is still present at startup, the previous run died mid-flight — [recover] restores those
 * originals and clears it. Restore is UNCONDITIONAL (blind restore of pre-run state), never
 * compare-and-restore: the most probable crash state is a transient one that matches no durable
 * record, so any "restore only if unchanged" guard would refuse to act on exactly the state it
 * exists to fix. The host supplies the storage (it owns the filesystem); the lib only defines
 * the shape.
 */
interface CalibrationJournal {
    /** Persist the pre-run state of every client the run may touch. Returns false if the write
     *  did not durably land: the caller MUST NOT then mutate any client, since a subsequent
     *  crash would be unrecoverable. */
    fun save(originals: Map<String, ClientSnapshot>): Boolean

    /** The originals from an unfinished run, or null if none is journaled. */
    fun load(): Map<String, ClientSnapshot>?

    /** Drop the journal — the run finished and its writes are intentional. */
    fun clear()
}

/**
 * Undo a calibration run that a process death interrupted. If the journal still holds
 * originals, the previous run never reached its finally, so restore each client's pre-run
 * latency via [setLatency] and volume via [setVolume], then clear the journal. Call once at
 * host startup (after the server control connection is up) BEFORE any new run. Safe to call
 * when nothing is journaled (returns empty). Returns the restored client ids. [runLog] gets the
 * line that says so, after the lines of the run that died.
 *
 * The only cost of the blind restore is reverting a deliberate human tweak made between the
 * crash and the next start: visible, one-off, human-recoverable. Restoring an offline client is
 * fine: the server persists it and applies it on reconnect.
 */
suspend fun CalibrationJournal.recover(
    setLatency: suspend (clientId: String, latencyMs: Int) -> Unit,
    setVolume: suspend (clientId: String, muted: Boolean, percent: Int) -> Unit,
    runLog: CalibrationLog? = null,
): List<String> {
    val pending = load() ?: return emptyList()
    runLog.w(TAG, "recovering ${pending.size} client(s) from an interrupted run: ${pending.keys}")
    pending.forEach { (id, s) ->
        setLatency(id, s.latencyMs)
        setVolume(id, s.volumeMuted, s.volumePercent)
    }
    clear()
    return pending.keys.toList()
}

private const val TAG = "Calibration"
