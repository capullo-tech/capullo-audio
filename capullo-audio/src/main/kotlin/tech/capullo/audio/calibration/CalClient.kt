package tech.capullo.audio.calibration

/** A connected client as a calibration sees it: what the server reports for it when the run
 *  starts. */
data class CalClient(
    val id: String,
    val name: String,
    val latencyMs: Int,
    val volumePercent: Int,
    val muted: Boolean,
    /** The media volume its phone reports for itself, in percent
     *  ([tech.capullo.audio.snapcast.DeviceState.outputVolume]); null when it reports none. A
     *  target at 0 gets no turn. */
    val outputVolume: Int? = null,
    /** Where its phone says it plays ([tech.capullo.audio.snapcast.DeviceState.outputType]);
     *  null when it reports none. The level round does not compare the reference when it is the
     *  phone's own speaker, next to the microphone. */
    val outputType: String? = null,
)

/** Id prefix of a web player's client: a browser, not a phone, so it takes no volume lease. */
internal const val WEB_CLIENT_PREFIX = "qcweb-"
