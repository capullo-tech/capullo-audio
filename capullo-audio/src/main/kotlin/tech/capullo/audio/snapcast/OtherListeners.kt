package tech.capullo.audio.snapcast

import tech.capullo.audio.calibration.SyncCalibrator

/**
 * True when somebody else listens to the broadcast: a client that is not this phone's own is
 * connected and not muted, in a group that is not muted.
 *
 * It decides whether a phone that loses its earphones pauses the broadcast or only goes silent
 * (see [tech.capullo.audio.player.DeviceSilence]). A wrong "true" only lets the stream run
 * unheard, because this phone is silent either way; a wrong "false" stops the music in another
 * room. So what is unclear counts as a listener: a client at volume 0 that is not muted, and
 * every client when [localId] is empty, because then none can be told to be this phone's.
 *
 * A web player counts. A calibration's reference tap does not: nobody hears it.
 *
 * [localId] is this phone's snapclient host id. The server's client id holds it and may add to
 * it, which is why the match is "contains", as everywhere else a client is told to be local.
 */
fun List<Group>.othersListening(localId: String): Boolean = any { group ->
    !group.muted && group.clients.any { client ->
        client.connected &&
            !client.config.volume.muted &&
            !client.id.startsWith(SyncCalibrator.REFERENCE_TAP_PREFIX) &&
            (localId.isEmpty() || !client.id.contains(localId))
    }
}
