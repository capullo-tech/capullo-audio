package tech.capullo.audio.calibration

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The sound the ultrasound run plays: one speaker at a time plays a probe the detector knows
 * exactly ([ProbeDetector]), while the music goes on.
 *
 * A probe is one linear sweep in the top of the audio band, and nothing else. The owner cut
 * the list to these on 2026-12-09: no audible fallback and no audible layer over a sweep.
 *
 * The rule for a probe, checked in `ProbeSignalTest`: the autocorrelation of the band-limited
 * sweep has no sidelobe above [MAX_SIDELOBE_DB] outside +-[SIDELOBE_GUARD_MS]. That excludes
 * fixed tones (a bell and a singing bowl were found 0 times on the rig), repeats, and an
 * exponential sweep with a harmonic copy of itself (the old "pew" matched itself 54 ms early
 * at -12 dB).
 *
 * The probe is TSIP: 12-16 kHz, 200 ms. Most people hear it, as a thin "tsip". The best numbers
 * of the lab of 2026-12-09 (the razr's own speaker and three Bluetooth speakers on SBC at
 * 44.1 kHz): 24 of 24 in silence, 21 of 21 another 12 dB down, 22 of 22 under music. It became
 * every new speaker's first probe on 2026-12-10, and all 463 probes in the rig's run logs since
 * were this one at [LEVEL_DBFS]; the quieter and higher sweeps that came before it are gone
 * (owner's decision, 2026-12-21).
 */
object ProbeSignal {

    /** The sweep's frequencies and length. */
    internal const val FROM_HZ = 12_000
    internal const val TO_HZ = 16_000
    internal const val LENGTH_MS = 200

    /** The detector's band: the sweep plus a margin, the band of the lab analysis. */
    const val BAND_LO_HZ = 11_500
    const val BAND_HI_HZ = 16_500

    /** The probe's peak level. */
    const val LEVEL_DBFS = -6

    /** No sidelobe of a probe's band-limited autocorrelation may be higher than this outside
     *  +-[SIDELOBE_GUARD_MS]. The lab's usable sounds measured -21 to -40 dB, the two that
     *  failed on the rig -15 dB (pew) and -0.3 dB (a bell of fixed tones). */
    const val MAX_SIDELOBE_DB = -20.0

    /** Half-width of the main lobe that [MAX_SIDELOBE_DB] does not look at. 1.5 ms is the
     *  lab's choice; the sweep (4 kHz wide) has its first null at 0.25 ms. */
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

    /** The sweep at [sampleRate], peak 1.0: what the detector looks for. */
    fun measuredLayer(sampleRate: Int): FloatArray {
        val n = LENGTH_MS * sampleRate / 1000
        val edge = SWEEP_EDGE_MS * sampleRate / 1000
        val slope = (TO_HZ - FROM_HZ) / (LENGTH_MS / 1000.0)
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val window = when {
                i < edge -> 0.5 * (1 - cos(PI * i / edge))
                i >= n - edge -> 0.5 * (1 - cos(PI * (n - 1 - i) / edge))
                else -> 1.0
            }
            (cos(2 * PI * (FROM_HZ * t + slope * t * t / 2)) * window).toFloat()
        }
    }

    /** What the server mixes into the stream for one probe: the sweep with its peak at
     *  [LEVEL_DBFS]. */
    fun render(sampleRate: Int): FloatArray {
        require(sampleRate / 2 > BAND_HI_HZ) { "the probe does not fit a $sampleRate Hz stream" }
        val sweep = measuredLayer(sampleRate)
        val gain = 10.0.pow(LEVEL_DBFS / 20.0).toFloat()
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
