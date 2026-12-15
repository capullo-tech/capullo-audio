package tech.capullo.audio.calibration

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationHostTest {

    private class Memory : AlignmentMemory {
        val known = LinkedHashMap<String, SpeakerRecord>()
        override fun record(clientId: String) = known[clientId]
        override fun remember(clientId: String, record: SpeakerRecord) {
            known[clientId] = record
        }
        override fun forget(clientId: String) {
            known.remove(clientId)
        }
        override fun forgetAll() = known.clear()
    }

    private val record = SpeakerRecord(0, ProbeSignal.Tier.TSIP, -6, 0.0, 0, 0.0, 0, null)

    private fun host(memory: AlignmentMemory) = CalibrationHost(
        context = ContextWrapper(null),
        control = { null },
        connectedClients = { emptyList() },
        clientLatencies = { emptyMap() },
        localClientId = { "me" },
        reference = { null },
        alignment = memory,
    )

    @Test
    fun `this device's own client coming back keeps its record, another's is forgotten`() {
        // The broadcaster's own client leaves on a pause and says hello on play (rig,
        // 2026-12-15): its record is the reference every other record is measured against.
        val memory = Memory().apply {
            remember("me", record)
            remember("neo", record)
            remember("guer", record)
        }
        val host = host(memory)

        host.forgetSpeaker("me")
        host.forgetSpeaker("neo")

        assertEquals(setOf("me", "guer"), memory.known.keys)
    }
}
