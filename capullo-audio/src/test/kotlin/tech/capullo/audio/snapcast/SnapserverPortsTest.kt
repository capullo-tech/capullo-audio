package tech.capullo.audio.snapcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.BindException
import java.net.ServerSocket

/**
 * No test here depends on which ports the machine has free: the pre-flight and the draws are
 * fakes, and the only real sockets are one the test itself holds and OS-assigned port 0.
 */
class SnapserverPortsTest {

    /** A bind that records what it opened and closed, and refuses the ports in [busy]. */
    private class FakeBind(private val busy: Set<Int> = emptySet()) : (Int) -> Closeable {
        val opened = mutableListOf<Int>()
        val closed = mutableListOf<Int>()
        override fun invoke(port: Int): Closeable {
            if (port in busy) throw BindException("Address already in use: $port")
            opened += port
            return Closeable { closed += port }
        }
    }

    @Test
    fun `fixed returns three consecutive ports`() {
        val p = SnapserverPorts.fixed(34000)
        assertEquals(34000, p.streamPort)
        assertEquals(34001, p.tcpPort)
        assertEquals(34002, p.httpPort)
    }

    @Test
    fun `fixedIfFree returns the trio and releases every port it bound`() {
        val bind = FakeBind()
        assertEquals(SnapserverPorts.fixed(40000), SnapserverPorts.fixedIfFree(40000, bind))
        assertEquals(listOf(40000, 40001, 40002), bind.opened)
        assertEquals(bind.opened.toSet(), bind.closed.toSet())
    }

    @Test
    fun `fixedIfFree returns null when a port in the trio is taken and releases what it bound`() {
        // A leaked pre-flight socket would keep the stream port from Snapserver.
        val bind = FakeBind(busy = setOf(40001))
        assertNull(SnapserverPorts.fixedIfFree(40000, bind))
        assertEquals(listOf(40000), bind.opened)
        assertEquals(listOf(40000), bind.closed)
    }

    @Test
    fun `fixedIfFree returns null for a port this process holds`() {
        // The real bind: a held port must count as taken.
        ServerSocket(0).use { held ->
            assertNull(SnapserverPorts.fixedIfFree(held.localPort))
        }
    }

    @Test
    fun `free skips a busy block and takes the next draw`() {
        val draws = ArrayDeque(listOf(40000, 50000))
        val p = SnapserverPorts.free({ draws.removeFirst() }) { base ->
            if (base == 40000) null else SnapserverPorts.fixed(base)
        }
        assertEquals(SnapserverPorts.fixed(50000), p)
        assertTrue("expected exactly two draws", draws.isEmpty())
    }

    @Test
    fun `free falls back to three distinct ports when every block is busy`() {
        // Every pre-flight fails; free() must still hand back three usable ports (OS-assigned, so
        // no block) instead of throwing or looping.
        val p = SnapserverPorts.free({ 40000 }) { null }
        assertEquals(3, setOf(p.streamPort, p.tcpPort, p.httpPort).size)
        assertTrue(p.streamPort > 0 && p.tcpPort > 0 && p.httpPort > 0)
    }

    @Test
    fun `random bases keep the whole block inside the ephemeral range`() {
        repeat(10_000) {
            val base = SnapserverPorts.randomBase()
            assertTrue("base $base outside 32768..60997", base >= 32768 && base + 2 <= 60999)
        }
    }
}
