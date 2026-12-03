package tech.capullo.audio.snapcast

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.capullo.audio.snapcast.Snapclient.ConnectionState
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.CONNECTED
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.ERROR
import tech.capullo.audio.snapcast.Snapclient.ConnectionState.STARTING
import tech.capullo.lib_snapcast_android.ClientState

class SnapclientConnectionStateTest {

    private sealed class Event {
        data class State(val state: ClientState, val message: String = "") : Event()
        data class Stats(val fill: Int) : Event()
        data object TimeSynced : Event()
    }

    private fun states(vararg events: Event, from: ConnectionState = STARTING): List<ConnectionState> {
        var state = from
        return events.map { ev ->
            state = when (ev) {
                is Event.State -> Snapclient.connectionStateAfterState(ev.state, ev.message, state)
                is Event.Stats -> Snapclient.connectionStateAfterStats(
                    SnapclientStats(0.0, 0.0, 0.0, 0.0, ev.fill, 88.0, 0),
                    state,
                )
                Event.TimeSynced -> Snapclient.connectionStateAfterTimeSync(state)
            }
            state
        }
    }

    @Test
    fun `a join is connected when the time sync completes, not when the socket opens`() {
        assertEquals(
            listOf(STARTING, STARTING, STARTING, STARTING, CONNECTED),
            states(
                Event.State(ClientState.CONNECTING),
                Event.State(ClientState.CONNECTED),
                Event.State(ClientState.PLAYING, "pcm 48000:16:2"),
                Event.Stats(fill = 1),
                Event.TimeSynced,
            ),
        )
    }

    @Test
    fun `a reconnect loop on a lossy link never reads as connected`() {
        val turn = arrayOf(
            Event.State(ClientState.CONNECTING),
            Event.State(ClientState.CONNECTED),
            Event.State(ClientState.PLAYING, "pcm 48000:16:2"),
            Event.Stats(fill = 6),
            Event.State(ClientState.DISCONNECTED, "Connection timed out"),
        )
        val seen = states(*turn, *turn, *turn)
        assertEquals(emptyList<ConnectionState>(), seen.filter { it == CONNECTED })
        assertEquals(listOf(STARTING, ERROR), seen.distinct())
    }

    @Test
    fun `a hello that times out fails the link`() {
        assertEquals(
            listOf(STARTING, ERROR),
            states(
                Event.State(ClientState.CONNECTED),
                Event.State(ClientState.DISCONNECTED, "Connection timed out"),
            ),
        )
    }

    @Test
    fun `a clean intentional stop does not mark the state as error`() {
        assertEquals(
            listOf(CONNECTED),
            states(Event.State(ClientState.DISCONNECTED, ""), from = CONNECTED),
        )
    }

    @Test
    fun `a link that failed is connected again only on new proof`() {
        assertEquals(
            listOf(ERROR, ERROR, ERROR, CONNECTED),
            states(
                Event.State(ClientState.DISCONNECTED, "Connection reset by peer"),
                Event.State(ClientState.CONNECTED),
                Event.Stats(fill = 74),
                Event.TimeSynced,
                from = CONNECTED,
            ),
        )
    }

    @Test
    fun `unbroken audio proves a link whose time sync is still running`() {
        assertEquals(
            listOf(STARTING, STARTING, STARTING, CONNECTED),
            states(
                Event.State(ClientState.CONNECTED),
                Event.Stats(fill = 192),
                Event.Stats(fill = 452),
                Event.Stats(fill = 500),
            ),
        )
    }
}
