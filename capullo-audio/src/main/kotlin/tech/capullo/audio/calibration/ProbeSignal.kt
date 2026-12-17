package tech.capullo.audio.calibration

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The sounds the ultrasound run plays: one speaker at a time plays a probe the detector
 * knows exactly ([ProbeDetector]), while the music goes on.
 *
 * A probe is one linear sweep in the top of the audio band, and nothing else. The owner cut
 * the list to these on 2026-12-09: no audible fallback and no audible layer over a sweep.
 *
 * The rule for a probe, checked in `ProbeSignalTest`: the autocorrelation of the band-limited
 * sweep has no sidelobe above [MAX_SIDELOBE_DB] outside +-[SIDELOBE_GUARD_MS]. That excludes
 * fixed tones (a bell and a singing bowl were found 0 times on the rig), repeats, and an
 * exponential sweep with a harmonic copy of itself (the old "pew" matched itself 54 ms early
 * at -12 dB).
 */
object ProbeSignal {

    /**
     * The ladder, from the least audible to the one most speakers pass. A known speaker's turn
     * walks it down from the tier it was last found on; a new speaker's first probe is the last
     * tier at its loudest. Sweeps, lengths and results are those of the rig of 2026-12-09 (the
     * razr's own speaker and three Bluetooth speakers on SBC at 44.1 kHz; found out of played
     * over all four). Nothing above about 20.5 kHz passes such a link, so no tier is above
     * 20 kHz.
     *
     * [bandLoHz]..[bandHiHz] is the detector's band: the sweep plus a margin, the bands of the
     * lab analysis. [startLevelDbfs] and [maxLevelDbfs] are peak levels: the weak chains
     * (LIFETRONS, HK Neo) lost most 14-17 kHz and 18-20 kHz probes at -18 dBFS, so a turn
     * starts 12 dB down and goes to -6 before it changes the tier. TSIP held at -18 dBFS too
     * (21 of 21); it is given the same two levels, to keep one rule.
     */
    enum class Tier(
        internal val fromHz: Int,
        internal val toHz: Int,
        internal val lengthMs: Int,
        val bandLoHz: Int,
        val bandHiHz: Int,
        val startLevelDbfs: Int,
        val maxLevelDbfs: Int,
    ) {
        /** 18-20 kHz, 400 ms. Heard by very few adults; by pets. 18 of 24 in silence, 14 of
         *  20 under full-level music: three speakers of four (the HK Neo is dead above 16 to
         *  17 kHz). */
        SILENT(18_000, 20_000, 400, 17_500, 20_500, -12, -6),

        /** 14-17 kHz, 200 ms. A faint high chirp to younger ears. 24 of 24 in silence, 22 of
         *  22 under full-level music. */
        AIR(14_000, 17_000, 200, 13_500, 17_500, -12, -6),

        /** 12-16 kHz, 200 ms. Most people hear it, as a thin "tsip". The best numbers of the
         *  lab: 24 of 24 in silence, 21 of 21 another 12 dB down, 22 of 22 under music. */
        TSIP(12_000, 16_000, 200, 11_500, 16_500, -12, -6),
        ;

        /** The next tier down the ladder, or null after the last. */
        fun next(): Tier? = entries.getOrNull(ordinal + 1)
    }

    /**
     * The two halves of a tier's sweep, for two speakers in one turn: one speaker plays the
     * stream's left channel and gets [LOW], the other the right channel and gets [HIGH]
     * ([ProbeMixer.playPair]). Each half is the tier's sweep over its own half of the band, as
     * long as the whole and with the same edges; its detector band is the tier's band cut at the
     * middle. Rig, 2026-12-17 (`session44-evidence-2026-12-15/HALFBAND-results.md`): with TSIP
     * split at 14 kHz, neither half's filter found the other's probe at the other speaker's
     * arrival in any run, and two speakers up to about 40 dB apart at the mic were both found.
     *
     * A half is 2 kHz wide, so its autocorrelation has a sidelobe of -19.2 dB outside
     * +-[SIDELOBE_GUARD_MS], 0.8 dB over [MAX_SIDELOBE_DB]; still 9 dB under the detector's
     * margin, which is what decides an arrival.
     */
    enum class Half {
        LOW,
        HIGH,
    }

