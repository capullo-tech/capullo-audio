package tech.capullo.audio.player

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
import tech.capullo.audio.latency.isBluetoothOutput
import tech.capullo.audio.latency.isWiredOutput

/**
 * Tells when this phone's earphones or Bluetooth speaker go away and when one connects, for
 * [DeviceSilence].
 *
 * "Go away" is `ACTION_AUDIO_BECOMING_NOISY`, which the system sends before the sound moves to
 * the phone's own speaker; a device-removed callback comes after it has moved. The system sends
 * it only to receivers that are registered at run time, so the app must call [start] while it
 * may play and [stop] when it is done.
 *
 * "Connects" is a Bluetooth media output (A2DP or LE Audio) or a wired one that was not there
 * before. A Bluetooth link for calls only (SCO) is not a media output and does not count.
 *
 * Both callbacks come on [handler]'s thread, the main thread by default.
 */
class OutputWatcher(
    context: Context,
    private val onDisconnected: () -> Unit,
    private val onConnected: () -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val outputs = ExternalOutputs()
    private var started = false

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            Log.i(TAG, "output disconnected (becoming noisy)")
            onDisconnected()
        }
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val added = addedDevices.orEmpty().filter { it.isSink }
            if (outputs.added(added.map { ExternalOutputs.Output(it.id, it.type) })) {
                Log.i(TAG, "output connected: " + added.joinToString { "${it.productName} type=${it.type}" })
                onConnected()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            outputs.removed(removedDevices.orEmpty().map { it.id })
        }
    }

    fun start() {
        if (started) return
        started = true
        // The outputs that are there now are not "connected again". Registering the callback
        // reports them as added once more, which is then no news.
        outputs.reset(
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .map { ExternalOutputs.Output(it.id, it.type) },
        )
        audioManager.registerAudioDeviceCallback(devices, handler)
        ContextCompat.registerReceiver(
            appContext,
            noisy,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            null,
            handler,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun stop() {
        if (!started) return
        started = false
        appContext.unregisterReceiver(noisy)
        audioManager.unregisterAudioDeviceCallback(devices)
    }

    private companion object {
        const val TAG = "OutputWatcher"
    }
}

/**
 * Which Bluetooth and wired outputs are connected, by the system's device id, so that an output
 * counts as "connected" once and the phone's own speaker never does. No Android type beyond the
 * constants, so it runs in a unit test.
 */
internal class ExternalOutputs {
    data class Output(val id: Int, val type: Int)

    private val present = mutableSetOf<Int>()

    fun reset(now: List<Output>) {
        present.clear()
        now.filter { isExternal(it.type) }.mapTo(present) { it.id }
    }

    /** True when one of [added] is a Bluetooth or wired output that was not there before. */
    fun added(added: List<Output>): Boolean = added.filter { isExternal(it.type) }.count { present.add(it.id) } > 0

    fun removed(ids: List<Int>) {
        present.removeAll(ids.toSet())
    }

    private fun isExternal(type: Int) = isBluetoothOutput(type) || isWiredOutput(type)
}
