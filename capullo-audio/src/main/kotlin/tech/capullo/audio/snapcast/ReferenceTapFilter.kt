package tech.capullo.audio.snapcast

/** Id prefix of the silent second snapclient that app builds from before 2026-12-04 start while
 *  they calibrate from a listening phone: an instrument, not a speaker. No build makes one any
 *  more; a room may still hold such a phone. */
const val REFERENCE_TAP_PREFIX = "qctap-"

/** Drops every [REFERENCE_TAP_PREFIX] client from a server status, and a group that held nothing
 *  else. */
fun List<Group>.withoutReferenceTaps(): List<Group> = mapNotNull { group ->
    val kept = group.clients.filterNot { it.id.startsWith(REFERENCE_TAP_PREFIX) }
    when {
        kept.isEmpty() -> null
        kept.size == group.clients.size -> group
        else -> group.copy(clients = kept)
    }
}
