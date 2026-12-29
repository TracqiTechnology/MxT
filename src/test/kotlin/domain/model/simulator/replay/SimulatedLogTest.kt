package domain.model.simulator.replay

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.KnockRiskLevel
import domain.model.simulator.plant.OutsideLogs
import domain.model.simulator.plant.PullMetrics
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulatedStep
import domain.model.simulator.plant.SimulationConditions
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** One export of a simulated pull: every value of a step under its name, unit and row. */
class SimulatedLogTest {

    private val first = SimulatedStep(
        timeSec = 0.5, rpm = 3000.0, targetLoadUncappedPct = 201.0, rlsolPct = 190.0, torqueCapped = true, pssolMbar = 2100.0,
        plsolMbar = 2150.0, pvdksMbar = 1900.0, relativeBoostMbar = 900.0, ldeMbar = 250.0, wgdcPct = 70.0, lditvPct = 41.0,
        kfldimxLimitPct = 80.0, pidMode = PidSimulator.PidMode.DYNAMIC, rlTruePct = 170.0, rlEcuPct = 172.0, airflowKgH = 720.0,
        targetLambda = 0.82, predictedLambda = 0.84, predictedStftPct = 5.0, timingDeg = 9.0, timingDeltaDeg = 1.5,
        optimalTimingDeg = 18.0, knockRisk = KnockRiskLevel.HIGH, torqueNm = 400.0, powerHp = 170.0,
        dominantError = Me7Simulator.ErrorSource.BOOST_SHORTFALL, expectedKnockRetardDeg = 2.0, effectiveInjectionMs = 11.0,
        injectionTimeMs = 12.0, injectorDutyPct = 30.0, mafVoltage = 4.1, mafAtCeiling = false, iatC = 31.0,
        outsideLogs = setOf(OutsideLogs.TURBO, OutsideLogs.KNOCK), ldptvPct = 12.0, ldrdtvPct = -3.0, camAngleDeg = 22.0,
        exhaustTempC = 850.0, fuelFlowGs = 16.5
    )

    /** The second step has the throttle holding boost back, no injection figure and the ECU in its quasi-stationary mode. */
    private val second = first.copy(
        timeSec = 0.52, rpm = 3010.0, torqueCapped = false, pidMode = PidSimulator.PidMode.QUASI_STATIONARY, throttlePct = Double.NaN,
        throttleCloses = true, overboostCut = true, mafAtCeiling = true, injectionTimeMs = Double.NaN
    )

    private val run = PullSimulationResult(
        "t", SimulationConditions(baroMbar = 990.0, coolantC = 88.0, gear = 4), listOf(first, second),
        PullMetrics(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0, 0, Me7Simulator.ErrorSource.ON_TARGET)
    )

    /** Channel name, unit, first and second row, worked out from the step above. */
    private val me7 = listOf(
        "TIME|s|0.5|0.52", "nmot|1/min|3000|3010", "wdkba|%|100|NaN", "pus_w|mbar|990|990", "tans|°C|31|31", "tmot|°C|88|88",
        "gangi||4|4", "rlsol_w|%|190|190", "sim_uncappedLoad|%|201|201", "sim_torqueCapped||1|0", "rl_w|%|170|170",
        "sim_ecuLoad|%|172|172", "pssol_w|mbar|2100|2100", "plsol_w|mbar|2150|2150", "pvdks_w|mbar|1900|1900",
        "sim_relativeBoost|mbar|900|900", "sim_boostDeviation|mbar|250|250", "ldtvm|%|70|70", "ldptv|%|12|12", "lditv_w|%|41|41",
        "ldrdtv|%|-3|-3", "B_lddy||1|0", "sim_boostLimit|%|80|80", "mshfm_w|g/s|200|200", "uhfm_w|V|4.1|4.1", "sim_mafAtCeiling||0|1",
        "lamsbg_w|λ|0.82|0.82", "lamsoni_w|λ|0.84|0.84", "fr_w||1.05|1.05", "ti_b1|ms|12|NaN", "sim_effectiveInjection|ms|11|11",
        "sim_injectorDuty|%|30|30", "sim_fuelFlow|g/s|16.5|16.5", "zwout|°|7|7", "sim_sparkBeforeKnock|°|9|9", "sim_sparkChange|°|1.5|1.5",
        "sim_optimalSpark|°|18|18", "sim_knockRetard|°|2|2", "sim_knockRisk||2|2", "wnwsrm_w|°KW|22|22", "tabgm_w|°C|850|850",
        "sim_torque|Nm|400|400", "sim_power|hp|170|170", "sim_bottleneck||2|2", "sim_throttleCloses||0|1", "sim_overboostCut||0|1",
        "sim_outsideLogs||9|9"
    )

    private fun text(v: Double) = if (v.isNaN()) "NaN" else if (v == Math.rint(v)) v.toLong().toString() else (Math.round(v * 10000) / 10000.0).toString()

    @Test
    fun `every value of a step is a channel`() {
        assertEquals(me7, run.toMe7LogMap().channels.map { "${it.name}|${it.unit}|${text(it.values[0])}|${text(it.values[1])}" })
    }

    @Test
    fun `MED17 has the names its logs use`() {
        val names = run.toMed17LogMap().channels.map { it.name }
        listOf("nmot_w", "pu_w", "pssol_w", "pvds_w", "pvdg1_w", "ldtvm_w", "frm_w", "ti_b1_pfi", "zwist", "sim_boostP").forEach {
            assert(it in names) { "$it missing from $names" }
        }
    }

    @Test
    fun `a column with a gap is in the channels and not among the columns the pipelines read`() {
        val log = run.toMe7LogMap()
        assertNull(log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER])
        assertNull(log[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER])
        assertEquals(listOf(3000.0, 3010.0), log[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
    }

    @Test
    fun `a series the run has no value for is left out`() {
        val none = run.copy(steps = run.steps.map { it.copy(mafVoltage = Double.NaN) })
        assertFalse(none.toMe7LogMap().channels.any { it.name == "uhfm_w" })
    }

    @Test
    fun `a channel takes the column name set for it`() {
        val renamed = run.toMe7LogMap(mapOf(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to "pvdk_w"))
        assertEquals(1900.0, renamed.channels.single { it.name == "pvdk_w" }.values[0])
        val med17 = run.toMed17LogMap(mapOf(Med17LogFileContract.Header.RPM_COLUMN_HEADER to "engine_speed"))
        assertEquals(3000.0, med17.channels.single { it.name == "engine_speed" }.values[0])
    }
}
