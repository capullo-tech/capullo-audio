package tech.capullo.audio.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What a phone does when its earphones or its Bluetooth speaker go away while it plays, and what
 * brings the sound back.
 *
 * A normal player pauses there, because the sound would go on from the phone's own speaker. A
 * phone in a Snapcast session cannot always pause: other rooms may listen to the same broadcast.
 * So a disconnect is decided by who else listens:
 *  - nobody else: the broadcast pauses, as in a normal player ([Hold.PAUSED]);
 *  - somebody else, or this phone may not pause the broadcast (it listens to another phone's
 *    broadcast and the stream is locked): the broadcast goes on and only this phone goes silent
 *    ([Hold.SILENT]); its local snapclient stops.
 *
 * The end of a sleep timer on a phone that listens to another phone's broadcast is decided the
 * same way ([onSleepTimer]).
 *
 * Play on this phone always brings the sound back ([onPlayPressed]). A hold that a disconnect
 * caused has two more ways back, each with a switch in [Settings]: an output connects again
 * within a time ([onOutputConnected]), and the app is opened ([onAppOpened], only while silent:
 * opening the app does not start a broadcast that the disconnect paused).
 *
 * While [Hold.SILENT] the app shows Play (button, notification, lock screen), because that is
 * what the next press does on this phone, although the broadcast plays for the others.
 *
 * No Android type, so the rules run in a unit test (`DeviceSilenceTest`). All calls come on one
 * thread (the main thread in the apps); nothing here is synchronized. [status] may be collected
 * anywhere.
 */
