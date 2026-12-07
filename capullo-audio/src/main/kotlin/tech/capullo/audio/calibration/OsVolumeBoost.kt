package tech.capullo.audio.calibration

import kotlin.math.roundToInt

/**
 * The device's own media-volume control (Android `AudioManager` / `STREAM_MUSIC` in production).
 * Abstracted so the boost state machine below is unit-testable off-device.
 */
interface DeviceVolume {
    /** Highest valid index for the media stream. Device-specific: 15 on most phones, but OEM
     *  builds vary wildly (160 on the ColorOS rig device), so targets are expressed in percent
     *  and converted here rather than hard-coded anywhere. */
    val maxIndex: Int
    fun current(): Int
    fun set(index: Int)
}

/**
 * What a boost holds: where the user had the volume, and where the boost put it. The second is
 * what tells the boost's own volume from one somebody set by hand since.
 */
data class OsVolumeHold(val preBoostIndex: Int, val boostedIndex: Int)

/**
 * Durable record of an unfinished boost, so a process death mid-boost is undone on the next start.
 * The server's [CalibrationJournal] cannot cover this: OS volume is not server state and no
 * `Client.SetVolume` read-back can observe it, so the boosted client owns its own recovery.
 */
interface OsVolumeJournal {
    /** Persist [hold]. Returns false if it did not durably land, in which case the caller must
     *  NOT boost — an un-journaled boost is unrecoverable and would leave a user's phone loud with
     *  no record of the original. */
    fun save(hold: OsVolumeHold): Boolean

    /** The record of an unfinished boost, or null if none is journaled. */
    fun load(): OsVolumeHold?

    /** Drop the journal — the boost has been released. */
    fun clear()
}

/**
 * Client-side OS media-volume boost for sync-calibration detectability, as a pure state machine.
 *
 * Why this exists: the snapclient's SW gain ([CalibrationControl.sendSetVolume]) is 100% by
 * default, so it has no headroom for a client that is simply too quiet — boosting it is a no-op
 * for the common case. The device's OS media volume is the knob that does have room, and it
 * drives a paired BT speaker as well as the built-in one (AVRCP absolute volume, rig-proven:
 * with SW pinned at 100, sweeping OS volume moved a speaker from below the z=9 attribution floor
 * to above it). See `SPEC-os-volume-boost.md`.
 *
 * LEASED, NOT LATCHED. [apply] arms a lease with an expiry sized to outlast the measurement round,
 * and the host calls [expireIfLapsed] from its own ticker. A server that crashes, is killed, or
 * loses the network simply stops sending leases and the boost undoes itself. An explicit "restore"
 * message could never cover those cases; here, doing nothing IS the restore. On a clean finish the
 * server still calls [release] so the volume drops immediately rather than at the end of the lease
 * window.
 *
 * THE VOLUME KNOB STAYS THE USER'S (2026-12-07, the owner's ruling after a calibration was turned
 * down by hand in a shared room). Three rules follow, and each replaces a behaviour that put the
 * measurement above the person holding the phone:
 *  - A phone at media volume 0 was muted by its user and is not boosted. It stays unmeasurable.
 *  - Once the volume is no longer where the boost put it, somebody changed it. [apply] then only
 *    keeps the lease alive: neither the same lease arriving again (the host re-sends it with every
 *    metadata change) nor a ramp step writes the volume a second time.
 *  - [release], [expireIfLapsed] and [recover] put the pre-boost volume back only while the
 *    volume is still where the boost put it. A volume set by hand is left as it is.
 *
 * Thread-safe by construction. The two callers genuinely differ: leases arrive on the host's
 * notification collector while the expiry failsafe runs on its own ticker, both on a pool
 * dispatcher, so relying on call-site confinement would leave the crash-safety path racing (a
 * ticker reading a stale expiry could restore mid-measurement, or collide with [release]). Every
 * entry point locks instead, which costs nothing at this call rate.
 */
