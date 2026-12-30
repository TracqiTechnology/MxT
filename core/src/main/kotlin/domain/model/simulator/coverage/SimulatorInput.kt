package domain.model.simulator.coverage

import domain.model.simulator.coverage.SimulatedFigure.BOOST
import domain.model.simulator.coverage.SimulatedFigure.FUEL_TRIM
import domain.model.simulator.coverage.SimulatedFigure.IGNITION
import domain.model.simulator.coverage.SimulatedFigure.INJECTION
import domain.model.simulator.coverage.SimulatedFigure.KNOCK
import domain.model.simulator.coverage.SimulatedFigure.LAMBDA
import domain.model.simulator.coverage.SimulatedFigure.LOAD
import domain.model.simulator.coverage.SimulatedFigure.POWER
import domain.model.simulator.coverage.SimulatedFigure.THROTTLE
import domain.model.simulator.coverage.SimulatedFigure.TORQUE
import domain.model.simulator.coverage.SimulatedFigure.WASTEGATE_DUTY
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.coverage.SimulatorDefaults as D

private val LOADS = setOf(LOAD, TORQUE, POWER)
private val PRESSURES = setOf(LOAD, BOOST)
private val CONTROL = setOf(BOOST, WASTEGATE_DUTY)
private val FUEL = setOf(LAMBDA, FUEL_TRIM)
private val TIMING = setOf(IGNITION, KNOCK, TORQUE, POWER)

/**
 * A map, constant or logged signal the ECU half of the simulator reads.
 *
 * [defaultText] names what stands in when the BIN has none; null where nothing does, and [absentNote] then says what that
 * means. A family whose default differs says so in [SimulatedEcu.defaultTextOf].
 */
