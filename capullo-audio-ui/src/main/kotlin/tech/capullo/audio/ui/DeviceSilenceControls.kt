package tech.capullo.audio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tech.capullo.audio.player.DeviceSilence

// What brings the sound back after earphones or a Bluetooth speaker disconnected: the settings of
// DeviceSilence, shared by every capullo app's Settings screen, and the words the apps show for
// that state.
//
// ONE block, as WebPlayerToggles and for its reason: the names and descriptions are what must be
// the same in every app. The two switch names were chosen by the owner (2026-12-03). Apps keep
// their own section header. The padding is baked in (see BalanceControls).
//
// The time row is only there while the reconnect switch is on: with the switch off it sets
// nothing.
@Composable
fun DeviceSilenceControls(
    resumeOnReconnect: Boolean,
    onResumeOnReconnectChange: (Boolean) -> Unit,
    reconnectWindowMin: Int,
    onReconnectWindowChange: (Int) -> Unit,
    resumeOnAppOpen: Boolean,
    onResumeOnAppOpenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        ToggleRow(
            label = "Resume when earphones reconnect",
            description = "After earphones or a Bluetooth speaker disconnect, the sound comes " +
                "back when one connects again in time.",
            checked = resumeOnReconnect,
            onToggle = onResumeOnReconnectChange,
        )
        if (resumeOnReconnect) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("Reconnect time", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "How long after the disconnect a reconnect still brings the sound back.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeviceSilence.RECONNECT_WINDOW_CHOICES_MIN.forEach { minutes ->
                        FilterChip(
                            selected = reconnectWindowMin == minutes,
                            onClick = { onReconnectWindowChange(minutes) },
                            label = { Text(DeviceSilenceText.reconnectWindow(minutes)) },
                        )
                    }
                }
            }
        }
        ToggleRow(
            label = "Resume when the app is opened",
            description = "While this phone is silent after a disconnect, opening the app " +
                "brings the sound back. A paused broadcast stays paused.",
            checked = resumeOnAppOpen,
            onToggle = onResumeOnAppOpenChange,
        )
    }
}

/** The words for the states of [DeviceSilence] outside the settings block, one copy for the apps. */
object DeviceSilenceText {
    /** The line under the player while this phone is silent and the broadcast may go on. */
    fun silentLine(cause: DeviceSilence.Cause?): String = when (cause) {
        DeviceSilence.Cause.SLEEP_TIMER -> "Silent on this device: sleep timer ended"
        else -> "Silent on this device: earphones disconnected"
    }

    fun reconnectWindow(minutes: Int): String = if (minutes == DeviceSilence.NO_RECONNECT_LIMIT) "No limit" else "$minutes min"

    /** Reason for `CalibrationHost.stop`: this phone is the reference speaker of the run. */
    const val CALIBRATION_STOPPED =
        "Stopped: the earphones or the speaker of this phone disconnected. Connect them and " +
            "run the calibration again."
}
