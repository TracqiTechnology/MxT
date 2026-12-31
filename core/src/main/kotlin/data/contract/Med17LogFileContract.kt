package data.contract

/**
 * MED17 log signal name contract — parallel to [Me7LogFileContract].
 *
 * MED17 shares many signal names with ME7 (nmot_w, rl_w, etc.) but adds
 * dual-injection signals (port + direct injector on-times and fuel share) and does
 * NOT have MAF-based signals (uhfm_w, mshfm_w).
 *
 * Defaults use Dyno Spectrum (DS1) signal names. Users can remap
 * headers in the Configuration screen via LogHeaderPreference.
 */
object Med17LogFileContract {
    const val START_TIME_LABEL = "start_time"
    const val TIME_COLUMN_LABEL = "TIME"
    const val RPM_COLUMN_LABEL = "nmot_w"
    const val STFT_COLUMN_LABEL = "fr_w"
    const val STFT_MIXED_COLUMN_LABEL = "frm_w"
    const val LTFT_COLUMN_LABEL = "fra_w"
    const val THROTTLE_PLATE_ANGLE_LABEL = "wdkba"
    const val LAMBDA_CONTROL_ACTIVE_LABEL = "B_lr"
    const val REQUESTED_LAMBDA_LABEL = "lamsbg_w"
    const val ENGINE_TEMPERATURE_LABEL = "tmot"
    const val FUEL_INJECTOR_ON_TIME_PORT_LABEL = "ti_b1_pfi"
    const val FUEL_INJECTOR_ON_TIME_DIRECT_LABEL = "ti_b1_gdi"
    const val ENGINE_LOAD_LABEL = "rl_w"
    const val WASTEGATE_DUTY_CYCLE_LABEL = "tvldste_w"
    const val BAROMETRIC_PRESSURE_LABEL = "pu_w"
    const val ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL = "psrg_w"
    // Measured pressure before the throttle (hPa): what the setpoint pvds_w is compared with.
    const val PRE_THROTTLE_PRESSURE_LABEL = "pvdg1_w"
    const val SELECTED_GEAR_LABEL = "gangi"
    const val WIDE_BAND_O2_LABEL = "lamsoni_w"
    const val REQUESTED_PRESSURE_LABEL = "pvds_w"
    const val REQUESTED_LOAD_LABEL = "rlsol_w"
    const val REQUESTED_LOAD_ALT_LABEL = "rlmds_w"
    const val ACTUAL_LOAD_LABEL = "rl"
    const val PORT_FUEL_SHARE_LABEL = "tqfuel_pfi_w"
    const val DIRECT_FUEL_SHARE_LABEL = "tqfuel_gdi_w"
    const val FUEL_PRESSURE_PORT_LABEL = "pfuel_pfi_w"
    const val FUEL_PRESSURE_DIRECT_LABEL = "pfuel_hde_w"
    const val LDR_DUTY_CYCLE_LABEL = "ldtvm_w"
    const val FUPSRLS_LABEL = "fupsrls_w"
    const val BATTERY_VOLTAGE_LABEL = "ubsq"
    const val FUEL_INJECTOR_ON_TIME_LABEL = "ti_l"
    const val FUEL_INJECTOR_FIRST_PULSE_LABEL = "ti1a_l"
    const val FUEL_MASS_REL_LABEL = "rk_w"
    const val PORT_FUEL_MASS_REL_LABEL = "rkpfi_w"
    const val LOAD_FOR_INJECTION_LABEL = "rlp_w"
    const val LONG_TERM_FT_LABEL = "longft1_w"
    const val PBRINTS_LABEL = "pbrints_w"
    const val PFI_INJECTION_TIME_LABEL = "te_l"
    const val PFI_SPLIT_FACTOR_LABEL = "InjSys_facPrtnPfiTar"
    const val PFI_SPLIT_FACTOR_UNLIM_LABEL = "InjSys_facPrtnPfiSpUnlimModNew"
    const val REQUESTED_PRESSURE_MAX_LABEL = "pvdxs_w"
    // Relative boost setpoint (hPa): the x axis quantity of KFLDIMX.
    const val RELATIVE_REQUESTED_PRESSURE_LABEL = "plsolr_w"
    const val INTAKE_TEMPERATURE_LABEL = "tans"
    // Integrator-limit channels logged on MED17 (reference before adaptation, corrected reference, final limit).
    // Fixed names, not profile columns (like ME7's SETPOINT_WORD_LABEL).
    const val ILIMIT_REF_LABEL = "ldimxr_w"
    const val ILIMIT_CORR_LABEL = "ldimxrk_w"
    const val ILIMIT_LABEL = "ldimx_w"
    const val BASE_BOOST_PRESSURE_LABEL = "plgru_w"
    const val STFT_BANK1_LABEL = "fr_w_b1"
    const val STFT_BANK2_LABEL = "fr_w_b2"

