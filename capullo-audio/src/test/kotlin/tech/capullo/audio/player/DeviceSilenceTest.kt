package tech.capullo.audio.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.audio.player.DeviceSilence.Cause
import tech.capullo.audio.player.DeviceSilence.Hold
import tech.capullo.audio.player.DeviceSilence.Status
import tech.capullo.audio.snapcast.Client
import tech.capullo.audio.snapcast.othersListening
import tech.capullo.audio.snapcast.testClient
import tech.capullo.audio.snapcast.testGroup

/**
 * The rules of [DeviceSilence] against a room: a broadcast that plays or not, this phone's
 * local snapclient, the other clients as the server reports them, and a system that may refuse
 * the audio focus. The room answers by cause (who is connected, who is muted), so "somebody else
 * listens" goes through the real [othersListening].
 */
class DeviceSilenceTest {

    private class Room(
        var playing: Boolean = true,
        var localRuns: Boolean = true,
        /** This phone listens to another phone's broadcast. */
        var joined: Boolean = false,
        var streamLocked: Boolean = false,
        var others: List<Client> = emptyList(),
        /** False while a call goes on: the system refuses the audio focus. */
        var systemGrantsFocus: Boolean = true,
    ) : DeviceSilence.Device {
        val me = "02:00:00:aa"
        var nowMs = 1_000_000L
        var settings = DeviceSilence.Settings()

        /** The sound comes out of this phone. */
        val soundHere get() = playing && localRuns

        fun minutesPass(min: Int, seconds: Int = 0) {
            nowMs += min * 60_000L + seconds * 1_000L
        }

        override fun session() = DeviceSilence.Session(
            playing = playing,
            audibleHere = localRuns,
            othersListen = (others.map { testGroup(it) } + testGroup(testClient(me, connected = localRuns)))
                .othersListening(me),
            mayPause = !(joined && streamLocked),
        )

        override fun goSilent() {
            localRuns = false
        }

        override fun comeBack(askedByUser: Boolean): Boolean {
            if (!askedByUser && !systemGrantsFocus) return false
            localRuns = true
            return true
        }

        override fun pauseBroadcast() {
            playing = false
        }

        override fun playBroadcast(askedByUser: Boolean): Boolean {
            if (!askedByUser && !systemGrantsFocus) return false
            playing = true
            return true
        }
    }

    private fun rules(room: Room) = DeviceSilence(room, { room.settings }, { room.nowMs })

    private val kitchen = testClient("kitchen")
    private val broadcaster = testClient("broadcaster")

    // --- what a disconnect does ---

