package tech.capullo.audio.snapcast

/**
 * True when the client with [clientId] is this phone's own snapclient.
 *
 * [localHostId] is the phone's snapclient host id ([Snapclient.localHostId]). The server names a
 * client by its host id and adds `#<n>` for an instance other than 1, so the client id holds the
 * host id: the match is "contains", not "equals". An empty host id is "not known yet" and matches
 * no client; without that guard it would match every client, because every string holds "".
 *
 * This is the one place that says which client is local. Do not write the comparison inline.
 */
fun isLocalClientId(
    clientId: String,
    localHostId: String,
): Boolean = localHostId.isNotEmpty() && clientId.contains(localHostId)

/** [isLocalClientId] for a client as the server reports it. */
fun Client.isLocal(localHostId: String): Boolean = isLocalClientId(id, localHostId)
