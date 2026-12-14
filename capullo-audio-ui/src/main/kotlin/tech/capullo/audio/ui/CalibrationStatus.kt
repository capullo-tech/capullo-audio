package tech.capullo.audio.ui

import tech.capullo.audio.calibration.SyncCalibrator

/**
 * The line [SnapcastControlSheet] shows for a calibration, as its `calibrationStatus`. Empty
 * while there is nothing to say.
 *
 * Here and not in each app: a state the library adds (`Partly`: some speakers were aligned and
 * the rest left out) then reads the same everywhere.
 */
fun calibrationStatusText(state: SyncCalibrator.State): String = when (state) {
    SyncCalibrator.State.Idle -> ""
    is SyncCalibrator.State.Running -> state.message
    is SyncCalibrator.State.Done -> "Calibrated: ${state.summary}"
    is SyncCalibrator.State.Partly -> "Partly calibrated: ${state.summary}"
    is SyncCalibrator.State.Failed -> "Calibration failed: ${state.reason}"
}
