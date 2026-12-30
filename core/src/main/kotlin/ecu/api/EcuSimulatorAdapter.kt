package ecu.api

import domain.model.logplotter.VehicleDynoProfile
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulationConditions

/**
 * Encapsulates ECU-family-specific closed-loop simulator behavior (torque/load ceilings,
 * pressure conversion, ECU load estimation, fuel scaling factor weighting, and drivetrain geometry).
 */
interface EcuSimulatorAdapter {

    /** Target relative load (`rlsol`, %), pre-cap target, and whether the torque structure capped it. */
    data class TargetLoadResult(
        val rlsol: Double,
        val uncappedTarget: Double,
        val torqueCapped: Boolean
    )

    /** ECU measured relative load (`rl_w`, %) and MAF scaling ratio for timing lookup. */
    data class MeasuredLoadResult(
        val rlEcu: Double,
        val mlhfmRatio: Double = 1.0,
        /** The load (%) the ECU meters fuel for: [rlEcu] where it measures load from pressure. */
        val meteredLoadPct: Double = rlEcu
    )

    /** Target pre-throttle (`plsol`) and manifold (`pssol`) absolute pressures (hPa). */
    data class TargetPressureResult(
        val plsol: Double,
        val pssol: Double,
        val ecuKfurl: Double
    )

    /** What the ECU reads at one logged moment, for running its setpoint path with no engine model. */
    data class SensorInputs(
        val rpm: Double,
        val baroMbar: Double,
        val iatC: Double,
        val coolantC: Double,
        /** Logged pressure before the throttle (hPa abs); NaN where it is not logged. */
        val pressureMbar: Double,
        val camAngleDeg: Double? = null,
        val knockFallback: Boolean = false,
        /** MED17's live fupsrls_w and pbrints_w. */
        val fupsrls: Double? = null,
        val pbrintsMbar: Double? = null,
        val gear: Int = 3
    )

    /** What the ECU asks for: load, and the pressures after and before the throttle (hPa abs). */
    data class Setpoints(val requestedLoadPct: Double, val manifoldMbar: Double, val boostMbar: Double)

    /** Inputs for a single operating-point static 4-link chain evaluation (`mxt_simulate(mode="static")`). */
    data class StaticPointRequest(
        val rpm: Double,
        val requestedLoadPct: Double,
        val baroMbar: Double = 1013.0,
        val iatC: Double = 25.0,
        val gear: Int = 3,
        val fupsrls: Double = 0.1037,
        val pbrintsMbar: Double = 0.0,
        val useNativeModel: Boolean = true,
        val snapshot: EcuCalibrationSnapshot,
        val me7Calibration: Me7Simulator.CalibrationSet,
        val physics: EcuPhysicsModel
    )

    /** Outputs of a single operating-point static 4-link chain evaluation. */
    data class StaticPointResult(
        val ldrxnTarget: Double,
        val torqueLimited: Boolean,
        val simulatedPssol: Double,
        val simulatedPlsol: Double,
        val predictedWgdc: Double,
        val simulatedRlFromPressure: Double,
        val kfpbrkCorrectionFactor: Double,
        val dominantError: Me7Simulator.ErrorSource
    )

    /** True when closed-loop engine simulation is supported for this ECU family. */
    val supported: Boolean

    /** True when WOT runs closed-loop wideband lambda control by default (MED17; ME7.5 wideband). */
    val wotWidebandClosedLoop: Boolean

    /** Maximum WGDC ceiling (%) permitted by the ECU boost controller (100% MED17, 95% ME7/MED9). */
    val maxWgdcPct: Double

    /** True when the ECU closes its throttle to hold the manifold at the request once boost runs over it (ME7 BGPSSOL, KFVPDKSD/E). */
    val throttleHoldsRequest: Boolean get() = false

    /** Plate opening (%) while the ECU holds manifold pressure. NaN where it cannot be calculated. */
    fun closingThrottlePct(
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        requestedLoadPct: Double,
        requestedManifoldMbar: Double,
        preThrottleMbar: Double,
        iatC: Double,
    ): Double = Double.NaN

    /** True when a diagnosed overboost fault applies the BIN's lower load ceiling. */
    val overboostLimitsLoad: Boolean get() = false

    /** Primary bundled `.mxtprofile.json` resource path for headless snapshot loading. */
    val defaultProfileResourcePath: String

    /** Default virtual dyno preset for the Log Plotter when no custom profile is set. */
    val defaultLogPlotterPreset: VehicleDynoProfile

    /** Default effective scalar KRKTE/KRKATE used for scaling ratios. */
    fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double?

    /** Default drivetrain gear ratios (`[default, 1st, 2nd, ..., top]`) when car profile omits them. */
    fun defaultGearRatios(): DoubleArray

