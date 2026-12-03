package tech.capullo.audio.snapcast

/** A client as the server reports it, with only what the tests look at. */
internal fun testClient(id: String, connected: Boolean = true, muted: Boolean = false, percent: Int = 100) = Client(
    config = ClientConfig(instance = 1, latency = 0, name = id, volume = Volume(muted, percent)),
    connected = connected,
    host = Host(arch = "", ip = "", mac = "", name = id, os = ""),
    id = id,
    lastSeen = LastSeen(0, 0),
    snapclient = SnapClient(name = "Snapclient", protocolVersion = 2, version = ""),
)

internal fun testGroup(vararg clients: Client, muted: Boolean = false) = Group(clients = clients.toList(), id = "g-" + clients.joinToString("-") { it.id }, muted = muted, name = "", streamId = "s")
