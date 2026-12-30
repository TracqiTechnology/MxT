package domain.model.simulator.plant

import domain.model.simulator.checks.CheckLimits
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.CoverageEntry
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.LoggedInputs
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorCoverage
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.replay.SimulatedLog
import domain.model.simulator.replay.SimulatedLogs
import domain.model.simulator.fuel.InjectionReplayError
import domain.model.simulator.fuel.Injection
import domain.model.simulator.fuel.MafSensor
import domain.model.simulator.fuel.PortInjection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** User-configurable "What-If" operating conditions for a simulated pull. */
data class SimulationConditions(
    val startRpm: Double = 2500.0,
    val endRpm: Double = 6500.0,
    val baroMbar: Double = 1013.0,
    /** The intake temperature at the start of the pull; it rises from there as the car's pulls did. */
    val iatC: Double = 25.0,
    val coolantC: Double = 90.0,
    val gear: Int = 3,
    /** The plant's time step. The boost controller runs at its family's own cycle, whatever this is. */
    val dtSec: Double = 0.02,
    /** Optional What-If physical injector swap ratio (`newPhysicalCc / basePhysicalCc`, e.g. 750/550 = 1.364). */
    val hardwareInjectorFlowRatio: Double = 1.0,
    /** Optional What-If max target load override (%, overrides LDRXN/baseline load ceiling when non-null). */
    val targetLoadOverridePct: Double? = null,
    /** Optional initial manifold pressure (mbar) at start of pull; null uses pre-spool default. */
    val initialPressureMbar: Double? = null,
    /** Optional What-If ethanol content override (0..100%) for flex-fuel stoichiometry simulation. */
    val ethanolPctOverride: Double? = null
)

enum class OutsideLogs { TURBO, AIRFLOW, FUELING, KNOCK }

/** One plant time-step of a closed-loop simulated WOT pull. */
data class SimulatedStep(
    val timeSec: Double,
    val rpm: Double,
    // Link 1: torque & load target
    val targetLoadUncappedPct: Double,
    val rlsolPct: Double,
    val torqueCapped: Boolean,
    // Link 2: VE forward (rlsol -> pssol -> plsol)
    val pssolMbar: Double,
    val plsolMbar: Double,
    // Link 3: closed-loop boost PID <-> turbo plant
    val pvdksMbar: Double,
    val relativeBoostMbar: Double,
    val ldeMbar: Double,
    val wgdcPct: Double,
    val lditvPct: Double,
    val kfldimxLimitPct: Double,
    val pidMode: PidSimulator.PidMode,
    // Link 4: physical engine airflow vs ECU measured load
    val rlTruePct: Double,
    val rlEcuPct: Double,
    val airflowKgH: Double,
    // Link 5: fueling & lambda
    val targetLambda: Double,
    val predictedLambda: Double,
    val predictedStftPct: Double,
    // Link 6: ignition, knock risk, virtual dyno
    /** The angle the ECU asks for before knock retard (°BTDC). */
    val timingDeg: Double,
    val timingDeltaDeg: Double,
    val optimalTimingDeg: Double,
    val knockRisk: KnockRiskLevel,
    val torqueNm: Double,
    val powerHp: Double,
    val dominantError: Me7Simulator.ErrorSource,
    /** Boost is so far over the request that the ECU holds the manifold at it with the throttle. */
    val throttleCloses: Boolean = false,
    /** Boost has been over the request by more than KFDLULS for TULV1: the overboost cut would act. */
    val overboostCut: Boolean = false,
    /** The knock retard the car's pulls lead to expect at [timingDeg], which torque is short of; 0 where too few went near. */
    val expectedKnockRetardDeg: Double = 0.0,
    /** The port injector's effective time (ms) before FKKVS and dead time; NaN where not modelled. */
    val effectiveInjectionMs: Double = Double.NaN,
    /** The port injector's drive time (ms) and its share of the cycle (%); NaN where not modelled. */
    val injectionTimeMs: Double = Double.NaN,
    val injectorDutyPct: Double = Double.NaN,
    /** The MAF sensor's voltage; NaN without MLHFM. */
    val mafVoltage: Double = Double.NaN,
    /** The air is at or past the top of MLHFM. */
    val mafAtCeiling: Boolean = false,
    /** The intake temperature (°C) at this step. */
    val iatC: Double = 25.0,
    val outsideLogs: Set<OutsideLogs> = emptySet(),
    /** The boost controller's P and D parts (%); NaN where the ECU does not drive the wastegate. */
    val ldptvPct: Double = Double.NaN,
    val ldrdtvPct: Double = Double.NaN,
    /** The throttle plate: 100 while it is open, NaN while it holds boost back, as its angle then is not worked out. */
    val throttlePct: Double = 100.0,
    /** The intake cam angle the logs show at this speed (°KW). */
    val camAngleDeg: Double = Double.NaN,
    val exhaustTempC: Double = Double.NaN,
    /** Fuel the engine burns (g/s), from its air and the lambda it runs at. */
    val fuelFlowGs: Double = Double.NaN,
    /** False where no lambda controller acts, so that a log shows a trim of 1 and the wideband shows the whole error. */
    val trimApplied: Boolean = true,
    /** Inputs that differ from the logs without being accounted for in [expectedKnockRetardDeg]. */
    val knockHeldAsLogged: Set<KnockInput> = emptySet()
) {
    val actualTimingDeg: Double get() = timingDeg - expectedKnockRetardDeg
}

/** High-level KPI metrics summarizing a simulated pull. */
data class PullMetrics(
    val peakBoostMbar: Double,
    val peakBoostPsi: Double,
    val peakLoadPct: Double,
    val peakTorqueNm: Double,
    val peakTorqueRpm: Double,
    val peakPowerHp: Double,
    val peakPowerRpm: Double,
    val pullTimeSec: Double,           // Time spent from 3000 (or startRpm) to 6500 (or endRpm)
    val maxOvershootMbar: Double,
    val meanAbsBoostErrorMbar: Double,
    val oscillationCount: Int,
    val windupPctOfPull: Double,
    val meanStftPct: Double,
    val maxAbsStftPct: Double,
    val worstLeanLambdaError: Double,  // max(predictedLambda - targetLambda)
    val highKnockRiskSteps: Int,
    val moderateKnockRiskSteps: Int,
    val torqueCappedSteps: Int,
    val dominantBottleneck: Me7Simulator.ErrorSource,
    /** Engine speeds, lowest and highest, between which the throttle closes on boost over the request; null when it never does. */
    val throttleClosesRpm: Pair<Double, Double>? = null,
    /** Engine speed at which the overboost cut would first act; null when it never does or the BIN's KFDLULS is not read. */
    val overboostCutRpm: Double? = null,
    /** The highest injector duty (%) of the pull, over 100 where the injectors run out; null where not modelled. */
    val peakInjectorDutyPct: Double? = null,
    /** The air reached the top of MLHFM. */
    val mafAtCeiling: Boolean = false
)

