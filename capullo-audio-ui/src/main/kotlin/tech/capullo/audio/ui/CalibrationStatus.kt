package tech.capullo.audio.ui

import tech.capullo.audio.calibration.CalibrationState

/**
 * The line [SnapcastControlSheet] shows for a calibration, as its `calibrationStatus`. Empty
 * while there is nothing to say.
 *
 * Here and not in each app: a state the library adds (`Partly`: some speakers were aligned and
 * the rest left out) then reads the same everywhere.
 */
fun calibrationStatusText(state: CalibrationState): String = when (state) {
    CalibrationState.Idle -> ""
    is CalibrationState.Running -> state.message
    is CalibrationState.Done -> "Calibrated: ${state.summary}"
    is CalibrationState.Partly -> "Partly calibrated: ${state.summary}"
    is CalibrationState.Failed -> "Calibration failed: ${state.reason}"
}
