package tech.capullo.audio.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/**
 * The confirmation before "Start fresh" (`CalibrationHost.startFresh`): the calibrations forget
 * every speaker and every latency goes to 0. One dialog for every place that offers it, so it
 * reads the same from the control sheet and from an app's settings.
 */
@Composable
fun StartFreshDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Start fresh?") },
        text = { Text("Calibrations forget every speaker, and every speaker's latency goes to 0.") },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onConfirm()
            }) { Text("Start fresh") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
