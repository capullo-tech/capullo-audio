package tech.capullo.audio.snapcast

import android.content.Context
import android.media.AudioManager
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import tech.capullo.audio.calibration.ReferencePcmRing
import tech.capullo.lib_snapcast_android.ChannelMode
import tech.capullo.lib_snapcast_android.ClientConfig
import tech.capullo.lib_snapcast_android.ClientState
import tech.capullo.lib_snapcast_android.SnapcastClient
import tech.capullo.lib_snapcast_android.SnapcastClientListener
import tech.capullo.lib_snapcast_android.SnapcastPcmTapListener
import tech.capullo.lib_snapcast_android.SyncStats
import java.util.UUID

/**
 * In-process Snapcast audio client backed by `lib-snapcast-android`'s JNI [SnapcastClient].
 *
 * Replaces the former `libsnapclient.so` subprocess, stdout parsing, `@snapclient_channel` abstract
 * socket, and `ReferenceTapProcess`:
 * - Connection state & 1 Hz sync stats arrive directly via structured JNI callbacks.
 * - Stereo / Left / Right channel routing switches live via [setChannel] without restarting audio.
 * - Pre-volume decoded PCM can be tapped dynamically via [setPcmTap] for room-mic calibration
 *   without spawning a second client or registering a phantom device on the server.
 * - While it runs it tells the server this phone's media volume and output ([DeviceState]), so
 *   that the broadcaster knows a phone whose volume is at 0.
 */
class Snapclient(private val context: Context) {

    private val lock = Any()

    // Oboe on every version: it drives AAudio from 8.1 and OpenSL ES below. snapcast's own
    // "opensl" player cannot work in this build: oboe, linked into the same library, defines
    // the global SL_IID_* symbols as null (it loads OpenSL ES itself and keeps private copies),
    // so that player's first GetInterface fails with SL_RESULT_PARAMETER_INVALID. Seen on an
    // Android 6.0.1 phone (HTC Desire 826), silent as a broadcaster and as a client.
    private val androidPlayer = "oboe"

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val rate: Int = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48_000
    private val fpb: Int = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0
    private val sampleFormat = "$rate:16:*"

    /**
     * Whether this client really hears the station, not whether a socket opened:
     * - [STARTING] until the first proof, [ERROR] once the link has failed and until it is proven again.
     * - [CONNECTED] only on proof that the link works both ways: the initial time sync with the
     *   server completed, or audio has played without a break for a full stats window (~6 s).
     */
    enum class ConnectionState { STARTING, CONNECTED, ERROR }

    private val _connectionState = MutableStateFlow(ConnectionState.STARTING)
    val connectionState = _connectionState.asStateFlow()

    // Buffered so slow collectors never stall the native stats worker; samples arrive ~1/s.
    private val _stats = MutableSharedFlow<SnapclientStats>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Per-second sync stats emitted directly from the native client; see [SnapclientStats]. */
    val stats = _stats.asSharedFlow()

    val storedHostId: String
        get() = localHostId(context)

    @Volatile private var nativeClient: SnapcastClient? = null

    @Volatile private var pcmTapRing: ReferencePcmRing? = null

    private val deviceState = DeviceStateReporter(context) { state -> nativeClient?.setClientState(state) }

    val isRunning: Boolean
        get() = nativeClient?.isRunning == true

    /** Asks the server's broadcaster for an ultrasound run under [requestId], through this
     *  client's state ([DeviceState.calibrate]); null takes the request back. Safe to call
     *  before or after [start]. See [tech.capullo.audio.calibration.CalibrationAsker]. */
    fun askCalibration(requestId: String?) = deviceState.ask(requestId)

    /** Switch live audio routing (`"stereo"`, `"left"`, `"right"`) without restarting playback. */
    fun setChannel(channel: String) {
        val mode = channelModeOf(channel)
        nativeClient?.setChannelMode(mode)
        Log.d(TAG, "Channel → $channel")
    }

    /**
     * Arms or disarms (pass `null`) a wait-free pre-volume PCM tap feeding [ring] directly from
     * this client's playback stream. Safe to call before or after [start].
     */
    fun setPcmTap(ring: ReferencePcmRing?) {
        pcmTapRing = ring
        val listener = ring?.let { r ->
            SnapcastPcmTapListener { pcm, length, sampleRate, bits, channels ->
                r.write(pcm, length, sampleRate, bits, channels)
            }
        }
        nativeClient?.setPcmTapListener(listener)
    }

