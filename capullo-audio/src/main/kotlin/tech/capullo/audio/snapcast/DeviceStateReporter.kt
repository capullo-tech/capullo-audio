package tech.capullo.audio.snapcast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import tech.capullo.audio.latency.outputRoute

/**
 * Watches this phone's media volume and its output, and hands [report] the [DeviceState] as
 * JSON each time it is another one. [Snapclient] runs it while its client runs.
 *
 * The volume is the media stream's for the output that plays now, so with a Bluetooth speaker
 * connected it is that speaker's volume, and a change of the output is a change of the volume
 * too. The callbacks come on [handler]'s thread, the main thread by default.
 */
internal class DeviceStateReporter(
    context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val report: (stateJson: String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var started = false
    private var last: String? = null
    private var calibrate: String? = null

    private val volume = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(EXTRA_STREAM_TYPE, AudioManager.STREAM_MUSIC) == AudioManager.STREAM_MUSIC) changed()
        }
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = changed()

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = changed()
    }

    /** The state as it is now, as JSON; what [start] compares the next one against. */
    @Synchronized
    fun read(): String = current().also { last = it }

    /** Puts [requestId] in the state as [DeviceState.calibrate], or takes it out with null. Sent
     *  at once while started; before that, [read] carries it. */
    @Synchronized
    fun ask(requestId: String?) {
        calibrate = requestId
        changed()
    }

    /** From here on every other state goes to [report], until [stop]. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        // Registering this callback reports the outputs that are there once more, which reads
        // the state again: a change between [read] and here is not lost.
        audioManager.registerAudioDeviceCallback(devices, handler)
        ContextCompat.registerReceiver(
            appContext,
            volume,
            IntentFilter().apply {
                addAction(VOLUME_CHANGED_ACTION)
                addAction(STREAM_MUTE_CHANGED_ACTION)
            },
            null,
            handler,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        appContext.unregisterReceiver(volume)
        audioManager.unregisterAudioDeviceCallback(devices)
    }

    private fun current(): String = DeviceState.of(
        volumeIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
        maxIndex = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
        route = audioManager.outputRoute(),
    ).copy(calibrate = calibrate).toJson().toString()

    @Synchronized
    private fun changed() {
        if (!started) return
        val now = current()
        if (now == last) return
        last = now
        Log.i(TAG, "device state: $now")
        report(now)
    }

    private companion object {
        const val TAG = "DeviceStateReporter"

        // AudioManager keeps these three names hidden, so they are written out here. A system
        // broadcast reaches a receiver that is not exported. A muted stream reads as volume 0.
        const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }
}