/** Complete output of a closed-loop WOT pull simulation for a single BIN. */
data class PullSimulationResult(
    val calibrationLabel: String,
    val conditions: SimulationConditions,
    val steps: List<SimulatedStep>,
    val metrics: PullMetrics,
    val knockAudit: List<KnockRiskAssessment> = emptyList(),
    /** How far a replay of a logged pull is from its logged injection time and MAF voltage; null for a what-if run. */
    val injectionError: InjectionReplayError? = null
) {
    /** Inputs held at their logged values in expected knock on any step of this pull. */
    val knockHeldAsLogged: Set<KnockInput>
        get() = steps.flatMapTo(linkedSetOf()) { it.knockHeldAsLogged }

    /**
     * This pull as an ME7 log, so it can be fed back into MxT's Closed Loop, Open Loop, LDRPID and Optimizer pipelines
     * and opened in the Plotter. [headers] are the column names set in Setup → Log Headers.
     */
    fun toMe7LogMap(headers: Map<Me7LogFileContract.Header, String> = emptyMap()): SimulatedLog<Me7LogFileContract.Header> =
        SimulatedLogs.me7(this, headers)

    /** The same as a MED17 log. */
    fun toMed17LogMap(headers: Map<Med17LogFileContract.Header, String> = emptyMap()): SimulatedLog<Med17LogFileContract.Header> =
        SimulatedLogs.med17(this, headers)
}

/** Side-by-side comparison of Base vs Candidate/Draft BIN simulated on the same physical engine plant. */
data class BinComparisonResult(
    val plant: EnginePlantModel,
    val baseResult: PullSimulationResult,
    val candidateResult: PullSimulationResult,
    val mapChanges: List<MapChangeSummary>,
    val knockAudit: List<KnockRiskAssessment>,
    val highlights: List<String>,
    /** False when the pull ran in another gear or DS1 map slot than the logs give: a what-if. */
    val asLogged: Boolean = true,
    /** What each BIN's simulated ECU read, defaulted and left out. */
    val baseCoverage: SimulatorCoverage = SimulatorCoverage(),
    val candidateCoverage: SimulatorCoverage = SimulatorCoverage(),
    val mapSwitchAvailable: Boolean = false
)

/**
 * Closed-loop ECU + physical engine plant simulator for ME7 and MED17.
 *
 * Drives the identified [EnginePlantModel] in true closed loop: the candidate BIN's
 * torque structure (`LDRXN`/`KFMIOP`/`KFMIRL`), forward VE model (`PLSOL`/`KFURL`/`KFPRG`/`KFPBRK`),
 * dual-mode boost PID (`KFLDRL`/`KFLDIMX`/`KFLDRQ0-2`), fueling (`MLHFM`/`KRKTE`/`RKW`), and
 * ignition (`KFZW`/`KFZWOP`) interact dynamically with the physical turbo, engine airflow,
 * fueling, and drivetrain inertia models. The boost controller runs at the family's own cycle time.
 */
object ClosedLoopEngineSimulator {

    private const val MBAR_TO_PSI = 0.0145038
    private const val MAX_SIM_TIME_SEC = 20.0
    /** Fewer steps than this (0.1 s) are the boost peak at the end of spool, not a cut. */
    private const val THROTTLE_CLOSES_MIN_STEPS = 5

    /**
     * Simulates BOTH [base] and [candidate] BINs on the same calibrated [plant] under identical
     * [conditions] and produces a full comparison with map diffs, knock audit, and takeaways.
     */
    fun compareBins(
        plant: EnginePlantModel,
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        conditions: SimulationConditions = defaultConditionsFor(plant),
        feedForward: Boolean = false
    ): BinComparisonResult {
        val (effBase, effCand) = base.reconcilePairForComparison(candidate)
        val baseRes = simulatePull(plant, effBase, conditions, referenceBase = effBase)
        val candRes = simulatePull(plant, effCand, conditions, referenceBase = effBase)
        val changes = effBase.diffAgainst(effCand)
        val knockAudit = candRes.knockAudit
        val highlights = buildHighlights(baseRes, candRes, effBase, effCand, changes, knockAudit, feedForward)
        return BinComparisonResult(
            plant = plant,
            baseResult = baseRes,
            candidateResult = candRes,
            mapChanges = changes,
            knockAudit = knockAudit,
            highlights = highlights,
            baseCoverage = coverageOf(plant, effBase),
            candidateCoverage = coverageOf(plant, effCand)
        )
    }

    private fun coverageOf(plant: EnginePlantModel, calibration: EcuCalibrationSnapshot): SimulatorCoverage =
        simulatedEcu(calibration).coverage(
            calibration,
            LoggedInputs(
                camAngle = plant.airflow.camAngleByRpm != null,
                camFactor = plant.airflow.camFactorByRpm != null,
                knockFallback = plant.airflow.appliesKnockFallback,
                exhaustTemperature = plant.fueling.exhaustTempGrid != null,
                fupsrls = plant.airflow.med17FupsrlsByRpm != null,
                pbrints = plant.airflow.med17PbrintsByRpm != null,
                coolant = plant.airflow.coolantLogged
            )
        ) + estimatedOfTheEngine(plant)

    /** What the engine half stands in for where the logs could not give it. */
    private fun estimatedOfTheEngine(plant: EnginePlantModel): List<CoverageEntry> = listOfNotNull(
        SimulatorInput.INTAKE_TEMPERATURE_RISE.takeIf { plant.intakeRise == null },
        SimulatorInput.WASTEGATE_CURVE.takeIf { plant.turbo.wastegate.isEmpty() }
    ).map { CoverageEntry(it.boschName, CoverageSource.NotModelled(it.absentNote), it.figures) }

