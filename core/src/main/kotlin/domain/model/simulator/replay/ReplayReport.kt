package domain.model.simulator.replay

import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.PlantBacktestValidator.HeldOutPull

/** A figure one half of the simulator is scored by. [key] names the signal and its unit. */
interface ReplaySignal {
    val key: String
    val title: String
    val unit: String
    val decimals: Int
}

/** What the ECU half is scored on: its own functions, fed what the car's sensors read. */
enum class EcuSignal(override val key: String, override val title: String, override val unit: String, override val decimals: Int) : ReplaySignal {
    REQUESTED_LOAD("requestedLoad_pct", "load request", "%", 1),
    MANIFOLD_REQUEST("manifoldRequest_mbar", "manifold request", "mbar", 0),
    BOOST_REQUEST("boostRequest_mbar", "boost request", "mbar", 0),
    WASTEGATE_DUTY("wastegateDuty_pts", "duty", "pts", 1),
    SPARK("spark_deg", "spark", "°", 1),
    LAMBDA_TARGET("lambdaTarget_lambda", "λ target", "λ", 3),
    PORT_INJECTION("portInjection_ms", "port time", "ms", 2)
}

/** What the engine half is scored on: the engine model, fed what the ECU commanded. */
enum class EngineSignal(override val key: String, override val title: String, override val unit: String, override val decimals: Int) : ReplaySignal {
    BOOST("boost_mbar", "boost", "mbar", 0),
    LOAD("load_pct", "load", "%", 1),
    AIRFLOW("airflow_gs", "airflow", "g/s", 1),
    LAMBDA("lambda_lambda", "λ", "λ", 3),
    KNOCK_RETARD("knockRetard_deg", "retard", "°", 1),
    MAF_VOLTAGE("mafVoltage_V", "MAF", "V", 2)
}

/**
 * The three figures of the check against logs the simulator has not seen: the two halves run together ([closedLoop]) and
 * each on its own, by [ReplaySignal.key]. A signal the logs or the BIN cannot score has no entry.
 */
data class ReplayReport(
    val closedLoop: HeldOutAccuracy?,
    val ecu: Map<String, Double> = emptyMap(),
    val engine: Map<String, Double> = emptyMap()
) {
    companion object {
        fun of(pulls: List<HeldOutPull>, closedLoop: HeldOutAccuracy?) =
            ReplayReport(closedLoop, median(pulls.map { it.ecuErrors }), median(pulls.map { it.engineErrors }))

        /** The median pull of each signal, over the pulls that have it. */
        fun median(pulls: List<Map<String, Double>>): Map<String, Double> =
            pulls.flatMap { it.entries }.filter { it.value.isFinite() }.groupBy({ it.key }, { it.value }).mapValues { (_, errors) ->
                val sorted = errors.sorted()
                (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            }
    }
}
