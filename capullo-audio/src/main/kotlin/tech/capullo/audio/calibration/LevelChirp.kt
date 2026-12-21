package tech.capullo.audio.calibration

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The sound of the level round of the ultrasound run ([UltrasoundCalibrator]): a soft
 * logarithmic sweep through the middle of the band, [FROM_HZ] to [TO_HZ] over [LENGTH_MS], at
 * music level. Each speaker plays one alone, and how strongly the microphone hears it is that
 * speaker's level at this phone.
 *
 * Form and measure are wave 3's (`session55-evidence-2026-12-21/level/`: `chirp.py`, and
 * `ch_energy` in `est4.py`). The owner chose them on 2026-12-21 over the power of the music
 * itself: the chirp was measurable at every microphone and volume, 19 to 42 dB over the room,
 * and one chirp of a steady speaker repeated within 0.5 dB. It is audible, about a second per
 * speaker; that replaced the "nothing audible" rule of 2026-12-09 for this round.
 *
 * **Measure.** The matched filter of the capture against the sweep; the arrival is its
 * strongest answer, and the level is the filter's energy from [BEFORE_MS] before the arrival to
 * [AFTER_MS] after it, the first path with the early reflections. Not thread-safe: a [Filter]
 * caches its spectra.
 */
object LevelChirp {

    /** The sweep: equal time per octave, so that it weights the band like third-octave bands. */
    internal const val FROM_HZ = 300.0
    internal const val TO_HZ = 4_500.0
    const val LENGTH_MS = 1_000

    /** Raised-cosine fades at each end. */
    private const val FADE_MS = 20

    /** The RMS level it is mixed at: wave 3's program had its music and its chirp at this. */
    const val LEVEL_DBFS_RMS = -18.0

    /** The window the energy is taken in, around the arrival (est4's `W_LO` and `W_HI`). */
    const val BEFORE_MS = 5
    const val AFTER_MS = 60

    /** The sweep at [sampleRate], peak 1.0: what the filter looks for. */
    fun measuredLayer(sampleRate: Int): FloatArray {
        val n = LENGTH_MS * sampleRate / 1000
        val seconds = LENGTH_MS / 1000.0
        val k = ln(TO_HZ / FROM_HZ)
        val fade = FADE_MS * sampleRate / 1000
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val ramp = when {
                i < fade -> 0.5 - 0.5 * cos(PI * i / fade)
                i >= n - fade -> 0.5 - 0.5 * cos(PI * (n - 1 - i) / fade)
                else -> 1.0
            }
            (sin(2 * PI * FROM_HZ * seconds / k * (exp(t * k / seconds) - 1)) * ramp).toFloat()
        }
    }

    /** What the server mixes into the stream: the sweep at [LEVEL_DBFS_RMS]. */
    fun render(sampleRate: Int): FloatArray {
        val sweep = measuredLayer(sampleRate)
        var sum = 0.0
        for (v in sweep) sum += v.toDouble() * v
        val gain = (10.0.pow(LEVEL_DBFS_RMS / 20) / sqrt(sum / sweep.size)).toFloat()
        for (i in sweep.indices) sweep[i] *= gain
        return sweep
    }

    /** The matched filter at one rate. */
    class Filter(private val sampleRate: Int) {
        val template = measuredLayer(sampleRate)

        /** Samples of [BEFORE_MS] and of [AFTER_MS]. */
        val before = BEFORE_MS * sampleRate / 1000
        val after = AFTER_MS * sampleRate / 1000

        private val spectra = HashMap<Int, Pair<DoubleArray, DoubleArray>>()

        /**
         * The filter's answer for a sweep that starts at index i of [region], for i below
         * [count]. [region] must hold `count - 1` samples more than the sweep.
         */
        fun scan(region: FloatArray, count: Int): DoubleArray {
            require(region.size >= count - 1 + template.size) { "the region ends before the last sweep it is asked about" }
            var n = 1
            while (n < region.size) n = n shl 1
            val re = DoubleArray(n)
            val im = DoubleArray(n)
            for (i in region.indices) re[i] = region[i].toDouble()
            Dsp.fft(re, im)
            val (tRe, tIm) = spectra.getOrPut(n) {
                val r = DoubleArray(n)
                val m = DoubleArray(n)
                for (i in template.indices) r[i] = template[i].toDouble()
                Dsp.fft(r, m)
                r to m
            }
            // Times the conjugate: a correlation. Nothing wraps into the indexes read, since
            // each reads at most [region]'s own length.
            for (k in 0 until n) {
                val xr = re[k]
                val xi = im[k]
                re[k] = xr * tRe[k] + xi * tIm[k]
                im[k] = xi * tRe[k] - xr * tIm[k]
            }
            Dsp.fft(re, im, inverse = true)
            return re.copyOf(count)
        }

        /** The energy of [answers] in the window around [arrival]. */
        fun energy(answers: DoubleArray, arrival: Int): Double {
            var sum = 0.0
            for (i in maxOf(arrival - before, 0)..minOf(arrival + after, answers.size - 1)) sum += answers[i] * answers[i]
            return sum
        }

        /** The energy a clean copy of the sweep as mixed ([render]) gives: the level's 0 dB. */
        val unitEnergy: Double by lazy {
            val sweep = render(sampleRate)
            val region = FloatArray(before + after + template.size)
            sweep.copyInto(region, before)
            energy(scan(region, before + after + 1), before)
        }
    }
}