    private fun simulatedEcu(calibration: EcuCalibrationSnapshot): SimulatedEcu =
        ecu.registry.EcuModules.forPlatform(calibration.platform).simulator as SimulatedEcu

    /** Sensible pull defaults derived from the car's calibrated plant summary. */
    fun defaultConditionsFor(plant: EnginePlantModel): SimulationConditions {
        val s = plant.summary
        val start = s.minLoggedRpm.coerceIn(2000.0, 3200.0)
        val end = s.maxLoggedRpm.coerceIn(max(start + 1500.0, 5500.0), 7200.0)
        return SimulationConditions(
            startRpm = start,
            endRpm = end,
            baroMbar = s.refBaroMbar,
            iatC = s.refIatC,
            gear = s.dominantGear.coerceIn(2, 5)
        )
    }

    /**
     * Runs a closed-loop WOT pull simulation for [calibration] on [plant].
     */
    fun simulatePull(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        conditions: SimulationConditions = defaultConditionsFor(plant),
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
    ): PullSimulationResult = simulatePull(plant, calibration, conditions, referenceBase, recordedCutAtRpm = null)

    internal fun simulatePullForBacktest(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        conditions: SimulationConditions,
        referenceBase: EcuCalibrationSnapshot,
        pull: LoggedWotPull,
    ): PullSimulationResult {
        val recordedMarks = recordedOverboostMarks(calibration, pull)
            ?: return simulatePull(plant, calibration, conditions, referenceBase)
        val faultRpm = pull.samples.getOrNull(recordedMarks.indexOfFirst { it })?.rpm
        return simulatePull(plant, calibration, conditions, referenceBase) { rpm ->
            faultRpm != null && rpm >= faultRpm
        }
    }

    private fun simulatePull(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        conditions: SimulationConditions,
        referenceBase: EcuCalibrationSnapshot,
        recordedCutAtRpm: ((Double) -> Boolean)?,
    ): PullSimulationResult {
        val dt = conditions.dtSec.coerceIn(0.005, 0.1)
        val startRpm = conditions.startRpm.coerceIn(1500.0, 6500.0)
        val endRpm = conditions.endRpm.coerceIn(startRpm + 300.0, 8000.0)
        val baro = conditions.baroMbar.coerceIn(650.0, 1120.0)
        val iat = conditions.iatC.coerceIn(-20.0, 110.0)
        val clt = conditions.coolantC.coerceIn(40.0, 120.0)

        var rpm = startRpm
        var timeSec = 0.0
        // Pre-spool initial pressure (slightly above atmospheric at WOT tip-in)
        var pvdks = conditions.initialPressureMbar ?: (baro + plant.turbo.startBoostMbar)
        val control = ControlState(BoostController(simulatedEcu(calibration).boostControllerCycleMs / 1000.0))

        val steps = mutableListOf<SimulatedStep>()
        val lambdaChanges = mutableListOf<Pair<Double, Double>>()
        val me7Cal = calibration.toMe7CalibrationSet()

        while (rpm <= endRpm && timeSec <= MAX_SIM_TIME_SEC) {
            val step = stepOnce(
                timeSec = timeSec,
                rpm = rpm,
                pvdksIn = pvdks,
                control = control,
                controlDt = if (steps.isEmpty()) 0.0 else dt,
                dt = dt,
                baro = baro,
                iat = iat + (plant.intakeRise?.at(timeSec) ?: 0.0),
                clt = clt,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = conditions,
                recordedCut = recordedCutAtRpm?.invoke(rpm),
            )
            steps += step.simulatedStep
            lambdaChanges += rpm to step.lambdaChange
            pvdks = step.nextPvdks

            val accel = plant.dyno.predictRpmAccel(rpm, step.simulatedStep.torqueNm, conditions.gear)
            rpm += accel * dt
            timeSec += dt
        }

        val metrics = computeMetrics(steps, startRpm, endRpm, dt)
        val sortedChanges = lambdaChanges.sortedBy { it.first }
        val rpmGrid = DoubleArray(sortedChanges.size) { sortedChanges[it].first }
        val deltaGrid = DoubleArray(sortedChanges.size) { sortedChanges[it].second }
        val whatIfEthanol = conditions.ethanolPctOverride?.takeIf { it.isFinite() } ?: Double.NaN
        val audit = plant.knock.auditKfzwTable(
            base = referenceBase,
            candidate = calibration,
            iatC = conditions.iatC,
            ethanolPct = whatIfEthanol,
            refEthanolPct = plant.fueling.refEthanolPct,
            lambdaChangeAtRpm = if (rpmGrid.isEmpty()) { _ -> Double.NaN } else { q -> interpolateGrid(rpmGrid, deltaGrid, q) }
        )
        return PullSimulationResult(
            calibrationLabel = calibration.label,
            conditions = conditions,
            steps = steps,
            metrics = metrics,
            knockAudit = audit
        )
    }

    /**
     * Replays a real logged pull's RPM/time trajectory through the closed-loop ECU + turbo/VE/fuel
     * plant (used by [PlantBacktestValidator] so backtest RMSE isn't distorted by gear/shift timing).
     */
    fun replayPullOverLoggedRpm(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        pull: LoggedWotPull,
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
    ): PullSimulationResult {
        val pts = pull.samples
        if (pts.isEmpty()) {
            return PullSimulationResult(
                calibration.label,
                defaultConditionsFor(plant),
                emptyList(),
                emptyMetrics()
            )
        }
        val first = pts.first()
        val cond = SimulationConditions(
            startRpm = first.rpm,
            endRpm = pts.last().rpm,
            baroMbar = first.baroMbar,
            iatC = first.iatC,
            coolantC = first.coolantC,
            gear = if (pull.gear in 1..7) pull.gear else 3,
            initialPressureMbar = if (first.actualMapMbar.isFinite()) first.actualMapMbar else null
        )

        var pvdks = if (first.actualMapMbar.isFinite()) first.actualMapMbar else first.baroMbar
        val control = ControlState(
            BoostController(
                simulatedEcu(calibration).boostControllerCycleMs / 1000.0,
                initialLditvPct = if (first.wgdcPct.isFinite()) (first.wgdcPct * 0.5).coerceIn(0.0, 80.0) else 0.0
            )
        )
        val me7Cal = calibration.toMe7CalibrationSet()
        val steps = mutableListOf<SimulatedStep>()
        val t0 = first.timeSec
        val recordedMarks = recordedOverboostMarks(calibration, pull)

        for (i in pts.indices) {
            val s = pts[i]
            val dt = if (i == 0) 0.02 else (s.timeSec - pts[i - 1].timeSec).coerceIn(0.005, 0.25)
            val step = stepOnce(
                timeSec = s.timeSec - t0,
                rpm = s.rpm,
                pvdksIn = pvdks,
                control = control,
                controlDt = if (i == 0) 0.0 else dt,
                camFactorLogged = s.camFactor.takeIf { it.isFinite() },
                dt = dt,
                baro = s.baroMbar,
                iat = s.iatC,
                clt = s.coolantC,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = cond,
                recordedCut = recordedMarks?.get(i),
            )
            steps += step.simulatedStep
            pvdks = step.nextPvdks
        }

        val metrics = computeMetrics(steps, cond.startRpm, cond.endRpm, 0.02)
        val replay = PullSimulationResult(calibration.label, cond, steps, metrics)
        return replay.copy(injectionError = InjectionReplayError.of(pull, replay))
    }

