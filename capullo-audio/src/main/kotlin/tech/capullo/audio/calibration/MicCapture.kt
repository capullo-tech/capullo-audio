package tech.capullo.audio.calibration

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * A recording of the room that can be read while it goes on. Sample indexes count from the
 * first sample and stay valid for the life of the stream, so times taken in different parts of
 * one stream can be compared.
 */
interface CaptureStream {
    val sampleRate: Int

    /** `System.nanoTime()` of sample 0, within about 50 ms. Valid once [available] is above 0. */
    val firstSampleNanos: Long

    /** True once no more samples will come: the recorder failed, or the stream was closed. */
    val ended: Boolean

    /** Samples recorded so far. */
    fun available(): Int

    /** The samples [from] until [until], which must be below [available] and not forgotten. */
    fun read(from: Int, until: Int): FloatArray

    /** Samples before [before] will not be read again; their memory may be given back. */
    fun forget(before: Int)

    /** Stops the recorder and gives the microphone back before it returns. */
    fun close()
}

/**
 * Records the room at 48 kHz mono for calibration, as float samples where the recorder gives
 * them and from 16-bit otherwise. Float is tried first because the 16-bit captures of the rig
 * peaked at 141 to 455 of 32768, and the Bluetooth speakers' band above 12 kHz sat within 5 dB
 * of the quantisation floor there. Prefers the UNPROCESSED source (no AGC/NS mangling the
 * correlation), falling back to VOICE_RECOGNITION.
 * Caller is responsible for RECORD_AUDIO being granted; [record] and [open] return null if the
 * recorder cannot be opened.
 */
class MicCapture(private val context: Context) {

    class Capture(val pcm: FloatArray, val firstSampleNanos: Long, val sampleRate: Int)

    /** Records [durationMs] and returns it, or null if the recorder failed. */
    suspend fun record(durationMs: Int): Capture? = withContext(Dispatchers.IO) {
        val stream = open() ?: return@withContext null
        try {
            val total = (SAMPLE_RATE.toLong() * durationMs / 1000).toInt()
            while (stream.available() < total) {
                if (stream.ended) return@withContext null
                delay(POLL_MS)
            }
            Capture(stream.read(0, total), stream.firstSampleNanos, SAMPLE_RATE)
        } finally {
            stream.close()
        }
    }

    /** Starts recording. The caller closes the stream. */
    fun open(): CaptureStream? {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val unprocessed = "true" ==
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        val source = if (unprocessed) {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        for (encoding in intArrayOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)) {
            val recorder = recorder(source, encoding) ?: continue
            try {
                recorder.startRecording()
            } catch (e: IllegalStateException) {
                Log.e(TAG, "AudioRecord did not start (encoding=$encoding): ${e.message}")
                recorder.release()
                continue
            }
            Log.i(TAG, "recording: source=$source encoding=$encoding")
            return Recording(recorder, float = encoding == AudioFormat.ENCODING_PCM_FLOAT)
        }
        return null
    }

    @SuppressLint("MissingPermission") // documented caller contract
    private fun recorder(source: Int, encoding: Int): AudioRecord? {
        val bytesPerSample = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, encoding)
        val recorder = try {
            AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                encoding,
                maxOf(minBuf * 4, SAMPLE_RATE / 2 * bytesPerSample),
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord create failed (encoding=$encoding): ${e.message}")
            return null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize (source=$source encoding=$encoding)")
            recorder.release()
            return null
        }
        return recorder
    }

    /** Reads the recorder on its own thread into blocks of one second. */
    private class Recording(private val recorder: AudioRecord, private val float: Boolean) : CaptureStream {
        override val sampleRate = SAMPLE_RATE

        @Volatile override var firstSampleNanos = 0L
            private set

        @Volatile override var ended = false
            private set

        @Volatile private var closed = false
        private val blocks = ArrayList<FloatArray?>()
        private var count = 0
        private val thread = Thread(::pump, "MicCapture").apply { start() }

        private fun pump() {
            val floats = FloatArray(SAMPLE_RATE / 10)
            val shorts = if (float) null else ShortArray(floats.size)
            try {
                while (!closed) {
                    val n = if (shorts == null) {
                        recorder.read(floats, 0, floats.size, AudioRecord.READ_BLOCKING)
                    } else {
                        recorder.read(shorts, 0, shorts.size).also {
                            for (i in 0 until it) floats[i] = shorts[i] / 32768.0f
                        }
                    }
                    if (n <= 0) {
                        if (!closed) Log.e(TAG, "AudioRecord read returned $n")
                        break
                    }
                    if (firstSampleNanos == 0L) {
                        // First data just left the driver: now-minus-chunk approximates sample 0.
                        // ±50 ms accuracy is plenty; alignment error cancels in peak spacing.
                        firstSampleNanos = System.nanoTime() - n * 1_000_000_000L / SAMPLE_RATE
                    }
                    append(floats, n)
                }
            } finally {
                ended = true
                try {
                    recorder.stop()
                } catch (_: Exception) {}
                recorder.release()
            }
        }

        private fun append(samples: FloatArray, n: Int) = synchronized(blocks) {
            var done = 0
            while (done < n) {
                val at = count % BLOCK
                if (at == 0) blocks += FloatArray(BLOCK)
                val part = minOf(n - done, BLOCK - at)
                samples.copyInto(blocks.last()!!, at, done, done + part)
                done += part
                count += part
            }
        }

        override fun available(): Int = synchronized(blocks) { count }

        override fun read(from: Int, until: Int): FloatArray = synchronized(blocks) {
            require(from in 0..until && until <= count) { "$from..$until of $count" }
            val out = FloatArray(until - from)
            var at = from
            while (at < until) {
                val block = checkNotNull(blocks[at / BLOCK]) { "sample $at was forgotten" }
                val part = minOf(until - at, BLOCK - at % BLOCK)
                block.copyInto(out, at - from, at % BLOCK, at % BLOCK + part)
                at += part
            }
            out
        }

        override fun forget(before: Int) = synchronized(blocks) {
            for (i in 0 until minOf(before / BLOCK, blocks.size)) blocks[i] = null
        }

        override fun close() {
            closed = true
            // Ends a read that waits. The thread releases the recorder; the next capture must
            // not open while this one still holds the microphone.
            try {
                recorder.stop()
            } catch (_: Exception) {}
            thread.join()
        }
    }

    companion object {
        private const val TAG = "MicCapture"
        const val SAMPLE_RATE = 48_000
        private const val BLOCK = SAMPLE_RATE
        private const val POLL_MS = 20L
    }
}
