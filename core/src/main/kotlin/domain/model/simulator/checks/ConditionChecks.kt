package domain.model.simulator.checks

import domain.model.CalibrationDefaults
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.KnockInput
import domain.model.simulator.plant.KnockRiskLevel
import domain.model.simulator.plant.PlantCalibrationSummary
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulationConditions
import domain.port.SimulationGateway
import domain.port.SimulationRunRequest
import kotlin.math.abs

data class ConditionCase(val iatC: Double, val baroMbar: Double, val gear: Int, val beyondLogs: Boolean)

enum class CheckId {
    OVERSHOOT, OVERBOOST_CUT, THROTTLE, I_TERM, TORQUE_CAP, TORQUE_MONITOR, LEAN, INJECTOR_DUTY, MAF_VOLTAGE, KNOCK
}

data class CheckLocation(
    val rpm: Double? = null,
    val endRpm: Double? = null,
    /** Share of the pedal axis used by the monitor. */
    val pedalPct: Double? = null
)

data class CheckResult(
    val id: CheckId,
    val fails: Boolean,
    val worstValue: Double,
    val worst: ConditionCase,
    val where: CheckLocation = CheckLocation(),
    val missing: List<String> = emptyList(),
    val heldAsLogged: Set<KnockInput> = emptySet()
)

data class ConditionChecks(val cases: Int, val results: List<CheckResult>, val reference: ConditionCase)

interface ConditionChecksGateway : SimulationGateway {
    /** Null if cancelled or if neither a pull nor a static check is available. */
    fun runChecks(
        request: SimulationRunRequest,
        gears: List<Int>,
        isActive: () -> Boolean
    ): ConditionChecks?
}

internal object CheckLimits {
    const val OVERSHOOT_MBAR = 120.0
    const val I_TERM_PERCENT_OF_PULL = 35.0
    const val LEAN_LAMBDA_ERROR = 0.04
}

private fun caseOf(summary: PlantCalibrationSummary, iat: Double, baro: Double, gear: Int) =
    ConditionCase(iat, baro, gear, summary.loggedIatRangeC?.contains(iat) != true ||
        summary.loggedBaroRangeMbar?.contains(baro) != true || gear !in summary.loggedGears)

fun conditionCases(reference: SimulationConditions, gears: List<Int>, summary: PlantCalibrationSummary): List<ConditionCase> {
    val temperatures = (listOf(reference.iatC) + CalibrationDefaults.SWEEP_INTAKE_TEMPERATURES_C).distinct()
        .sortedBy { abs(it - reference.iatC) }
    val pressures = (listOf(reference.baroMbar) + CalibrationDefaults.SWEEP_AMBIENT_PRESSURES_MBAR).distinct()
        .sortedBy { abs(it - reference.baroMbar) }
    val orderedGears = gears.sortedBy { abs(it - reference.gear) }
    return temperatures.flatMap { iat ->
        pressures.flatMap { baro -> orderedGears.map { gear -> caseOf(summary, iat, baro, gear) } }
    }.sortedBy { (if (it.iatC == reference.iatC) 0 else 1) + (if (it.baroMbar == reference.baroMbar) 0 else 1) +
        (if (it.gear == reference.gear) 0 else 1) }
}

object ConditionSweep {
    fun run(
        plant: EnginePlantModel,
        candidate: EcuCalibrationSnapshot,
        gears: List<Int>,
        conditions: SimulationConditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant),
        monitor: Me7TorqueMonitorCheck? = null,
        isActive: () -> Boolean = { true }
    ): ConditionChecks? {
        if (!isActive()) return null
        val reference = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val referenceCase = caseOf(plant.summary, reference.iatC, reference.baroMbar, reference.gear)
        val results = linkedMapOf<CheckId, CheckResult>()

        fun record(result: CheckResult) {
            val previous = results[result.id]
            if (previous == null || !previous.worstValue.isFinite() || result.fails && !previous.fails ||
                result.fails == previous.fails && result.worstValue > previous.worstValue
            ) results[result.id] = result
        }

        monitor?.let {
            val result = it.staticWorst(referenceCase)
            record(result.copy(missing = it.missingInputs(hasPulls = plant.summary.wotPullCount > 0)))
        }
        if (plant.summary.wotPullCount == 0) {
            return results.takeIf { it.isNotEmpty() }?.let { ConditionChecks(0, it.values.toList(), referenceCase) }
        }

        val (base, tuned) = plant.baseCalibration.reconcilePairForComparison(candidate)
        val cases = conditionCases(reference, gears, plant.summary)
        for (case in cases) {
            if (!isActive()) return null
            val pull = ClosedLoopEngineSimulator.simulatePull(
                plant, tuned, conditions.copy(iatC = case.iatC, baroMbar = case.baroMbar, gear = case.gear), referenceBase = base
            )
            for (result in checksOf(case, tuned, pull)) record(result)
            monitor?.worstIn(case, pull)?.let(::record)
        }
        return if (isActive()) ConditionChecks(cases.size, results.values.sortedBy { it.id.ordinal }, referenceCase) else null
    }

    private fun checksOf(case: ConditionCase, calibration: EcuCalibrationSnapshot, pull: PullSimulationResult): List<CheckResult> {
        val metrics = pull.metrics
        val steps = pull.steps
        fun check(id: CheckId, value: Double, fails: Boolean, rpm: Double? = null, endRpm: Double? = null) =
            CheckResult(id, fails, value, case, CheckLocation(rpm, endRpm))

        return buildList {
            add(check(CheckId.OVERSHOOT, metrics.maxOvershootMbar, metrics.maxOvershootMbar > CheckLimits.OVERSHOOT_MBAR))
            if (steps.any { calibration.kfdlulsAt(it.rpm, it.plsolMbar) != null }) {
                val cut = metrics.overboostCutRpm
                add(check(CheckId.OVERBOOST_CUT, metrics.maxOvershootMbar, cut != null, cut))
            }
            val closes = metrics.throttleClosesRpm
            add(check(CheckId.THROTTLE, closes?.let { it.second - it.first } ?: 0.0, closes != null, closes?.first, closes?.second))
            if (calibration.kfldimx != null) {
                add(check(CheckId.I_TERM, metrics.windupPctOfPull, metrics.windupPctOfPull > CheckLimits.I_TERM_PERCENT_OF_PULL))
            }
            val capped = steps.firstOrNull { it.torqueCapped }
            add(check(CheckId.TORQUE_CAP, metrics.torqueCappedSteps.toDouble(), capped != null, capped?.rpm))
            add(check(CheckId.LEAN, metrics.worstLeanLambdaError, metrics.worstLeanLambdaError > CheckLimits.LEAN_LAMBDA_ERROR))
            metrics.peakInjectorDutyPct?.let { add(check(CheckId.INJECTOR_DUTY, it, it >= 100.0)) }
            steps.asSequence().map { it.mafVoltage }.filter { it.isFinite() }.maxOrNull()?.let {
                add(check(CheckId.MAF_VOLTAGE, it, metrics.mafAtCeiling))
            }
            val risky = steps.filter { it.knockRisk == KnockRiskLevel.HIGH }.maxByOrNull { it.expectedKnockRetardDeg }
            val knock = risky ?: steps.maxByOrNull { it.expectedKnockRetardDeg }
            if (knock != null) {
                add(check(CheckId.KNOCK, knock.expectedKnockRetardDeg, risky != null, knock.rpm).copy(heldAsLogged = pull.knockHeldAsLogged))
            }
        }
    }
}
