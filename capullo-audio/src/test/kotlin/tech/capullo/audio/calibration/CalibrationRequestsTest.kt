package tech.capullo.audio.calibration

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.audio.calibration.SyncCalibrator.State

class CalibrationRequestsTest {

    @Test
    fun `an offer reads back as it was sent, and anything else is no offer`() {
        val offers = listOf(
            CalibrationOffer(State.Idle),
            CalibrationOffer(State.Running("OnePlus: listening for the probe at -6 dBFS"), request = "a1"),
            CalibrationOffer(State.Done("every speaker in step"), request = "a1"),
            CalibrationOffer(State.Partly("HTC not found")),
            CalibrationOffer(State.Done("razr [S]"), request = "b2", refused = "the stream is locked"),
            CalibrationOffer(State.Failed("no probe of razr, the reference, was found")),
        )
        for (offer in offers) assertEquals(offer, CalibrationOffer.parse(offer.toJson()))
        // The level report stays with the broadcaster.
        val levels = LevelReport(anchorId = null, speakers = emptyMap())
        assertEquals(State.Done("x"), CalibrationOffer.parse(CalibrationOffer(State.Done("x", levels)).toJson())!!.state)

        assertNull(CalibrationOffer.parse(null))
        assertNull(CalibrationOffer.parse(""))
        assertNull(CalibrationOffer.parse("not json"))
        assertNull(CalibrationOffer.parse("""{"state":"dancing"}"""))
    }

    @Test
    fun `progress goes out at most once a pace, the latest of it, and an end at once`() = runTest {
        val states = MutableStateFlow<State>(State.Idle)
        val sent = ArrayList<Pair<Long, State>>()
        val job = launch { CalibrationOffer.paced(states, paceMs = 4_000).collect { sent += testScheduler.currentTime to it } }
        runCurrent()
        states.value = State.Running("a")
        advanceTimeBy(1_000)
        states.value = State.Running("b")
        advanceTimeBy(1_000)
        states.value = State.Running("c")
        advanceTimeBy(3_000)
        states.value = State.Running("d")
        advanceTimeBy(500)
        states.value = State.Done("all in step")
        runCurrent()
        job.cancel()

        assertEquals(
            listOf(0L to State.Idle, 4_000L to State.Running("c"), 5_500L to State.Done("all in step")),
            sent,
        )
    }

    @Test
    fun `a request is answered once, then taken back, and the client shows the broadcaster's run`() = runTest {
        val sent = ArrayList<String?>()
        val asker = CalibrationAsker(backgroundScope, { sent += it }, newId = { "a1" })

        assertFalse("no broadcaster that takes requests", asker.ask("razr"))
        assertNull(asker.state.value)

        asker.onOffer(CalibrationOffer(State.Done("an earlier run")))
        assertTrue(asker.ask("razr"))
        assertEquals(listOf<String?>("a1"), sent)
        assertEquals(State.Running("asked razr for a calibration"), asker.state.value)
        assertFalse("a second press while one waits", asker.ask("razr"))
        // Another client's run going on does not answer this one.
        asker.onOffer(CalibrationOffer(State.Done("an earlier run")))
        assertEquals(State.Running("asked razr for a calibration"), asker.state.value)

        asker.onOffer(CalibrationOffer(State.Running("asked by OnePlus"), request = "a1"))
        assertEquals(listOf("a1", null), sent)
        assertEquals(State.Running("asked by OnePlus"), asker.state.value)
        assertFalse("not while the broadcaster runs", asker.ask("razr"))

        asker.onOffer(CalibrationOffer(State.Done("every speaker in step"), request = "a1"))
        assertEquals(State.Done("every speaker in step"), asker.state.value)
        advanceTimeBy(CalibrationAsker.ANSWER_TIMEOUT_MS * 2)
        assertEquals("nothing more sent once answered", listOf("a1", null), sent)
    }

    @Test
    fun `a refusal shows until the broadcaster's state moves on`() = runTest {
        val sent = ArrayList<String?>()
        val asker = CalibrationAsker(backgroundScope, { sent += it }, newId = { "b2" })
        asker.onOffer(CalibrationOffer(State.Done("an earlier run")))
        asker.ask("razr")

        asker.onOffer(CalibrationOffer(State.Done("an earlier run"), request = "b2", refused = "the stream is locked"))
        assertEquals(listOf("b2", null), sent)
        assertEquals(State.Failed("razr did not run it: the stream is locked"), asker.state.value)
        asker.onOffer(CalibrationOffer(State.Done("an earlier run"), request = "b2", refused = "the stream is locked"))
        assertEquals(State.Failed("razr did not run it: the stream is locked"), asker.state.value)

        asker.onOffer(CalibrationOffer(State.Running("asked by OPPO"), request = "c3"))
        assertEquals(State.Running("asked by OPPO"), asker.state.value)
    }

    @Test
    fun `no answer, or the offer gone, takes the request back`() = runTest {
        val sent = ArrayList<String?>()
        val asker = CalibrationAsker(backgroundScope, { sent += it }, newId = { "d4" })
        asker.onOffer(CalibrationOffer(State.Idle))
        asker.ask("razr")
        advanceTimeBy(CalibrationAsker.ANSWER_TIMEOUT_MS - 1)
        assertEquals(listOf<String?>("d4"), sent)
        advanceTimeBy(2)
        assertEquals(listOf("d4", null), sent)
        assertEquals(State.Failed("razr did not answer"), asker.state.value)

        asker.ask("razr")
        asker.onOffer(null)
        assertEquals(listOf("d4", null, "d4", null), sent)
        assertNull(asker.state.value)
        advanceTimeBy(CalibrationAsker.ANSWER_TIMEOUT_MS * 2)
        assertEquals(4, sent.size)
    }
}
