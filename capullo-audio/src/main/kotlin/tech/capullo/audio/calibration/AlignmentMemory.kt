package tech.capullo.audio.calibration

import android.content.Context
import android.util.Log
import java.io.File
import kotlin.math.abs

/**
 * What the ultrasound runs ([UltrasoundCalibrator]) learned about one speaker, as it played
 * when it was last measured.
 *
 * A record holds only while the speaker's latency is still [latencyMs]: a latency changed by
 * hand makes it a new speaker again. The run decides from it per speaker: none, a new speaker
 * (a full turn from latency 0, first contact on the last tier); one, a check of two probes at
 * [tier] and [levelDbfs] where [offsetMs] puts it.
 */
data class SpeakerRecord(
    /** The latency it was aligned with, or corrected to. */
    val latencyMs: Int,
    val tier: ProbeSignal.Tier,
    val levelDbfs: Int,
    /** Its arrival against the reference's at the last measurement, ms; later is positive. */
    val offsetMs: Double,
    /** When that was, wall clock ms. */
    val atMs: Long,
    /** The first measurement at [latencyMs]: the drift is read against it. */
    val sinceOffsetMs: Double,
    val sinceAtMs: Long,
    /** How many ms a minute its arrival moves against the reference's, later positive. 0: it
     *  held still over [DRIFT_SPAN_MS] or more, or moved slower than [DRIFT_MIN_MS_PER_MIN].
     *  Null: not measured that long yet. */
    val driftMsPerMin: Double?,
) {
    /** It moved at least [DRIFT_NOISE_MS] over at least [DRIFT_SPAN_MS], at a rate that can
     *  be reported. */
    val drifting: Boolean get() = driftMsPerMin != null && driftMsPerMin != 0.0

    companion object {
        /** Two measurements this far apart or more give a drift rate. */
        const val DRIFT_SPAN_MS = 120_000L

        /** Less than this between them is "held still": runs repeated without a restart agreed
         *  within 1 to 2 ms (rig, 2026-12-10). */
        const val DRIFT_NOISE_MS = 4.0

        /** Slower than this is held still: the report gives one decimal, and a rate that prints
         *  as 0.0 says nothing. A step of a few ms over hours lands here. */
        const val DRIFT_MIN_MS_PER_MIN = 0.05

        /**
         * The record after a measurement of [offsetMs] at [latencyMs]. At the latency of
         * [previous], the drift is read against its first measurement there; at another, that
         * first measurement is this one, and the drift known so far is kept: a speaker that
         * drifts goes on drifting after a correction.
         */
        fun measured(
            previous: SpeakerRecord?,
            latencyMs: Int,
            tier: ProbeSignal.Tier,
            levelDbfs: Int,
            offsetMs: Double,
            atMs: Long,
        ): SpeakerRecord {
            val since = previous?.takeIf { it.latencyMs == latencyMs }
            val sinceOffset = since?.sinceOffsetMs ?: offsetMs
            val sinceAt = since?.sinceAtMs ?: atMs
            val span = atMs - sinceAt
            val moved = offsetMs - sinceOffset
            val drift = when {
                span < DRIFT_SPAN_MS -> previous?.driftMsPerMin
                abs(moved) < DRIFT_NOISE_MS -> 0.0
                else -> (moved * 60_000 / span).takeIf { abs(it) >= DRIFT_MIN_MS_PER_MIN } ?: 0.0
            }
            return SpeakerRecord(latencyMs, tier, levelDbfs, offsetMs, atMs, sinceOffset, sinceAt, drift)
        }
    }
}

/**
 * The [SpeakerRecord] of every speaker the ultrasound runs aligned. The server does not see
 * through which output a client plays, so the host calls [forget] when a client connects
 * again, and [forgetAll] when this device's own output changes (every speaker is measured
 * against this device's) and when the user starts fresh.
 *
 * Apart from the records: the clients a run saw follow a channel tag ([followsTags]), the ones
 * that may share a turn. That is the client's app, not its output or this device's, so [forget]
 * and [forgetAll] keep it; only [forgetFollowers] drops it, when the user starts fresh.
 *
 * An implementation must never throw into a run.
 */
interface AlignmentMemory {
    fun record(clientId: String): SpeakerRecord?

    fun remember(clientId: String, record: SpeakerRecord)

    fun forget(clientId: String)

    fun forgetAll()

    /** True when a run saw [clientId] play only the channel its tag names. */
    fun followsTags(clientId: String): Boolean = false

    fun noteFollowsTags(clientId: String) {}

    /** Forgets every client a run saw follow its tag: each must show it again before it shares
     *  a turn. */
    fun forgetFollowers() {}
}

/** [AlignmentMemory] as a TSV, one line per speaker: the client id, then the fields of its
 *  [SpeakerRecord] in their order, `-` for a drift not known yet. A line in any other shape
 *  (the two columns of before 2026-12-14) is a speaker without a record. The clients that
 *  follow their tags are kept in a second file beside it, one id a line. */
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

    private val tagFile = File(file.path + ".tags")
    private val tagged: MutableSet<String> by lazy {
        try {
            if (tagFile.exists()) tagFile.readLines().filter { it.isNotBlank() }.toMutableSet() else HashSet()
        } catch (e: Exception) {
            Log.e(TAG, "clients that follow their tags not read: ${e.message}")
            HashSet()
        }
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

    @Synchronized
    override fun followsTags(clientId: String) = clientId in tagged

    @Synchronized
    override fun noteFollowsTags(clientId: String) {
        if (tagged.add(clientId)) writeTags()
    }

    @Synchronized
    override fun forgetFollowers() {
        if (tagged.isEmpty()) return
        tagged.clear()
        writeTags()
    }

    private fun writeTags() {
        try {
            tagFile.writeText(tagged.joinToString("") { "$it\n" })
        } catch (e: Exception) {
            Log.e(TAG, "clients that follow their tags not written: ${e.message}")
        }
    }

    private fun write() {
        try {
            file.writeText(
                records.entries.joinToString("") { (id, r) ->
                    listOf(
                        id, r.latencyMs, r.tier.name, r.levelDbfs, r.offsetMs, r.atMs,
                        r.sinceOffsetMs, r.sinceAtMs, r.driftMsPerMin ?: "-",
                    ).joinToString("\t", postfix = "\n")
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "speaker records not written: ${e.message}")
        }
    }

    private fun parse(line: String): Pair<String, SpeakerRecord>? {
        val f = line.split('\t').takeIf { it.size == 9 } ?: return null
        val record = SpeakerRecord(
            latencyMs = f[1].toIntOrNull() ?: return null,
            tier = ProbeSignal.Tier.entries.firstOrNull { it.name == f[2] } ?: return null,
            levelDbfs = f[3].toIntOrNull() ?: return null,
            offsetMs = f[4].toDoubleOrNull() ?: return null,
            atMs = f[5].toLongOrNull() ?: return null,
            sinceOffsetMs = f[6].toDoubleOrNull() ?: return null,
            sinceAtMs = f[7].toLongOrNull() ?: return null,
            driftMsPerMin = if (f[8] == "-") null else f[8].toDoubleOrNull() ?: return null,
        )
        return f[0] to record
    }

    companion object {
        private const val TAG = "AlignmentMemory"
    }
}
