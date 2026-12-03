package tech.capullo.audio.snapcast

import tech.capullo.audio.calibration.SyncCalibrator

/**
 * Drops any legacy calibration reference-tap client from a server status.
 *
 * In-process [Snapclient] taps pre-volume PCM directly via [Snapclient.setPcmTap] without
 * registering a second client, so new builds never produce phantom tap entries. This filter
 * remains for mixed-version LANs where an older app still uses a subprocess reference tap.
 */
fun List<Group>.withoutReferenceTaps(): List<Group> = mapNotNull { group ->
    val kept = group.clients.filterNot { it.id.startsWith(SyncCalibrator.REFERENCE_TAP_PREFIX) }
    when {
        kept.isEmpty() -> null
        kept.size == group.clients.size -> group
        else -> group.copy(clients = kept)
    }
}
