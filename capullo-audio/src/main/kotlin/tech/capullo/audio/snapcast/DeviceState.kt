package tech.capullo.audio.snapcast

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import tech.capullo.audio.latency.OutputRoute

/**
 * What a phone says about its own output: the `state` object its [Snapclient] reports to the
 * server, which keeps it per client without reading it and hands it to every controller
 * ([Client.state], [ClientOnStateChanged]).
 *
 * It is the device's own report and sets nothing. A browser, a build from before this, and any
 * client of a server from before it report none: every field is then null, and whoever reads it
 * treats the device as before (the ultrasound run gives it its turn).
 */
data class DeviceState(
    /** The media volume in percent of its range. 0 only when the phone plays nothing: its
     *  volume is at the lowest step, or the media stream is muted. */
    val outputVolume: Int? = null,
    /** [SPEAKER], [BLUETOOTH], [WIRED] or [OTHER]. */
    val outputType: String? = null,
    /** The Bluetooth device's name as the phone has it; empty for every other output. */
    val outputName: String = "",
    /** An ultrasound run this phone asks the broadcaster for: the request's id, until the
     *  broadcaster answers it ([tech.capullo.audio.calibration.CalibrationAsker]). */
    val calibrate: String? = null,
) {
    /** What a device list says about the output: the Bluetooth device's name, "speaker" for
     *  the phone's own, "wired"; null when there is nothing to say. Mirrored in the web
     *  player (`cState` in `webui/index.html`). */
    val outputLabel: String?
        get() = when (outputType) {
            SPEAKER -> "speaker"
            BLUETOOTH -> outputName.ifEmpty { "Bluetooth" }
            WIRED -> "wired"
            else -> null
        }

    fun toJson(): JsonObject = buildJsonObject {
        outputVolume?.let { put(KEY_VOLUME, it) }
        outputType?.let { type ->
            putJsonObject(KEY_OUTPUT) {
                put(KEY_TYPE, type)
                if (outputName.isNotEmpty()) put(KEY_NAME, outputName)
            }
        }
        calibrate?.let { put(KEY_CALIBRATE, it) }
    }

    companion object {
        const val SPEAKER = "speaker"
        const val BLUETOOTH = "bluetooth"
        const val WIRED = "wired"
        const val OTHER = "other"

        private const val KEY_VOLUME = "outputVolume"
        private const val KEY_OUTPUT = "output"
        private const val KEY_TYPE = "type"
        private const val KEY_NAME = "name"
        private const val KEY_CALIBRATE = "calibrate"

        /**
         * This phone's state: the media volume at step [volumeIndex] of [maxIndex], playing
         * through [route]. A volume above the lowest step is never reported as 0, however
         * small its share of the range (the OPPO has 160 steps).
         */
        fun of(volumeIndex: Int, maxIndex: Int, route: OutputRoute): DeviceState = DeviceState(
            outputVolume = if (volumeIndex <= 0 || maxIndex <= 0) 0 else (volumeIndex * 100 / maxIndex).coerceIn(1, 100),
            outputType = when (route.kind) {
                OutputRoute.Kind.BUILTIN -> SPEAKER
                OutputRoute.Kind.BLUETOOTH -> BLUETOOTH
                OutputRoute.Kind.WIRED -> WIRED
                OutputRoute.Kind.OTHER -> OTHER
            },
            outputName = if (route.kind == OutputRoute.Kind.BLUETOOTH) route.displayName else "",
        )

        /**
         * Reads a client's [state] as the server hands it on. Lenient on purpose: the object is
         * whatever that client sent, and one client's odd value must not cost a controller its
         * whole client list. A key that is missing or of another type reads as not reported.
         */
        fun from(state: JsonObject?): DeviceState {
            val output = state?.get(KEY_OUTPUT) as? JsonObject
            fun text(obj: JsonObject?, key: String) = (obj?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
            return DeviceState(
                outputVolume = (state?.get(KEY_VOLUME) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull,
                outputType = text(output, KEY_TYPE),
                outputName = text(output, KEY_NAME).orEmpty(),
                calibrate = text(state, KEY_CALIBRATE)?.takeIf { it.isNotEmpty() },
            )
        }
    }
}
