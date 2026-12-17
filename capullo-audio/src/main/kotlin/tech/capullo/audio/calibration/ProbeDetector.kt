package tech.capullo.audio.calibration

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Finds a probe of [ProbeSignal] in a mic capture: a matched filter against the measured
 * layer, limited to the layer's band, at the capture's full rate (no decimation: the high
 * tiers live above 11.5 kHz), read as an envelope.
 *
 * The rule is the one that produced the rig tables of 2026-12-09
 * (`REVIEW-turn-calibration.md`), with the arrival widened from 6 to 10 dB on 2026-12-12; the
 * 150 ms and 10 dB margin below are that analysis' choices, applied to every probe alike:
 *
 *  - The ARRIVAL is the earliest answer of the strongest one's cluster: walking back from the
 *    strongest, the earliest sample within [arrivalRatio] of it, as long as no gap longer than
 *    [clusterGapMs] separates it from the next such sample. Strongest is not first: the HK
 *    Neo's strongest 17-20 kHz arrival was a reflection 15.4 ms after the first one, and the
 *    OnePlus 3T's 12-16 kHz probe reached the razr as four answers, at -29.1 ms (-6.0 to
 *    -8.9 dB), -26.6 ms (-5.0 to -6.2 dB), -19.8 ms (-1.8 to -4.1 dB) and 0 ms. With 6 dB the
 *    arrival flipped between -26.6 and -19.8 ms on a fraction of a dB, and on -19.8 ms the
 *    earlier answers fell before it and the margin dropped to 6 dB. "First above a noise
 *    threshold" fires on sidelobes (5 to 114 ms early on the razr), hence relative to the
 *    strongest; the gap keeps a ghost of the template (54 ms early) out of the cluster.
 *  - It is ACCEPTED only if the strongest stands [MIN_MARGIN_DB] above everything in the
 *    [PRE_ARRIVAL_MS] before the arrival. A speaker that does not pass the band, a ghost of
 *    the template and plain noise all fail this.
 *
 * [arrivalRatio] and [clusterGapMs] differ from the defaults only to replay the lab's own rule.
 *
 * Not thread-safe: a [Template] caches its spectra.
 */