enum class SimulatorInput(
    val boschName: String,
    val figures: Set<SimulatedFigure>,
    val defaultText: String? = null,
    val absentNote: String? = null,
    val presentIn: (EcuCalibrationSnapshot) -> Boolean = { false }
) {
    // Torque and load
    LDRXN("LDRXN", LOADS, "logged full-throttle load, else ${D.TARGET_LOAD_PCT} %", presentIn = { it.ldrxn != null || it.ldrxnFallback != null }),
    KFTARX("KFTARX", LOADS, "${D.KFTARX}", presentIn = { it.kftarx != null }),
    KFMIRL("KFMIRL", LOADS, presentIn = { it.kfmirl != null }),
    KFMIOP("KFMIOP", LOADS, presentIn = { it.kfmiop != null }),
    LDRXNZK("LDRXNZK", LOADS, presentIn = { it.ldrxnzk != null }),
    KFTARXZK("KFTARXZK", LOADS, presentIn = { it.kftarxzk != null }),
    KLMDMXNMOT("KLMDMXNMOT", LOADS, presentIn = { it.klmdmxnmot != null }),
    KFMDRLMXNMOT("KFMDRLMXNMOT", LOADS, presentIn = { it.kfmdrlmxnmot != null }),
    KFRLXTSRN("KFRLXTSRN", LOADS, presentIn = { it.kfrlxtsrn != null }),
    MDNORM("MDNORM", setOf(TORQUE), presentIn = { it.mdnorm != null }),
    ACCPED_FULL_PEDAL("AccPed_trqEng1_MAP", LOADS, presentIn = { it.fullPedalMap != null }),

    // Pressure
    KFLDHBN("KFLDHBN", PRESSURES, presentIn = { it.kfldhbn != null }),
    KFVNTUXS("KFVNTUXS", PRESSURES, presentIn = { it.kfvntuxs != null }),
    KFVVTVATU("KFVVTVATU", PRESSURES, presentIn = { it.kfvvtvatu != null }),
    PVDSRXABS("PVDSRXABS", PRESSURES, presentIn = { it.pvdsrxabs != null }),
    DS1_BOOST_TARGET("DS1 boost target", PRESSURES, presentIn = { it.ds1BoostTarget != null }),
    KFURL("KFURL", PRESSURES, "${D.KFURL} %/hPa", presentIn = { it.kfurl != null }),
    KFPRG("KFPRG", PRESSURES, "${D.KFPRG_HPA} hPa", presentIn = { it.kfprg != null }),
    KFPBRK("KFPBRK", PRESSURES, "${D.KFPBRK}", presentIn = { it.kfpbrk != null }),
    KFFWTBR("KFFWTBR", PRESSURES, "built-in temperature curve", presentIn = { it.kffwtbr != null }),
    FWFTBRTA("FWFTBRTA", PRESSURES, "built-in temperature curve", presentIn = { it.fwftbrta != null }),
    KFVPDKSD("KFVPDKSD", PRESSURES, absentNote = "taken as 1"),
    CAM_ANGLE("cam angle (log)", PRESSURES, "first cam row of KFURL and KFPRG"),
    FUPSRLS("fupsrls_w (log)", PRESSURES, "KFURL and KFPRG"),
    PBRINTS("pbrints_w (log)", PRESSURES, "0 hPa"),

    // Throttle opening in the Plotter
    KUMSRL("KUMSRL", setOf(THROTTLE), absentNote = "throttle angle blank", presentIn = { it.kumsrl != null }),
    KLAF("KLAF", setOf(THROTTLE), absentNote = "throttle angle blank", presentIn = { it.klaf != null }),
    KFWDKMSN("KFWDKMSN", setOf(THROTTLE), absentNote = "throttle angle blank", presentIn = { it.kfwdkmsn != null }),
    WDKUGDN("WDKUGDN", setOf(THROTTLE), absentNote = "upper throttle range blank", presentIn = { it.wdkugdn != null }),
    PSPVDKUG("PSPVDKUG", setOf(THROTTLE), absentNote = "throttle angle blank", presentIn = { it.pspvdkug != null }),

    // Boost control
    KFLDRL("KFLDRL", setOf(WASTEGATE_DUTY, BOOST), "duty passed through", presentIn = { it.kfldrl != null }),
    KFLDIMX("KFLDIMX", CONTROL, "${D.ME7_MAX_WGDC_PCT} %", presentIn = { it.kfldimx != null }),
    LDIATA("LDIATA", CONTROL, "${D.LDIATA_PCT} %", presentIn = { it.imxAmbOffset != null }),
    KFLDIOPU("KFLDIOPU", CONTROL, "${D.KFLDIOPU_PCT} %", presentIn = { it.kfldiopu != null }),
    KFLDIWL("KFLDIWL", CONTROL, "${D.KFLDIWL_PCT} %", presentIn = { it.kfldiwl != null }),
    COOLANT_TEMPERATURE("coolant temperature (log)", CONTROL, "warm engine"),
    LDDIMXN("LDDIMXN", CONTROL, "${D.LDDIMXN_PCT} % margin", presentIn = { it.lddimxn != null }),
    LDDIMNN("LDDIMNN", CONTROL, "lower limit ${D.LOWER_LIMIT_PCT} %", presentIn = { it.lddimnn != null }),
    TVLDMX("TVLDMX", CONTROL, "${D.ME7_MAX_WGDC_PCT} %", presentIn = { it.tvldmx != null }),
    LIMIT_ADAPTATION("I-limit adaptation", CONTROL, absentNote = "taken as 0"),
    UMDYLDR(
        "UMDYLDR", CONTROL, "${D.UMDYLDR_SHARE * 100} % of setpoint, at least ${D.UMDYLDR_MIN_MBAR} mbar",
        presentIn = { it.umdyldr != null }
    ),
    KFLDRQ0("KFLDRQ0", CONTROL, "${D.ME7_Q0} %/100 hPa", presentIn = { it.kfldrq0 != null || it.ldrq0dy != null }),
    KFLDRQ1("KFLDRQ1", CONTROL, "${D.ME7_Q1} %/100 hPa", presentIn = { it.kfldrq1 != null || it.ldrq1dy != null }),
    KFLDRQ2("KFLDRQ2", CONTROL, "${D.ME7_Q2} %/100 hPa", presentIn = { it.kfldrq2 != null }),
    LDRQ0S("LDRQ0S", CONTROL, "${D.STATIONARY_SHARE} × dynamic P", presentIn = { it.kfldrq0 == null && it.ldrq0s != null }),
    LDRQ1ST("LDRQ1ST", CONTROL, "${D.STATIONARY_SHARE} × dynamic I", presentIn = { it.kfldrq1 == null && it.ldrq1st != null }),
    OVERSHOOT_I_FLOOR(
        "I-term unwind on overshoot", CONTROL,
        "at least ${D.OVERSHOOT_I_SHARE} × dynamic I past ${D.UMDYLDR_SHARE * 100} % of setpoint, at least ${D.UMDYLDR_MIN_MBAR} mbar"
    ),
    KFDLULS("KFDLULS", setOf(BOOST), absentNote = "no overboost cut shown", presentIn = { it.kfdluls != null }),
    TULV1("TULV1", setOf(BOOST), "${D.TULV1_SEC} s", presentIn = { it.tulv1 != null }),
    LDORXN("LDORXN", LOADS + BOOST, absentNote = "overboost mark only", presentIn = { it.ldorxn != null }),

    // Fuel
    MLHFM("MLHFM", FUEL + LOAD, presentIn = { it.mlhfm != null }),
    KRKTE("KRKTE", FUEL, presentIn = { it.krkte != null || it.krktePfi != null || it.krkteGdi != null }),
    // Listed in KRKTE's place where the BIN holds both.
    KRKTE_PFI("KRKTE_PFI", FUEL),
    KRKTE_GDI("KRKTE_GDI", FUEL),
    TVUB("TVUB", FUEL + INJECTION, "${D.TVUB_MS} ms", presentIn = { it.tvub != null }),
    FKKVS("FKKVS", FUEL, presentIn = { it.fkkvs != null }),
    KFKHFM("KFKHFM", FUEL, presentIn = { it.kfkhfm != null }),
    RKW("RKW", FUEL, presentIn = { it.rkw != null || it.rkwTables.isNotEmpty() }),
    PFI_SPLIT("PFI_SPLIT_WARM", FUEL, presentIn = { it.pfiSplitWarm != null }),
    // Listed only by the families that inject directly: port injection time is modelled, direct is not.
    INJECTION_TIME("injection time", setOf(SimulatedFigure.INJECTION), absentNote = "not modelled"),
    LAMFA("LAMFA", setOf(LAMBDA), absentNote = "logged lambda", presentIn = { it.lamfa != null }),
    KFLBTS("KFLBTS", setOf(LAMBDA), absentNote = "logged lambda", presentIn = { it.kflbts != null }),
    TABGBTS("TABGBTS", setOf(LAMBDA), absentNote = "taken from load", presentIn = { it.tabgbts != null }),
    EXHAUST_TEMPERATURE("exhaust temperature", setOf(LAMBDA), absentNote = "estimated from load and speed"),
    // Of the engine half: listed where the logs could not give it.
    INTAKE_TEMPERATURE_RISE("intake temperature rise", PRESSURES, absentNote = "constant through the pull"),
    WASTEGATE_CURVE("wastegate curve", CONTROL, absentNote = "linear in duty"),

    // Ignition
    KFZW("KFZW", TIMING, "${D.KFZW_DEG}°", presentIn = { it.kfzw != null }),
    KFZW2("KFZW2", TIMING, absentNote = "KFZW alone", presentIn = { it.kfzw2 != null }),
    KFZWOP("KFZWOP", setOf(TORQUE, POWER, IGNITION), "base BIN's timing + ${D.KFZWOP_OVER_BASE_DEG}°", presentIn = { it.kfzwop != null }),
    KFZWOP2("KFZWOP2", setOf(TORQUE, POWER, IGNITION), absentNote = "KFZWOP alone", presentIn = { it.kfzwop2 != null }),
    KFZWWLNM("KFZWWLNM", TIMING, "${D.WARM_UP_DEG}°", presentIn = { it.kfzwwlnm != null }),
    KFZWWLRL("KFZWWLRL", TIMING, "${D.WARM_UP_DEG}°", presentIn = { it.kfzwwlrl != null }),
    FZWWLRLN("FZWWLRLN", TIMING, "${D.FZWWLRLN}", presentIn = { it.fzwwlrln != null }),
    CAM_FACTOR("cam factor (log)", TIMING, "cam at rest (KFZW)"),
    TORQUE_INTERVENTIONS("torque interventions (MDZW)", TIMING, absentNote = "not modelled"),
    LATE_LIMIT("late limit (ZWMIN)", TIMING, absentNote = "not modelled"),
    EGR_LAMBDA_TIMING("EGR and lambda timing corrections", TIMING, absentNote = "not modelled"),
    BANK2_OFFSET("bank 2 timing offset", TIMING, absentNote = "not modelled"),
    CONTINUOUS_CAM("continuous cam correction", TIMING, absentNote = "not modelled")
}
