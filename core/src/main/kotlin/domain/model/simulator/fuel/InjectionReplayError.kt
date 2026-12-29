package domain.model.simulator.fuel

import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PullSimulationResult
import kotlin.math.abs

/** How far a replayed pull's fuel figures are from the log: the median over the rows that have both. */
data class InjectionReplayError(val injectionTimeMs: Double?, val mafVoltage: Double?) {
    companion object {
        /** [run] is [pull] replayed over its own logged engine speed, one step per row. */
        fun of(pull: LoggedWotPull, run: PullSimulationResult): InjectionReplayError {
            fun median(misses: List<Double>): Double? = misses.filter { it.isFinite() }.sorted().takeIf { it.isNotEmpty() }
                ?.let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2.0 }
            val rows = pull.samples.zip(run.steps)
            return InjectionReplayError(
                median(rows.map { (logged, step) -> abs(step.injectionTimeMs - logged.injectionTimeMs) }),
                median(rows.map { (logged, step) -> abs(step.mafVoltage - logged.mafVoltage) })
            )
        }
    }
}
