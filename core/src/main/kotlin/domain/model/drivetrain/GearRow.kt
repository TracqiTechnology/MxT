package domain.model.drivetrain

/**
 * One aligned positive finite `(rpm, speedKmh)` sample read from an ME7 log for gear-ratio detection.
 * [rowNumber] is the 1-based CSV data record number after the header row so missing, zero, or partial
 * rows leave a gap that breaks a consecutive steady-state run.
 */
data class GearRow(
    val rpm: Double,
    val speedKmh: Double,
    val rowNumber: Int,
)
