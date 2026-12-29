package domain.model.simulator.replay

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import domain.model.logplotter.LogChannel
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.OutsideLogs
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulatedStep

/**
 * One simulated pull as a log. As a map it holds the columns MxT's calibration pipelines read, each complete: those take
 * no blanks. [channels] holds every series the run worked out, under the name the car's own logger gives the same
 * quantity, or a `sim_` name where only the model has it, with NaN where it has no value. A series with no value at all
 * is left out.
 */
class SimulatedLog<H : Enum<H>>(
    private val columns: Map<H, List<Double>>,
    val channels: List<LogChannel>
) : Map<H, List<Double>> by columns

/** The series of a simulated pull and their names in each family's logs. */
object SimulatedLogs {

    private class Series(val me7: String, val unit: String, val med17: String = me7, val of: (SimulatedStep) -> Double)

    private fun flag(value: Boolean) = if (value) 1.0 else 0.0

    /** Bits of `sim_outsideLogs`: turbo 1, airflow 2, fueling 4, knock 8. */
    private fun outside(set: Set<OutsideLogs>): Double = set.sumOf { 1 shl it.ordinal }.toDouble()

    private fun series(run: PullSimulationResult): List<Series> = listOf(
        Series(Me7LogFileContract.TIME_COLUMN_LABEL, "s") { it.timeSec },
        Series(Me7LogFileContract.RPM_COLUMN_LABEL, "1/min", Med17LogFileContract.RPM_COLUMN_LABEL) { it.rpm },
        Series(Me7LogFileContract.THROTTLE_PLATE_ANGLE_LABEL, "%") { it.throttlePct },
        Series(Me7LogFileContract.BAROMETRIC_PRESSURE_LABEL, "mbar", Med17LogFileContract.BAROMETRIC_PRESSURE_LABEL) { run.conditions.baroMbar },
        Series(Me7LogFileContract.INTAKE_TEMPERATURE_LABEL, "°C") { it.iatC },
        Series(Med17LogFileContract.ENGINE_TEMPERATURE_LABEL, "°C") { run.conditions.coolantC },
        Series(Me7LogFileContract.SELECTED_GEAR_LABEL, "") { run.conditions.gear.toDouble() },
        Series(Me7LogFileContract.REQUESTED_LOAD_LABEL, "%") { it.rlsolPct },
        Series("sim_uncappedLoad", "%") { it.targetLoadUncappedPct },
        Series("sim_torqueCapped", "") { flag(it.torqueCapped) },
        Series(Me7LogFileContract.ENGINE_LOAD_LABEL, "%") { it.rlTruePct },
        Series("sim_ecuLoad", "%") { it.rlEcuPct },
        Series(Me7LogFileContract.REQUESTED_PRESSURE_LABEL, "mbar") { it.pssolMbar },
        Series(Me7LogFileContract.SETPOINT_WORD_LABEL, "mbar", Med17LogFileContract.REQUESTED_PRESSURE_LABEL) { it.plsolMbar },
        Series(Me7LogFileContract.ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL, "mbar", Med17LogFileContract.PRE_THROTTLE_PRESSURE_LABEL) { it.pvdksMbar },
        Series("sim_relativeBoost", "mbar") { it.relativeBoostMbar },
        Series("sim_boostDeviation", "mbar") { it.ldeMbar },
        Series(Me7LogFileContract.WASTEGATE_DUTY_CYCLE_LABEL, "%", Med17LogFileContract.LDR_DUTY_CYCLE_LABEL) { it.wgdcPct },
        // LDRPID's three parts and its dynamic mode (me7-raw.txt:144361-144366).
        Series("ldptv", "%", "sim_boostP") { it.ldptvPct },
        Series("lditv_w", "%", "sim_boostI") { it.lditvPct },
        Series("ldrdtv", "%", "sim_boostD") { it.ldrdtvPct },
        Series("B_lddy", "", "sim_boostDynamic") { flag(it.pidMode == PidSimulator.PidMode.DYNAMIC) },
        Series("sim_boostLimit", "%") { it.kfldimxLimitPct },
        Series(Me7LogFileContract.MAF_GRAMS_PER_SECOND_LABEL, "g/s") { it.airflowKgH / 3.6 },
        Series(Me7LogFileContract.MAF_VOLTAGE_LABEL, "V") { it.mafVoltage },
        Series("sim_mafAtCeiling", "") { flag(it.mafAtCeiling) },
        Series(Me7LogFileContract.REQUESTED_LAMBDA_LABEL, "λ") { it.targetLambda },
        Series(Me7LogFileContract.WIDE_BAND_O2_LABEL, "λ") { it.predictedLambda },
        Series(Me7LogFileContract.STFT_COLUMN_LABEL, "", Med17LogFileContract.STFT_MIXED_COLUMN_LABEL) { trimOf(it) },
        Series(Me7LogFileContract.FUEL_INJECTOR_ON_TIME_LABEL, "ms", Med17LogFileContract.FUEL_INJECTOR_ON_TIME_PORT_LABEL) { it.injectionTimeMs },
        Series("sim_effectiveInjection", "ms") { it.effectiveInjectionMs },
        Series("sim_injectorDuty", "%") { it.injectorDutyPct },
        Series("sim_fuelFlow", "g/s") { it.fuelFlowGs },
        // The angle after knock retard, which is what zwout and zwist hold.
        Series("zwout", "°", "zwist") { it.actualTimingDeg },
        Series("sim_sparkBeforeKnock", "°") { it.timingDeg },
        Series("sim_sparkChange", "°") { it.timingDeltaDeg },
        Series("sim_optimalSpark", "°") { it.optimalTimingDeg },
        Series("sim_knockRetard", "°") { it.expectedKnockRetardDeg },
        Series("sim_knockRisk", "") { it.knockRisk.ordinal.toDouble() },
        Series(Me7LogFileContract.INTAKE_CAM_ANGLE_LABEL, "°KW") { it.camAngleDeg },
        Series("tabgm_w", "°C", "sim_exhaustTemperature") { it.exhaustTempC },
        Series("sim_torque", "Nm") { it.torqueNm },
        Series("sim_power", "hp") { it.powerHp },
        Series("sim_bottleneck", "") { it.dominantError.ordinal.toDouble() },
        Series("sim_throttleCloses", "") { flag(it.throttleCloses) },
        Series("sim_overboostCut", "") { flag(it.overboostCut) },
        Series("sim_outsideLogs", "") { outside(it.outsideLogs) }
    )

