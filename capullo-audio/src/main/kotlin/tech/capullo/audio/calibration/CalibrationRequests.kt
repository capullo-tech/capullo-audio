package tech.capullo.audio.calibration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * What a broadcaster that takes calibration requests from the phones listening to it says in its
 * stream metadata (key [METADATA_KEY]), which the server hands to every control connection.
 *
 * A client asks with a request id in its own state ([tech.capullo.audio.snapcast.DeviceState.calibrate]),
 * which the server hands to the broadcaster. The broadcaster answers each id once: [request] is the
 * last id it answered, [refused] why it did not run that one (null: it ran it). [state] is its
 * calibration as it goes, [paced]: what a client shows. A broadcaster without this key takes no
 * requests, and its clients offer no button.
 */
data class CalibrationOffer(
    val state: SyncCalibrator.State,
    val request: String? = null,
    val refused: String? = null,
) {
    fun toJson(): String = buildJsonObject {
        put(KEY_STATE, kindOf(state))
        textOf(state)?.let { put(KEY_TEXT, it) }
        request?.let { put(KEY_REQUEST, it) }
        refused?.let { put(KEY_REFUSED, it) }
    }.toString()

    companion object {
        const val METADATA_KEY = "calibration"

        /** A running calibration's progress goes out at most this often: each is a metadata push
         *  to every control connection. The start, the end and the answers go out at once. */
        const val PACE_MS = 4_000L

        private const val KEY_STATE = "state"
        private const val KEY_TEXT = "text"
        private const val KEY_REQUEST = "request"
        private const val KEY_REFUSED = "refused"

        /** The offer in [raw], the metadata's value; null when there is none or it is not one. */
        fun parse(raw: String?): CalibrationOffer? {
            if (raw.isNullOrEmpty()) return null
            val json = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            fun text(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val words = text(KEY_TEXT).orEmpty()
            val state = when (text(KEY_STATE)) {
                "running" -> SyncCalibrator.State.Running(words)
                "done" -> SyncCalibrator.State.Done(words)
                "partly" -> SyncCalibrator.State.Partly(words)
                "failed" -> SyncCalibrator.State.Failed(words)
                "idle" -> SyncCalibrator.State.Idle
                else -> return null
            }
            return CalibrationOffer(state, text(KEY_REQUEST), text(KEY_REFUSED))
        }

        /**
         * [states] for the metadata: a [SyncCalibrator.State.Running] at most once every [paceMs],
         * the latest one when it is due; every other state at once.
         */
        fun paced(states: Flow<SyncCalibrator.State>, paceMs: Long = PACE_MS): Flow<SyncCalibrator.State> = channelFlow {
            var gate: Job? = null
            states.collectLatest { state ->
                if (state is SyncCalibrator.State.Running) gate?.join()
                send(state)
                gate?.cancel()
                gate = launch { delay(paceMs) }
            }
        }

        private fun kindOf(state: SyncCalibrator.State) = when (state) {
            SyncCalibrator.State.Idle -> "idle"
            is SyncCalibrator.State.Running -> "running"
            is SyncCalibrator.State.Done -> "done"
            is SyncCalibrator.State.Partly -> "partly"
            is SyncCalibrator.State.Failed -> "failed"
        }

        private fun textOf(state: SyncCalibrator.State) = when (state) {
            SyncCalibrator.State.Idle -> null
            is SyncCalibrator.State.Running -> state.message
            is SyncCalibrator.State.Done -> state.summary
            is SyncCalibrator.State.Partly -> state.summary
            is SyncCalibrator.State.Failed -> state.reason
        }
    }
}

/**
 * A client's calibrate button: [ask] asks the broadcaster for an ultrasound run, and [state] is what
 * the client shows, the broadcaster's run as its [CalibrationOffer] says, or this phone's own word
 * on its request.
 *
 * A request id goes into the client's state through [send], and out again once the broadcaster has
 * answered it or after [ANSWER_TIMEOUT_MS]. The client sends its state again after every hello, so
 * an id left there would reach a broadcaster that starts again as a new request; the broadcaster
 * answers each id once, so the same id after a reconnect runs nothing.
 */
class CalibrationAsker(
    private val scope: CoroutineScope,
    private val send: (requestId: String?) -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString().substring(0, 8) },
) {
    private val _state = MutableStateFlow<SyncCalibrator.State?>(null)

    /** Null while the broadcaster takes no requests: then there is no button. */
    val state: StateFlow<SyncCalibrator.State?> = _state.asStateFlow()

    private var offer: CalibrationOffer? = null
    private var pending: String? = null
    private var broadcaster = ""
    private var timeout: Job? = null

    /** This phone's word, shown instead of the broadcaster's state: while a request waits, and
     *  after a refusal or no answer until the broadcaster's state moves on from [heldAgainst]. */
    private var note: SyncCalibrator.State? = null
    private var heldAgainst: SyncCalibrator.State? = null

    /** The broadcaster's latest offer; null when it has none, or this phone listens to none. */
    @Synchronized
    fun onOffer(next: CalibrationOffer?) {
        offer = next
        if (next == null) {
            takeBack()
            note = null
            _state.value = null
            return
        }
        if (pending != null && next.request == pending) {
            takeBack()
            note = next.refused?.let { SyncCalibrator.State.Failed("$broadcaster did not run it: $it") }
            heldAgainst = next.state
        } else if (pending == null && note != null && next.state != heldAgainst) {
            note = null
        }
        _state.value = note ?: next.state
    }

    /** Asks [broadcasterName]'s phone for a run. False, and nothing sent, when it takes no
     *  requests, a request already waits, or its calibration is running. */
    @Synchronized
    fun ask(broadcasterName: String): Boolean {
        val current = offer ?: return false
        if (pending != null || current.state is SyncCalibrator.State.Running) return false
        val id = newId()
        pending = id
        broadcaster = broadcasterName
        send(id)
        note = SyncCalibrator.State.Running("asked $broadcasterName for a calibration")
        _state.value = note
        timeout = scope.launch {
            delay(ANSWER_TIMEOUT_MS)
            synchronized(this@CalibrationAsker) {
                if (pending != id) return@launch
                takeBack()
                note = SyncCalibrator.State.Failed("$broadcasterName did not answer")
                heldAgainst = offer?.state
                _state.value = note
            }
        }
        return true
    }

    private fun takeBack() {
        timeout?.cancel()
        timeout = null
        if (pending == null) return
        pending = null
        send(null)
    }

    companion object {
        /** A broadcaster answers within about a second (one state notification, one metadata
         *  push); one that has not answered by then is not going to. */
        const val ANSWER_TIMEOUT_MS = 20_000L
    }
}