    // Bug #6: additive idle adaptation, map-switch index, and contamination
    // filter channels (DS1 signal names).
    const val ADDITIVE_ADAPTATION_LABEL = "rka_w"
    const val MAP_SWITCH_LABEL = "mapswitch"
    const val ETHANOL_CONTENT_LABEL = "ethanolpercent"
    const val LAMBDA_CONTROL_CONTINUOUS_LABEL = "B_lrs"
    const val FUEL_CUT_LABEL = "B_sa"
    const val PURGE_ACTIVE_LABEL = "B_te"
    const val PURGE_RATE_LABEL = "tateout_w"
    const val PURGE_FUEL_SHARE_LABEL = "ftead_w"
    const val FULL_LOAD_ENRICHMENT_LABEL = "B_vl"
    const val CATALYST_HEATING_LABEL = "B_lamkh"
    const val TRANSIENT_COMP_ACTIVE_LABEL = "B_ukg"
    const val TRANSIENT_COMP_MASS_LABEL = "rkukg_w"
    const val CONTROLLER_HELD_MIN_LABEL = "B_lamsmn"
    const val CONTROLLER_HELD_STRATEGY_LABEL = "B_lrmsbs"

    // The DS1 flex blend factors (%), the stock base-ignition mix (cam and flap factors 0..1, valve-lift state bit)
    // and the trims as the MxT Logger writes them (%).
    const val FUEL_BLEND_LABEL = "blendfuel"
    const val IGNITION_BLEND_LABEL = "blendignition"
    const val LOAD_BLEND_LABEL = "blendload"
    const val INTAKE_CAM_FACTOR_LABEL = "fwnwe"
    const val EXHAUST_CAM_FACTOR_LABEL = "fwnwa"
    const val FLAP_FACTOR_LABEL = "flb_w"
    const val VALVE_LIFT_STATE_LABEL = "Ign_bVlvLExNxtIAs"
    const val STFT_PERCENT_LABEL = "stft_pct"
    const val LTFT_PERCENT_LABEL = "ltft_pct"

    // Derived channels produced by FuelTrimAnalyzer.mergeAlignedLogs — never
    // present in a DS1 log file (the "mxt_" prefix cannot match a DS1 signal).
    const val SOURCE_FILE_INDEX_LABEL = "mxt_source_file"
    const val LTFT_FROM_LONGFT_LABEL = "mxt_ltft_longft1"
    const val RKA_LOGGED_LABEL = "mxt_rka_logged"
    // What each row ran on: a row channel with every tick up to the row taken in, the dropped ones too.
    const val ROW_MAP_SWITCH_LABEL = "mxt_row_mapswitch"
    const val ROW_ETHANOL_LABEL = "mxt_row_ethanol"
    const val ROW_FUEL_BLEND_LABEL = "mxt_row_blendfuel"
    const val ROW_IGNITION_BLEND_LABEL = "mxt_row_blendignition"
    const val ROW_LOAD_BLEND_LABEL = "mxt_row_blendload"
    const val ROW_INTAKE_CAM_FACTOR_LABEL = "mxt_row_fwnwe"
    const val ROW_EXHAUST_CAM_FACTOR_LABEL = "mxt_row_fwnwa"
    const val ROW_FLAP_FACTOR_LABEL = "mxt_row_flb"
    const val ROW_VALVE_LIFT_STATE_LABEL = "mxt_row_valvelift"