class DeviceSilence(
    private val device: Device,
    private val settings: () -> Settings,
    /** A clock that does not jump, in milliseconds (`SystemClock.elapsedRealtime` in the apps). */
    private val nowMs: () -> Long,
    private val log: (String) -> Unit = {},
) {
    /** What this class holds back. */
    enum class Hold {
        NONE,

        /** The broadcast goes on for the others; this phone's local snapclient is stopped. */
        SILENT,

        /** The broadcast is paused, because nobody else listened. */
        PAUSED,
    }

    enum class Cause { OUTPUT_DISCONNECTED, SLEEP_TIMER }

    data class Status(val hold: Hold, val cause: Cause?) {
        /** This phone makes no sound although the broadcast may play: the app shows Play. */
        val silentHere: Boolean get() = hold == Hold.SILENT

        companion object {
            val NONE = Status(Hold.NONE, null)
        }
    }

    data class Settings(
        val resumeOnReconnect: Boolean = true,
        val resumeOnAppOpen: Boolean = true,
        /** Minutes after a disconnect in which a reconnect brings the sound back;
         *  [NO_RECONNECT_LIMIT] for any time. */
        val reconnectWindowMin: Int = DEFAULT_RECONNECT_WINDOW_MIN,
    )

    /** The session at the moment of an event, as the app knows it. */
    data class Session(
        /** The broadcast plays: this phone's own, or the one it listens to. */
        val playing: Boolean,
        /** This phone's local snapclient runs, so the sound comes out of this phone. */
        val audibleHere: Boolean,
        /** A client that is not this phone's is connected and not muted (`othersListening`). */
        val othersListen: Boolean,
        /** This phone may pause the broadcast. False on a phone that listens to another phone's
         *  broadcast while its stream is locked. */
        val mayPause: Boolean,
    )

    /** What the rules do to the phone; the app gives the real one. */
    interface Device {
        fun session(): Session

        /** Stops the local snapclient and gives up the audio focus, so that nothing but
         *  [comeBack] starts it again. The broadcast is not touched. */
        fun goSilent()

        /**
         * Starts the local snapclient again. With [askedByUser] false (an output connected) the
         * app must first get the audio focus and return false without a sound when the system
         * refuses it: a call is going on, and nothing would pause the sound again.
         */
        fun comeBack(askedByUser: Boolean): Boolean

        /** Pauses the broadcast for every listener, as the Pause button does. */
        fun pauseBroadcast()

        /** Plays the broadcast again, as the Play button does; false when refused, by the rule
         *  of [comeBack]. Only called with `askedByUser = false`: a Play press goes its usual way. */
        fun playBroadcast(askedByUser: Boolean): Boolean
    }

    private val _status = MutableStateFlow(Status.NONE)
    val status: StateFlow<Status> = _status.asStateFlow()

    private var disconnectedAtMs = 0L

    private val hold get() = _status.value.hold
    private val cause get() = _status.value.cause

    private fun set(hold: Hold, cause: Cause?, why: String) {
        log("$why -> $hold${cause?.let { " ($it)" }.orEmpty()}")
        _status.value = Status(hold, cause)
    }

    /**
     * The output is about to go away (`ACTION_AUDIO_BECOMING_NOISY`). Nothing happens when the
     * broadcast does not play or this phone makes no sound anyway. That covers a second
     * disconnect under a hold: a silent phone makes no sound, a paused broadcast does not play.
     */
    fun onOutputDisconnected() {
        val s = device.session()
        if (!s.playing || !s.audibleHere) return log("disconnect: no sound from this phone ($s)")
        disconnectedAtMs = nowMs()
        if (s.othersListen || !s.mayPause) {
            device.goSilent()
            set(Hold.SILENT, Cause.OUTPUT_DISCONNECTED, "disconnect ($s)")
        } else {
            set(Hold.PAUSED, Cause.OUTPUT_DISCONNECTED, "disconnect ($s)")
            device.pauseBroadcast()
        }
    }

    /** A Bluetooth or wired output connected: any one, not only the one that went away. */
    fun onOutputConnected() {
        if (hold == Hold.NONE || cause != Cause.OUTPUT_DISCONNECTED) return
        val st = settings()
        if (!st.resumeOnReconnect) return log("reconnect: switched off")
        val sinceMs = nowMs() - disconnectedAtMs
        if (st.reconnectWindowMin != NO_RECONNECT_LIMIT && sinceMs > st.reconnectWindowMin * 60_000L) {
            return log("reconnect: ${sinceMs / 1000} s after the disconnect, too late")
        }
        val back = if (hold == Hold.SILENT) {
            device.comeBack(askedByUser = false)
        } else {
            device.playBroadcast(askedByUser = false)
        }
        if (back) set(Hold.NONE, null, "reconnect") else log("reconnect: refused, still $hold")
    }

    /** The app came to the front. */
    fun onAppOpened() {
        if (hold != Hold.SILENT || cause != Cause.OUTPUT_DISCONNECTED) return
        if (!settings().resumeOnAppOpen) return log("app opened: switched off")
        device.comeBack(askedByUser = true)
        set(Hold.NONE, null, "app opened")
    }

    /**
     * Play asked on this phone: the app's button, the notification, the lock screen, an earbud
     * button. Not a Play that another listener sent.
     *
     * Returns true when the press is used up: the sound is back on this phone, and the broadcast
     * already plays for the others, so the caller must not pass the Play on. Returns false when
     * the caller plays as usual.
     */
    fun onPlayPressed(): Boolean {
        when (hold) {
            Hold.NONE -> return false
            Hold.PAUSED -> {
                set(Hold.NONE, null, "play")
                return false
            }
            Hold.SILENT -> {
                val playing = device.session().playing
                device.comeBack(askedByUser = true)
                set(Hold.NONE, null, "play")
                return playing
            }
        }
    }

    /**
     * Pause asked by a person or by a sleep timer, on any phone: not by this class. A broadcast
     * that a disconnect paused is from now on paused by that request, and a reconnect does not
     * play it. A silent phone stays silent.
     */
    fun onUserPause() {
        if (hold == Hold.PAUSED) set(Hold.NONE, null, "pause by request")
    }

    /** The broadcast plays again, whoever asked: a pause of this class is over. */
    fun onBroadcastPlaying() {
        if (hold == Hold.PAUSED) set(Hold.NONE, null, "broadcast plays")
    }

    /**
     * The sleep timer of a phone that listens to another phone's broadcast ended. It pauses the
     * broadcast when it plays and nobody else listens, as [onOutputDisconnected] does; that pause
     * is not held, so a reconnect does not play it. Otherwise only this phone goes silent, and
     * then only Play brings the sound back, not a reconnect and not the app.
     */
    fun onSleepTimer() {
        val s = device.session()
        if (s.playing && s.audibleHere && !s.othersListen && s.mayPause) {
            log("sleep timer: nobody else listens, the broadcast pauses ($s)")
            device.pauseBroadcast()
            return
        }
        if (hold != Hold.SILENT) device.goSilent()
        set(Hold.SILENT, Cause.SLEEP_TIMER, "sleep timer ($s)")
    }

    /** The session ended (the broadcast stopped, the phone left): nothing is held any more. */
    fun reset() {
        if (hold != Hold.NONE) set(Hold.NONE, null, "session ended")
    }

    companion object {
        /** [Settings.reconnectWindowMin] for "a reconnect brings the sound back at any time". */
        const val NO_RECONNECT_LIMIT = 0

        /**
         * Default of [Settings.reconnectWindowMin]. Proposed by the agent and accepted by the
         * owner on 2026-12-03 ("10 min default is ok"); not measured. Shorter, and earphones
         * that were only put down for a moment no longer bring the sound back; longer, and a
         * phone starts to play in earphones that were connected for something else.
         */
        const val DEFAULT_RECONNECT_WINDOW_MIN = 10

        /** The choices the apps offer for [Settings.reconnectWindowMin], in minutes. Proposed
         *  with the first app that used them (2026-12-03); not measured. */
        val RECONNECT_WINDOW_CHOICES_MIN = listOf(2, DEFAULT_RECONNECT_WINDOW_MIN, 30, NO_RECONNECT_LIMIT)
    }
}
