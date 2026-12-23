package tech.capullo.audio.calibration

import android.util.Log

/**
 * A copy of what a calibration logs, in a place that outlives logcat.
 *
 * logcat is a ring. On the OPPO it held 50 to 70 minutes (2026-09-06), so a run that failed and
 * was looked at later had left nothing: every line of the reported failures was gone, and the run
 * had to be put together from `dumpsys` and file times. [UltrasoundCalibrator] and [CalibrationHost]
 * therefore log through [i], [w] and [e], which write to logcat and to this log in one call. A
 * line cannot be in one and not in the other, as long as nobody calls `Log` directly there.
 *
 * It holds the measurements too (peaks, the two halves of a delta, levels), not only the lines
 * the user sees: a question about a gate needs the numbers the gate saw.
 *
 * An implementation must never throw into a run.
 */
fun interface CalibrationLog {
    /** [message] is one line: its first letter is the level (I, W or E). */
    fun line(message: String)
}

internal fun CalibrationLog?.i(tag: String, message: String) {
    Log.i(tag, message)
    this?.line("I $message")
}

internal fun CalibrationLog?.w(tag: String, message: String) {
    Log.w(tag, message)
    this?.line("W $message")
}

internal fun CalibrationLog?.e(tag: String, message: String) {
    Log.e(tag, message)
    this?.line("E $message")
}
