package tech.capullo.audio

import android.content.Context
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tech.capullo.audio.contracts.MediaSourceProvider
import tech.capullo.audio.contracts.NowPlayingSource
import tech.capullo.audio.contracts.PlaybackController
import tech.capullo.audio.player.ExoMediaPlayback
import tech.capullo.audio.snapcast.SnapcastStreamControl
import tech.capullo.audio.snapcast.Snapserver

/**
 * The delivery engine's reusable core: consumes a [MediaSourceProvider] through the
 * [QueuePlaybackLoop] (`idAt → mediaRequestFor → play → onQueueAdvanced`), decodes the resolved item
 * through ExoPlayer, tees the PCM into the in-process [Snapserver], and publishes now-playing +
 * transport via [SnapcastStreamControl]. This owns the *player*; the app's `MediaSessionService`
 * owns the Android Service shell, notifications, and app-specific watchdog/UI.
 *
 * Broadcasting flow:  source → ExoPlayer(SnapcastRenderersFactory) → SnapcastPcmSink → Snapserver → LAN.
 *
 * @param streamName the Snapcast stream identity broadcast to web players and snapclients - each app
 *   supplies its own (e.g. "QuantumCast", "Telecloud") so instances stay distinguishable on a LAN.
 */
@UnstableApi
public class CapulloAudioEngine(
    private val context: Context,
    private val source: MediaSourceProvider,
    private val nowPlaying: NowPlayingSource,
    private val controller: PlaybackController,
    private val scope: CoroutineScope,
    private val streamName: String = Snapserver.DEFAULT_STREAM_NAME,
) {
    private var snapserver: Snapserver? = null
    private var playback: ExoMediaPlayback? = null
    private var loop: QueuePlaybackLoop? = null
    private var streamControl: SnapcastStreamControl? = null

    /** Bring up the in-process snapserver, playback loop, stream control, and metadata forwarding.
     *  Call before [play]/[playQueue]. */
    public fun startBroadcast(@Suppress("UNUSED_PARAMETER") parentJob: Job? = null) {
        val server = Snapserver(context, streamName).also { snapserver = it }
        val mediaPlayback = ExoMediaPlayback(context, server).also { playback = it }
        val playbackLoop = QueuePlaybackLoop(source, nowPlaying, mediaPlayback, scope)
            .also { loop = it }

        // The control reads the OVERLAID flow (source metadata + the engine's real clock).
        val control = SnapcastStreamControl(
            playbackLoop.nowPlaying,
            controller,
        ).also { streamControl = it }
        server.start(control)

        // Push every overlaid now-playing change out to web players / snapclients…
        scope.launch { playbackLoop.nowPlaying.collect { streamControl?.notifyPropertiesChanged() } }
        // …and keep the overlay fed by the source's own metadata emissions (new title/art post-fetch).
        scope.launch { nowPlaying.nowPlaying.collect { playbackLoop.republish() } }
    }

    /** Resolve [id] via the source and start decoding it - the app-driven selection path (radio). */
    public suspend fun play(id: String) {
        val l = loop ?: error("startBroadcast() must run before play()")
        l.play(id)
    }

    /** Start from the queue's current index and auto-advance through a finite playlist (Telecloud). */
    public suspend fun playQueue() {
        val l = loop ?: error("startBroadcast() must run before playQueue()")
        l.start()
    }

    public fun stop() {
        playback?.release()
        playback = null
        loop = null
        streamControl?.stop()
        streamControl = null
        snapserver?.stop()
        snapserver = null
    }
}
