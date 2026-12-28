package domain.model

/** Platform detection thresholds and calibration defaults. Pressure ranges use Bosch native units. */
object CalibrationDefaults {
    // ME7 Funktionsrahmen: me7/me7-raw.txt:53540–54661, 224212.
    const val ME7_KFURL_NATIVE_FACTOR = 0.3 / 65536
    const val ME7_KFPRG_NATIVE_FACTOR = 2560.0 / 65536
    const val ME7_DSLGRAD_NATIVE_FACTOR = 1.0 / 64
    val ME7_DSLGRAD_5120_NATIVE_RANGE = 200.0..485.0
    val ME7_HALF_SCALE_LOG_BARO_RANGE = 380.0..550.0
    // A 600 hPa ambient can be real at altitude. Doubling it exceeds the range of real ambient pressure.
    val ME7_NORMAL_LOG_BARO_RANGE = 600.0..1100.0
    val ME7_KFURL_STOCK_FACTOR_RANGE = 3.5e-6..6.5e-6
    val ME7_KFURL_5120_FACTOR_RANGE = 1.5e-6..3.4e-6
    val ME7_KFPRG_STOCK_FACTOR_RANGE = 0.025..0.055
    val ME7_KFPRG_5120_FACTOR_RANGE = 0.060..0.120
    val ME7_KFURL_PHYSICAL_MAX_RANGE = 0.080..0.175
    val ME7_KFURL_5120_NATIVE_MAX_RANGE = 0.175..0.450
    val ME7_KFPRG_PHYSICAL_MAX_RANGE = 185.0..420.0
    val ME7_KFPRG_5120_NATIVE_MAX_RANGE = 35.0..185.0

    // MxT refresh handoff, MED17 Injectors rule, line 127: initial gasoline inputs for an unprofiled car.
    const val MED17_UNPROFILED_GASOLINE_DENSITY_G_PER_CC = 0.7135
    const val MED17_UNPROFILED_GASOLINE_STOICH_AFR = 14.7

    const val MED17_DS1_MIN_TABLE_CELLS = 4
    const val MED17_DS1_MIN_AXIS_POINTS = 3
    const val MED17_DS1_MIN_PROBED_TABLES = 10
    const val MED17_DS1_MAX_PLAUSIBLE_ABS_VALUE = 50_000.0
    const val MED17_DS1_PASS_RATIO = 0.80
    const val MED17_DS1_FAIL_RATIO = 0.50
    val MED17_CAL_SLICE_BYTES = 262_144L..1_048_576L

    // The handoff of December 27 marks these starting values as the designer's own picks: not measurements, kept here so
    // the owner can change them in one place.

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