    private fun trimOf(step: SimulatedStep): Double = if (step.trimApplied) 1.0 + step.predictedStftPct / 100.0 else 1.0

    private fun channels(run: PullSimulationResult, name: (Series) -> String): List<LogChannel> = series(run).mapNotNull { series ->
        val values = DoubleArray(run.steps.size) { series.of(run.steps[it]) }
        if (values.none { it.isFinite() }) return@mapNotNull null
        LogChannel(id = name(series), name = name(series), unit = series.unit, values = values)
    }

    private fun <H> complete(columns: List<Pair<H, List<Double>>>): Map<H, List<Double>> =
        columns.filter { (_, values) -> values.all { it.isFinite() } }.toMap()

    /** [headers] are the column names set in Setup → Log Headers; a column not in it keeps its default name. */
    fun me7(run: PullSimulationResult, headers: Map<Me7LogFileContract.Header, String> = emptyMap()): SimulatedLog<Me7LogFileContract.Header> {
        val renamed = headers.entries.associate { it.key.header to it.value }
        val steps = run.steps
        val columns = listOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { it.throttlePct },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { run.conditions.baroMbar },
            Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { it.iatC },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { run.conditions.gear.toDouble() },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to steps.map { trimOf(it) },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 0.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to steps.map { it.airflowKgH / 3.6 },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to steps.map { it.injectionTimeMs },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to steps.map { it.mafVoltage }
        )
        return SimulatedLog(complete(columns), channels(run) { renamed[it.me7] ?: it.me7 })
    }

    fun med17(run: PullSimulationResult, headers: Map<Med17LogFileContract.Header, String> = emptyMap()): SimulatedLog<Med17LogFileContract.Header> {
        val renamed = headers.entries.associate { it.key.header to it.value }
        val steps = run.steps
        val trim = steps.map(::trimOf)
        val columns = listOf(
            Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { it.throttlePct },
            Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { run.conditions.baroMbar },
            Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { it.iatC },
            Med17LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { run.conditions.gear.toDouble() },
            Med17LogFileContract.Header.STFT_COLUMN_HEADER to trim,
            Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER to trim,
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Med17LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda },
            Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_PORT_HEADER to steps.map { it.injectionTimeMs }
        )
        return SimulatedLog(complete(columns), channels(run) { renamed[it.med17] ?: it.med17 })
    }
}