class OsVolumeBoost(
    private val device: DeviceVolume,
    private val journal: OsVolumeJournal,
    /** Ceiling on how loud a boost may go. Auto-triggered runs should pass a lower cap than
     *  user-initiated ones: the boost is transient (~30 s), so the risk is peak startle. */
    private val capPercent: Int = 100,
) {

    private var hold: OsVolumeHold? = null

    /** The index the last [apply] asked for. It differs from [OsVolumeHold.boostedIndex] when
     *  the system limited the write, and it is what makes the same lease again cost nothing. */
    private var requestedIndex = 0
    private var leaseExpiryMs: Long = 0L

    val isBoosted: Boolean get() = synchronized(this) { hold != null }

    /**
     * Boost to [targetPercent] (clamped to the cap) and arm/extend the lease to
     * [nowMs] + [leaseMs]. Also the call for a lease that arrives again and for a ramp step: a
     * new target keeps the ORIGINAL pre-boost value, so a two-step ramp still restores to where
     * the user had it, and stepping up costs no settle time (no release-then-reacquire).
     *
     * The volume is written only while it is this boost's to write: not on a phone its user has
     * at 0, and not after somebody changed it during the boost (see the class comment).
     *
     * Returns true if this device holds a boost afterwards. False: the user has it muted, or the
     * pre-boost state could not be journaled; the device volume is then left untouched.
     */
    @Synchronized
    fun apply(targetPercent: Int, nowMs: Long, leaseMs: Long): Boolean {
        val held = hold
        val pre = held?.preBoostIndex ?: device.current()
        if (held == null && pre == 0) return false
        // Never quieter than the user's own setting: a "boost" that computes a lower index than
        // the current one (target below where they had it) must not turn their music down.
        val target = maxOf(indexFor(targetPercent), pre)
        if (held != null) {
            leaseExpiryMs = nowMs + leaseMs
            if (target == requestedIndex || device.current() != held.boostedIndex) return true
        }
        // Journaled before the write, with the index about to be written: a process that dies
        // between the two finds the volume at one of the two recorded values.
        if (!journal.save(OsVolumeHold(pre, target))) return held != null
        device.set(target)
        // Read back: the system may refuse or limit the write (Do Not Disturb, the safe-volume
        // limit of a headset), and a volume that differs from the record reads as set by hand.
        val written = device.current()
        if (written != target) journal.save(OsVolumeHold(pre, written))
        hold = OsVolumeHold(pre, written)
        requestedIndex = target
        leaseExpiryMs = nowMs + leaseMs
        return true
    }

    /**
     * End the boost now (the clean-finish path): the pre-boost volume comes back unless somebody
     * changed the volume during the boost. No-op when not boosted.
     */
    @Synchronized
    fun release() {
        val held = hold ?: return
        restore(held)
        hold = null
        leaseExpiryMs = 0L
    }

    /**
     * End the boost if the lease has lapsed — the failsafe for a server that stopped sending
     * leases (crashed, killed, network lost). Host calls this from a ticker. Returns true if the
     * boost ended here.
     */
    @Synchronized
    fun expireIfLapsed(nowMs: Long): Boolean {
        if (hold == null || nowMs < leaseExpiryMs) return false
        release()
        return true
    }

    /**
     * Undo a boost that a process death interrupted: if the journal still holds a record, the
     * previous run never released. Call once at app start, before any new boost. Returns true if
     * it put the pre-boost volume back.
     *
     * Not blind any more. The ruling for the server journal (restore without comparing, because
     * the likeliest interrupted state is one no durable record matches) was made for a journal
     * that held the pre-boost value alone. This one also holds the index the boost wrote, so the
     * interrupted states are recorded: still at the pre-boost value, at the boosted one, or
     * neither, and neither means a person set it. What stays unmatched is a write that the system
     * limited in the instant before the process died; that phone keeps the limited volume.
     */
    @Synchronized
    fun recover(): Boolean {
        val held = journal.load() ?: return false
        return restore(held)
    }

    /** Puts the pre-boost volume back if the volume is still the boost's, and drops the record. */
    private fun restore(held: OsVolumeHold): Boolean {
        val ours = device.current() == held.boostedIndex
        if (ours) device.set(held.preBoostIndex)
        journal.clear()
        return ours
    }

    private fun indexFor(targetPercent: Int): Int {
        val pct = targetPercent.coerceIn(0, capPercent)
        return (device.maxIndex * pct / 100.0).roundToInt().coerceIn(0, device.maxIndex)
    }
}
