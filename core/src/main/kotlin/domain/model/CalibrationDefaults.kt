package domain.model

/**
 * The starting values the handoff of December 27 marks as the designer's own picks: not measurements, kept here so
 * the owner can change them in one place.
 */
object CalibrationDefaults {
    /** NMAXF, the overspeed fault, follows this far above the higher limit when the file's is lower. */
    const val OVERSPEED_FAULT_ABOVE_RPM = 300.0

    /** DNMAXH when launch control or the ignition cut is newly turned on and none is typed. */
    const val FUEL_CUT_ABOVE_LIMIT_RPM = 50.0

    /** VNMX when launch control is turned on: below this road speed the lower limit holds. */
    const val LAUNCH_RELEASE_SPEED_KMH = 1.25

    /** ITNMXH when launch control is turned on: the raised limit is armed again at once. */
    const val LAUNCH_REARM_SECONDS = 0.0

    /** NMAX and NMAXOG this far above an ignition cut, as its torque backstop. */
    const val IGNITION_BACKSTOP_ABOVE_RPM = 100.0

    /** The dwell map's engine-speed axis step: the cut lands on a multiple of it, the last dwell this far below. */
    const val IGNITION_CUT_STEP_RPM = 40.0
}
