package tech.capullo.audio.calibration

import android.content.Context
import android.util.Log
import java.io.File

/**
 * What the ultrasound runs ([UltrasoundCalibrator]) learned about one speaker, as it played
 * when it was last measured.
 *
 * A record holds only while the speaker's latency is still [latencyMs]: a latency changed by
 * hand makes it a new speaker again. The run decides from it per speaker: none, a new speaker
 * (a full turn from latency 0); one, a check of two probes where [offsetMs] puts it.
 */
data class SpeakerRecord(
    /** The latency it was aligned with, or corrected to. */
    val latencyMs: Int,
    /** Its arrival against the reference's at the last measurement, ms; later is positive. */
    val offsetMs: Double,
)

/**
 * The [SpeakerRecord] of every speaker the ultrasound runs aligned. The server does not see
 * through which output a client plays, so the host calls [forget] when a client connects
 * again, and [forgetAll] when this device's own output changes (every speaker is measured
 * against this device's) and when the user starts fresh.
 *
 * An implementation must never throw into a run.
 */
interface AlignmentMemory {
    fun record(clientId: String): SpeakerRecord?

    fun remember(clientId: String, record: SpeakerRecord)

    fun forget(clientId: String)

    fun forgetAll()
}

/**
 * [AlignmentMemory] as a TSV, one line per speaker: the client id, the latency and the offset.
 * A line of the nine columns written before 2026-12-21 is read for those two and the rest is
 * left: the probe and level it was found with, and what a drift rate was read from. A line in
 * any other shape (the two columns of before 2026-12-14) is a speaker without a record.
 */
class FileAlignmentMemory(private val file: File) : AlignmentMemory {

    /** In app storage. */
    constructor(context: Context) : this(File(context.filesDir, "calibration_aligned.tsv"))

    private val records: MutableMap<String, SpeakerRecord> by lazy {
        val read = LinkedHashMap<String, SpeakerRecord>()
        try {
            if (file.exists()) file.forEachLine { line -> parse(line)?.let { read[it.first] = it.second } }
        } catch (e: Exception) {
            Log.e(TAG, "speaker records not read: ${e.message}")
        }
        read
    }

    @Synchronized
    override fun record(clientId: String): SpeakerRecord? = records[clientId]

    @Synchronized
    override fun remember(clientId: String, record: SpeakerRecord) {
        if (records.put(clientId, record) != record) write()
    }

    @Synchronized
    override fun forget(clientId: String) {
        if (records.remove(clientId) != null) write()
    }

    @Synchronized
    override fun forgetAll() {
        if (records.isEmpty()) return
        records.clear()
        write()
    }

    private fun write() {
        try {
            file.writeText(records.entries.joinToString("") { (id, r) -> "$id\t${r.latencyMs}\t${r.offsetMs}\n" })
        } catch (e: Exception) {
            Log.e(TAG, "speaker records not written: ${e.message}")
        }
    }

    private fun parse(line: String): Pair<String, SpeakerRecord>? {
        val f = line.split('\t')
        val offset = when (f.size) {
            3 -> f[2]
            9 -> f[4]
            else -> return null
        }
        val record = SpeakerRecord(
            latencyMs = f[1].toIntOrNull() ?: return null,
            offsetMs = offset.toDoubleOrNull() ?: return null,
        )
        return f[0] to record
    }

    companion object {
        private const val TAG = "AlignmentMemory"
    }
}