    @Test
    fun `alone, a disconnect pauses the broadcast like a normal player`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertFalse(room.playing)
        assertTrue("the local client is not stopped by a pause", room.localRuns)
        assertEquals(Status(Hold.PAUSED, Cause.OUTPUT_DISCONNECTED), rules.status.value)
    }

    @Test
    fun `with a second listener the broadcast goes on and only this phone goes silent`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue(room.playing)
        assertFalse(room.soundHere)
        assertEquals(Status(Hold.SILENT, Cause.OUTPUT_DISCONNECTED), rules.status.value)
        assertTrue(rules.status.value.silentHere)
    }

    @Test
    fun `with only a muted second client a disconnect pauses the broadcast`() {
        val room = Room(others = listOf(testClient("kitchen", muted = true)))
        rules(room).onOutputDisconnected()
        assertFalse(room.playing)
    }

    @Test
    fun `a phone that listens alone to another phone's broadcast pauses it`() {
        // The broadcaster's own client is stopped (its speaker was released), so nobody else hears.
        val room = Room(joined = true, others = listOf(testClient("broadcaster", connected = false)))
        rules(room).onOutputDisconnected()
        assertFalse(room.playing)
    }

    @Test
    fun `a joined phone only goes silent when the broadcaster's phone plays too`() {
        val room = Room(joined = true, others = listOf(broadcaster))
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue(room.playing)
        assertFalse(room.soundHere)
        assertEquals(Hold.SILENT, rules.status.value.hold)
    }

    @Test
    fun `a joined phone with a locked stream only goes silent, even alone`() {
        val room = Room(joined = true, streamLocked = true)
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue("a locked stream is not this phone's to pause", room.playing)
        assertFalse(room.soundHere)
        assertEquals(Hold.SILENT, rules.status.value.hold)
    }

    /** The lock is about the phones that listen: the broadcaster pauses its own broadcast. */
    @Test
    fun `the broadcaster alone pauses its broadcast with the stream locked`() {
        val room = Room(streamLocked = true)
        rules(room).onOutputDisconnected()
        assertFalse(room.playing)
    }

    @Test
    fun `a disconnect while the broadcast is paused does nothing`() {
        val room = Room(playing = false, others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue(room.localRuns)
        assertEquals(Status.NONE, rules.status.value)
    }

    /** Another app has the audio focus: the local client is stopped already. */
    @Test
    fun `a disconnect while this phone makes no sound does nothing`() {
        val room = Room(localRuns = false)
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue(room.playing)
        assertEquals(Status.NONE, rules.status.value)
    }

    // --- Play ---

    @Test
    fun `Play after a pause by disconnect plays as usual`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertFalse("the press goes on to the player", rules.onPlayPressed())
        assertEquals(Status.NONE, rules.status.value)
    }

    @Test
    fun `Play while silent brings the sound back on this phone only and is used up`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        assertTrue("the broadcast plays already: the press must not go on", rules.onPlayPressed())
        assertTrue(room.soundHere)
        assertEquals(Status.NONE, rules.status.value)
        assertFalse("the next press is a normal one", rules.onPlayPressed())
    }

    @Test
    fun `Play while silent also plays a broadcast that somebody paused meanwhile`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.playing = false // the kitchen pressed Pause
        assertFalse("the press goes on, so the broadcast plays again", rules.onPlayPressed())
        assertTrue(room.localRuns)
    }

    /** A call goes on, but the user asked: Play is never refused. */
    @Test
    fun `Play brings the sound back even when a reconnect was refused`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.systemGrantsFocus = false
        rules.onOutputConnected()
        assertFalse("no sound into a call without a press", room.soundHere)
        assertEquals(Hold.SILENT, rules.status.value.hold)
        rules.onPlayPressed()
        assertTrue(room.soundHere)
    }

    // --- an output connects again ---

    @Test
    fun `a reconnect inside the time brings the sound back`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(9, seconds = 59)
        rules.onOutputConnected()
        assertTrue(room.soundHere)
        assertEquals(Status.NONE, rules.status.value)
    }

    @Test
    fun `a reconnect after the time changes nothing, and Play still works`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(10, seconds = 1)
        rules.onOutputConnected()
        assertFalse(room.soundHere)
        assertEquals(Hold.SILENT, rules.status.value.hold)
        assertTrue(rules.onPlayPressed())
        assertTrue(room.soundHere)
    }

    @Test
    fun `the time is the one in the settings`() {
        val room = Room(others = listOf(kitchen))
        room.settings = DeviceSilence.Settings(reconnectWindowMin = 2)
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(3)
        rules.onOutputConnected()
        assertFalse(room.soundHere)
    }

    @Test
    fun `with no limit a reconnect brings the sound back after hours`() {
        val room = Room(others = listOf(kitchen))
        room.settings = DeviceSilence.Settings(reconnectWindowMin = DeviceSilence.NO_RECONNECT_LIMIT)
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(600)
        rules.onOutputConnected()
        assertTrue(room.soundHere)
    }

    @Test
    fun `with the reconnect switch off a reconnect changes nothing`() {
        val room = Room(others = listOf(kitchen))
        room.settings = DeviceSilence.Settings(resumeOnReconnect = false)
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onOutputConnected()
        assertFalse(room.soundHere)
        assertEquals(Hold.SILENT, rules.status.value.hold)
    }

    @Test
    fun `a reconnect inside the time plays a broadcast that the disconnect paused`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(1)
        rules.onOutputConnected()
        assertTrue(room.soundHere)
        assertEquals(Status.NONE, rules.status.value)
    }

    @Test
    fun `a reconnect after the time does not play a paused broadcast`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(11)
        rules.onOutputConnected()
        assertFalse(room.playing)
    }

    @Test
    fun `a reconnect does not play a paused broadcast into a call`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.systemGrantsFocus = false
        rules.onOutputConnected()
        assertFalse(room.playing)
        assertEquals("still held: a later reconnect may play it", Hold.PAUSED, rules.status.value.hold)
    }

    @Test
    fun `an output that connects with nothing held does nothing`() {
        val room = Room(playing = false)
        val rules = rules(room)
        rules.onOutputConnected()
        assertFalse(room.playing)
    }

    /** Somebody played and paused again: that pause is theirs, not the disconnect's. */
    @Test
    fun `a reconnect does not play a broadcast that was played and paused again meanwhile`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.playing = true
        rules.onBroadcastPlaying()
        room.playing = false
        rules.onOutputConnected()
        assertFalse(room.playing)
    }

    @Test
    fun `a reconnect does not play a broadcast that was paused by request after the disconnect`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onUserPause() // the sleep timer of the broadcaster ended
        rules.onOutputConnected()
        assertFalse(room.playing)
    }

    @Test
    fun `the time counts from the last disconnect`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(30)
        rules.onPlayPressed()
        rules.onOutputDisconnected()
        room.minutesPass(5)
        rules.onOutputConnected()
        assertTrue(room.soundHere)
    }

    // --- the app is opened ---

    @Test
    fun `opening the app brings the sound back while silent`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.minutesPass(120)
        rules.onAppOpened()
        assertTrue(room.soundHere)
        assertEquals(Status.NONE, rules.status.value)
    }

    @Test
    fun `with the app switch off opening the app changes nothing`() {
        val room = Room(others = listOf(kitchen))
        room.settings = DeviceSilence.Settings(resumeOnAppOpen = false)
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onAppOpened()
        assertFalse(room.soundHere)
    }

    @Test
    fun `opening the app does not play a broadcast that the disconnect paused`() {
        val room = Room()
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onAppOpened()
        assertFalse(room.playing)
        assertEquals(Hold.PAUSED, rules.status.value.hold)
    }

    // --- a second event, the end of the session ---

    @Test
    fun `a second disconnect while silent changes nothing`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        room.others = emptyList() // the kitchen left; this phone is silent already
        rules.onOutputDisconnected()
        assertTrue("a silent phone does not pause the broadcast later", room.playing)
        assertEquals(Hold.SILENT, rules.status.value.hold)
    }

    @Test
    fun `the end of the session forgets the hold`() {
        val room = Room(others = listOf(kitchen))
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.reset()
        assertEquals(Status.NONE, rules.status.value)
        rules.onOutputConnected()
        assertFalse("nothing comes back after the end", room.localRuns)
    }

    // --- the sleep timer of a phone that listens to another phone ---

    @Test
    fun `the sleep timer of a phone that listens alone pauses the broadcast`() {
        val room = Room(joined = true)
        val rules = rules(room)
        rules.onSleepTimer()
        assertFalse(room.playing)
        assertEquals("a pause by the timer is not held", Status.NONE, rules.status.value)
    }

    @Test
    fun `the sleep timer only silences this phone when somebody else listens`() {
        val room = Room(joined = true, others = listOf(broadcaster))
        val rules = rules(room)
        rules.onSleepTimer()
        assertTrue(room.playing)
        assertFalse(room.soundHere)
        assertEquals(Status(Hold.SILENT, Cause.SLEEP_TIMER), rules.status.value)
    }

    @Test
    fun `the sleep timer only silences this phone when the stream is locked`() {
        val room = Room(joined = true, streamLocked = true)
        rules(room).onSleepTimer()
        assertTrue(room.playing)
        assertFalse(room.soundHere)
    }

    @Test
    fun `after the sleep timer only Play brings the sound back`() {
        val room = Room(joined = true, others = listOf(broadcaster))
        val rules = rules(room)
        rules.onSleepTimer()
        rules.onOutputConnected()
        rules.onAppOpened()
        assertFalse(room.soundHere)
        assertTrue(rules.onPlayPressed())
        assertTrue(room.soundHere)
    }

    /** The broadcast is paused when the timer ends: the phone must not play when it goes on. */
    @Test
    fun `the sleep timer silences this phone when the broadcast is paused`() {
        val room = Room(joined = true, playing = false)
        val rules = rules(room)
        rules.onSleepTimer()
        room.playing = true // the broadcaster pressed Play
        assertFalse(room.soundHere)
        assertEquals(Status(Hold.SILENT, Cause.SLEEP_TIMER), rules.status.value)
    }

    @Test
    fun `a sleep timer that ends after a disconnect ends the reconnect`() {
        val room = Room(joined = true, others = listOf(broadcaster))
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onSleepTimer()
        rules.onOutputConnected()
        assertFalse(room.soundHere)
        assertEquals(Status(Hold.SILENT, Cause.SLEEP_TIMER), rules.status.value)
    }

    @Test
    fun `a sleep timer that ends after a pause by disconnect silences this phone`() {
        val room = Room(joined = true)
        val rules = rules(room)
        rules.onOutputDisconnected()
        rules.onSleepTimer()
        rules.onOutputConnected()
        assertFalse(room.playing)
        room.playing = true // the broadcaster pressed Play
        assertFalse(room.soundHere)
    }
}
