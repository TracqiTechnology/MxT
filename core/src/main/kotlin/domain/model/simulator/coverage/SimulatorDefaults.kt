package domain.model.simulator.coverage

/**
 * Every number the simulated ECU uses where the BIN gives none. Each is named by a [SimulatorInput], so the coverage
 * list on Simulate shows it.
 */
object SimulatorDefaults {
    /** Target load (%) with no LDRXN, no logged full-throttle load and no KFMIRL. */
    const val TARGET_LOAD_PCT = 185.0
    /** The target load of the static one-point evaluation with no LDRXN. */
    const val STATIC_LDRXN_PCT = 191.0
    const val KFTARX = 1.0
    const val KFURL = 0.106
    const val KFPRG_HPA = 70.0
    const val KFPBRK = 1.016

    /** ME7 gains, % duty per 100 hPa. */
    const val ME7_Q0 = 5.5
    const val ME7_Q1 = 4.5
    const val ME7_Q2 = 0.6
    /** The quasi-stationary gain as a share of the dynamic one, with no LDRQ0S or LDRQ1ST. */
    const val STATIONARY_SHARE = 0.35
    /** The least share of the dynamic I gain that unwinds the I-term on an overshoot past [UMDYLDR_SHARE] of the setpoint. */
    const val OVERSHOOT_I_SHARE = 0.5

    /** MED9 gains, % duty per 100 hPa. */
    const val MED9_Q0 = 4.0
    const val MED9_Q1 = 1.5
    const val MED9_Q2 = 0.6

    /** MED17 gains, % duty per 100 hPa. */
    const val MED17_Q0 = 5.5
    const val MED17_Q1 = 4.5
    const val MED17_Q2 = 6.0
    /** MED17's quasi-stationary gain in % per 1000 hPa per unit of the %/100 hPa dynamic one: 0.35 × 10. */
    const val MED17_STATIONARY_FACTOR = 3.5

    /** Dynamic mode above this share of the relative setpoint, and never below [UMDYLDR_MIN_MBAR], with no UMDYLDR. */
    const val UMDYLDR_SHARE = 0.06
    const val UMDYLDR_MIN_MBAR = 50.0

    const val ME7_MAX_WGDC_PCT = 95.0
    const val MED17_MAX_WGDC_PCT = 100.0

    const val LDIATA_PCT = 0.0
    const val KFLDIOPU_PCT = 0.0
    const val KFLDIWL_PCT = 0.0
    const val KFLDIBS_PCT = 0.0
    const val CWLDIMX = 0
    /** KFLDIWL's warm value applies from this coolant temperature, or from the map's highest start temperature. */
    const val WARM_COOLANT_MIN_C = 70.0
    /** ME7's KFLDIOPU may go without KFLDIWL where it is this near zero at its highest pressure. */
    const val SEA_LEVEL_ZERO_TOLERANCE = 0.5
    /** The battery voltage with none logged. */
    const val BATTERY_VOLTS = 14.0
    const val LDDIMXN_PCT = 0.0
    /** The I-term's lower limit with no LDDIMNN. */
    const val LOWER_LIMIT_PCT = 0.0
    const val TULV1_SEC = 0.0
    const val TVUB_MS = 0.7

    const val KFZW_DEG = 10.0
    /** MBT this far over the base BIN's timing with no KFZWOP. */
    const val KFZWOP_OVER_BASE_DEG = 6.0
    const val WARM_UP_DEG = 0.0
    const val FZWWLRLN = 1.0

    /** The exhaust temperature with none logged: this much at no load, more per % load and per rpm past [EXHAUST_FROM_RPM]. */
    const val EXHAUST_BASE_C = 520.0
    const val EXHAUST_C_PER_LOAD_PCT = 1.9
    const val EXHAUST_C_PER_RPM = 0.035
    const val EXHAUST_FROM_RPM = 2500.0

    fun estimatedExhaustTempC(rpm: Double, loadPct: Double): Double =
        EXHAUST_BASE_C + loadPct * EXHAUST_C_PER_LOAD_PCT + (rpm - EXHAUST_FROM_RPM).coerceAtLeast(0.0) * EXHAUST_C_PER_RPM
}