class ProbeDetector(
    private val sampleRate: Int = MicCapture.SAMPLE_RATE,
    private val arrivalRatio: Double = FIRST_ARRIVAL_RATIO,
    clusterGapMs: Int = CLUSTER_GAP_MS,
) {

    private val clusterGap =
        (clusterGapMs.toLong() * sampleRate / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** A measured layer at this detector's rate and the band it is looked for in. */
    class Template(val samples: FloatArray, val loHz: Int, val hiHz: Int) {
        /** By FFT size: the conjugate spectrum times the band weight, positive bins only. */
        internal val spectra = HashMap<Int, Pair<DoubleArray, DoubleArray>>()

        /** By FFT size: the envelope a unit-gain copy of the layer gives. */
        internal val unitPeaks = HashMap<Int, Double>()
    }

    /**
     * [arrival] and [peak] are capture indexes of the probe's first sample, for the first and
     * for the strongest path. [gain] is the strongest path's amplitude against the layer at
     * peak 1.0. [marginDb] is the strongest over the highest point of the pre-arrival window.
     */
    class Detection(
        val arrival: Int,
        val peak: Int,
        val gain: Double,
        val marginDb: Double,
        val accepted: Boolean,
    )

    private val templates = HashMap<Pair<ProbeSignal.Tier, ProbeSignal.Half?>, Template>()

    /** The template of [tier]'s probe, or of [half] of it ([ProbeSignal.Half]). */
    fun template(tier: ProbeSignal.Tier, half: ProbeSignal.Half? = null): Template = templates.getOrPut(tier to half) {
        val (loHz, hiHz) = ProbeSignal.bandOf(tier, half)
        Template(ProbeSignal.measuredLayer(tier, sampleRate, half), loHz, hiHz)
    }

    /**
     * Looks for a probe that starts in [from] until [until] of [capture]. Returns null if the
     * window holds nothing at all (digital silence, or it lies outside the capture).
     *
     * An arrival whose pre-arrival window starts before the capture is not accepted: the
     * margin would be taken over less than it promises.
     */
    fun detect(capture: FloatArray, template: Template, from: Int, until: Int): Detection? {
        val searchFrom = from.coerceAtLeast(0)
        val searchUntil = until.coerceAtMost(capture.size)
        if (searchFrom >= searchUntil) return null
        val pre = PRE_ARRIVAL_MS * sampleRate / 1000
        val edge = FILTER_EDGE_MS * sampleRate / 1000
        val start = (searchFrom - pre - edge).coerceAtLeast(0)
        val end = (searchUntil + template.samples.size + edge).coerceAtMost(capture.size)
        val count = searchUntil - start
        val envelope = envelope(capture, start, end, template, count)

        var peak = searchFrom - start
        for (i in peak until count) if (envelope[i] > envelope[peak]) peak = i
        if (envelope[peak] <= 0.0) return null
        val threshold = arrivalRatio * envelope[peak]
        var arrival = peak
        var back = peak - 1
        while (back >= searchFrom - start && arrival - back <= clusterGap) {
            if (envelope[back] >= threshold) arrival = back
            back--
        }

        val preFrom = arrival + start - pre
        val preUntil = arrival - PRE_ARRIVAL_GUARD_MS * sampleRate / 1000
        var before = 0.0
        for (i in (preFrom - start).coerceAtLeast(0) until preUntil) {
            if (envelope[i] > before) before = envelope[i]
        }
        val marginDb = 20 * log10(envelope[peak] / before)
        return Detection(
            arrival = arrival + start,
            peak = peak + start,
            gain = envelope[peak] / unitPeak(template, envelope.size),
            marginDb = marginDb,
            accepted = preFrom >= 0 && marginDb >= MIN_MARGIN_DB,
        )
    }

    /**
     * The envelope of the band-limited matched filter for probe starts at `start + i`, for i
     * below [count]; the rest of the returned array (as long as the FFT) is scratch. One pass
     * in the frequency domain: capture spectrum times the conjugate template spectrum times
     * the band weight, negative frequencies dropped, so the inverse transform is the analytic
     * signal and its magnitude the envelope.
     */
    internal fun envelope(
        capture: FloatArray,
        start: Int,
        end: Int,
        template: Template,
        count: Int,
    ): DoubleArray {
        // Room for the template's length and the filter's ringing, so that the circular
        // correlation does not wrap into the part that is read.
        val needed = end - start + template.samples.size + FILTER_EDGE_MS * sampleRate / 1000
        var n = 1
        while (n < needed) n = n shl 1
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in start until end) re[i - start] = capture[i].toDouble()
        Dsp.fft(re, im)
        val (tRe, tIm) = spectrum(template, n)
        for (k in 0 until n / 2) {
            val xr = re[k]
            val xi = im[k]
            re[k] = xr * tRe[k] - xi * tIm[k]
            im[k] = xr * tIm[k] + xi * tRe[k]
        }
        re.fill(0.0, n / 2, n)
        im.fill(0.0, n / 2, n)
        Dsp.fft(re, im, inverse = true)
        for (i in 0 until count) re[i] = hypot(re[i], im[i])
        return re
    }

    private fun spectrum(template: Template, n: Int) = template.spectra.getOrPut(n) {
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in template.samples.indices) re[i] = template.samples[i].toDouble()
        Dsp.fft(re, im)
        val outRe = DoubleArray(n / 2)
        val outIm = DoubleArray(n / 2)
        for (k in 1 until n / 2) {
            // 2 for the dropped negative half; conjugate for a correlation.
            val w = 2 * bandWeight(k.toDouble() * sampleRate / n, template.loHz, template.hiHz)
            outRe[k] = re[k] * w
            outIm[k] = -im[k] * w
        }
        outRe to outIm
    }

    /** What [envelope] reads at the start of a clean copy of the layer at peak 1.0. */
    private fun unitPeak(template: Template, n: Int) = template.unitPeaks.getOrPut(n) {
        val (tRe, tIm) = spectrum(template, n)
        var sum = 0.0
        for (k in 1 until n / 2) {
            val w = 2 * bandWeight(k.toDouble() * sampleRate / n, template.loHz, template.hiHz)
            if (w > 0.0) sum += (tRe[k] * tRe[k] + tIm[k] * tIm[k]) / w
        }
        sum / n
    }

    /**
     * The band limit: the power response of a Butterworth band-pass of [BAND_ORDER] pole
     * pairs, squared. It is what the lab analysis applied (that filter, run forward and
     * backward, over the capture and over the template), so that the margins measured there
     * hold here. Zero phase: the weight is real.
     */
    private fun bandWeight(hz: Double, loHz: Int, hiHz: Int): Double {
        val w = tan(PI * hz / sampleRate)
        val lo = tan(PI * loHz / sampleRate)
        val hi = tan(PI * hiHz / sampleRate)
        val detune = (w * w - lo * hi) / (w * (hi - lo))
        return 1 / (1 + detune.pow(2 * BAND_ORDER)).pow(2)
    }

    companion object {
        /** An answer within this share of the strongest (10 dB) belongs to the arrival's
         *  cluster. As deep as [MIN_MARGIN_DB], so nothing that counts as an answer can stand in
         *  the window that must be clear. 12 dB was tried: it sits on AIR's first sidelobe
         *  (0.6 ms early, in 40 of 150 noisy probes at a 14 dB margin) and moved arrivals of the
         *  lab captures by up to 20.8 ms; 10 dB moved them by at most 2.2 ms. */
        const val FIRST_ARRIVAL_RATIO = 0.3162

        /** The longest gap within a cluster. Wider than the 19.8 ms between the OnePlus 3T's
         *  last two answers and the HK Neo's 15.4 ms reflection; narrower than the 54 ms of the
         *  pew's ghost. */
        const val CLUSTER_GAP_MS = 25

        /** The strongest must stand this far above everything in the pre-arrival window. With
         *  it, the lab's control (a bell of fixed tones) was found 0 times of 60 and the
         *  12-16 kHz sweep 67 of 67. */
        const val MIN_MARGIN_DB = 10.0

        /** Length of the pre-arrival window. It must cover the ghost of a bad template (the
         *  pew's sat 54 ms early) and a first path hidden under a stronger reflection. */
        const val PRE_ARRIVAL_MS = 150

        /** The pre-arrival window ends this long before the arrival: the main lobe's own rise
         *  is not "something before it". */
        const val PRE_ARRIVAL_GUARD_MS = 3

        /** Capture taken in on each side of what is read, for the band filter's ringing. A
         *  guess with room: the narrowest band, a half of TSIP, is 2.5 kHz wide, so its
         *  response is over within a few ms. */
        internal const val FILTER_EDGE_MS = 20

        /** Butterworth order of the band limit, as `butter(6, ...)` of the lab analysis. */
        private const val BAND_ORDER = 6
    }
}
