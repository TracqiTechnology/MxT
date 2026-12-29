package domain.model.simulator.replay

import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.coverage.SimulatorInput.*
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.PlantBacktestValidator.HeldOutPull

/** A figure one half of the simulator is scored by. [key] names the signal and its unit. */
interface ReplaySignal {
    val key: String
    val title: String
    val unit: String
    val decimals: Int
}

// What EcuReplay.run reads for each signal, over all families: a family that does not list an input cannot default it.
private val LOAD_CEILING = setOf(
    LDRXN, KFTARX, LDRXNZK, KFTARXZK, KFMIRL, KFMIOP, KLMDMXNMOT, KFMDRLMXNMOT, KFRLXTSRN
)
private val PRESSURE_REQUEST = LOAD_CEILING + setOf(
    KFURL, KFPRG, KFPBRK, KFFWTBR, FWFTBRTA, KFVPDKSD, KFLDHBN, KFVNTUXS, KFVVTVATU, PVDSRXABS, DS1_BOOST_TARGET,
    CAM_ANGLE, FUPSRLS, PBRINTS
)
private val BOOST_DUTY = PRESSURE_REQUEST + setOf(
    KFLDRL, KFLDIMX, LDIATA, KFLDIOPU, LDDIMXN, LDDIMNN, TVLDMX, LIMIT_ADAPTATION, UMDYLDR,
    KFLDRQ0, KFLDRQ1, KFLDRQ2, LDRQ0S, LDRQ1ST, OVERSHOOT_I_FLOOR, KFLDIWL, KFLDIBS, CWLDIMX,
    COOLANT_TEMPERATURE, BATTERY_VOLTAGE
)
private val SPARK_PATH = setOf(KFZW, KFZW2, KFZWWLNM, KFZWWLRL, FZWWLRLN, CAM_FACTOR)
private val TARGET_LAMBDA = setOf(LAMFA, KFLBTS, TABGBTS, EXHAUST_TEMPERATURE)
private val PORT_TIME = TARGET_LAMBDA + setOf(KRKTE, KRKTE_PFI, TVUB, FKKVS, PFI_SPLIT)

/** What the ECU half is scored on: its own functions, fed what the car's sensors read. */
enum class EcuSignal(
    override val key: String,
    override val title: String,
    override val unit: String,
    override val decimals: Int,
    /** What this signal's own replay reads. A default of anything else is not behind its score. */
    val inputs: Set<SimulatorInput>
) : ReplaySignal {
    REQUESTED_LOAD("requestedLoad_pct", "load request", "%", 1, LOAD_CEILING),
    MANIFOLD_REQUEST("manifoldRequest_mbar", "manifold request", "mbar", 0, PRESSURE_REQUEST),
    BOOST_REQUEST("boostRequest_mbar", "boost request", "mbar", 0, PRESSURE_REQUEST),
    WASTEGATE_DUTY("wastegateDuty_pts", "duty", "pts", 1, BOOST_DUTY),
    SPARK("spark_deg", "spark", "°", 1, SPARK_PATH),
    LAMBDA_TARGET("lambdaTarget_lambda", "λ target", "λ", 3, TARGET_LAMBDA),
    PORT_INJECTION("portInjection_ms", "port time", "ms", 2, PORT_TIME)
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
    val engine: Map<String, Double> = emptyMap(),
    val ecuSignalsUsingDefaults: Set<EcuSignal> = emptySet()
) {
    companion object {
        fun of(pulls: List<HeldOutPull>, closedLoop: HeldOutAccuracy?): ReplayReport {
            val scoredWithDefaults = EcuSignal.entries.filterTo(mutableSetOf()) { signal ->
                pulls.any { pull ->
                    signal.inputs.any { it in pull.ecuDefaultedInputs } && pull.ecuErrors[signal.key]?.isFinite() == true
                }
            }
            return ReplayReport(closedLoop, median(pulls.map { it.ecuErrors }), median(pulls.map { it.engineErrors }), scoredWithDefaults)
        }

        /** The median pull of each signal, over the pulls that have it. */
        fun median(pulls: List<Map<String, Double>>): Map<String, Double> =
            pulls.flatMap { it.entries }.filter { it.value.isFinite() }.groupBy({ it.key }, { it.value }).mapValues { (_, errors) ->
                val sorted = errors.sorted()
                (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            }
    }
}
