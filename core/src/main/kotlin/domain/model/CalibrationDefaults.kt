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

    // The handoff of December 27 marks these starting values as the designer's own picks: not measurements, kept here so
    // the owner can change them in one place.

    val SWEEP_INTAKE_TEMPERATURES_C = listOf(0.0, -15.0, 45.0)
    val SWEEP_AMBIENT_PRESSURES_MBAR = listOf(850.0, 1040.0)

    /** Engine speed from which the Pedal tab's knobs shape a pedal map; below it is creep and pulling away. */
    const val PEDAL_KNOBS_FROM_RPM = 1250.0

    /** The Response knob runs from minus to plus this, bending the part below the line with these two exponents. */
    const val PEDAL_RESPONSE_RANGE = 100.0
    const val PEDAL_RESPONSE_MIN_POWER = 0.5
    const val PEDAL_RESPONSE_MAX_POWER = 2.0

    /** The relative load MED17 reaches with the manifold at ambient pressure (handoff of December 27, "The line in each map"). */
    const val PEDAL_MED17_AMBIENT_LOAD_PCT = 100.0

    // Fitting the pedal sensor's scaling from logs: a sample counts while the pedal stays within this range over the
    // samples on each side of it, and the fit needs this many of them over this much pedal travel.
    const val PEDAL_STEADY_SAMPLES_EACH_SIDE = 5
    const val PEDAL_STEADY_RANGE_PCT = 1.0
    const val PEDAL_FIT_MIN_SAMPLES = 20
    const val PEDAL_FIT_MIN_TRAVEL_PCT = 40.0

    /** How close logged airflow comes to a KFMLDMX cell before the cell is lifted to leave this much above it. */
    const val MAF_LIMIT_MARGIN = 0.10

    /** Closed-loop rows a KFKHFM cell needs before it moves from the file's value. */
    const val MAF_KFKHFM_MIN_ROWS = 5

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

    /** Default road-speed limit (km/h) proposed when switching VMAXNB back on from Off. */
    const val SPEED_LIMIT_DEFAULT_ON_KMH = 250.0

    /** Minimum road speed (km/h) for a steady-gear log window. */
    const val GEAR_MIN_SPEED_KMH = 8.0

    /** Minimum engine speed (rpm) for a steady-gear log window. */
    const val GEAR_MIN_RPM = 1000.0

    /** Number of consecutive valid rows required to emit one steady-gear endpoint. */
    const val GEAR_STEADY_WINDOW_ROWS = 6

    /** Maximum max/min quotient ratio across a steady-gear window. */
    const val GEAR_STEADY_MAX_MIN_RATIO = 1.02

    /** Multiplicative width of a pooled log-space cluster window. */
    const val GEAR_CLUSTER_WINDOW_RATIO = 1.06

    /** Minimum steady endpoints in a cluster to count as a logged gear. */
    const val GEAR_CLUSTER_MIN_ROWS = 12

    /** Ratio radius around a chosen cluster median within which nearby duplicate peaks are suppressed. */
    const val GEAR_DUPLICATE_SUPPRESS_RATIO = 1.10

    /** Near-tie log-distance margin for disputing an incomplete gear-to-band assignment. */
    const val GEAR_ASSIGNMENT_AMBIGUITY_RATIO = 1.02

    /** Overlap fraction applied on each side of the geometric middle between adjacent logged gears (±3%). */
    const val GEAR_BAND_OVERLAP_FRACTION = 0.03

    /** Plausible rpm per km/h bounds for real forward gears; peaks outside are treated as slip/coasting outliers. */
    const val GEAR_MIN_PLAUSIBLE_QUOTIENT = 5.0
    const val GEAR_MAX_PLAUSIBLE_QUOTIENT = 400.0

    /** Load (%) where the lambda-target ramp starts moving away from the file's low-load edge. */
    const val LAMBDA_LOAD_START_PCT = 100.0

    /** Load (%) where the lambda-target ramp reaches full target (f = 1). */
    const val LAMBDA_LOAD_FULL_PCT = 150.0

    /** Requested torque (%) where ME7 LAMFA starts moving away from the row's low-request edge. */
    const val LAMFA_REQUEST_START_PCT = 70.0

    /** Requested torque (%) where ME7 LAMFA reaches full request weight (1.0). */
    const val LAMFA_REQUEST_FULL_PCT = 90.0

    /** MED17 KLTAIKRBTS exhaust-temperature threshold (°C) proposed when any file point exceeds it. */
    const val MED17_LAMBDA_EXHAUST_C = 300.0

    /** Spare time fraction left below TDLDRA when setting ME7 underboost fault NDLDRAPU / TDLDRA (1/3 spare). */
    const val UNDERBOOST_SPARE_TIME_FRACTION = 1.0 / 3.0

    /** Throttle Handoff (mine): how long after the request the dynamic map counts the boost that is there, as opened. */
    const val THROTTLE_HANDOFF_WINDOW_SECONDS = 0.5

    /** The window a tuner may type, seconds. */
    const val THROTTLE_HANDOFF_WINDOW_MIN_SECONDS = 0.1
    const val THROTTLE_HANDOFF_WINDOW_MAX_SECONDS = 3.0

    /** Tip-in (mine): the highest request in the window stands at least this far above the boost at its start, hPa. */
    const val TIP_IN_MIN_REQUEST_RISE_HPA = 100.0

    /** Tip-in (mine): samples further apart than this do not describe one tip-in, seconds. */
    const val TIP_IN_MAX_SAMPLE_GAP_SECONDS = 1.0

    /** Tip-in (mine): an rpm row needs this many before it is measured. */
    const val TIP_IN_MIN_PER_ROW = 2

    /** Tip-in (mine): the boost is no longer waited for after this long, seconds. */
    const val TIP_IN_GIVE_UP_SECONDS = 6.0

    /** Knock (the designer's): the intake air, °C, at which the level of ME7 knock that stays in KFZW is read. */
    const val ME7_KNOCK_REFERENCE_IAT_MIN_C = 20.0
    const val ME7_KNOCK_REFERENCE_IAT_MAX_C = 30.0

    /** KFTARXZK as a share of KFTARX where the file holds none below it (the function text puts it about 10 % below). */
    const val KFTARXZK_SHARE_OF_KFTARX = 0.90

    /** MED17 Boost Request lifts a load limit the new boost is over to this share of the load it needs. */
    const val MED17_LOAD_LIMIT_MARGIN = 1.05

    /** MED17 Boost Request lifts a compressor-outlet limit the new boost is over to this much above its ratio. */
    const val MED17_COMPRESSOR_RATIO_MARGIN = 0.2

    /** The least boost (mbar absolute) MED17 Boost Request fills its limit with: less is a number still being typed. */
    const val MED17_MIN_BOOST_FILL_MBAR = 1100.0

    /** A full-pedal MED17 sample this close to the requested boost (hPa) shows the duty that boost takes. */
    const val MED17_ON_TARGET_BOOST_MBAR = 100.0
}
