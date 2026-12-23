package tech.capullo.audio.calibration

/**
 * The snapserver control surface the calibrator needs: set a client's latency, mute/unmute
 * it, and request a status refresh. [tech.capullo.audio.snapcast.SnapcastControlClient]
 * implements this in production; tests supply a fake so a run can be driven without a server.
 */
interface CalibrationControl {
    /** Set a client's server-persisted latency; returns the request id (or null if unsent). */
    suspend fun sendSetLatency(clientId: String, latencyMs: Int): Int?

    /** Mute/unmute a client (a run mutes every speaker but the one whose turn it is). */
    suspend fun sendSetVolume(clientId: String, muted: Boolean, percent: Int)

    /** Ask the server for a fresh status (so a read-back can observe the latest latencies). */
    suspend fun sendGetStatus()
}
