package tech.capullo.audio.snapcast

import android.content.Context
import android.util.Log
import tech.capullo.audio.calibration.ProbeMixer
import tech.capullo.audio.player.SnapcastPcmFormat
import tech.capullo.lib_snapcast_android.JniPcmStreamConfig
import tech.capullo.lib_snapcast_android.ServerConfig
import tech.capullo.lib_snapcast_android.SnapcastServer
import java.io.File
import java.nio.ByteBuffer

/**
 * In-process Snapcast broadcast server backed by `lib-snapcast-android`'s JNI [SnapcastServer].
 *
 * Replaces the former subprocess + named FIFO + `snapserver.conf` + `libsnapcontrol.so` stack:
 * decoded PCM enters via [writePcm] straight into the native `JniPcmStream` lock-free ring buffer,
 * and metadata/transport JSON-RPC flows in-process through [SnapcastStreamControl].
 *
 * @param streamName the Snapcast stream's `name=` - the identity shown in the web player and to
 *   snapclients. Each app supplies its own (e.g. "QuantumCast", "Telecloud") so multiple capullo
 *   apps on one LAN stay distinguishable.
 * @param ports the TCP ports Snapserver binds. Default is the legacy fixed 1604/1605/1680; pass
 *   [SnapserverPorts.free] for a random consecutive stream/tcp/http block so multiple capullo apps
 *   coexist on one device. Read back off [ports] to wire NSD / the listen-in URL / the local
 *   snapclient / control client.
 */
class Snapserver(
    private val context: Context,
    val streamName: String = DEFAULT_STREAM_NAME,
    val ports: SnapserverPorts = SnapserverPorts.Fixed,
) {
    private val lock = Any()

    @Volatile private var nativeServer: SnapcastServer? = null

    @Volatile private var attachedControl: SnapcastStreamControl? = null

    /**
     * Adds a calibration's probes to the PCM as it enters the stream. Every write goes through
     * it, so its frame count is the stream's; it does nothing until a calibration plays.
     */
    val probes = ProbeMixer(SnapcastPcmFormat.SAMPLE_RATE_HZ, SnapcastPcmFormat.CHANNEL_COUNT)

    private val nativeOut = ProbeMixer.Out { buffer, offset, length ->
        nativeServer?.writePcm(streamName, buffer, offset, length) ?: 0
    }

    val isRunning: Boolean
        get() = nativeServer?.isRunning == true

    init {
        copyWebUiAsset()
        writeListenInfo()
    }

    /**
     * Starts the in-process Snapserver on its native Boost.Asio threads. Non-blocking and
     * idempotent: calling while already running is a no-op.
     */
    fun start(control: SnapcastStreamControl? = null) {
        synchronized(lock) {
            if (nativeServer?.isRunning == true) return
            val callback = control?.createCallback()
            val config = ServerConfig(
                dataDir = context.cacheDir.absolutePath,
                streamPort = ports.streamPort,
                controlPort = ports.tcpPort,
                httpPort = ports.httpPort,
                httpDocRoot = docRoot(context).absolutePath,
                codec = CODEC,
                sampleFormat = SAMPLE_FORMAT,
                // Snapserver persists muted=true in server.json and skips chunk delivery to
                // reconnecting muted clients; clear persisted muted flags while preserving
                // per-client latency calibration and volumes.
                clearMutedOnStart = true,
                jniStreams = listOf(
                    JniPcmStreamConfig(
                        name = streamName,
                        codec = CODEC,
                        sampleFormat = SAMPLE_FORMAT,
                        idleThresholdMs = DRYOUT_MS,
                        controlCallback = callback,
                    ),
                ),
            )
            val srv = SnapcastServer(config)
            control?.attach(srv)
            try {
                srv.start()
                nativeServer = srv
                attachedControl = control
                Log.i(TAG, "Snapserver started (stream=$streamName, ports=${ports.streamPort}/${ports.tcpPort}/${ports.httpPort})")
            } catch (e: Exception) {
                control?.detach()
                runCatching { srv.stop() }
                Log.e(TAG, "Failed to start Snapserver: ${e.message}", e)
                throw e
            }
        }
    }

    /**
     * Feeds [length] bytes of [SnapcastPcmFormat] PCM from direct [buffer] starting at [offset]
     * into the native `JniPcmStream` ring buffer. Returns bytes written, or `0` if not running or
     * the ring buffer is full.
     */
    fun writePcm(buffer: ByteBuffer, offset: Int = buffer.position(), length: Int = buffer.remaining()): Int {
        val srv = nativeServer ?: return 0
        if (!srv.isRunning || length <= 0) return 0
        return probes.write(buffer, offset, length, nativeOut)
    }

    /** Stops the in-process Snapserver cleanly and detaches any [SnapcastStreamControl]. */
    fun stop() {
        val srv: SnapcastServer?
        val ctl: SnapcastStreamControl?
        synchronized(lock) {
            srv = nativeServer
            ctl = attachedControl
            nativeServer = null
            attachedControl = null
        }
        ctl?.detach()
        if (srv != null) {
            runCatching { srv.stop() }
                .onFailure { Log.w(TAG, "Snapserver stop error: ${it.message}") }
            Log.d(TAG, "Snapserver stopped")
        }
    }

    // The served pages: the web player, and the join URL's landing page ([JoinUrl]) with this app
    // filled in as the one it offers. snapserver serves nested doc_root directories and maps a target
    // ending in '/' to that directory's index.html, so join/index.html answers `/join/`.
    private fun copyWebUiAsset() {
        val webuiDir = docRoot(context)
        try {
            webuiDir.mkdirs()
            context.assets.open("webui/index.html").use { input ->
                File(webuiDir, "index.html").outputStream().use { output -> input.copyTo(output) }
            }
            val join = context.assets.open("webui/join/index.html").use { it.readBytes().decodeToString() }
            File(webuiDir, "join").mkdirs()
            File(webuiDir, "join/index.html").writeText(JoinUrl.landingPage(join, context.packageName))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy WebUI: ${e.message}")
        }
    }

    // The stream port is random (see [SnapserverPorts.free]) and appears nowhere on the HTTP /
    // JSON-RPC surface - the web URL only exposes the HTTP port. A snapclient needs the raw-TCP stream
    // port, which a cross-network listener otherwise can't know. Publish the resolved ports as a tiny
    // `listen.json` in the served doc_root (next to index.html).
    private fun writeListenInfo() {
        try {
            val webuiDir = docRoot(context).apply { mkdirs() }
            File(webuiDir, "listen.json").writeText(
                """{"streamPort":${ports.streamPort},"tcpPort":${ports.tcpPort},"httpPort":${ports.httpPort}}""",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write listen.json: ${e.message}")
        }
    }

    companion object {
        const val DEFAULT_STREAM_NAME = "Capullo"

        /**
         * Snapserver's HTTP doc_root: the web player (`index.html`), `listen.json`, app-written
         * files like Telecloud's `webcfg.json`, and the published art (`art/`, see [SnapcastArtwork]).
         */
        fun docRoot(context: Context): File = File(context.filesDir, "webui")

        private const val CODEC = "pcm"
        private const val DRYOUT_MS = 10_000

        // How snapserver interprets the raw PCM the players write via writePcm(). SnapcastPcmFormat
        // owns it, and its stage() produces that PCM, so the two cannot drift apart.
        internal const val SAMPLE_FORMAT = SnapcastPcmFormat.SNAPCAST_SAMPLE_FORMAT
        private const val TAG = "Snapserver"
    }
}
