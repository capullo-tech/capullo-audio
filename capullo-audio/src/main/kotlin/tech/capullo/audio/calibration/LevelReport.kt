package tech.capullo.audio.calibration

import kotlin.math.roundToInt

/**
 * What the level round of an ultrasound run heard of each speaker at the microphone of the
 * phone that ran it, at the volumes the users had set ([LevelChirp]): one number per speaker,
 * against one of them. Nothing is written from it (owner's decision, 2026-12-20: a report
 * first; "even out" is decided after using it). It holds where that phone is, and only while
 * the volumes are the ones it was made at.
 */
data class LevelReport(
    /** The speaker the others are told against; null when none was heard. The reference,
     *  unless it plays through the phone's own speaker, next to the microphone, or was not
     *  heard: then the loudest of the others. */
    val anchorId: String?,
    /** Per client id, in the order of the run: the reference first. */
    val speakers: Map<String, Speaker>,
) {
    data class Speaker(
        val name: String,
        /** In dB against the anchor, 0 for the anchor itself; null when it was not heard
         *  here, or ([nextToMic]) not compared. */
        val db: Double?,
        /** Its Snapcast volume and its phone's media volume when it played: once either
         *  changes, the reading no longer holds. */
        val volumePercent: Int,
        val outputVolume: Int?,
        /** The reference, playing through the phone's own speaker: it sits next to the
         *  microphone and reads too loud, so it is not compared and played no chirp. */
        val nextToMic: Boolean = false,
    )

    /**
     * What [id]'s card says, or null when nothing still holds: [now] gives a client's Snapcast
     * volume and media volume as they are now, null for one that is gone. A difference holds
     * while its own volumes and the anchor's are unchanged.
     */
    fun cardText(id: String, now: (String) -> Pair<Int, Int?>?): String? {
        val speaker = speakers[id] ?: return null
        fun holds(sid: String, s: Speaker) = now(sid) == (s.volumePercent to s.outputVolume)
        if (!holds(id, speaker)) return null
        return when {
            speaker.nextToMic -> "next to the mic"
            id == anchorId -> "level reference"
            speaker.db == null -> "not heard here"
            anchorId == null || !holds(anchorId, speakers.getValue(anchorId)) -> null
            else -> difference(speaker.db) + " here"
        }
    }

    /** The end of the run's summary: every speaker against the anchor. */
    fun summary(): String {
        val reference = speakers.entries.first()
        val anchor = anchorId?.let { speakers.getValue(it) } ?: return "levels: no speaker was heard here"
        val why = when {
            anchorId == reference.key -> ""
            reference.value.nextToMic -> ", the loudest (${reference.value.name} plays on this phone's own speaker, next to the mic)"
            else -> ", the loudest (${reference.value.name} was not heard here)"
        }
        val others = speakers.filter { (id, s) -> id != anchorId && !s.nextToMic }.values
            .joinToString { s -> s.name + " " + (s.db?.let { difference(it) } ?: "not heard") }
        return "levels here against ${anchor.name}$why: " + others.ifEmpty { "no other speaker" }
    }

    companion object {
        /** "2 dB louder", "14 dB quieter", "as loud": in whole dB. */
        fun difference(db: Double): String {
            val whole = db.roundToInt()
            return when {
                whole == 0 -> "as loud"
                whole > 0 -> "$whole dB louder"
                else -> "${-whole} dB quieter"
            }
        }
    }
}

/** The level report a calibration's end state carries, if any. */
val SyncCalibrator.State.levelReport: LevelReport?
    get() = when (this) {
        is SyncCalibrator.State.Done -> levels
        is SyncCalibrator.State.Partly -> levels
        is SyncCalibrator.State.Failed -> levels
        else -> null
    }
