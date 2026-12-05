package tech.capullo.audio.snapcast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalClientTest {

    private val me = "02:00:00:aa"

    @Test
    fun `the client that carries this phone's host id is local`() {
        assertTrue(isLocalClientId(me, me))
        assertTrue(testClient(me).isLocal(me))
    }

    /** Snapcast adds `#<n>` to the host id for an instance other than 1. */
    @Test
    fun `a second instance on this phone is local`() {
        assertTrue(isLocalClientId("$me#2", me))
        assertTrue(testClient("$me#2").isLocal(me))
    }

    @Test
    fun `another device is not local`() {
        assertFalse(isLocalClientId("02:00:00:bb", me))
        assertFalse(isLocalClientId("qcweb-1f3a", me))
    }

    /** Every string holds "", so without the guard an unknown host id would match every client. */
    @Test
    fun `an empty host id matches no client`() {
        assertFalse(isLocalClientId(me, ""))
        assertFalse(isLocalClientId("", ""))
        assertFalse(testClient("kitchen").isLocal(""))
    }

    @Test
    fun `a client whose id is only a part of the host id is not local`() {
        assertFalse(isLocalClientId("02:00", me))
        assertFalse(isLocalClientId("", me))
    }
}
