package tech.capullo.audio.snapcast

import tech.capullo.lib_snapcast_android.SyncStats

/**
 * One per-second sync-stats sample emitted wait-free by the native [Snapclient] via
 * `lib-snapcast-android`'s [SyncStats] callback.
 *
 * Positive error = playing late relative to server time. The error is measured against the
 * player-reported DAC time, so it reads ~0 whenever snapclient believes itself synced — any
 * reported-vs-acoustic latency gap is invisible to it. Use the medians to detect non-convergence
 * after route/codec transitions, and [reportedOutputLatencyMs] to see what the player thinks the
 * output (e.g. BT A2DP) latency is.
 */
data class SnapclientStats(
    /** Sync error of the latest chunk, ms. */
    val chunkErrorMs: Double,
    /** Median sync error over the last 20 samples (sub-second window), ms. */
    val miniMedianErrorMs: Double,
    /** Median sync error over the last 100 samples (~seconds), ms. */
    val shortMedianErrorMs: Double,
    /** Median sync error over the last 500 samples (~tens of seconds), ms. */
    val medianErrorMs: Double,
    /** Fill count of the stats window; maxes out at [WINDOW], and starts over on a reconnect. */
    val statsWindowFill: Int,
    /** Player-reported output (DAC) latency, ms — on A2DP this is the BT stack's estimate. */
    val reportedOutputLatencyMs: Double,
    /** Net frames inserted/dropped for soft-sync since the previous sample. */
    val frameDelta: Int,
) {
    companion object {
        /** Samples in the native client's stats window (`client/stream.cpp`): about 6 s of audio. */
        const val WINDOW = 500

        /** Converts a native [SyncStats] snapshot from `lib-snapcast-android` into ms units. */
        fun fromNative(stats: SyncStats): SnapclientStats = SnapclientStats(
            chunkErrorMs = stats.chunkAgeMs,
            miniMedianErrorMs = stats.miniMedianMs,
            shortMedianErrorMs = stats.shortMedianMs,
            medianErrorMs = stats.medianMs,
            statsWindowFill = stats.bufferSize,
            reportedOutputLatencyMs = stats.dacLatencyMs,
            frameDelta = stats.frameDelta,
        )
    }
}
