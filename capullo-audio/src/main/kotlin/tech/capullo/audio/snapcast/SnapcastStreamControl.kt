package tech.capullo.audio.snapcast

import android.util.Log
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tech.capullo.audio.contracts.NowPlaying
import tech.capullo.audio.contracts.PlaybackController
import tech.capullo.lib_snapcast_android.SnapcastServer
import tech.capullo.lib_snapcast_android.StreamControlCallback

private const val TAG = "SnapcastStreamControl"
private const val NOTIFY_READY = """{"jsonrpc":"2.0","method":"Plugin.Stream.Ready"}"""

/**
 * How a [NowPlaying] maps onto the Snapcast web-player metadata JSON. Defaults reproduce
 * QuantumCast's radio schema (album → "station"); an app can override the album key.
 *
 * ART: snapserver parses this JSON on its stream-control thread, so a large embedded image stalls
 * metadata/broadcast processing at every track change. Full-size art therefore travels as `artUrl`
 * (a file served by this snapserver, see [SnapcastArtwork]), and [NowPlaying.artworkBase64] may
 * only be a small fallback thumbnail: the mapper embeds it as `artData` only up to
 * [MAX_ART_DATA_CHARS] and only when its bytes are a recognised image ([embeddedArt]).
 */
class SnapcastMetadataMapper(
    private val albumKey: String = "station",
) {
    fun playbackStatus(np: NowPlaying): String = if (np.isPlaying) "playing" else "paused"

    fun metadata(np: NowPlaying): JSONObject? {
        val hasCore = np.title.isNotEmpty() || np.artist.isNotEmpty() || np.album.isNotEmpty()
        val art = embeddedArt(np.artworkBase64)
        if (!hasCore && np.extras.isEmpty() && art == null) return null
        val meta = JSONObject()
        if (np.title.isNotEmpty()) meta.put("title", np.title)
        if (np.artist.isNotEmpty()) meta.put("artist", JSONArray().put(np.artist))
        if (np.album.isNotEmpty()) meta.put(albumKey, np.album)
        np.streamUrl?.takeIf { it.isNotEmpty() }?.let { meta.put("url", it) }
        // App-specific fields verbatim (country, countrycode, codec, bitrate, youtubeUrl, artUrl, …).
        // Except `artData`: that key belongs to the capped embed below.
        for ((k, v) in np.extras) if (v.isNotEmpty() && k != "artData") meta.put(k, v)
        art?.let { meta.put("artData", JSONObject().put("data", it.data).put("extension", it.extension)) }
        return meta
    }

    companion object {
        /**
         * Largest `artData` payload embedded, in base64 characters (~12 KB of image). A
         * [SnapcastArtwork] thumbnail is a few KB; this leaves room without letting a real image through.
         */
        const val MAX_ART_DATA_CHARS = 16 * 1024

        /**
         * The `artData` to embed for [base64], or null: none given, over [MAX_ART_DATA_CHARS], or not a
         * JPEG/PNG/WebP/GIF. The extension is read from the bytes, never taken from the caller.
         */
        fun embeddedArt(base64: String?): ArtData? {
            if (base64.isNullOrEmpty()) return null
            if (base64.length > MAX_ART_DATA_CHARS) {
                Log.w(TAG, "artData of ${base64.length} chars over the $MAX_ART_DATA_CHARS cap - not embedded; publish full art via SnapcastArtwork")
                return null
            }
            val format = ArtFormat.sniffBase64(base64) ?: return null
            return ArtData(base64, format.extension)
        }
    }
}

/**
 * In-process Snapcast stream-control bridge implementing the Snapcast JSON-RPC 2.0 stream-plugin
 * protocol directly over [StreamControlCallback] (replacing `libsnapcontrol.so` and abstract Unix
 * sockets).
 *
 * Driven entirely by the platform contract: a `StateFlow<NowPlaying>` (read) plus a
 * [PlaybackController] (transport). Attach to a [Snapserver] via `snapserver.start(streamControl)`.
 */
