package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** [LevelChirp]: its level as mixed, and the filter's arrival and energy on a known capture. */
class LevelChirpTest {

    private val rate = 48_000

    @Test
    fun `the chirp is mixed at -18 dBFS RMS`() {
        val chirp = LevelChirp.render(rate)
        val rms = sqrt(chirp.sumOf { it.toDouble() * it } / chirp.size)
        assertEquals(LevelChirp.LEVEL_DBFS_RMS, 20 * log10(rms), 0.01)
        assertEquals(rate * LevelChirp.LENGTH_MS / 1000, chirp.size)
    }

    @Test
    fun `a copy 12 dB down with a reflection in noise reads 12 dB down at its first path, as the window holds both`() {
        val filter = LevelChirp.Filter(rate)
        val chirp = LevelChirp.render(rate)
        val noise = Random(3)
        val region = FloatArray(3 * rate) { (noise.nextGaussian() * 0.002).toFloat() }
        val at = 40_000
        val echo = at + rate * 20 / 1000 // inside the window, 20 ms later
        for (i in chirp.indices) {
            region[at + i] += 0.25f * chirp[i]
            region[echo + i] += -0.1f * chirp[i] // an inverted reflection, 8 dB under the first path
        }
        val count = region.size - filter.template.size + 1
        val answers = filter.scan(region, count)

        val strongest = answers.indices.maxBy { abs(answers[it]) }
        assertEquals(at.toDouble(), strongest.toDouble(), 1.0)
        val db = 10 * log10(filter.energy(answers, strongest) / filter.unitEnergy)
        // The first path's 0.25 and the reflection's 0.1 add up in energy: 10 log10(0.0625 + 0.01).
        assertEquals(10 * log10(0.0725), db, 0.2)
    }
}