    /** The sweep's frequencies of [half] of [tier]. */
    internal fun sweepOf(tier: Tier, half: Half?): Pair<Int, Int> {
        val mid = (tier.fromHz + tier.toHz) / 2
        return when (half) {
            null -> tier.fromHz to tier.toHz
            Half.LOW -> tier.fromHz to mid
            Half.HIGH -> mid to tier.toHz
        }
    }

    /** The detector's band of [half] of [tier]: the tier's band, cut at the sweep's middle. */
    internal fun bandOf(tier: Tier, half: Half?): Pair<Int, Int> {
        val mid = (tier.fromHz + tier.toHz) / 2
        return when (half) {
            null -> tier.bandLoHz to tier.bandHiHz
            Half.LOW -> tier.bandLoHz to mid
            Half.HIGH -> mid to tier.bandHiHz
        }
    }

    /** No sidelobe of a probe's band-limited autocorrelation may be higher than this outside
     *  +-[SIDELOBE_GUARD_MS]. The lab's usable sounds measured -21 to -40 dB, the two that
     *  failed on the rig -15 dB (pew) and -0.3 dB (a bell of fixed tones). */
    const val MAX_SIDELOBE_DB = -20.0

    /** Half-width of the main lobe that [MAX_SIDELOBE_DB] does not look at. 1.5 ms is the
     *  lab's choice; the narrowest sweep (2 kHz wide) has its first null at 0.5 ms. */
    const val SIDELOBE_GUARD_MS = 1.5

    /** Raised-cosine edges of a sweep, so that it starts and ends without a click. Read from
     *  the lab's signals (a 0.3 Tukey window on 200 ms). */
    private const val SWEEP_EDGE_MS = 30

    /**
     * Silence between the end of one probe and the start of the next, in ms. Long enough for
     * the last probe's tail to leave the 150 ms the detector looks at before an arrival (the
     * razr's 17-20 kHz tail fell 40 dB within 5 to 20 ms; the Bluetooth speakers reached the
     * mic through a dense tail of reflections); short enough for 5 probes in about 3 s.
     * Never one fixed gap [inference, not measured]: with a fixed period, a search window
     * wider than the period finds the neighbouring probe as readily as the right one, and the
     * arrivals of a turn would agree with each other at a wrong lag.
     */
    internal const val MIN_GAP_MS = 350
    internal const val MAX_GAP_MS = 550

    /** The sweep of [tier] at [sampleRate], peak 1.0: what the detector looks for. With
     *  [half], that half of it ([Half]). */
    fun measuredLayer(tier: Tier, sampleRate: Int, half: Half? = null): FloatArray {
        val (fromHz, toHz) = sweepOf(tier, half)
        val n = tier.lengthMs * sampleRate / 1000
        val edge = SWEEP_EDGE_MS * sampleRate / 1000
        val slope = (toHz - fromHz) / (tier.lengthMs / 1000.0)
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val window = when {
                i < edge -> 0.5 * (1 - cos(PI * i / edge))
                i >= n - edge -> 0.5 * (1 - cos(PI * (n - 1 - i) / edge))
                else -> 1.0
            }
            (cos(2 * PI * (fromHz * t + slope * t * t / 2)) * window).toFloat()
        }
    }

    /** What the server mixes into the stream for one probe: the sweep of [tier] (or [half] of
     *  it) with its peak at [levelDbfs]. */
    fun render(tier: Tier, sampleRate: Int, levelDbfs: Int, half: Half? = null): FloatArray {
        require(levelDbfs in tier.startLevelDbfs..tier.maxLevelDbfs) {
            "$tier is played at ${tier.startLevelDbfs}..${tier.maxLevelDbfs} dBFS, not $levelDbfs"
        }
        require(sampleRate / 2 > tier.bandHiHz) { "$tier does not fit a $sampleRate Hz stream" }
        val sweep = measuredLayer(tier, sampleRate, half)
        val gain = 10.0.pow(levelDbfs / 20.0).toFloat()
        for (i in sweep.indices) sweep[i] *= gain
        return sweep
    }

    /** The gaps between the probes of a run. Seeded: a run can be replayed. */
    class Gaps(seed: Long) {
        private val random = Random(seed)

        /** The next gap in samples at [sampleRate]: see [MIN_GAP_MS]. */
        fun next(sampleRate: Int): Int {
            val ms = random.nextDouble(MIN_GAP_MS.toDouble(), MAX_GAP_MS.toDouble())
            return (ms * sampleRate / 1000).roundToInt()
        }
    }
}
