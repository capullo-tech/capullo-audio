package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.log10

/**
 * [ProbeDetector] on captures built here. These prove the rule on signals whose answer is
 * known; they say nothing about rooms and speakers. That evidence is the rig lab of
 * 2026-12-09 and its offline replay ([ProbeLabReplayTest]).
 */
class ProbeDetectorTest {

    private val rate = MicCapture.SAMPLE_RATE
    private val detector = ProbeDetector(rate)
    private val air = detector.template(ProbeSignal.Tier.AIR)
    private val silent = detector.template(ProbeSignal.Tier.SILENT)

    private fun ms(ms: Double) = (ms * rate / 1000).toInt()

    /** White noise at [rms], the floor of a room. */
    private fun room(seconds: Double, rms: Double, seed: Long = 1): FloatArray {
        val random = Random(seed)
        return FloatArray((seconds * rate).toInt()) { (random.nextGaussian() * rms).toFloat() }
    }

    private fun FloatArray.play(template: ProbeDetector.Template, at: Int, gain: Double) = apply {
        for (i in template.samples.indices) this[at + i] += (template.samples[i] * gain).toFloat()
    }

    /** A speaker that passes nothing above [cutoffHz], as the HK Neo above 16 to 17 kHz. */
    private fun FloatArray.throughSpeaker(cutoffHz: Int): FloatArray {
        var n = 1
        while (n < size) n = n shl 1
        val re = DoubleArray(n) { if (it < size) this[it].toDouble() else 0.0 }
        val im = DoubleArray(n)
        Dsp.fft(re, im)
        val cut = (cutoffHz.toLong() * n / rate).toInt()
        for (k in cut..n - cut) {
            re[k] = 0.0
            im[k] = 0.0
        }
        Dsp.fft(re, im, inverse = true)
        return FloatArray(size) { re[it].toFloat() }
    }

    private fun assertArrivalAt(expected: Int, d: ProbeDetector.Detection) {
        // "First within 10 dB of the strongest" is on the main lobe's rise: at most half a
        // main lobe (1 / bandwidth, 0.33 ms for the 3 kHz of AIR) before the true start.
        assertTrue("arrival ${d.arrival}, expected $expected", expected - d.arrival in 0..ms(0.33))
    }

    @Test
    fun `a probe in room noise is found where it starts, with its gain`() {
        for (at in intArrayOf(ms(400.0), ms(733.3), ms(1210.7))) {
            val capture = room(2.0, rms = 0.01).play(air, at, gain = 0.02)
            val d = detector.detect(capture, air, at - ms(300.0), at + ms(300.0))!!
            assertTrue("margin ${d.marginDb}", d.accepted)
            assertArrivalAt(at, d)
            assertEquals(at.toDouble(), d.peak.toDouble(), 1.0)
            assertEquals(0.0, 20 * log10(d.gain / 0.02), 0.5)
        }
    }

    @Test
    fun `noise alone is not accepted`() {
        for (seed in 1L..20L) {
            val d = detector.detect(room(2.0, rms = 0.01, seed), air, ms(400.0), ms(1000.0))!!
            assertFalse("seed $seed: margin ${d.marginDb}", d.accepted)
        }
    }

    @Test
    fun `digital silence gives no detection`() {
        assertNull(detector.detect(FloatArray(rate), air, ms(300.0), ms(600.0)))
    }

    @Test
    fun `the first path is the arrival when a reflection is stronger`() {
        // The HK Neo's case: its strongest 17-20 kHz arrival was a reflection 15.4 ms late.
        val at = ms(600.0)
        val capture = room(2.0, rms = 0.001)
            .play(air, at, gain = 0.06)
            .play(air, at + ms(15.4), gain = 0.1)
        val d = detector.detect(capture, air, at - ms(40.0), at + ms(40.0))!!
        assertTrue("margin ${d.marginDb}", d.accepted)
        assertArrivalAt(at, d)
        assertEquals((at + ms(15.4)).toDouble(), d.peak.toDouble(), 1.0)
    }

