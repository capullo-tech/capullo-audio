package tech.capullo.audio.snapcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tech.capullo.audio.latency.OutputRoute

class DeviceStateTest {

    private val guer = OutputRoute("bt:AA:BB", OutputRoute.Kind.BLUETOOTH, "Guer")

    @Test
    fun `only the lowest step reads as volume 0`() {
        assertEquals(0, DeviceState.of(0, 160, OutputRoute.BUILTIN).outputVolume)
        // One step of the OPPO's 160 is under one percent, and it plays.
        assertEquals(1, DeviceState.of(1, 160, OutputRoute.BUILTIN).outputVolume)
        assertEquals(53, DeviceState.of(8, 15, OutputRoute.BUILTIN).outputVolume)
        assertEquals(100, DeviceState.of(15, 15, OutputRoute.BUILTIN).outputVolume)
    }

    @Test
    fun `what a phone reports is what a controller reads`() {
        val bluetooth = DeviceState.of(0, 15, guer)
        assertEquals("""{"outputVolume":0,"output":{"type":"bluetooth","name":"Guer"}}""", bluetooth.toJson().toString())
        assertEquals(bluetooth, DeviceState.from(bluetooth.toJson()))

        val speaker = DeviceState.of(8, 15, OutputRoute.BUILTIN)
        assertEquals("""{"outputVolume":53,"output":{"type":"speaker"}}""", speaker.toJson().toString())
        assertEquals(speaker, DeviceState.from(speaker.toJson()))
    }

    @Test
    fun `a calibration request rides along and goes again, and an empty one is none`() {
        val asking = DeviceState.of(8, 15, OutputRoute.BUILTIN).copy(calibrate = "a1b2c3d4")
        assertEquals("""{"outputVolume":53,"output":{"type":"speaker"},"calibrate":"a1b2c3d4"}""", asking.toJson().toString())
        assertEquals(asking, DeviceState.from(asking.toJson()))
        assertNull(DeviceState.from(asking.copy(calibrate = "").toJson()).calibrate)
    }

    @Test
    fun `a device list names the output, and says nothing where there is nothing to say`() {
        assertEquals("Guer", DeviceState.of(5, 15, guer).outputLabel)
        assertEquals("Bluetooth", DeviceState(outputType = DeviceState.BLUETOOTH).outputLabel)
        assertEquals("speaker", DeviceState.of(5, 15, OutputRoute.BUILTIN).outputLabel)
        assertEquals("wired", DeviceState.of(5, 15, OutputRoute("wired", OutputRoute.Kind.WIRED, "Wired")).outputLabel)
        assertNull(DeviceState.of(5, 15, OutputRoute("other:9", OutputRoute.Kind.OTHER, "Other")).outputLabel)
        assertNull(DeviceState.from(null).outputLabel)
    }
}
