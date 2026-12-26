package domain.model.simulator.plant

import domain.model.optimizer.OptimizerDiagnostics
import domain.model.simulator.Me7Simulator.ErrorSource

/** One measure on the revision the draft came from and on the draft, both simulated on the same plant. */
data class Predicted(val current: Double, val draft: Double)

/**
 * What the draft changes in the simulated pull, in the optimizer's own measures: the mean load deficit and pressure
 * error, the share of the pull each chain link passes and how much of the error is gone.
 *
 * A car with an adaptive VE model has no fixed VE map to be judged by, so it gets no load deficit and no airflow link.
 */
data class DraftPrediction(
    /** Target load minus rl_w, in percent load. */
    val loadDeficit: Predicted?,
    /** pssol minus pvdks, in mbar. */
    val pressureError: Predicted,
    /** Percent of the pull each link is not the first to fail: LDRXN → rlsol. */
    val torqueOk: Predicted,
    /** pssol → pvdks. */
    val boostOk: Predicted,
    /** pvdks → rl_w. */
    val airflowOk: Predicted?,
    val improvementPercent: Double
) {
    companion object {
        fun of(current: List<SimulatedStep>, draft: List<SimulatedStep>, adaptiveVe: Boolean): DraftPrediction? {
            if (current.isEmpty() || draft.isEmpty()) return null
            fun both(measure: (List<SimulatedStep>) -> Double) = Predicted(measure(current), measure(draft))
            fun passing(link: ErrorSource) = both { steps -> 100.0 * steps.count { it.dominantError != link } / steps.size }
            val load = both { steps -> steps.map { it.targetLoadUncappedPct - it.rlEcuPct }.average() }
            val pressure = both { steps -> steps.map { it.pssolMbar - it.pvdksMbar }.average() }
            return DraftPrediction(
                loadDeficit = load.takeUnless { adaptiveVe },
                pressureError = pressure,
                torqueOk = passing(ErrorSource.TORQUE_CAPPED),
                boostOk = passing(ErrorSource.BOOST_SHORTFALL),
                airflowOk = if (adaptiveVe) null else passing(ErrorSource.VE_MISMATCH),
                improvementPercent = OptimizerDiagnostics.convergenceImprovement(
                    if (adaptiveVe) 0.0 else load.current, pressure.current,
                    if (adaptiveVe) 0.0 else load.draft, pressure.draft
                )
            )
        }
    }
}