    enum class Header(val header: String, val title: String, val isOneBitFlag: Boolean = false) {
        START_TIME_HEADER(START_TIME_LABEL, "Start Time"),
        TIME_STAMP_COLUMN_HEADER(TIME_COLUMN_LABEL, "Timestamp"),
        RPM_COLUMN_HEADER(RPM_COLUMN_LABEL, "RPM"),
        STFT_COLUMN_HEADER(STFT_COLUMN_LABEL, "Short Term Fuel Trim"),
        STFT_MIXED_COLUMN_HEADER(STFT_MIXED_COLUMN_LABEL, "Short Term Fuel Trim (Mixed)"),
        LTFT_COLUMN_HEADER(LTFT_COLUMN_LABEL, "Long Term Fuel Trim"),
        THROTTLE_PLATE_ANGLE_HEADER(THROTTLE_PLATE_ANGLE_LABEL, "Throttle Plate Angle"),
        LAMBDA_CONTROL_ACTIVE_HEADER(LAMBDA_CONTROL_ACTIVE_LABEL, "Lambda Control", isOneBitFlag = true),
        REQUESTED_LAMBDA_HEADER(REQUESTED_LAMBDA_LABEL, "Requested Lambda"),
        ENGINE_TEMPERATURE_HEADER(ENGINE_TEMPERATURE_LABEL, "Coolant Temperature"),
        FUEL_INJECTOR_ON_TIME_PORT_HEADER(FUEL_INJECTOR_ON_TIME_PORT_LABEL, "Port Injector On-Time"),
        FUEL_INJECTOR_ON_TIME_DIRECT_HEADER(FUEL_INJECTOR_ON_TIME_DIRECT_LABEL, "Direct Injector On-Time"),
        ENGINE_LOAD_HEADER(ENGINE_LOAD_LABEL, "Engine Load"),
        WASTEGATE_DUTY_CYCLE_HEADER(WASTEGATE_DUTY_CYCLE_LABEL, "Wastegate Duty Cycle"),
        BAROMETRIC_PRESSURE_HEADER(BAROMETRIC_PRESSURE_LABEL, "Barometric Pressure"),
        ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER(ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL, "Absolute Pressure"),
        PRE_THROTTLE_PRESSURE_HEADER(PRE_THROTTLE_PRESSURE_LABEL, "Pre-Throttle Pressure"),
        SELECTED_GEAR_HEADER(SELECTED_GEAR_LABEL, "Selected Gear"),
        WIDE_BAND_O2_HEADER(WIDE_BAND_O2_LABEL, "Wide Band O2"),
        REQUESTED_PRESSURE_HEADER(REQUESTED_PRESSURE_LABEL, "Requested Pressure"),
        REQUESTED_LOAD_HEADER(REQUESTED_LOAD_LABEL, "Requested Load"),
        REQUESTED_LOAD_ALT_HEADER(REQUESTED_LOAD_ALT_LABEL, "Requested Load (Alt)"),
        ACTUAL_LOAD_HEADER(ACTUAL_LOAD_LABEL, "Actual Load"),
        PORT_FUEL_SHARE_HEADER(PORT_FUEL_SHARE_LABEL, "Port Fuel Share"),
        DIRECT_FUEL_SHARE_HEADER(DIRECT_FUEL_SHARE_LABEL, "Direct Fuel Share"),
        FUEL_PRESSURE_PORT_HEADER(FUEL_PRESSURE_PORT_LABEL, "Port Fuel Rail Pressure"),
        FUEL_PRESSURE_DIRECT_HEADER(FUEL_PRESSURE_DIRECT_LABEL, "Direct Fuel Rail Pressure"),
        LDR_DUTY_CYCLE_HEADER(LDR_DUTY_CYCLE_LABEL, "LDR Duty Cycle"),
        FUPSRLS_HEADER(FUPSRLS_LABEL, "VE Correction Factor"),
        BATTERY_VOLTAGE_HEADER(BATTERY_VOLTAGE_LABEL, "Battery Voltage"),
        FUEL_INJECTOR_ON_TIME_HEADER(FUEL_INJECTOR_ON_TIME_LABEL, "GDI Injector On-Time"),
        FUEL_INJECTOR_FIRST_PULSE_HEADER(FUEL_INJECTOR_FIRST_PULSE_LABEL, "First Injection Pulse"),
        FUEL_MASS_REL_HEADER(FUEL_MASS_REL_LABEL, "Relative Fuel Mass"),
        PORT_FUEL_MASS_REL_HEADER(PORT_FUEL_MASS_REL_LABEL, "Port Relative Fuel Mass"),
        LOAD_FOR_INJECTION_HEADER(LOAD_FOR_INJECTION_LABEL, "Load for Injection"),
        LONG_TERM_FT_HEADER(LONG_TERM_FT_LABEL, "Long Term Fuel Trim (Alt)"),
        PBRINTS_HEADER(PBRINTS_LABEL, "Intake Manifold Model Pressure"),
        PFI_INJECTION_TIME_HEADER(PFI_INJECTION_TIME_LABEL, "PFI Injection Time"),
        PFI_SPLIT_FACTOR_HEADER(PFI_SPLIT_FACTOR_LABEL, "PFI Split Factor"),
        PFI_SPLIT_FACTOR_UNLIM_HEADER(PFI_SPLIT_FACTOR_UNLIM_LABEL, "PFI Split Factor (Unlimited)"),
        REQUESTED_PRESSURE_MAX_HEADER(REQUESTED_PRESSURE_MAX_LABEL, "Max Requested Pressure"),
        RELATIVE_REQUESTED_PRESSURE_HEADER(RELATIVE_REQUESTED_PRESSURE_LABEL, "Relative Requested Pressure"),
        INTAKE_TEMPERATURE_HEADER(INTAKE_TEMPERATURE_LABEL, "Charge Air Temperature"),
        STFT_BANK1_HEADER(STFT_BANK1_LABEL, "Short Term Fuel Trim Bank 1"),
        STFT_BANK2_HEADER(STFT_BANK2_LABEL, "Short Term Fuel Trim Bank 2"),

