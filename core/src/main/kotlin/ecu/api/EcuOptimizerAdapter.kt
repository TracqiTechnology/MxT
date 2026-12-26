package ecu.api

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.optimizer.LogSummary
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.model.simulator.plant.EcuCalibrationSnapshot

/**
 * Encapsulates ECU-family-specific Optimizer behavior: signal chain structure, tab set,
 * and dispatching into the right optimization pipeline without `if (isMed17)` in UI/CLI/Agent.
 */
interface EcuOptimizerAdapter {

    /** Inputs needed to run one Optimizer analysis pass across any supported ECU family. */
    data class AnalysisRequest(
        val values: Map<Me7LogFileContract.Header, List<Double>>,
        val rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>? = null,
        val kfldrlMap: Map3d? = null,
        val kfldimxMap: Map3d? = null,
        val kfpbrkMap: Map3d? = null,
        val kfmiopMap: Map3d? = null,
        val kfmiopDefinition: TableDefinition? = null,
        val kfmirlMap: Map3d? = null,
        val kfmirlDefinition: TableDefinition? = null,
        val kfldrq0Map: Map3d? = null,
        val kfldrq1Map: Map3d? = null,
        val kfldrq2Map: Map3d? = null,
        val ldrq0dy: Double = 1.0,
        val kfurl: Double = 0.106,
        val kfurlMap: Map3d? = null,
        val fupsrlsValues: List<Double>? = null,
        val ldrxnTarget: Double = 191.0,
        val toleranceMbar: Double = 30.0,
        val minThrottleAngle: Double = 80.0,
        val kfldimxOverheadPercent: Double = 8.0,
        val logSummaries: List<LogSummary> = emptyList(),
        val kfmiopMaxEncodable: Double? = null,
        val kfldrq0MaxEncodable: Double? = null,
        val kfldrq1MaxEncodable: Double? = null,
        val kfldrq2MaxEncodable: Double? = null,
        val invertThroughKfldrl: Boolean = false,
        val boostControlMode: OptimizerCalculator.BoostControlMode = OptimizerCalculator.BoostControlMode.AUTO,
        val directInjectorFlowCcMin: Double? = null,
        val allTables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        /**
         * What Boost Control reads for KFLDRL and KFLDIMX. Its mode, tolerance, overhead, throttle and inversion
         * are taken from this request. Without it the proposal reads [values] and the maps above.
         */
        val boost: BoostControlProposal.Inputs? = null,
        /** Why Boost Control's log parse cannot read these logs. */
        val boostUnreadable: String? = null,
        /**
         * Whether the proposal reads [values] where Boost Control cannot read the logs, and says so: the headless
         * commands do. The app does not, as its Boost Control page would propose nothing either.
         */
        val boostFallbackToOwnRows: Boolean = true,
        val kfldimxFromSteadyDuty: Boolean = false,
        /**
         * Reads each row's target load (%) from the file, null where the file names none for it; [ldrxnTarget] then
         * stands for no row. Without it every row's target is [ldrxnTarget].
         */
        val targetAt: ((OptimizerCalculator.WotLogEntry) -> OptimizerCalculator.FileTarget)? = null
    )

    /** True when the Optimizer supports this ECU family. */
    val supported: Boolean

    /** True when this ECU family has a calibratable static VE (`KFPBRK`) tab. */
    val hasStaticVeTab: Boolean

    /** Signal-chain links evaluated for this ECU family. */
    val checkedLinks: List<SignalChain.LinkId>

    /**
     * The map that allows a row at this point less load than its torque limit does, so that a row below its target
     * there is not held back by torque; null where torque holds it back, or the family has one limit.
     */
    fun limitBelowTorque(calibration: EcuCalibrationSnapshot, rpm: Double, iatC: Double, gear: Int): String? = null

    /** Run the platform-appropriate Optimizer analysis pass. */
    fun analyze(request: AnalysisRequest): OptimizerCalculator.OptimizerResult?
}
