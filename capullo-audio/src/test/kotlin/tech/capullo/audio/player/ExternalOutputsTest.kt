package tech.capullo.audio.player

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.audio.player.ExternalOutputs.Output

class ExternalOutputsTest {

    private val speaker = Output(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val earpiece = Output(3, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
    private val a2dp = Output(40, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    private val callLink = Output(41, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val wired = Output(50, AudioDeviceInfo.TYPE_WIRED_HEADPHONES)

    @Test
    fun `a Bluetooth media output that appears is connected`() {
        val outputs = ExternalOutputs().apply { reset(listOf(speaker, earpiece)) }
        assertTrue(outputs.added(listOf(a2dp)))
    }

    @Test
    fun `wired earphones that appear are connected`() {
        val outputs = ExternalOutputs().apply { reset(listOf(speaker)) }
        assertTrue(outputs.added(listOf(wired)))
    }

    /** Registering the device callback reports what is there already. */
    @Test
    fun `an output that was there at the start is no news`() {
        val outputs = ExternalOutputs().apply { reset(listOf(speaker, a2dp)) }
        assertFalse(outputs.added(listOf(speaker, earpiece, a2dp)))
    }

    @Test
    fun `the phone's own speaker is never connected again`() {
        val outputs = ExternalOutputs().apply { reset(emptyList()) }
        assertFalse(outputs.added(listOf(speaker, earpiece)))
    }

    /** Earphones often bring the call link up first, or alone; it carries no media. */
    @Test
    fun `a Bluetooth link for calls only does not count`() {
        val outputs = ExternalOutputs().apply { reset(listOf(speaker)) }
        assertFalse(outputs.added(listOf(callLink)))
    }

    @Test
    fun `an output that went away and comes back is connected again`() {
        val outputs = ExternalOutputs().apply { reset(listOf(speaker, a2dp)) }
        outputs.removed(listOf(a2dp.id))
        assertTrue(outputs.added(listOf(a2dp)))
        assertFalse(outputs.added(listOf(a2dp)))
    }
}