        // Bug #6: additive idle adaptation + map switch + contamination filters
        ADDITIVE_ADAPTATION_HEADER(ADDITIVE_ADAPTATION_LABEL, "Additive Mixture Adaptation"),
        MAP_SWITCH_HEADER(MAP_SWITCH_LABEL, "Map Switch"),
        ETHANOL_CONTENT_HEADER(ETHANOL_CONTENT_LABEL, "Ethanol Content"),
        LAMBDA_CONTROL_CONTINUOUS_HEADER(LAMBDA_CONTROL_CONTINUOUS_LABEL, "Lambda Control (Continuous)", isOneBitFlag = true),
        FUEL_CUT_HEADER(FUEL_CUT_LABEL, "Overrun Fuel Cut", isOneBitFlag = true),
        PURGE_ACTIVE_HEADER(PURGE_ACTIVE_LABEL, "Canister Purge Active", isOneBitFlag = true),
        PURGE_RATE_HEADER(PURGE_RATE_LABEL, "Canister Purge Rate"),
        PURGE_FUEL_SHARE_HEADER(PURGE_FUEL_SHARE_LABEL, "Purge Fuel Share"),
        FULL_LOAD_ENRICHMENT_HEADER(FULL_LOAD_ENRICHMENT_LABEL, "Full-Load Enrichment", isOneBitFlag = true),
        CATALYST_HEATING_HEADER(CATALYST_HEATING_LABEL, "Catalyst Heating", isOneBitFlag = true),
        TRANSIENT_COMP_ACTIVE_HEADER(TRANSIENT_COMP_ACTIVE_LABEL, "Transient Compensation Active", isOneBitFlag = true),
        TRANSIENT_COMP_MASS_HEADER(TRANSIENT_COMP_MASS_LABEL, "Transient Compensation Fuel"),
        CONTROLLER_HELD_MIN_HEADER(CONTROLLER_HELD_MIN_LABEL, "Controller Held (Component Protection)", isOneBitFlag = true),
        CONTROLLER_HELD_STRATEGY_HEADER(CONTROLLER_HELD_STRATEGY_LABEL, "Controller Held (Strategy)", isOneBitFlag = true),