    /** A replay scores the plant against what the car did. The car's two recorded pressures determine the fault. */
    private fun recordedOverboostMarks(calibration: EcuCalibrationSnapshot, pull: LoggedWotPull): BooleanArray? {
        if (!ecu.registry.EcuModules.forPlatform(calibration.platform).simulator.overboostLimitsLoad) return null
        val timer = OverboostTimer()
        return BooleanArray(pull.samples.size) { i ->
            val row = pull.samples[i]
            val elapsed = if (i == 0) 0.0 else row.timeSec - pull.samples[i - 1].timeSec
            timer.mark(calibration, row.rpm, row.observed.boostRequestMbar, row.observed.prePressureMbar, elapsed)
        }
    }

    // ── One closed-loop control + plant step ────────────────────

    private data class StepTransition(
        val simulatedStep: SimulatedStep,
        val nextPvdks: Double,
        val lambdaChange: Double
    )

    /** What the ECU carries from one plant step to the next. */
    private class ControlState(val boost: BoostController) {
        val overboostTimer = OverboostTimer()
        var overboostLoadCap = false
    }

    /** DLDR diagnoses continuous excess over KFDLULS for TULV1 (me7/me7-raw.txt:145944-145952). */
    private class OverboostTimer {
        private var elapsedSec = -1.0

        fun mark(calibration: EcuCalibrationSnapshot, rpm: Double, request: Double, pressure: Double, dtSec: Double): Boolean {
            if (!dtSec.isFinite() || dtSec < 0.0) elapsedSec = -1.0
            val threshold = if (request.isFinite() && pressure.isFinite()) calibration.kfdlulsAt(rpm, request) else null
            elapsedSec = if (threshold != null && pressure - request > threshold) {
                if (elapsedSec < 0.0) 0.0 else elapsedSec + dtSec
            } else -1.0
            return elapsedSec >= 0.0 && elapsedSec >= (calibration.tulv1 ?: SimulatorDefaults.TULV1_SEC) - 1e-9
        }
    }

