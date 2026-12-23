package tech.capullo.audio.calibration

/** What a calibration is doing, as [CalibrationHost] and [CalibrationAsker] publish it. A run's
 *  end states carry its [LevelReport], when it made one. */
sealed class CalibrationState {
    data object Idle : CalibrationState()
    data class Running(val message: String) : CalibrationState()
    data class Done(val summary: String, val levels: LevelReport? = null) : CalibrationState()

    /** Some speakers are aligned and the rest were left out with nothing written (they do not
     *  hold still, or were not heard). */
    data class Partly(val summary: String, val levels: LevelReport? = null) : CalibrationState()
    data class Failed(val reason: String, val levels: LevelReport? = null) : CalibrationState()
}
