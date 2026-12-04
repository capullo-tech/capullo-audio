package tech.capullo.audio.calibration

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ring buffer of the reference PCM, fed either from the broadcaster's [tech.capullo.audio.player.SnapcastPcmSink]
 * (48 kHz / 16-bit / stereo, [tech.capullo.audio.player.SnapcastPcmFormat]) or from a client's native
 * [tech.capullo.audio.snapcast.Snapclient] PCM tap, and stored as 48 kHz mono float. Armed only
 * while a calibration runs; writes are cheap enough for the playback/tap worker thread.
 *
 * The ring records [lastWriteNanos] so a mic capture can be coarsely aligned to ring
 * indices by wall clock. Coarse is enough: alignment error shifts BOTH speakers' peaks
 * by the same amount, and only their spacing matters.
 */
class ReferencePcmRing(seconds: Int = 30, private val sampleRate: Int = 48_000) {

    private val buf = FloatArray(seconds * sampleRate)
    private var writePos = 0

    // Resampler state for non-matching input sample rates (e.g. a 44.1 kHz Oboe client tap).
    private var resamplePhase = 0.0
    private var prevSample = 0f
    private var hasPrevSample = false
    private var lastInputRate = 0

    @Volatile var totalSamples = 0L
        private set

    @Volatile var lastWriteNanos = 0L
        private set

    /** Called from the playback thread with the tee'd 16-bit stereo buffer (position untouched). */
    fun write(pcm: ByteBuffer) {
        val b = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var wrote = 0
        while (b.remaining() >= 4) {
            val l = b.short.toInt()
            val r = b.short.toInt()
            buf[writePos] = (l + r) / 65536.0f // mono mixdown, scaled to ±1
            writePos = (writePos + 1) % buf.size
            wrote++
        }
        synchronized(this) {
            totalSamples += wrote
            lastWriteNanos = System.nanoTime()
        }
    }

    /**
     * Called from a native [tech.capullo.audio.snapcast.Snapclient] PCM tap callback with
     * little-endian interleaved PCM. Fast-paths matching [sampleRate] / 16-bit / stereo, and
     * linearly resamples + mixes down other formats (such as a 44.1 kHz device output stream) to
     * [sampleRate] mono float so [DelayMeasurement] always receives a rate-matched reference.
     */
    fun write(pcm: ByteArray, length: Int, sampleRate: Int, bits: Int, channels: Int) {
        if (length <= 0 || sampleRate <= 0 || channels <= 0) return
        val bytesPerSample = bits / 8
        if (bytesPerSample <= 0) return
        val frameSize = bytesPerSample * channels
        val frameCount = length / frameSize
        if (frameCount <= 0) return

        var wrote = 0
        if (sampleRate == this.sampleRate && bits == 16 && channels == 2) {
            var off = 0
            for (i in 0 until frameCount) {
                val l = (pcm[off + 1].toInt() shl 8) or (pcm[off].toInt() and 0xFF)
                val r = (pcm[off + 3].toInt() shl 8) or (pcm[off + 2].toInt() and 0xFF)
                buf[writePos] = (l + r) / 65536.0f
                writePos = (writePos + 1) % buf.size
                off += 4
                wrote++
            }
        } else {
            if (lastInputRate != sampleRate) {
                lastInputRate = sampleRate
                resamplePhase = 0.0
                hasPrevSample = false
            }
            val step = sampleRate.toDouble() / this.sampleRate.toDouble()
            for (i in 0 until frameCount) {
                val curr = readMonoFrame(pcm, i * frameSize, bytesPerSample, channels)
                if (!hasPrevSample) {
                    prevSample = curr
                    hasPrevSample = true
                }
                if (sampleRate == this.sampleRate) {
                    buf[writePos] = curr
                    writePos = (writePos + 1) % buf.size
                    wrote++
                } else {
                    while (resamplePhase < 1.0) {
                        val frac = resamplePhase.toFloat()
                        buf[writePos] = prevSample + (curr - prevSample) * frac
                        writePos = (writePos + 1) % buf.size
                        wrote++
                        resamplePhase += step
                    }
                    resamplePhase -= 1.0
                }
                prevSample = curr
            }
        }

        if (wrote > 0) {
            synchronized(this) {
                totalSamples += wrote
                lastWriteNanos = System.nanoTime()
            }
        }
    }

    private fun readMonoFrame(pcm: ByteArray, offset: Int, bytesPerSample: Int, channels: Int): Float {
        var sum = 0f
        var pos = offset
        for (ch in 0 until channels) {
            val s = when (bytesPerSample) {
                2 -> {
                    val v = (pcm[pos + 1].toInt() shl 8) or (pcm[pos].toInt() and 0xFF)
                    v / 32768.0f
                }
                3 -> {
                    val v = (pcm[pos + 2].toInt() shl 16) or
                        ((pcm[pos + 1].toInt() and 0xFF) shl 8) or
                        (pcm[pos].toInt() and 0xFF)
                    v / 8388608.0f
                }
                4 -> {
                    val v = (pcm[pos + 3].toInt() shl 24) or
                        ((pcm[pos + 2].toInt() and 0xFF) shl 16) or
                        ((pcm[pos + 1].toInt() and 0xFF) shl 8) or
                        (pcm[pos].toInt() and 0xFF)
                    v / 2147483648.0f
                }
                else -> 0f
            }
            sum += s
            pos += bytesPerSample
        }
        return sum / channels
    }

    /** Ordered copy of the ring (oldest→newest) plus the wall time of its last sample. */
    fun snapshot(): Snapshot {
        val pos: Int
        val total: Long
        val nanos: Long
        synchronized(this) {
            pos = writePos
            total = totalSamples
            nanos = lastWriteNanos
        }
        val filled = if (total >= buf.size) buf.size else pos
        val out = FloatArray(filled)
        if (total >= buf.size) {
            System.arraycopy(buf, pos, out, 0, buf.size - pos)
            System.arraycopy(buf, 0, out, buf.size - pos, pos)
        } else {
            System.arraycopy(buf, 0, out, 0, filled)
        }
        return Snapshot(out, nanos, sampleRate)
    }

    class Snapshot(val pcm: FloatArray, val lastSampleNanos: Long, val sampleRate: Int)
}