    /**
     * Link 1: Compute ECU target relative cylinder charge (`rlsol`, %) at [rpm] from this ECU
     * family's torque/load ceiling maps (`LDRXN`/`KFTARX`/`KFMIOP`/`KFMIRL` on ME7;
     * `KLMDMXNMOT`/`KFMDRLMXNMOT`/`KFRLXTSRN`/`KFLMIRL` on MED17).
     */
    fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): TargetLoadResult

    /**
     * Link 2: Convert target load (`rlsol`, %) to pre-throttle (`plsol`) and manifold (`pssol`)
     * setpoint pressures (hPa abs), applying platform-authentic pressure-ratio ceilings.
     */
    fun computeTargetPressures(
        rpm: Double,
        rlsol: Double,
        pvdksIn: Double,
        baroMbar: Double,
        iatC: Double,
        cltC: Double,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): TargetPressureResult

    /**
     * Links 1 and 2 from logged sensors alone. Null where the BIN holds no load target: nothing is taken from the engine
     * model in its place.
     */
    fun setpointsFromSensors(
        inputs: SensorInputs,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet
    ): Setpoints? = null

    /** The BIN's lambda target stands by itself; otherwise it is the earlier revision's logged target plus the BIN's change. */
    val lambdaTargetFromBin: Boolean get() = false

    /**
     * Link 4: Compute the ECU's measured relative load (`rl_w`, %) at an operating point.
     */
    fun computeEcuMeasuredLoad(
        actualPressureMbar: Double,
        rpm: Double,
        baroMbar: Double,
        iatC: Double,
        cltC: Double,
        trueLoadPct: Double,
        ecuKfurl: Double,
        airflowKgH: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        plant: EnginePlantModel
    ): MeasuredLoadResult

    /** Link 3: compute closed-loop boost PID step (`ldptv`, `deltaLditv`, `ldrdtv`) for this ECU family. */
    fun computeClosedLoopPidStep(
        pidMode: PidSimulator.PidMode,
        timeSec: Double,
        dtSec: Double,
        rpm: Double,
        lde: Double,
        prevLde: Double,
        dynamicThreshold: Double,
        calibration: EcuCalibrationSnapshot,
        physics: EcuPhysicsModel
    ): EcuPhysicsModel.PidStepResult

    /** Evaluate a single static operating point (`mxt_simulate(mode="static")`) using platform-native chain math. */
    fun simulateStaticPoint(request: StaticPointRequest): StaticPointResult {
        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = request.baroMbar,
            intakeTempC = request.iatC,
            coolantTempC = 96.0,
            kfurl = request.me7Calibration.kfurlAt(request.rpm),
            fupsrls = request.fupsrls,
            pbrintsMbar = request.pbrintsMbar,
            useNativeMed17Model = false
        )
        val estPressure = request.physics.loadToPressure(request.requestedLoadPct, params)
            .coerceAtLeast(request.baroMbar)
        val entry = OptimizerCalculator.WotLogEntry(
            rpm = request.rpm,
            requestedLoad = request.requestedLoadPct,
            actualLoad = request.requestedLoadPct,
            requestedMap = estPressure,
            actualMap = estPressure,
            barometricPressure = request.baroMbar,
            wgdc = 50.0,
            throttleAngle = 100.0,
            intakeAirTemp = request.iatC
        )
        val res = Me7Simulator.simulateEntry(entry, request.me7Calibration)
        return StaticPointResult(
            ldrxnTarget = res.ldrxnTarget,
            torqueLimited = res.torqueLimited,
            simulatedPssol = res.simulatedPssol,
            simulatedPlsol = res.simulatedPlsol,
            predictedWgdc = res.predictedWgdc,
            simulatedRlFromPressure = res.simulatedRlFromPressure,
            kfpbrkCorrectionFactor = res.kfpbrkCorrectionFactor,
            dominantError = res.dominantError
        )
    }

    /** Platform-authentic bottleneck label naming this ECU family's torque/VE/boost maps. */
    fun formatBottleneck(source: Me7Simulator.ErrorSource): String = when (source) {
        Me7Simulator.ErrorSource.TORQUE_CAPPED -> "Torque capped (KFMIOP/KFMIRL)"
        Me7Simulator.ErrorSource.PSSOL_WRONG -> "VE forward error (PLSOL)"
        Me7Simulator.ErrorSource.BOOST_SHORTFALL -> "Boost shortfall (KFLDRL/KFLDIMX)"
        Me7Simulator.ErrorSource.VE_MISMATCH -> "VE mismatch (KFPBRK)"
        Me7Simulator.ErrorSource.ON_TARGET -> "On target"
    }

    /** Platform-authentic torque-structure cap highlight text. */
    fun formatTorqueCapHighlight(torqueCappedSteps: Int): String =
        "Torque structure cap detected: KFMIOP/KFMIRL caps requested load below target on $torqueCappedSteps steps."

    /** Platform-specific calibration warnings during plant fitting (e.g. DS1 switch vs logged ethanol mismatch). */
    fun checkCalibrationWarnings(
        base: EcuCalibrationSnapshot,
        refEthanolPct: Double?
    ): List<String> = emptyList()

    /**
     * Nominal base-BIN peak load ceiling (%) at [rpm], [refIatC], and [gear], used during plant
     * fitting to flag obvious Base BIN <-> Log mismatches (e.g. stock BIN paired with Stage 3 logs).
     */
    fun baseLoadCeilingPct(
        calibration: EcuCalibrationSnapshot,
        rpm: Double = 5000.0,
        refIatC: Double = 25.0,
        gear: Int = 3
    ): Double? = calibration.ldrxnAt(rpm)

    /** Additional platform-specific highlights comparing [base] vs [candidate] (e.g. MED17 MDNORM consistency). */
    fun buildPlatformHighlights(
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        baseResult: PullSimulationResult,
        candidateResult: PullSimulationResult
    ): List<String> = emptyList()
}
