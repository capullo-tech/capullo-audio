package tech.capullo.audio.lyrics

import tech.capullo.audio.snapcast.Group
import tech.capullo.audio.snapcast.isLocal

object LyricsTiming {

    /**
     * The player's position is what ExoPlayer hands the snapserver; the snapserver holds that
     * much audio before any client plays it (snapcast's default buffer, which this library keeps).
     */
    const val SNAPSERVER_BUFFER_MS = 1_000L

    /** One press of "earlier" or "later" for a song's own lyrics offset. */
    const val SONG_NUDGE_STEP_MS = 500L

    /**
     * How far behind the player's position this device's speaker is. The local snapclient plays a
     * configured latency earlier than the buffer, so that latency comes off. Not playing through a
     * local client (none connected yet, the speaker released to another app, or
     * [localHostId] not known) leaves the buffer.
     */
    fun autoDelayMs(groups: List<Group>, localHostId: String): Long {
        val local = groups.asSequence()
            .flatMap { it.clients }
            .firstOrNull { it.connected && it.isLocal(localHostId) }
        return SNAPSERVER_BUFFER_MS - (local?.config?.latency ?: 0)
    }

    fun lineIndex(lyrics: Lyrics, positionMs: Long, offsetMs: Long): Int = if (lyrics.synced) {
        Lrc.currentLineIndex(lyrics.lines, positionMs - offsetMs)
    } else {
        -1
    }

    /** The inverse of [lineIndex]: seeking here highlights the tapped line at once. */
    fun seekTarget(
        lineTimeMs: Long,
        offsetMs: Long,
    ): Long = (lineTimeMs + offsetMs).coerceAtLeast(0)
}
