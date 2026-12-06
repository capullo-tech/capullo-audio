package tech.capullo.audio.calibration

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [CalibrationLog] as a text file in [dir], next to [FileCalibrationJournal]: one line per
 * logged line, `yyyy-MM-ddTHH:mm:ss.SSS L message`, in the phone's local time as logcat prints
 * it. Each line is written before [line] returns, so the lines of a run that the system killed
 * are there at the next start.
 *
 * The app's private storage cannot be read over adb in a release build. [exportTo] copies the
 * log to a folder that can.
 */
class FileCalibrationLog(private val dir: File) : CalibrationLog {

    constructor(context: Context) : this(context.filesDir)

    private val file = File(dir, NAME)
    private val older = File(dir, OLDER_NAME)
    private val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)

    // Synchronized: the run and the host's track poll log from two coroutines, and the date
    // format is not safe for two threads.
    @Synchronized
    override fun line(message: String) {
        try {
            if (file.length() >= MAX_BYTES) {
                older.delete()
                file.renameTo(older)
            }
            file.appendText("${stamp.format(Date())} $message\n")
        } catch (e: Exception) {
            Log.e(TAG, "append failed: ${e.message}")
        }
    }

    /**
     * Copies the log, and the one set aside before it, into [target] under their own names and
     * returns the copies, the older first. Empty when nothing was logged yet. Throws what the
     * copy throws: this is not called from a run.
     */
    @Synchronized
    fun exportTo(target: File): List<File> = listOf(older, file).filter { it.exists() }
        .map { it.copyTo(File(target, it.name), overwrite = true) }

    companion object {
        private const val TAG = "CalibrationLog"
        internal const val NAME = "calibration_log.txt"
        internal const val OLDER_NAME = "calibration_log.1.txt"

        /** At this size the log is set aside as [OLDER_NAME] and a new one starts. The one set
         *  aside before it is deleted, so the two files hold at most about twice this. A guess,
         *  not measured: a run of about 7 minutes with its retries is taken as a few hundred lines
         *  of about 100 bytes, so some tens of kilobytes, and one file then holds more than ten
         *  runs. Too small and the run in question is gone before anybody looks; too large only
         *  costs storage. */
        internal const val MAX_BYTES = 512 * 1024L
    }
}