    /**
     * Starts the in-process Snapcast client connecting to [scheme]://[snapserverAddress]:[snapserverPort].
     * Non-blocking: native Boost.Asio handles connection and automatic reconnection internally.
     *
     * [scheme] `tcp` dials the raw stream port; `ws`/`wss` dial snapserver's HTTP port and stream
     * over its `/stream` websocket, the only way through an HTTPS tunnel.
     */
    fun start(
        snapserverAddress: String = "localhost",
        snapserverPort: Int = 1604,
        audioChannel: String = "stereo",
        freshId: Boolean = false,
        scheme: String = "tcp",
    ) {
        stop()
        synchronized(lock) {
            _connectionState.value = ConnectionState.STARTING
            val hostId = loadHostId(freshId)
            val uri = serverUri(scheme, snapserverAddress, snapserverPort)
            val config = ClientConfig(
                uri = uri,
                hostId = hostId,
                playerName = androidPlayer,
                sampleFormat = sampleFormat,
                channelMode = channelModeOf(audioChannel),
                sampleRateHint = rate,
                framesPerBurstHint = fpb,
            )
            val client = SnapcastClient(
                config = config,
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        _connectionState.update { current -> connectionStateAfterState(state, message, current) }
                        if (state == ClientState.ERROR || (state == ClientState.DISCONNECTED && message.isNotEmpty())) {
                            Log.w(TAG, "Snapclient state=$state ($message)")
                        } else {
                            Log.d(TAG, "Snapclient state=$state ${message.ifEmpty { "" }}".trim())
                        }
                    }

                    override fun onTimeSynced(diffToServerMs: Double) {
                        _connectionState.update { current -> connectionStateAfterTimeSync(current) }
                        Log.d(TAG, "Snapclient time synced (diff=${diffToServerMs}ms)")
                    }

                    override fun onSyncStats(stats: SyncStats) {
                        val s = SnapclientStats.fromNative(stats)
                        _connectionState.update { current -> connectionStateAfterStats(s, current) }
                        _stats.tryEmit(s)
                        Log.i(
                            TAG,
                            "Stats sync med=${s.medianErrorMs}ms " +
                                "(mini=${s.miniMedianErrorMs} short=${s.shortMedianErrorMs}) " +
                                "reportedDac=${s.reportedOutputLatencyMs}ms " +
                                "fill=${s.statsWindowFill} frameDelta=${s.frameDelta}",
                        )
                    }
                },
            )
            pcmTapRing?.let { r ->
                client.setPcmTapListener { pcm, length, sampleRate, bits, channels ->
                    r.write(pcm, length, sampleRate, bits, channels)
                }
            }
            try {
                // Before the start, so that the first hello is followed by it; the native client
                // keeps it and sends it again after every reconnect.
                client.setClientState(deviceState.read())
                client.start()
                nativeClient = client
                deviceState.start()
                Log.i(TAG, "Snapclient started ($uri, player=$androidPlayer, channel=$audioChannel)")
            } catch (e: Exception) {
                Log.e(TAG, "Snapclient start failed: ${e.message}", e)
                runCatching { client.stop() }
                _connectionState.value = ConnectionState.ERROR
            }
        }
    }

    /** Stops the in-process Snapcast client cleanly and releases its audio output. */
    fun stop() {
        deviceState.stop()
        val client = synchronized(lock) {
            val c = nativeClient
            nativeClient = null
            c
        }
        if (client != null) {
            runCatching { client.setPcmTapListener(null) }
            runCatching { client.stop() }
                .onFailure { Log.w(TAG, "Snapclient stop error: ${it.message}") }
            Log.d(TAG, "Snapclient stopped")
        }
    }

    private fun loadHostId(fresh: Boolean = false): String {
        if (fresh) {
            context.getSharedPreferences("SNAPCAST_CLIENT_HOST_ID", Context.MODE_PRIVATE)
                .edit { remove("SNAPCAST_CLIENT_HOST_ID_PREFERENCE") }
        }
        return localHostId(context)
    }

    companion object {
        private const val TAG = "Snapclient"

        internal fun channelModeOf(channel: String): ChannelMode = when (channel.lowercase()) {
            "left" -> ChannelMode.LEFT
            "right" -> ChannelMode.RIGHT
            else -> ChannelMode.STEREO
        }

        /**
         * Next [ConnectionState] on a native [ClientState] transition.
         *
         * TCP connect (`CONNECTED`) and player start (`PLAYING`) prove nothing by themselves on a
         * lossy link that loops on time-sync timeouts; only [connectionStateAfterTimeSync] or a
         * full stats window ([connectionStateAfterStats]) promotes the state to [ConnectionState.CONNECTED].
         * A non-empty [message] on [ClientState.DISCONNECTED] indicates a transport/timeout fault
         * triggering reconnect (whereas an empty message is a clean intentional `stop()`).
         */
        internal fun connectionStateAfterState(
            state: ClientState,
            message: String,
            current: ConnectionState,
        ): ConnectionState = when (state) {
            ClientState.ERROR -> ConnectionState.ERROR
            ClientState.DISCONNECTED -> if (message.isNotEmpty()) ConnectionState.ERROR else current
            ClientState.CONNECTING, ClientState.CONNECTED, ClientState.PLAYING -> current
        }

        /** Initial 50 quick time syncs completed: bidirectional link is proven. */
        internal fun connectionStateAfterTimeSync(@Suppress("UNUSED_PARAMETER") current: ConnectionState): ConnectionState = ConnectionState.CONNECTED

        /** A full stats window (~6 s of unbroken audio) proves the link even when quick syncs are slow. */
        internal fun connectionStateAfterStats(stats: SnapclientStats, current: ConnectionState): ConnectionState = if (stats.statsWindowFill >= SnapclientStats.WINDOW) ConnectionState.CONNECTED else current

        /**
         * The snapserver URI a snapclient dials: `<scheme>://<host>:<port>`, an IPv6 host bracketed.
         * The port is always explicit: snapclient defaults `wss` to 1788, not 443.
         */
        internal fun serverUri(scheme: String, host: String, port: Int): String = "$scheme://${JoinUrl.authority(host, port)}"

        /**
         * The persistent hostId this device's snapclient registers with — equals its client id on
         * any snapserver (used to exclude self from connected-client counts). Generated + persisted
         * on first read so the UI has a stable self-id even before the first client run.
         */
        fun localHostId(context: Context): String {
            val prefs = context.getSharedPreferences("SNAPCAST_CLIENT_HOST_ID", Context.MODE_PRIVATE)
            return prefs.getString("SNAPCAST_CLIENT_HOST_ID_PREFERENCE", null) ?: run {
                val id = UUID.randomUUID().toString()
                prefs.edit { putString("SNAPCAST_CLIENT_HOST_ID_PREFERENCE", id) }
                id
            }
        }
    }
}