        // What a row ran on: flex blends, the stock ignition mix, and the Logger's percent trims
        FUEL_BLEND_HEADER(FUEL_BLEND_LABEL, "Fuel Blend"),
        IGNITION_BLEND_HEADER(IGNITION_BLEND_LABEL, "Ignition Blend"),
        LOAD_BLEND_HEADER(LOAD_BLEND_LABEL, "Load Blend"),
        INTAKE_CAM_FACTOR_HEADER(INTAKE_CAM_FACTOR_LABEL, "Intake Cam Factor"),
        EXHAUST_CAM_FACTOR_HEADER(EXHAUST_CAM_FACTOR_LABEL, "Exhaust Cam Factor"),
        FLAP_FACTOR_HEADER(FLAP_FACTOR_LABEL, "Charge Motion Flap Factor"),
        VALVE_LIFT_STATE_HEADER(VALVE_LIFT_STATE_LABEL, "Valve Lift State", isOneBitFlag = true),
        STFT_PERCENT_HEADER(STFT_PERCENT_LABEL, "Short Term Fuel Trim (%)"),
        LTFT_PERCENT_HEADER(LTFT_PERCENT_LABEL, "Long Term Fuel Trim (%)"),

        // Derived channels (see labels above) — produced by merging, never parsed
        SOURCE_FILE_INDEX_HEADER(SOURCE_FILE_INDEX_LABEL, "Source File Index"),
        LTFT_FROM_LONGFT_HEADER(LTFT_FROM_LONGFT_LABEL, "LTFT From longft1_w"),
        RKA_LOGGED_HEADER(RKA_LOGGED_LABEL, "rka_w Logged In Source File"),
        ROW_MAP_SWITCH_HEADER(ROW_MAP_SWITCH_LABEL, "Row Map Switch"),
        ROW_ETHANOL_HEADER(ROW_ETHANOL_LABEL, "Row Ethanol Content"),
        ROW_FUEL_BLEND_HEADER(ROW_FUEL_BLEND_LABEL, "Row Fuel Blend"),
        ROW_IGNITION_BLEND_HEADER(ROW_IGNITION_BLEND_LABEL, "Row Ignition Blend"),
        ROW_LOAD_BLEND_HEADER(ROW_LOAD_BLEND_LABEL, "Row Load Blend"),
        ROW_INTAKE_CAM_FACTOR_HEADER(ROW_INTAKE_CAM_FACTOR_LABEL, "Row Intake Cam Factor"),
        ROW_EXHAUST_CAM_FACTOR_HEADER(ROW_EXHAUST_CAM_FACTOR_LABEL, "Row Exhaust Cam Factor"),
        ROW_FLAP_FACTOR_HEADER(ROW_FLAP_FACTOR_LABEL, "Row Charge Motion Flap Factor"),
        ROW_VALVE_LIFT_STATE_HEADER(ROW_VALVE_LIFT_STATE_LABEL, "Row Valve Lift State");

        /** The column name the contract ships with (immutable; per-car overrides live in [LogHeaderConfig]). */
        val defaultHeader: String get() = header
    }

    val DEFAULT_HEADERS: Map<Header, String> = Header.entries.associateWith { it.defaultHeader }

    fun resolveHeaders(overrides: Map<String, String>): Map<Header, String> =
        Header.entries.associateWith { overrides[it.name] ?: it.defaultHeader }
}
