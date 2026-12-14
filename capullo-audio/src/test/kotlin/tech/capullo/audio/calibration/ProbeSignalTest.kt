package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

class ProbeSignalTest {

    private val rate = MicCapture.SAMPLE_RATE
    private val detector = ProbeDetector(rate)

    /**
     * The highest point of the band-limited autocorrelation outside
     * +-[ProbeSignal.SIDELOBE_GUARD_MS], in dB against its peak, and where it is in ms.
     */
    private fun worstSidelobe(template: ProbeDetector.Template): Pair<Double, Double> {
        val pad = template.samples.size
        val padded = FloatArray(3 * pad)
        template.samples.copyInto(padded, pad)
        val envelope = detector.envelope(padded, 0, padded.size, template, 2 * pad)
        val guard = (ProbeSignal.SIDELOBE_GUARD_MS * rate / 1000).toInt()
        var worst = 0
        for (i in 0 until 2 * pad) {
            if (abs(i - pad) > guard && envelope[i] > envelope[worst]) worst = i
        }
        return 20 * log10(envelope[worst] / envelope[pad]) to (worst - pad) * 1000.0 / rate
    }

    @Test
    fun `every measured layer keeps its sidelobes under the limit`() {
        for (tier in ProbeSignal.Tier.entries) {
            val (db, atMs) = worstSidelobe(detector.template(tier))
            assertTrue(
                "$tier: sidelobe %.1f dB at %.1f ms".format(db, atMs),
                db < ProbeSignal.MAX_SIDELOBE_DB,
            )
        }
    }

    @Test
    fun `an exponential sweep with its own harmonic breaks the rule at the ghost's offset`() {
        // The old "pew": the second harmonic of a falling exponential sweep is the same sweep
        // earlier in time, by T * ln 2 / ln(from / to).
        val seconds = 0.2
        val from = 6000.0
        val to = 500.0
        val n = (seconds * rate).toInt()
        val pew = FloatArray(n) { i ->
            val t = i.toDouble() / rate
            val phase = 2 * PI * from * seconds / ln(to / from) * ((to / from).pow(t / seconds) - 1)
            ((cos(phase) + 0.5 * cos(2 * phase)) * sin(PI * i / n)).toFloat()
        }
        val (db, atMs) = worstSidelobe(ProbeDetector.Template(pew, 400, 13_500))
        assertTrue("sidelobe %.1f dB".format(db), db > ProbeSignal.MAX_SIDELOBE_DB)
        assertEquals(seconds * 1000 * ln(2.0) / ln(from / to), abs(atMs), 1.0)
    }

    @Test
    fun `fixed tones break the rule`() {
        val n = rate / 2
        val bell = FloatArray(n) { i ->
            val t = i.toDouble() / rate
            (exp(-t / 0.2) * (sin(2 * PI * 880 * t) + 0.5 * sin(2 * PI * 2400 * t))).toFloat()
        }
        val (db, _) = worstSidelobe(ProbeDetector.Template(bell, 700, 9_000))
        assertTrue("sidelobe %.1f dB".format(db), db > -3.0)
    }

    @Test
    fun `a rendered probe peaks at its level, also at 44100 Hz`() {
        for (streamRate in intArrayOf(44_100, 48_000)) {
            for (tier in ProbeSignal.Tier.entries) {
                val peak = ProbeSignal.render(tier, streamRate, tier.maxLevelDbfs).maxOf { abs(it) }
                assertEquals("$tier at $streamRate", tier.maxLevelDbfs.toDouble(), 20 * log10(peak.toDouble()), 0.1)
            }
        }
    }

    @Test
    fun `gaps repeat with the seed, stay in range and are not one period`() {
        val a = ProbeSignal.Gaps(7).let { g -> List(50) { g.next(rate) } }
        val b = ProbeSignal.Gaps(7).let { g -> List(50) { g.next(rate) } }
        assertEquals(a, b)
        assertTrue(a.all { it in ProbeSignal.MIN_GAP_MS * rate / 1000..ProbeSignal.MAX_GAP_MS * rate / 1000 })
        // Spread over most of the range, so that no two neighbours can be told as one period.
        assertTrue(a.max() - a.min() > (ProbeSignal.MAX_GAP_MS - ProbeSignal.MIN_GAP_MS) * rate / 1000 / 2)
    }
}