    private fun stepOnce(
        timeSec: Double,
        rpm: Double,
        pvdksIn: Double,
        control: ControlState,
        /** Time since the previous step; 0 on the first. */
        controlDt: Double,
        dt: Double,
        baro: Double,
        iat: Double,
        clt: Double,
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        referenceBase: EcuCalibrationSnapshot,
        conditions: SimulationConditions,
        camFactorLogged: Double? = null,
        recordedCut: Boolean? = null,
    ): StepTransition {
        val ecuModule = ecu.registry.EcuModules.forPlatform(calibration.platform)
        val simAdapter = ecuModule.simulator
        val physics = ecuModule.physics

        // ── Link 1: Torque & Load Ceilings -> rlsol ────────────────────
        val targetLoad = simAdapter.computeTargetLoadCeiling(
            rpm = rpm,
            iatC = iat,
            calibration = calibration,
            referenceBase = referenceBase,
            plant = plant,
            conditions = conditions
        )
        val hasLoadCap = simAdapter.overboostLimitsLoad && calibration.tulv1 != null && calibration.ldorxn != null
        if (recordedCut == true && hasLoadCap) control.overboostLoadCap = true
        // LDRLMX takes the lower LDORXN ceiling during the fault (me7/me7-raw.txt:142495-142496).
        val rlsol = if (control.overboostLoadCap) {
            min(targetLoad.rlsol, calibration.ldorxnAt(rpm) ?: targetLoad.rlsol)
        } else targetLoad.rlsol
        val uncappedTarget = targetLoad.uncappedTarget
        val torqueCapped = targetLoad.torqueCapped

        // ── Link 2: rlsol -> pssol -> plsol (+ pressure-ratio & absolute boost ceilings) ──
        fun pressuresFor(loadPct: Double) = simAdapter.computeTargetPressures(
            rpm = rpm,
            rlsol = loadPct,
            pvdksIn = pvdksIn,
            baroMbar = baro,
            iatC = iat,
            cltC = clt,
            calibration = calibration,
            me7Cal = me7Cal,
            plant = plant,
            conditions = conditions
        )
        val targetPressures = pressuresFor(rlsol)
        val plsol = targetPressures.plsol
        val pssol = targetPressures.pssol
        val ecuKfurl = targetPressures.ecuKfurl

        // ── Link 3: Closed-Loop Bosch LDRPID <-> TurboPlantModel ───────
        val lde = plsol - pvdksIn
        val relSetpointMbar = (plsol - baro).coerceAtLeast(0.0)
        val boost = boostDuty(
            control.boost, simAdapter, physics, calibration, rpm, plsol, pvdksIn, baro, iat, clt, controlDt,
            plant.turbo.isExternalBoostControl
        )
        val wgdc = boost.wgdcPct
        val nextLditv = boost.lditvPct
        val imxLimit = boost.limitPct

        // ── Link 4: Physical airflow & ECU measured load ───────────────
        // Past the request the ECU closes the throttle, and the engine gets the pressure and load asked for whatever the turbo makes.
        // The pressure-based throttle hold is independent of the diagnosis timer (me7/me7-raw.txt:130348-130362, 146372-146381).
        val breathed = if (simAdapter.throttleHoldsRequest) plant.airflow.breathedPressure(pvdksIn, pssol) else pvdksIn
        val throttleCloses = breathed < pvdksIn
        val drawn = plant.airflow.trueLoadPct(rpm, breathed, baro, iat, clt, referenceBase)
        val rlTrue = if (simAdapter.throttleHoldsRequest) min(drawn, rlsol) else drawn
        val open = if (throttleCloses) plant.airflow.trueLoadPct(rpm, pvdksIn, baro, iat, clt, referenceBase) else drawn
        val nextPvdks = plant.turbo.nextAbsPressure(pvdksIn, rpm, wgdc, baro, iat, dt, flowShare = rlTrue / open)
        val airflowKgH = plant.airflow.trueAirflowKgH(rpm, rlTrue)
        val measuredLoad = simAdapter.computeEcuMeasuredLoad(
            actualPressureMbar = breathed,
            rpm = rpm,
            baroMbar = baro,
            iatC = iat,
            cltC = clt,
            trueLoadPct = rlTrue,
            ecuKfurl = ecuKfurl,
            airflowKgH = airflowKgH,
            calibration = calibration,
            referenceBase = referenceBase,
            me7Cal = me7Cal,
            plant = plant
        )
        val rlEcu = measuredLoad.rlEcu
        val mlhfmRatio = measuredLoad.mlhfmRatio

        // ── Link 5: Fueling & Lambda ───────────────────────────────────
        val exhaustTempC = plant.fueling.exhaustTemperatureAt(rpm, rlTrue)
        val baseTrim = plant.fueling.baseTrimFactorAt(rpm, rlTrue)
        val baseLoggedLam = plant.fueling.targetLambdaAt(rpm, rlTrue)
        val baseCalLam = referenceBase.targetLambdaAt(rpm, rlTrue, exhaustTempC)
        val candCalLam = calibration.targetLambdaAt(rpm, rlTrue, exhaustTempC)
        val targetLam = if (calibration.ds1MapSwitchLabel != null && candCalLam != null) {
            // DS1's selected bank and slot already give the absolute fueling target.
            candCalLam
        } else {
            if (baseCalLam != null && candCalLam != null) {
                (baseLoggedLam + (candCalLam - baseCalLam)).coerceIn(0.62, 1.05)
            } else baseLoggedLam
        }
        val baseTargetLam = if (referenceBase.ds1MapSwitchLabel != null && baseCalLam != null) {
            baseCalLam
        } else if (baseCalLam != null) {
            baseLoggedLam.coerceIn(0.62, 1.05)
        } else {
            baseLoggedLam
        }
        val fuelRatio = plant.fueling.commandedFuelRatio(
            base = referenceBase,
            candidate = calibration,
            rpm = rpm,
            loadPct = rlTrue,
            trueAirflowKgH = airflowKgH,
            hardwareInjectorFlowRatio = conditions.hardwareInjectorFlowRatio,
            targetLambda = targetLam,
            batteryVolts = plant.fueling.refBatteryVolts,
            ethanolPctOverride = conditions.ethanolPctOverride
        )
        val totalFuelErrorFactor = (baseTrim / fuelRatio).coerceIn(0.50, 1.60)
        val baseFuelErrorFactor = baseTrim.coerceIn(0.50, 1.60)
        // Closed-loop wideband (MED17 / ME7.5) absorbs up to ±25% via STFT before lambda drifts off target;
        // narrowband ME7.1 runs open-loop at WOT enrichment so lambda shifts directly with fueling error.
        val closedLoopWideband = simAdapter.wotWidebandClosedLoop || plant.fueling.hasWidebandClosedLoopWot
        val predictedStftPct: Double
        val predictedLambda: Double
        val basePredictedLambda: Double
        if (closedLoopWideband) {
            val clampedStft = totalFuelErrorFactor.coerceIn(0.75, 1.25)
            predictedStftPct = (clampedStft - 1.0) * 100.0
            val uncompensatedResidual = totalFuelErrorFactor / clampedStft
            predictedLambda = (targetLam * uncompensatedResidual).coerceIn(0.55, 1.35)
            val clampedBaseStft = baseFuelErrorFactor.coerceIn(0.75, 1.25)
            basePredictedLambda = (baseTargetLam * (baseFuelErrorFactor / clampedBaseStft)).coerceIn(0.55, 1.35)
        } else {
            predictedStftPct = (totalFuelErrorFactor - 1.0) * 100.0
            predictedLambda = (targetLam * totalFuelErrorFactor).coerceIn(0.55, 1.35)
            basePredictedLambda = (baseTargetLam * baseFuelErrorFactor).coerceIn(0.55, 1.35)
        }
        val lambdaChange = predictedLambda - basePredictedLambda

        // ── Injection and MAF ──────────────────────────────────────────
        // The ECU meters fuel for the load it measures, which is not always what the cylinders take in.
        val injection = injectionAt(plant, calibration, rpm, measuredLoad.meteredLoadPct, targetLam, baseTrim)

        val overboostCut = recordedCut ?: run {
            // The new load ceiling must not create excess against its own lower request.
            val diagnosisRequest = if (rlsol < targetLoad.rlsol) pressuresFor(targetLoad.rlsol).plsol else plsol
            control.overboostTimer.mark(calibration, rpm, diagnosisRequest, pvdksIn, controlDt)
        }
        if (recordedCut == null && overboostCut && hasLoadCap) {
            // Fault recovery needs idle. A full-pedal pull stays protected from the next step to the end.
            control.overboostLoadCap = true
        }

        // ── Link 6: Ignition, Knock Risk & Virtual Dyno ────────────────
        // On MAF-based ECUs, editing MLHFM shifts ECU load lookup (rl_w) in KFZW/KFZWOP!
        val candLoadForTiming = if (abs(mlhfmRatio - 1.0) > 1e-4) {
            (rlTrue * mlhfmRatio).coerceIn(5.0, 500.0)
        } else rlTrue
        val camFactor = camFactorLogged ?: plant.airflow.camFactorAt(rpm)
        fun ignitionOf(map: EcuCalibrationSnapshot, load: Double) =
            simulatedEcu(map).ignition(IgnitionRequest(rpm, load, camFactor, iat, clt, map))
        val baseTiming = ignitionOf(referenceBase, rlTrue).beforeKnockDeg
        val candTiming = if (calibration.kfzw == null) baseTiming else ignitionOf(calibration, candLoadForTiming).beforeKnockDeg
        val optTiming = ignitionOf(calibration, rlTrue).optimalDeg ?: (baseTiming + SimulatorDefaults.KFZWOP_OVER_BASE_DEG)
        val whatIfEthanol = conditions.ethanolPctOverride?.takeIf { it.isFinite() } ?: Double.NaN
        val knockAssessment = plant.knock.assess(
            rpm, rlTrue, baseTiming, candTiming, iat,
            lambdaChange = lambdaChange,
            ethanolPct = whatIfEthanol,
            refEthanolPct = plant.fueling.refEthanolPct
        )

        val retard = knockAssessment.expectedRetardDeg ?: 0.0
        // The torque-per-load fit already holds the knock the base revision had, so each side loses its own retard.
        val baseRetard = if (candTiming == baseTiming) retard
        else plant.knock.assess(rpm, rlTrue, baseTiming, baseTiming, iat).expectedRetardDeg ?: 0.0
        val torqueNm = plant.dyno.predictTorqueNm(
            rpm = rpm,
            actualLoadPct = rlTrue,
            timingDeg = candTiming - retard,
            optimalTimingDeg = optTiming,
            baseTimingDeg = baseTiming - baseRetard
        )
        val powerHp = DynoPlantModel.torqueToHp(torqueNm, rpm)

        // ── 4-Link Chain Diagnosis ─────────────────────────────────────
        val boostError = pssol - pvdksIn
        // Both at the same pressure: what the closing throttle takes away is no error of the VE model.
        val veRatio = if (rlEcu > 5.0) drawn / rlEcu else 1.0
        val pssolErr = 0.0 // simulated pssol is self-consistent with candidate VE model
        val dominant = Me7Simulator.diagnoseChain(
            torqueLimited = torqueCapped,
            pssolError = pssolErr,
            boostError = if (rpm >= 3400.0) boostError else 0.0,
            kfpbrkCorrectionFactor = veRatio
        )

        val step = SimulatedStep(
            timeSec = timeSec,
            rpm = rpm,
            targetLoadUncappedPct = uncappedTarget,
            rlsolPct = rlsol,
            torqueCapped = torqueCapped,
            pssolMbar = pssol,
            plsolMbar = plsol,
            pvdksMbar = pvdksIn,
            relativeBoostMbar = (pvdksIn - baro).coerceAtLeast(0.0),
            ldeMbar = lde,
            wgdcPct = wgdc,
            lditvPct = nextLditv,
            kfldimxLimitPct = imxLimit,
            pidMode = control.boost.mode,
            rlTruePct = rlTrue,
            rlEcuPct = rlEcu,
            airflowKgH = airflowKgH,
            targetLambda = targetLam,
            predictedLambda = predictedLambda,
            predictedStftPct = predictedStftPct,
            timingDeg = candTiming,
            timingDeltaDeg = candTiming - baseTiming,
            optimalTimingDeg = optTiming,
            knockRisk = knockAssessment.level,
            torqueNm = torqueNm,
            powerHp = powerHp,
            dominantError = dominant,
            throttleCloses = throttleCloses,
            overboostCut = overboostCut,
            expectedKnockRetardDeg = retard,
            effectiveInjectionMs = injection.effectiveMs,
            injectionTimeMs = injection.timeMs,
            injectorDutyPct = injection.dutyPct,
            mafVoltage = MafSensor.voltage(referenceBase, rpm, rlTrue, airflowKgH),
            mafAtCeiling = MafSensor.atCeiling(referenceBase, rpm, rlTrue, airflowKgH),
            iatC = iat,
            ldptvPct = if (plant.turbo.isExternalBoostControl) Double.NaN else control.boost.ldptvPct,
            ldrdtvPct = if (plant.turbo.isExternalBoostControl) Double.NaN else control.boost.ldrdtvPct,
            throttlePct = if (throttleCloses) simAdapter.closingThrottlePct(calibration, rpm, rlsol, pssol, pvdksIn, iat) else 100.0,
            camAngleDeg = plant.airflow.camAngleAt(rpm) ?: Double.NaN,
            exhaustTempC = exhaustTempC,
            trimApplied = closedLoopWideband,
            fuelFlowGs = airflowKgH / 3.6 / (predictedLambda *
                FuelingPlantModel.ethanolStoichAfr(conditions.ethanolPctOverride ?: plant.fueling.refEthanolPct)),
            outsideLogs = buildSet {
                if (!plant.turbo.dynamics.wasLoggedAt(rpm, wgdc, relSetpointMbar)) add(OutsideLogs.TURBO)
                if (!plant.airflow.wasAirflowLoggedAt(rpm)) add(OutsideLogs.AIRFLOW)
                if (!plant.fueling.wasFuelingLoggedAt(rpm, rlTrue)) add(OutsideLogs.FUELING)
                if (knockAssessment.beyondLogs) add(OutsideLogs.KNOCK)
            },
            knockHeldAsLogged = knockAssessment.heldAsLogged
        )

        return StepTransition(step, nextPvdks, lambdaChange)
    }

