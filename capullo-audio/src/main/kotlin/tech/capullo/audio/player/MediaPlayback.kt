package tech.capullo.audio.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import tech.capullo.audio.contracts.MediaRequest
import tech.capullo.audio.snapcast.Snapserver

/**
 * Engine-internal seam over the Media3 player.
 *
 * The contract-consuming queue-advance loop (`QueuePlaybackLoop`) talks to this instead of ExoPlayer
 * directly, so that loop can be unit-tested on the JVM with a fake.
 */
internal interface MediaPlayback {
    /** Resolve a neutral [request] into a Media3 `MediaItem` and start decoding it into the server. */
    fun play(request: MediaRequest)

    /** Live playback position (ms). The engine owns this clock; the loop overlays it onto NowPlaying. */
    val positionMs: Long

    /** Live playing/paused state; likewise overlaid onto the source's NowPlaying. */
    val isPlaying: Boolean

    /** Invoked when the current item finishes (`STATE_ENDED`) so a finite playlist can auto-advance. */
    var onEnded: (() -> Unit)?

    /** Invoked when `isPlaying` flips so the overlay can be re-published to snapclients / web players. */
    var onStateChanged: (() -> Unit)?

    /** Release the player and close the PCM sink. */
    fun release()
}

/** Adapts a neutral [MediaRequest] into a Media3 [MediaItem] - the one place Media3 meets the SPI. */
@UnstableApi
internal fun MediaRequest.toMediaItem(): MediaItem = MediaItem.Builder()
    .setUri(uri)
    .apply { mimeType?.let { setMimeType(it) } }
    .build()

/**
 * The real [MediaPlayback]: an ExoPlayer whose PCM is teed directly into [server] via
 * [SnapcastRenderersFactory]/[SnapcastPcmSink].
 */
@UnstableApi
internal class ExoMediaPlayback(
    private val context: Context,
    private val server: Snapserver,
) : MediaPlayback {

    private var exoPlayer: ExoPlayer? = null
    private var pcmSink: SnapcastPcmSink? = null

    override var onEnded: (() -> Unit)? = null
    override var onStateChanged: (() -> Unit)? = null

    override val positionMs: Long get() = exoPlayer?.currentPosition ?: 0L
    override val isPlaying: Boolean get() = exoPlayer?.isPlaying ?: false

    override fun play(request: MediaRequest) {
        releasePlayer()

        val sink = SnapcastPcmSink(server).also { pcmSink = it }

        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(10_000)
            .setUserAgent("capullo-audio")
            .apply { if (request.headers.isNotEmpty()) setDefaultRequestProperties(request.headers) }
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .build()

        val player = ExoPlayer.Builder(context, SnapcastRenderersFactory(context, sink))
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { exoPlayer = it }
        player.volume = 0f // local audio comes from Snapclient; the tee is pre-volume
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> pcmSink?.enableWrites()
                    Player.STATE_ENDED -> onEnded?.invoke()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                onStateChanged?.invoke()
            }
        })
        player.setMediaItem(request.toMediaItem())
        player.prepare()
        player.play()
    }

    override fun release() = releasePlayer()

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
        pcmSink?.close()
        pcmSink = null
    }
}
