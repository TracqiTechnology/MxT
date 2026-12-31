package data.contract

object Me7LogFileContract {
    const val START_TIME_LABEL = "start_time"
    const val TIME_COLUMN_LABEL = "TIME"
    const val RPM_COLUMN_LABEL = "nmot"
    const val STFT_COLUMN_LABEL = "fr_w"
    const val LTFT_COLUMN_LABEL = "fra_w"
    const val MAF_VOLTAGE_LABEL = "uhfm_w"
    const val MAF_GRAMS_PER_SECOND_LABEL = "mshfm_w"
    const val THROTTLE_PLATE_ANGLE_LABEL = "wdkba"
    const val LAMBDA_CONTROL_ACTIVE_LABEL = "B_lr"
    const val REQUESTED_LAMBDA_LABEL = "lamsbg_w"
    const val FUEL_INJECTOR_ON_TIME_LABEL = "ti_b1"
    const val ENGINE_LOAD_LABEL = "rl_w"
    const val WASTEGATE_DUTY_CYCLE_LABEL = "ldtvm"
    const val BAROMETRIC_PRESSURE_LABEL = "pus_w"
    const val ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL = "pvdks_w"
    const val SELECTED_GEAR_LABEL = "gangi"
    const val WIDE_BAND_O2_LABEL = "lamsoni_w"
    const val REQUESTED_PRESSURE_LABEL = "pssol_w"
    const val REQUESTED_LOAD_LABEL = "rlsol_w"
    const val ACTUAL_LOAD_LABEL = "rl"
    const val THROTTLE_MODEL_AIRFLOW_LABEL = "msdk_w"
    const val INTAKE_TEMPERATURE_LABEL = "tans"
    const val REQUESTED_PRESSURE_MAX_LABEL = "pvdxs_w"
    // Absolute boost setpoint of the LDR (hPa) as ME7Logger names it: plsol_w, else plsol (coarser, one byte). Fixed
    // names, not profile columns: the profile's REQUESTED_PRESSURE column is pssol_w, which is not this setpoint.
    const val SETPOINT_WORD_LABEL = "plsol_w"
    const val SETPOINT_BYTE_LABEL = "plsol"
    // Relative boost setpoint (hPa): the x axis quantity of KFLDIMX (ME7 FR, LDR block diagram).
    const val RELATIVE_REQUESTED_PRESSURE_LABEL = "plsolr_w"
    // Optional coolant, battery voltage, and integrator-limit channels read by Boost Control when present.
    // Fixed names, not profile columns (like SETPOINT_WORD_LABEL).
    const val ENGINE_TEMPERATURE_LABEL = "tmot"
    const val BATTERY_VOLTAGE_LABEL = "wub"
    const val BATTERY_VOLTAGE_ALT_LABEL = "ubsq"
    const val ILIMIT_REF_LABEL = "ldimxr_w"
    const val ILIMIT_CORR_LABEL = "ldimxrk_w"
    const val ILIMIT_LABEL = "ldimx_w"
    const val BASE_BOOST_PRESSURE_LABEL = "plgru_w"

    // Optional channels for the additive-adaptation-aware fuel-trim corrections and
    // the closed-loop sample-quality filters. Names are the exact ME7 channel names
    // from the ME7 Funktionsrahmen (private me7-internal/me7/me7-raw.txt — GKRA rk_w
    // chain at lines 158173-158191, rka_w 158180, rkukg_w 158187; LRAEB 4.110
    // adaptation enable conditions at 172275) and the repo's ME7Logger ECU
    // definitions (example/me7/ME7_06A906032TE.ecu).
    const val RELATIVE_FUEL_MASS_LABEL = "rk_w"          // relative fuel mass (%)
    const val ADDITIVE_ADAPTATION_LABEL = "rka_w"        // additive adaptive fuel-mass correction (%)
    const val CANISTER_PURGE_ACTIVE_LABEL = "B_te"       // canister purge active
    const val FULL_LOAD_ENRICHMENT_LABEL = "B_vl"        // full-load enrichment
    const val CATALYST_HEATING_LABEL = "B_kh"            // catalyst heating
    const val TRANSIENT_COMPENSATION_LABEL = "rkukg_w"   // additive transient-compensation fuel mass (ME7 FR 158187)
    const val FUEL_CUT_ACTIVE_LABEL = "B_sa"             // fuel cut active

    // Intake cam angle (°KW) the ECU addresses KFURL and KFPRG by (ME7 FR: wnwsrm_w, the setpoint-corrected
    // angle, me7-raw.txt l.52965); read by the WDKUGDN tool. A user who logs wnwi_w sets it in Setup -> Log Headers.
    const val INTAKE_CAM_ANGLE_LABEL = "wnwsrm_w"

