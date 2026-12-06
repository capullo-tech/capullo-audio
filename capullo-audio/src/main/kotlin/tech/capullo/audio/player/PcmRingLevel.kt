package tech.capullo.audio.player

/**
 * The writer's estimate of how much PCM the in-process server's ring still holds, so the silence
 * keep-alive can write what the reader will need instead of a fixed amount per pass.
 *
 * The server (`JniPcmStream` in lib-snapcast-android) takes the ring's PCM at exactly real time
 * while it has data, and has no call that reports its fill. So every write adds its bytes, real
 * time drains them, and the estimate never goes below 0. When the reader runs dry the true ring
 * and the estimate are both empty, so the error does not build up.
 *
 * Why a level and not a rate: a keep-alive that writes one fixed chunk per pass falls behind the
 * reader whenever a pass oversleeps, and the reader then resyncs on each late chunk (QuantumCast,
 * paused: 2 to 8 `onResync` a second on two phones). One that matched real time with a fixed
 * lead instead would add that lead to the ring at every gap, and the ring would grow by it on
 * each pause. Topping a level up to [targetBytes] does neither.
 *
 * Not thread-safe; the owner serializes calls (the sink does so under its write lock).
 */
internal class PcmRingLevel(
    private val bytesPerSecond: Int,
    private val frameBytes: Int,
    private val targetBytes: Int,
) {

    private var bytes = 0L
    private var atNs = 0L

    /** Bytes the ring holds at [nowNs], by the estimate. */
    fun level(nowNs: Long): Long {
        if (bytes == 0L) return 0L
        val drained = (nowNs - atNs) / 1_000 * bytesPerSecond / 1_000_000
        return (bytes - drained).coerceAtLeast(0L)
    }

    /** [count] bytes went into the ring at [nowNs]. */
    fun wrote(count: Int, nowNs: Long) {
        bytes = level(nowNs) + count
        atNs = nowNs
    }

    /** The ring is new or was cleared (a new server): it holds nothing. */
    fun reset() {
        bytes = 0L
    }

    /** Silence to write at [nowNs] so the ring holds [targetBytes] again: whole frames, 0 if none. */
    fun silenceOwed(nowNs: Long): Int {
        val owed = (targetBytes - level(nowNs)).coerceAtLeast(0L).toInt()
        return owed - owed % frameBytes
    }
}