    @Test
    fun `a copy 54 ms early and 8 dB down fails the margin, 14 dB down passes`() {
        // What a template with a ghost does (the pew), and what the 10 dB margin is for. The
        // window is the calibrator's +-60 ms, so the ghost lies inside it: the cluster gap,
        // not the window, keeps it from being the arrival.
        val at = ms(600.0)
        fun detect(ghostDb: Double): ProbeDetector.Detection {
            val capture = room(2.0, rms = 0.001)
                .play(air, at, gain = 0.1)
                .play(air, at - ms(54.0), gain = 0.1 * Math.pow(10.0, ghostDb / 20))
            return detector.detect(capture, air, at - ms(60.0), at + ms(60.0))!!
        }
        val loud = detect(-8.0)
        assertArrivalAt(at, loud)
        assertEquals(8.0, loud.marginDb, 0.5)
        assertFalse(loud.accepted)
        val faint = detect(-14.0)
        assertArrivalAt(at, faint)
        assertTrue("margin ${faint.marginDb}", faint.accepted)
    }

    @Test
    fun `a cluster's earliest answer is the arrival, wherever its second one lies around 6 dB`() {
        // The OnePlus 3T's 12-16 kHz probe at the razr, 2026-12-10: answers at -29.1 ms (-8 dB),
        // -26.6 ms (-5.3 to -6.2 dB) and -19.8 ms (-1.8 to -4.1 dB) before the strongest. Under
        // the old 6 dB rule the arrival flipped with the second answer, and the margin with it.
        val tsip = detector.template(ProbeSignal.Tier.TSIP)
        val strongest = ms(700.0)
        val first = strongest - ms(29.1)
        for ((secondDb, thirdDb) in listOf(-5.3 to -1.8, -6.2 to -4.1)) {
            fun db(v: Double) = 0.1 * Math.pow(10.0, v / 20)
            val capture = room(2.0, rms = 0.001)
                .play(tsip, first, gain = db(-8.0))
                .play(tsip, strongest - ms(26.6), gain = db(secondDb))
                .play(tsip, strongest - ms(19.8), gain = db(thirdDb))
                .play(tsip, strongest, gain = db(0.0))
            val d = detector.detect(capture, tsip, strongest - ms(60.0), strongest + ms(60.0))!!
            assertTrue("second at $secondDb dB: margin ${d.marginDb}", d.accepted)
            // Half TSIP's main lobe: 1 / 5 kHz.
            assertTrue("second at $secondDb dB: arrival ${d.arrival}, expected $first", first - d.arrival in 0..ms(0.2))
            assertEquals(strongest.toDouble(), d.peak.toDouble(), 1.0)
        }
    }

    @Test
    fun `a speaker that does not pass the band fails that tier and passes the next`() {
        val silentAt = ms(400.0)
        val airAt = ms(1300.0)
        val played = FloatArray(2 * rate).play(silent, silentAt, gain = 0.25).play(air, airAt, gain = 0.25)
        val heard = played.throughSpeaker(cutoffHz = 16_500)
        val capture = room(2.0, rms = 0.01).also { for (i in it.indices) it[i] += heard[i] }

        val high = detector.detect(capture, silent, silentAt - ms(40.0), silentAt + ms(40.0))!!
        assertFalse("margin ${high.marginDb}", high.accepted)
        val low = detector.detect(capture, air, airAt - ms(40.0), airAt + ms(40.0))!!
        assertTrue("margin ${low.marginDb}", low.accepted)
        assertArrivalAt(airAt, low)
    }

    @Test
    fun `an arrival too close to the start of the capture is not accepted`() {
        val at = ms(100.0) // less than PRE_ARRIVAL_MS of capture before it
        val capture = room(1.0, rms = 0.001).play(air, at, gain = 0.1)
        val d = detector.detect(capture, air, 0, at + ms(40.0))!!
        assertArrivalAt(at, d)
        assertFalse(d.accepted)
    }
}