    enum class Header(val header: String, val title: String, val isOneBitFlag: Boolean = false) {
        START_TIME_HEADER(START_TIME_LABEL, "Start Time"),
        TIME_STAMP_COLUMN_HEADER(TIME_COLUMN_LABEL, "Timestamp"),
        RPM_COLUMN_HEADER(RPM_COLUMN_LABEL, "RPM"),
        STFT_COLUMN_HEADER(STFT_COLUMN_LABEL, "Short Term Fuel Trim"),
        LTFT_COLUMN_HEADER(LTFT_COLUMN_LABEL, "Long Term Fuel Trim"),
        MAF_VOLTAGE_HEADER(MAF_VOLTAGE_LABEL, "MAF Voltage"),
        MAF_GRAMS_PER_SECOND_HEADER(MAF_GRAMS_PER_SECOND_LABEL, "MAF g/sec"),
        THROTTLE_PLATE_ANGLE_HEADER(THROTTLE_PLATE_ANGLE_LABEL, "Throttle Plate Angle"),
        LAMBDA_CONTROL_ACTIVE_HEADER(LAMBDA_CONTROL_ACTIVE_LABEL, "Lambda Control", isOneBitFlag = true),
        REQUESTED_LAMBDA_HEADER(REQUESTED_LAMBDA_LABEL, "Requested Lambda"),
        FUEL_INJECTOR_ON_TIME_HEADER(FUEL_INJECTOR_ON_TIME_LABEL, "Fuel Injector On-Time"),
        ENGINE_LOAD_HEADER(ENGINE_LOAD_LABEL, "Engine Load"),
        WASTEGATE_DUTY_CYCLE_HEADER(WASTEGATE_DUTY_CYCLE_LABEL, "Wastegate Duty Cycle"),
        BAROMETRIC_PRESSURE_HEADER(BAROMETRIC_PRESSURE_LABEL, "Barometric Pressure"),
        ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER(ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL, "Absolute Pressure"),
        SELECTED_GEAR_HEADER(SELECTED_GEAR_LABEL, "Selected Gear"),
        WIDE_BAND_O2_HEADER(WIDE_BAND_O2_LABEL, "Wide Band O2"),
        REQUESTED_PRESSURE_HEADER(REQUESTED_PRESSURE_LABEL, "Requested Pressure"),
        REQUESTED_LOAD_HEADER(REQUESTED_LOAD_LABEL, "Requested Load"),
        ACTUAL_LOAD_HEADER(ACTUAL_LOAD_LABEL, "Actual Load"),
        THROTTLE_MODEL_AIRFLOW_HEADER(THROTTLE_MODEL_AIRFLOW_LABEL, "Throttle Model Airflow"),
        INTAKE_TEMPERATURE_HEADER(INTAKE_TEMPERATURE_LABEL, "Intake Air Temperature"),
        REQUESTED_PRESSURE_MAX_HEADER(REQUESTED_PRESSURE_MAX_LABEL, "Max Requested Pressure"),
        RELATIVE_REQUESTED_PRESSURE_HEADER(RELATIVE_REQUESTED_PRESSURE_LABEL, "Relative Requested Pressure"),
        RELATIVE_FUEL_MASS_HEADER(RELATIVE_FUEL_MASS_LABEL, "Relative Fuel Mass"),
        ADDITIVE_ADAPTATION_HEADER(ADDITIVE_ADAPTATION_LABEL, "Additive Adaptation"),
        CANISTER_PURGE_ACTIVE_HEADER(CANISTER_PURGE_ACTIVE_LABEL, "Canister Purge Active", isOneBitFlag = true),
        FULL_LOAD_ENRICHMENT_HEADER(FULL_LOAD_ENRICHMENT_LABEL, "Full Load Enrichment", isOneBitFlag = true),
        CATALYST_HEATING_HEADER(CATALYST_HEATING_LABEL, "Catalyst Heating", isOneBitFlag = true),
        TRANSIENT_COMPENSATION_HEADER(TRANSIENT_COMPENSATION_LABEL, "Transient Compensation"),
        FUEL_CUT_ACTIVE_HEADER(FUEL_CUT_ACTIVE_LABEL, "Fuel Cut Active", isOneBitFlag = true),
        INTAKE_CAM_ANGLE_HEADER(INTAKE_CAM_ANGLE_LABEL, "Intake Cam Angle");

        /** The column name the contract ships with (immutable; per-car overrides live in [LogHeaderConfig]). */
        val defaultHeader: String get() = header
    }

    val DEFAULT_HEADERS: Map<Header, String> = Header.entries.associateWith { it.defaultHeader }

    fun resolveHeaders(overrides: Map<String, String>): Map<Header, String> =
        Header.entries.associateWith { overrides[it.name] ?: it.defaultHeader }
}
