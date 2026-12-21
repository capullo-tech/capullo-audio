package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What [LevelReport] says on a card and in a run's summary, and when a card says nothing. */
class LevelReportTest {

    private fun speaker(name: String, db: Double?, nextToMic: Boolean = false) = LevelReport.Speaker(name, db, volumePercent = 100, outputVolume = 33, nextToMic = nextToMic)

    private val report = LevelReport(
        anchorId = "neo",
        speakers = linkedMapOf(
            "neo" to speaker("HK Neo", 0.0),
            "guer" to speaker("Guer", 2.4),
            "op3" to speaker("OnePlus", -13.6),
            "same" to speaker("Same", 0.3),
            "htc" to speaker("HTC", null),
        ),
    )

    private val asMade: (String) -> Pair<Int, Int?>? = { 100 to 33 }

    @Test
    fun `a card says its difference in whole dB, the anchor and one not heard say so`() {
        assertEquals("level reference", report.cardText("neo", asMade))
        assertEquals("2 dB louder here", report.cardText("guer", asMade))
        assertEquals("14 dB quieter here", report.cardText("op3", asMade))
        assertEquals("as loud here", report.cardText("same", asMade))
        assertEquals("not heard here", report.cardText("htc", asMade))
        assertNull(report.cardText("web", asMade))
    }

    @Test
    fun `a card says nothing once its own volume, or the anchor's, is not the one it was measured at`() {
        assertNull(report.cardText("guer") { if (it == "guer") 80 to 33 else 100 to 33 })
        assertNull(report.cardText("guer") { if (it == "guer") 100 to 40 else 100 to 33 })
        assertNull(report.cardText("guer") { if (it == "neo") 100 to 20 else 100 to 33 })
        assertNull(report.cardText("guer") { if (it == "guer") null else 100 to 33 })
        // Not heard holds on its own volumes alone.
        assertEquals("not heard here", report.cardText("htc") { if (it == "neo") 100 to 20 else 100 to 33 })
    }

    @Test
    fun `the summary gives each against the reference, or against the loudest and why`() {
        assertEquals(
            "levels here against HK Neo: Guer 2 dB louder, OnePlus 14 dB quieter, Same as loud, HTC not heard",
            report.summary(),
        )
        val ownSpeaker = LevelReport(
            "guer",
            linkedMapOf("razr" to speaker("razr", null, nextToMic = true), "guer" to speaker("Guer", 0.0), "op3" to speaker("OnePlus", -12.0)),
        )
        assertEquals(
            "levels here against Guer, the loudest (razr plays on this phone's own speaker, next to the mic): OnePlus 12 dB quieter",
            ownSpeaker.summary(),
        )
        assertEquals("next to the mic", ownSpeaker.cardText("razr", asMade))
        val unheard = LevelReport("guer", linkedMapOf("neo" to speaker("HK Neo", null), "guer" to speaker("Guer", 0.0)))
        assertEquals("levels here against Guer, the loudest (HK Neo was not heard here): HK Neo not heard", unheard.summary())
        assertEquals("levels: no speaker was heard here", LevelReport(null, linkedMapOf("neo" to speaker("HK Neo", null))).summary())
    }
}