class SnapcastStreamControl(
    private val state: StateFlow<NowPlaying>,
    private val controller: PlaybackController,
    private val mapper: SnapcastMetadataMapper = SnapcastMetadataMapper(),
) {
    private val sendLock = Any()

    @Volatile private var server: SnapcastServer? = null

    @Volatile private var streamId: String? = null

    @Volatile var isStreamLocked: Boolean = false
        set(value) {
            field = value
            notifyPropertiesChanged()
        }

    // Metadata serialization cache: serialized once per track and reused across transport flips
    // and GetProperties polls.
    private val metaCacheLock = Any()
    private var metaCachePrimed = false
    private var cachedMetaFields: String? = null
    private var cachedMetaJson: String? = null

    internal fun attach(srv: SnapcastServer) {
        synchronized(sendLock) {
            server = srv
            streamId = null
        }
    }

    internal fun detach() {
        synchronized(sendLock) {
            server = null
            streamId = null
        }
    }

    fun stop() {
        detach()
    }

    internal fun createCallback(): StreamControlCallback = object : StreamControlCallback {
        override fun onStart(streamId: String) {
            synchronized(sendLock) {
                this@SnapcastStreamControl.streamId = streamId
            }
            Log.d(TAG, "In-process stream control ready for stream=$streamId")
            send(streamId, NOTIFY_READY)
            notifyPropertiesChanged()
        }

        override fun onCommand(streamId: String, jsonLine: String) {
            if (jsonLine.isBlank()) return
            handleLine(streamId, jsonLine)
        }
    }

    fun notifyPropertiesChanged() {
        synchronized(sendLock) {
            val srv = server ?: return
            val id = streamId ?: return
            if (!srv.isRunning) return
            srv.sendControlMessage(
                id,
                """{"jsonrpc":"2.0","method":"Plugin.Stream.Player.Properties","params":${propertiesString()}}""",
            )
        }
    }

    private fun send(targetStreamId: String, json: String) {
        synchronized(sendLock) {
            val srv = server ?: return
            if (!srv.isRunning) return
            srv.sendControlMessage(targetStreamId, json)
        }
    }

    private fun metadataJson(np: NowPlaying): String? = synchronized(metaCacheLock) {
        val artKey = np.artworkBase64?.let { "${it.length}:${it.hashCode()}" }
        val fields = "${np.title} ${np.artist} ${np.album} ${np.streamUrl} " +
            "${np.extras} $artKey"
        if (!metaCachePrimed || fields != cachedMetaFields) {
            cachedMetaFields = fields
            cachedMetaJson = mapper.metadata(np)?.toString()
            metaCachePrimed = true
        }
        cachedMetaJson
    }

    private fun propertiesString(): String {
        val np = state.value
        val locked = isStreamLocked
        val obj = JSONObject()
            .put("playbackStatus", mapper.playbackStatus(np))
            .put("loopStatus", "none")
            .put("shuffle", false)
            .put("volume", 100)
            .put("mute", false)
            .put("canPlay", !locked)
            .put("canPause", !locked)
            .put("canSeek", false)
            .put("canGoNext", !locked && np.canGoNext)
            .put("canGoPrevious", !locked && np.canGoPrevious)
            .put("canControl", true)
        val base = obj.toString()
        val meta = metadataJson(np) ?: return base
        return base.substring(0, base.length - 1) + ",\"metadata\":" + meta + "}"
    }

    private fun handleLine(targetStreamId: String, line: String) {
        val req = try {
            JSONObject(line)
        } catch (e: JSONException) {
            Log.w(TAG, "JSON parse error: ${e.message}")
            return
        }
        val id: Any? = if (req.has("id") && !req.isNull("id")) req.get("id") else null
        val method = req.optString("method", "")
        if (method.isEmpty()) return

        try {
            val result: Any = when (method) {
                "Plugin.Stream.Player.GetProperties" -> {
                    if (id != null) sendRawResult(targetStreamId, id, propertiesString())
                    return
                }
                "Plugin.Stream.Player.Control" -> {
                    val command = req.optJSONObject("params")?.optString("command") ?: ""
                    if (isStreamLocked) {
                        Log.d(TAG, "Stream locked - ignoring control command: $command")
                    } else {
                        when (command) {
                            "play" -> controller.play()
                            "pause", "stop" -> controller.pause()
                            "playPause" -> if (state.value.isPlaying) controller.pause() else controller.play()
                            "next" -> controller.next()
                            "previous" -> controller.previous()
                            else -> Log.d(TAG, "Unhandled control command: $command")
                        }
                    }
                    "ok"
                }
                "Plugin.Stream.Player.SetProperty" -> "ok"
                else -> {
                    if (id != null) sendError(targetStreamId, id, -32601, "Method not found: $method")
                    return
                }
            }
            if (id != null) sendResult(targetStreamId, id, result)
        } catch (e: Throwable) {
            Log.e(TAG, "Dispatch error", e)
            if (id != null) sendError(targetStreamId, id, -32603, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun sendResult(targetStreamId: String, id: Any, result: Any) {
        send(targetStreamId, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
    }

    private fun sendRawResult(targetStreamId: String, id: Any, rawResult: String) {
        val head = JSONObject().put("jsonrpc", "2.0").put("id", id).toString()
        send(targetStreamId, head.substring(0, head.length - 1) + ",\"result\":" + rawResult + "}")
    }

    private fun sendError(targetStreamId: String, id: Any, code: Int, message: String) {
        send(
            targetStreamId,
            JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("error", JSONObject().put("code", code).put("message", message)).toString(),
        )
    }
}
