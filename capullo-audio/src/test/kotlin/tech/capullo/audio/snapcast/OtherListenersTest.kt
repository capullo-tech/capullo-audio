package tech.capullo.audio.snapcast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.audio.calibration.SyncCalibrator

class OtherListenersTest {

    private val me = "02:00:00:aa"

    @Test
    fun `this phone alone is nobody else`() {
        assertFalse(listOf(testGroup(testClient(me))).othersListening(me))
        assertFalse(emptyList<Group>().othersListening(me))
    }

    /** The server may add to the host id; such a client is still this phone's. */
    @Test
    fun `a client whose id holds this phone's id is this phone's`() {
        assertFalse(listOf(testGroup(testClient("$me#2"))).othersListening(me))
    }

    @Test
    fun `a second client that is connected and not muted listens`() {
        val groups = listOf(testGroup(testClient(me)), testGroup(testClient("kitchen")))
        assertTrue(groups.othersListening(me))
    }

    @Test
    fun `a muted client does not listen`() {
        val groups = listOf(testGroup(testClient(me), testClient("kitchen", muted = true)))
        assertFalse(groups.othersListening(me))
    }

    @Test
    fun `a client that is not connected does not listen`() {
        val groups = listOf(testGroup(testClient(me), testClient("kitchen", connected = false)))
        assertFalse(groups.othersListening(me))
    }

    @Test
    fun `a client in a muted group does not listen`() {
        val groups = listOf(testGroup(testClient(me)), testGroup(testClient("kitchen"), muted = true))
        assertFalse(groups.othersListening(me))
    }

    /** Unclear counts as a listener: a wrong yes only lets the stream run unheard. */
    @Test
    fun `a client at volume 0 that is not muted listens`() {
        val groups = listOf(testGroup(testClient(me), testClient("kitchen", percent = 0)))
        assertTrue(groups.othersListening(me))
    }

    @Test
    fun `a web player listens`() {
        val groups = listOf(testGroup(testClient(me), testClient("qcweb-1f3a")))
        assertTrue(groups.othersListening(me))
    }

    @Test
    fun `a calibration's reference tap does not listen`() {
        val tap = testClient(SyncCalibrator.REFERENCE_TAP_PREFIX + "x")
        assertFalse(listOf(testGroup(testClient(me)), testGroup(tap)).othersListening(me))
    }

    /** Without this phone's id no client can be told to be its own, so each one counts. */
    @Test
    fun `with no id of this phone every connected unmuted client listens`() {
        assertTrue(listOf(testGroup(testClient(me))).othersListening(""))
    }
}