    /** The port injector's figures; a family that injects only directly has none. */
    private fun injectionAt(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        loadPct: Double,
        targetLambda: Double,
        trimFactor: Double
    ): Injection {
        if (!simulatedEcu(calibration).injectsOnPort) return Injection()
        val dual = ecu.registry.EcuModules.forPlatform(calibration.platform).workflow.capabilities.hasDualInjection
        return PortInjection.at(
            calibration = calibration,
            krkteMsPerPct = if (dual) calibration.krktePfi else calibration.effectiveKrkte,
            rpm = rpm,
            loadPct = loadPct,
            targetLambda = targetLambda,
            trimFactor = trimFactor,
            batteryVolts = plant.fueling.refBatteryVolts,
            share = if (dual) plant.fueling.pfiShareAt(rpm, loadPct, calibration) else 1.0,
            // The dual-injection port has its own FKKVSPFI, which is not read.
            useFkkvs = !dual
        )
    }

    /** The duty the ECU's boost controller puts out, its I-part and its I-limit (%). */
    internal data class BoostDuty(val wgdcPct: Double, val lditvPct: Double, val limitPct: Double)

    /** Link 3 on the ECU's side: [controller] moves [controlDt] on with the pressure it reads. */
    internal fun boostDuty(
        controller: BoostController,
        simAdapter: ecu.api.EcuSimulatorAdapter,
        physics: ecu.api.EcuPhysicsModel,
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        plsol: Double,
        pressureMbar: Double,
        baro: Double,
        iat: Double,
        coolantC: Double,
        controlDt: Double,
        externalBoostControl: Boolean
    ): BoostDuty {
        val lde = plsol - pressureMbar
        val relSetpointMbar = (plsol - baro).coerceAtLeast(0.0)
        val defaultThreshold = max(SimulatorDefaults.UMDYLDR_MIN_MBAR, relSetpointMbar * SimulatorDefaults.UMDYLDR_SHARE)
        val dynamicThreshold = calibration.umdyldr ?: defaultThreshold

        val maxWgdcPct = calibration.tvldmx ?: simAdapter.maxWgdcPct
        val ecu = simAdapter as SimulatedEcu
        val standalone = calibration.kfldiopu?.let { ecu.kfldiopuStandaloneAllowed(it) } == true
        // What goes on top of KFLDIMX: the intake temperature's offset and the KFLDIOPU and KFLDIWL pair.
        val offsets = calibration.imxAmbOffsetAt(rpm, iat) +
            calibration.imxAltitudeWarmUpAt(rpm, baro, coolantC, standalone)
        if (externalBoostControl) {
            val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)
            // A family with no KFLDIWL keeps KFLDIOPU out of an external controller's limit.
            val terms = if (SimulatorInput.KFLDIWL in ecu.inputs()) offsets else calibration.imxAmbOffsetAt(rpm, iat)
            val imxLimit = rawImx?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { (it + terms).coerceIn(0.0, maxWgdcPct) } ?: 0.0
            return BoostDuty(0.0, 0.0, imxLimit)
        }
        // The I-term may go LDDIMXN above and LDDIMNN below its steady-state need: KFLDIMX plus those terms, never past
        // TVLDMX (LDRPID, me7-raw.txt:143580-143635 and 144378-144380).
        val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)?.takeIf { it.isFinite() && it >= 0.0 }
        val need = (rawImx ?: maxWgdcPct) + offsets
        val imxLimit = (need + calibration.imxUpperMarginAt(rpm)).coerceIn(0.0, maxWgdcPct)
        val lowerMargin = calibration.imxLowerMarginAt(rpm)
        val lowerLimit = if (rawImx != null && lowerMargin != null) (need - lowerMargin).coerceIn(0.0, imxLimit)
        else SimulatorDefaults.LOWER_LIMIT_PCT

        controller.step(controlDt, lde, dynamicThreshold, lowerLimit, imxLimit) { mode, time, cycle, deviation, previous ->
            simAdapter.computeClosedLoopPidStep(
                pidMode = mode,
                timeSec = time,
                dtSec = cycle,
                rpm = rpm,
                lde = deviation,
                prevLde = previous,
                // Only the floor under the I gain on overshoot uses it there. UMDYLDR switches on boost under the
                // request alone (me7-raw.txt:144361-144380), so it says nothing about boost over it.
                dynamicThreshold = defaultThreshold,
                calibration = calibration,
                physics = physics
            )
        }
        val lditv = controller.lditvPct
        val ldtv = (controller.ldptvPct + lditv + controller.ldrdtvPct).coerceIn(0.0, maxWgdcPct)
        return BoostDuty((calibration.kfldrlAt(rpm, ldtv) ?: ldtv).coerceIn(0.0, maxWgdcPct), lditv, imxLimit)
    }

    // ── Metrics & Takeaways ──────────────────────────────────────────────

    private fun computeMetrics(
        steps: List<SimulatedStep>,
        startRpm: Double,
        endRpm: Double,
        dt: Double
    ): PullMetrics {
        if (steps.isEmpty()) return emptyMetrics()
        val peakBoostStep = steps.maxByOrNull { it.relativeBoostMbar }!!
        val peakLoad = steps.maxOf { it.rlTruePct }
        val peakTqStep = steps.maxByOrNull { it.torqueNm }!!
        val peakHpStep = steps.maxByOrNull { it.powerHp }!!

        // Pull time between 3000 RPM (or startRpm if higher) and endRpm
        val tLowRpm = max(startRpm, 3000.0)
        val tStart = steps.firstOrNull { it.rpm >= tLowRpm }?.timeSec ?: steps.first().timeSec
        val tEnd = steps.last().timeSec
        val pullTime = (tEnd - tStart).coerceAtLeast(0.0)

        // Boost control metrics after initial spool (>3300 RPM or after 25% of pull)
        val postSpool = steps.filter { it.rpm >= max(startRpm + 700.0, 3300.0) }.ifEmpty { steps }
        val maxOvershoot = postSpool.maxOf { max(0.0, -it.ldeMbar) }
        val meanAbsBoostErr = postSpool.map { abs(it.ldeMbar) }.average()
        var oscillations = 0
        var prevSign = 0.0
        for (s in postSpool) {
            if (abs(s.ldeMbar) > 25.0) {
                val sg = sign(s.ldeMbar)
                if (prevSign != 0.0 && sg != prevSign) oscillations++
                prevSign = sg
            }
        }
        val windupCount = postSpool.count { it.kfldimxLimitPct > 0.0 && it.lditvPct >= it.kfldimxLimitPct * 0.98 && it.ldeMbar > 35.0 }
        val windupPct = 100.0 * windupCount / max(1, postSpool.size)

        val meanStft = steps.map { it.predictedStftPct }.average()
        val maxAbsStft = steps.maxOf { abs(it.predictedStftPct) }
        val worstLean = steps.maxOf { it.predictedLambda - it.targetLambda }
        val highKr = steps.count { it.knockRisk == KnockRiskLevel.HIGH }
        val modKr = steps.count { it.knockRisk == KnockRiskLevel.MODERATE }
        val tqCapped = steps.count { it.torqueCapped }
        val closing = steps.filter { it.throttleCloses }

        val dominantCounts = postSpool.groupingBy { it.dominantError }.eachCount()
        val bottleneck = dominantCounts.entries
            .filter { it.key != Me7Simulator.ErrorSource.ON_TARGET }
            .maxByOrNull { it.value }?.key
            ?: Me7Simulator.ErrorSource.ON_TARGET

        return PullMetrics(
            peakBoostMbar = peakBoostStep.relativeBoostMbar,
            peakBoostPsi = peakBoostStep.relativeBoostMbar * MBAR_TO_PSI,
            peakLoadPct = peakLoad,
            peakTorqueNm = peakTqStep.torqueNm,
            peakTorqueRpm = peakTqStep.rpm,
            peakPowerHp = peakHpStep.powerHp,
            peakPowerRpm = peakHpStep.rpm,
            pullTimeSec = pullTime,
            maxOvershootMbar = maxOvershoot,
            meanAbsBoostErrorMbar = meanAbsBoostErr,
            oscillationCount = oscillations,
            windupPctOfPull = windupPct,
            meanStftPct = meanStft,
            maxAbsStftPct = maxAbsStft,
            worstLeanLambdaError = worstLean,
            highKnockRiskSteps = highKr,
            moderateKnockRiskSteps = modKr,
            torqueCappedSteps = tqCapped,
            dominantBottleneck = bottleneck,
            throttleClosesRpm = if (closing.size >= THROTTLE_CLOSES_MIN_STEPS) closing.first().rpm to closing.last().rpm else null,
            overboostCutRpm = steps.firstOrNull { it.overboostCut }?.rpm,
            peakInjectorDutyPct = steps.map { it.injectorDutyPct }.filter { it.isFinite() }.maxOrNull(),
            mafAtCeiling = steps.any { it.mafAtCeiling }
        )
    }

    private fun emptyMetrics() = PullMetrics(
        0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0, 0,
        Me7Simulator.ErrorSource.ON_TARGET
    )

    private fun buildHighlights(
        base: PullSimulationResult,
        cand: PullSimulationResult,
        baseSnapshot: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        changes: List<MapChangeSummary>,
        knockAudit: List<KnockRiskAssessment>,
        feedForward: Boolean
    ): List<String> {
        val out = mutableListOf<String>()
        val simAdapter = ecu.registry.EcuModules.forPlatform(candidate.platform).simulator
        val bm = base.metrics
        val cm = cand.metrics

        val candKfldrlZeroed = candidate.kfldrl?.let { map ->
            val maxCell = map.zAxis.flatMap { row -> row.asList() }.filter { it.isFinite() }.maxOrNull()
            maxCell != null && maxCell <= 1.0
        } ?: false
        if (candKfldrlZeroed) {
            out += "Candidate BIN has KFLDRL set to 0% — boost runs on wastegate spring pressure (0% commanded WGDC)."
        }

        if (changes.isEmpty()) {
            out += "Base and Candidate BINs have identical mapped calibration tables."
        }

        val dBoost = cm.peakBoostMbar - bm.peakBoostMbar
        if (abs(dBoost) >= 15.0) {
            val sign = if (dBoost > 0) "+" else ""
            out += String.format(
                java.util.Locale.ROOT,
                "Peak boost shifts %s%.0f mbar (%s%.1f PSI): %.0f -> %.0f mbar.",
                sign, dBoost, sign, dBoost * MBAR_TO_PSI, bm.peakBoostMbar, cm.peakBoostMbar
            )
        }

        val dHp = cm.peakPowerHp - bm.peakPowerHp
        if (abs(dHp) >= 3.0) {
            val sign = if (dHp > 0) "+" else ""
            out += String.format(
                java.util.Locale.ROOT,
                "Virtual dyno predicts %s%.0f HP (%s%.0f Nm) and %+.2fs pull time.",
                sign, dHp, if (cm.peakTorqueNm >= bm.peakTorqueNm) "+" else "",
                cm.peakTorqueNm - bm.peakTorqueNm, cm.pullTimeSec - bm.pullTimeSec
            )
        }

        if (cm.torqueCappedSteps > 0) {
            out += simAdapter.formatTorqueCapHighlight(cm.torqueCappedSteps)
        }
        if (cm.maxOvershootMbar > CheckLimits.OVERSHOOT_MBAR) {
            out += String.format(
                java.util.Locale.ROOT,
                "Boost overshoot warning: peaks %.0f mbar above plsol — review KFLDRL/KFLDIMX.",
                cm.maxOvershootMbar
            )
        }
        cm.overboostCutRpm?.let {
            out += String.format(java.util.Locale.ROOT, "Overboost cut (KFDLULS) from %.0f RPM.", it)
        }
        val closes = cm.throttleClosesRpm
        val closedBefore = bm.throttleClosesRpm
        if (closes != null) {
            out += String.format(
                java.util.Locale.ROOT,
                "At %.0f °C intake the throttle closes between %.0f and %.0f RPM: boost runs over the request.",
                cand.conditions.iatC, closes.first, closes.second
            )
        } else if (closedBefore != null) {
            out += String.format(
                java.util.Locale.ROOT,
                "At %.0f °C intake the throttle stays open; before, boost over the request closed it between %.0f and %.0f RPM.",
                cand.conditions.iatC, closedBefore.first, closedBefore.second
            )
        }
        if (cm.dominantBottleneck == Me7Simulator.ErrorSource.BOOST_SHORTFALL &&
            (cm.windupPctOfPull > CheckLimits.I_TERM_PERCENT_OF_PULL || (feedForward && cm.meanAbsBoostErrorMbar > 80.0))
        ) {
            if (feedForward) {
                out += "Feed-forward pre-control active: adjust KFLDRL duty cells rather than raising KFLDIMX to reach target boost."
            } else {
                out += String.format(
                    java.util.Locale.ROOT,
                    "I-term clamped at KFLDIMX for %.0f%% of pull with boost shortfall — raise KFLDIMX or check turbo headroom.",
                    cm.windupPctOfPull
                )
            }
        }
        if (cm.worstLeanLambdaError > CheckLimits.LEAN_LAMBDA_ERROR) {
            out += String.format(
                java.util.Locale.ROOT,
                "Fueling lean warning: predicted WOT lambda runs +%.3f leaner than target (max |STFT| %.1f%%).",
                cm.worstLeanLambdaError, cm.maxAbsStftPct
            )
        } else if (abs(bm.meanStftPct) - abs(cm.meanStftPct) >= 1.5) {
            out += String.format(
                java.util.Locale.ROOT,
                "Fuel trims improved: mean STFT moves from %+.1f%% to %+.1f%%.",
                bm.meanStftPct, cm.meanStftPct
            )
        }

        val highRiskCells = knockAudit.count { it.level == KnockRiskLevel.HIGH }
        if (highRiskCells > 0) {
            out += "Knock risk warning: $highRiskCells KFZW cell(s) where heavy knock retard is expected, or where timing goes up although the car already knocks."
        }
        out += simAdapter.buildPlatformHighlights(baseSnapshot, candidate, base, cand)
        return out
    }
}
