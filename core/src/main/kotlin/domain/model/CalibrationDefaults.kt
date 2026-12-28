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
    val ME7_DOUBLE_SCALE_LOG_BARO_RANGE =
        (2 * ME7_NORMAL_LOG_BARO_RANGE.start)..(2 * ME7_NORMAL_LOG_BARO_RANGE.endInclusive)
    // The stock .ecu files in example/me7 and the 5120 .ecu in binaries/me7 use this factor and twice it.
    const val ME7_ECU_PRESSURE_FACTOR = 2560.0 / 65536
    val ME7_KFURL_STOCK_FACTOR_RANGE = 3.5e-6..6.5e-6
    val ME7_KFURL_5120_FACTOR_RANGE = 1.5e-6..3.4e-6
    val ME7_KFPRG_STOCK_FACTOR_RANGE = 0.025..0.055
    val ME7_KFPRG_5120_FACTOR_RANGE = 0.060..0.120
    val ME7_KFURL_PHYSICAL_MAX_RANGE = 0.080..0.175
    val ME7_KFURL_5120_NATIVE_MAX_RANGE = 0.175..0.450
    val ME7_KFPRG_PHYSICAL_MAX_RANGE = 185.0..420.0
    val ME7_KFPRG_5120_NATIVE_MAX_RANGE = 35.0..185.0

    // MxT first-drive defaults: round values checked against real drives.
    const val LEARNED_TRIM_SETTLED_MIN_SECONDS = 60.0
    const val LEARNED_TRIM_SETTLED_MAX_SPAN = 0.02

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
}
