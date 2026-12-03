package tech.capullo.audio.calibration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ReferencePcmRingTest {

    @Test
    fun `native tap fast path matches ByteBuffer write at 48 kHz stereo`() {
        val frames = 960
        val bytes = ByteArray(frames * 4)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 440.0 * i / 48_000.0) * 16_000.0).toInt().toShort()
            bb.putShort(s)
            bb.putShort(s)
        }
        bb.flip()

        val ringBuf = ReferencePcmRing(seconds = 2)
        ringBuf.write(bb)
        val ringArr = ReferencePcmRing(seconds = 2)
        ringArr.write(bytes, bytes.size, sampleRate = 48_000, bits = 16, channels = 2)

        val snapBuf = ringBuf.snapshot()
        val snapArr = ringArr.snapshot()
        assertEquals(frames, snapArr.pcm.size)
        assertEquals(snapBuf.pcm.size, snapArr.pcm.size)
        for (i in snapBuf.pcm.indices) {
            assertEquals(snapBuf.pcm[i], snapArr.pcm[i], 1e-6f)
        }
    }

    @Test
    fun `native tap resamples 44_1 kHz stereo input to 48 kHz cleanly`() {
        val inRate = 44_100
        val inFrames = 4_410 // 100 ms
        val bytes = ByteArray(inFrames * 4)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until inFrames) {
            val s = (sin(2.0 * PI * 1_000.0 * i / inRate) * 20_000.0).toInt().toShort()
            bb.putShort(s)
            bb.putShort(s)
        }

        val ring = ReferencePcmRing(seconds = 2, sampleRate = 48_000)
        ring.write(bytes, bytes.size, sampleRate = inRate, bits = 16, channels = 2)
        val snap = ring.snapshot()

        // 100 ms at 48 kHz = ~4800 samples
        assertTrue("expected ~4800 resampled samples, got ${snap.pcm.size}", abs(snap.pcm.size - 4_800) <= 4)
        assertEquals(48_000, snap.sampleRate)
        val peak = snap.pcm.maxOf { abs(it) }
        assertTrue("expected non-zero sine peak (~0.61), got $peak", peak in 0.5f..0.7f)
    }
}
