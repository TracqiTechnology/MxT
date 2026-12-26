package domain.model.simulator.plant

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** User-configurable "What-If" operating conditions for a simulated pull. */
data class SimulationConditions(
    val startRpm: Double = 2500.0,
    val endRpm: Double = 6500.0,
    val baroMbar: Double = 1013.0,
    val iatC: Double = 25.0,
    val coolantC: Double = 90.0,
    val gear: Int = 3,
    val dtSec: Double = 0.02, // 50 Hz Bosch LDR controller cycle
    /** Optional What-If physical injector swap ratio (`newPhysicalCc / basePhysicalCc`, e.g. 750/550 = 1.364). */
    val hardwareInjectorFlowRatio: Double = 1.0,
    /** Optional What-If max target load override (%, overrides LDRXN/baseline load ceiling when non-null). */
    val targetLoadOverridePct: Double? = null,
    /** Optional initial manifold pressure (mbar) at start of pull; null uses pre-spool default. */
    val initialPressureMbar: Double? = null,
    /** Optional What-If ethanol content override (0..100%) for flex-fuel stoichiometry simulation. */
    val ethanolPctOverride: Double? = null
)

/** One 50 Hz time-step of a closed-loop simulated WOT pull. */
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
    val timingDeg: Double,
    val timingDeltaDeg: Double,
    val optimalTimingDeg: Double,
    val knockRisk: KnockRiskLevel,
    val torqueNm: Double,
    val powerHp: Double,
    val dominantError: Me7Simulator.ErrorSource,
    /** Boost is so far over the request that the ECU holds the manifold at it with the throttle. */
    val throttleCloses: Boolean = false
)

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
    val throttleClosesRpm: Pair<Double, Double>? = null
)

/** Complete output of a closed-loop WOT pull simulation for a single BIN. */
data class PullSimulationResult(
    val calibrationLabel: String,
    val conditions: SimulationConditions,
    val steps: List<SimulatedStep>,
    val metrics: PullMetrics,
    val knockAudit: List<KnockRiskAssessment> = emptyList()
) {
    /**
     * Exports this simulated pull in [Me7LogFileContract.Header] format so it can be fed directly
     * back into MxT's Closed Loop, Open Loop, LDRPID, and Optimizer pipelines.
     */
    fun toMe7LogMap(): Map<Me7LogFileContract.Header, List<Double>> {
        val baro = conditions.baroMbar
        return mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { baro },
            Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { conditions.iatC },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { conditions.gear.toDouble() },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 0.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to steps.map { it.airflowKgH / 3.6 }
        )
    }

    /**
     * Exports this simulated pull in [Med17LogFileContract.Header] format for MED17 E2E tests.
     */
    fun toMed17LogMap(): Map<Med17LogFileContract.Header, List<Double>> {
        val baro = conditions.baroMbar
        return mapOf(
            Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { 100.0 },
            Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { baro },
            Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { conditions.iatC },
            Med17LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { conditions.gear.toDouble() },
            Med17LogFileContract.Header.STFT_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Med17LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda }
        )
    }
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
    val asLogged: Boolean = true
)

/**
 * Closed-loop 50 Hz ECU + physical engine plant simulator for ME7 and MED17.
 *
 * Drives the identified [EnginePlantModel] in true closed loop: the candidate BIN's
 * torque structure (`LDRXN`/`KFMIOP`/`KFMIRL`), forward VE model (`PLSOL`/`KFURL`/`KFPRG`/`KFPBRK`),
 * dual-mode boost PID (`KFLDRL`/`KFLDIMX`/`KFLDRQ0-2`), fueling (`MLHFM`/`KRKTE`/`RKW`), and
 * ignition (`KFZW`/`KFZWOP`) interact dynamically with the physical turbo, engine airflow,
 * fueling, and drivetrain inertia models at every 20 ms step.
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
        conditions: SimulationConditions = defaultConditionsFor(plant)
    ): BinComparisonResult {
        val (effBase, effCand) = base.reconcilePairForComparison(candidate)
        val baseRes = simulatePull(plant, effBase, conditions, referenceBase = effBase)
        val candRes = simulatePull(plant, effCand, conditions, referenceBase = effBase)
        val changes = effBase.diffAgainst(effCand)
        val knockAudit = plant.knock.auditKfzwTable(effBase, effCand, conditions.iatC)
        val highlights = buildHighlights(baseRes, candRes, effBase, effCand, changes, knockAudit)
        return BinComparisonResult(
            plant = plant,
            baseResult = baseRes,
            candidateResult = candRes,
            mapChanges = changes,
            knockAudit = knockAudit,
            highlights = highlights
        )
    }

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
     * Runs a closed-loop 50 Hz WOT pull simulation for [calibration] on [plant].
     */
    fun simulatePull(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        conditions: SimulationConditions = defaultConditionsFor(plant),
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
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
        var lditv = 0.0
        var prevLde = 0.0
        var pidMode = PidSimulator.PidMode.DYNAMIC

        val steps = mutableListOf<SimulatedStep>()
        val me7Cal = calibration.toMe7CalibrationSet()

        while (rpm <= endRpm && timeSec <= MAX_SIM_TIME_SEC) {
            val step = stepOnce(
                timeSec = timeSec,
                rpm = rpm,
                pvdksIn = pvdks,
                lditvIn = lditv,
                prevLde = prevLde,
                pidModeIn = pidMode,
                dt = dt,
                baro = baro,
                iat = iat,
                clt = clt,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = conditions
            )
            steps += step.simulatedStep
            pvdks = step.nextPvdks
            lditv = step.nextLditv
            prevLde = step.simulatedStep.ldeMbar
            pidMode = step.nextPidMode

            val accel = plant.dyno.predictRpmAccel(rpm, step.simulatedStep.torqueNm, conditions.gear)
            rpm += accel * dt
            timeSec += dt
        }

        val metrics = computeMetrics(steps, startRpm, endRpm, dt)
        val audit = plant.knock.auditKfzwTable(referenceBase, calibration)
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
        var lditv = if (first.wgdcPct.isFinite()) (first.wgdcPct * 0.5).coerceIn(0.0, 80.0) else 0.0
        var prevLde = 0.0
        var pidMode = PidSimulator.PidMode.DYNAMIC
        val me7Cal = calibration.toMe7CalibrationSet()
        val steps = mutableListOf<SimulatedStep>()
        val t0 = first.timeSec

        for (i in pts.indices) {
            val s = pts[i]
            val dt = if (i == 0) 0.02 else (s.timeSec - pts[i - 1].timeSec).coerceIn(0.005, 0.25)
            val step = stepOnce(
                timeSec = s.timeSec - t0,
                rpm = s.rpm,
                pvdksIn = pvdks,
                lditvIn = lditv,
                prevLde = prevLde,
                pidModeIn = pidMode,
                dt = dt,
                baro = s.baroMbar,
                iat = s.iatC,
                clt = s.coolantC,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = cond
            )
            steps += step.simulatedStep
            pvdks = step.nextPvdks
            lditv = step.nextLditv
            prevLde = step.simulatedStep.ldeMbar
            pidMode = step.nextPidMode
        }

        val metrics = computeMetrics(steps, cond.startRpm, cond.endRpm, 0.02)
        return PullSimulationResult(calibration.label, cond, steps, metrics)
    }

    // ── Single 50 Hz closed-loop control + plant step ────────────────────

    private data class StepTransition(
        val simulatedStep: SimulatedStep,
        val nextPvdks: Double,
        val nextLditv: Double,
        val nextPidMode: PidSimulator.PidMode
    )

    private fun stepOnce(
        timeSec: Double,
        rpm: Double,
        pvdksIn: Double,
        lditvIn: Double,
        prevLde: Double,
        pidModeIn: PidSimulator.PidMode,
        dt: Double,
        baro: Double,
        iat: Double,
        clt: Double,
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        referenceBase: EcuCalibrationSnapshot,
        conditions: SimulationConditions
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
        val rlsol = targetLoad.rlsol
        val uncappedTarget = targetLoad.uncappedTarget
        val torqueCapped = targetLoad.torqueCapped

        // ── Link 2: rlsol -> pssol -> plsol (+ pressure-ratio & absolute boost ceilings) ──
        val targetPressures = simAdapter.computeTargetPressures(
            rpm = rpm,
            rlsol = rlsol,
            pvdksIn = pvdksIn,
            baroMbar = baro,
            iatC = iat,
            cltC = clt,
            calibration = calibration,
            me7Cal = me7Cal,
            plant = plant,
            conditions = conditions
        )
        val plsol = targetPressures.plsol
        val pssol = targetPressures.pssol
        val ecuKfurl = targetPressures.ecuKfurl

        // ── Link 3: Closed-Loop Bosch LDRPID <-> TurboPlantModel ───────
        val lde = plsol - pvdksIn
        val relSetpointMbar = (plsol - baro).coerceAtLeast(0.0)
        val dynamicThreshold = max(50.0, relSetpointMbar * 0.06)

        val pidMode = when (pidModeIn) {
            PidSimulator.PidMode.DYNAMIC ->
                if (timeSec > 0.0 && prevLde > 0.0 && lde <= 0.0) PidSimulator.PidMode.QUASI_STATIONARY
                else PidSimulator.PidMode.DYNAMIC
            PidSimulator.PidMode.QUASI_STATIONARY ->
                if (lde > dynamicThreshold) PidSimulator.PidMode.DYNAMIC
                else PidSimulator.PidMode.QUASI_STATIONARY
        }

        val maxWgdcPct = simAdapter.maxWgdcPct
        val nextLditv: Double
        val wgdc: Double
        val imxLimit: Double
        if (plant.turbo.isExternalBoostControl) {
            val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)
            val imxAmb = calibration.imxAmbOffsetAt(rpm, iat)
            imxLimit = rawImx?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { (it + imxAmb).coerceIn(0.0, maxWgdcPct) } ?: 0.0
            nextLditv = 0.0
            wgdc = 0.0
        } else {
            val pidStep = simAdapter.computeClosedLoopPidStep(
                pidMode = pidMode,
                timeSec = timeSec,
                dtSec = dt,
                rpm = rpm,
                lde = lde,
                prevLde = prevLde,
                dynamicThreshold = dynamicThreshold,
                calibration = calibration,
                physics = physics
            )

            val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)
            val imxAmb = calibration.imxAmbOffsetAt(rpm, iat)
            imxLimit = ((rawImx?.takeIf { it.isFinite() && it >= 0.0 } ?: maxWgdcPct) + imxAmb).coerceIn(0.0, maxWgdcPct)
            nextLditv = (lditvIn + pidStep.deltaLditv).coerceIn(0.0, imxLimit)

            val ldtv = (pidStep.ldptv + nextLditv + pidStep.ldrdtv).coerceIn(0.0, maxWgdcPct)
            wgdc = (calibration.kfldrlAt(rpm, ldtv) ?: ldtv).coerceIn(0.0, maxWgdcPct)
        }

        // ── Link 4: Physical airflow & ECU measured load ───────────────
        // Past the request the ECU closes the throttle, and the engine gets the pressure and load asked for whatever the turbo makes.
        val breathed = if (simAdapter.throttleHoldsRequest) plant.airflow.breathedPressure(pvdksIn, pssol) else pvdksIn
        val drawn = plant.airflow.trueLoadPct(rpm, breathed, baro, iat, clt, referenceBase)
        val rlTrue = if (simAdapter.throttleHoldsRequest) min(drawn, rlsol) else drawn
        val open = if (breathed < pvdksIn) plant.airflow.trueLoadPct(rpm, pvdksIn, baro, iat, clt, referenceBase) else drawn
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
        val estimatedEgtC = 520.0 + rlTrue * 1.9 + (rpm - 2500.0).coerceAtLeast(0.0) * 0.035
        val baseTrim = plant.fueling.baseTrimFactorAt(rpm, rlTrue)
        val baseLoggedLam = plant.fueling.targetLambdaAt(rpm, rlTrue)
        val baseCalLam = referenceBase.targetLambdaAt(rpm, rlTrue, estimatedEgtC)
        val candCalLam = calibration.targetLambdaAt(rpm, rlTrue, estimatedEgtC)
        val targetLam = if (baseCalLam != null && candCalLam != null) {
            (baseLoggedLam + (candCalLam - baseCalLam)).coerceIn(0.62, 1.05)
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
        // Closed-loop wideband (MED17 / ME7.5) absorbs up to ±25% via STFT before lambda drifts off target;
        // narrowband ME7.1 runs open-loop at WOT enrichment so lambda shifts directly with fueling error.
        val closedLoopWideband = simAdapter.wotWidebandClosedLoop || plant.fueling.hasWidebandClosedLoopWot
        val predictedStftPct: Double
        val predictedLambda: Double
        if (closedLoopWideband) {
            val clampedStft = totalFuelErrorFactor.coerceIn(0.75, 1.25)
            predictedStftPct = (clampedStft - 1.0) * 100.0
            val uncompensatedResidual = totalFuelErrorFactor / clampedStft
            predictedLambda = (targetLam * uncompensatedResidual).coerceIn(0.55, 1.35)
        } else {
            predictedStftPct = (totalFuelErrorFactor - 1.0) * 100.0
            predictedLambda = (targetLam * totalFuelErrorFactor).coerceIn(0.55, 1.35)
        }

        // ── Link 6: Ignition, Knock Risk & Virtual Dyno ────────────────
        // On MAF-based ECUs, editing MLHFM shifts ECU load lookup (rl_w) in KFZW/KFZWOP!
        val candLoadForTiming = if (abs(mlhfmRatio - 1.0) > 1e-4) {
            (rlTrue * mlhfmRatio).coerceIn(5.0, 500.0)
        } else rlTrue
        val baseTiming = referenceBase.kfzwAt(rpm, rlTrue) ?: 10.0
        val candTiming = calibration.kfzwAt(rpm, candLoadForTiming) ?: baseTiming
        val optTiming = calibration.kfzwopAt(rpm, rlTrue) ?: (baseTiming + 6.0)
        val knockAssessment = plant.knock.assess(rpm, rlTrue, baseTiming, candTiming, iat)

        val torqueNm = plant.dyno.predictTorqueNm(
            rpm = rpm,
            actualLoadPct = rlTrue,
            timingDeg = candTiming,
            optimalTimingDeg = optTiming,
            baseTimingDeg = baseTiming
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
            pidMode = pidMode,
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
            throttleCloses = breathed < pvdksIn
        )

        return StepTransition(step, nextPvdks, nextLditv, pidMode)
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
            throttleClosesRpm = if (closing.size >= THROTTLE_CLOSES_MIN_STEPS) closing.first().rpm to closing.last().rpm else null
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
        knockAudit: List<KnockRiskAssessment>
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
        if (cm.maxOvershootMbar > 120.0) {
            out += String.format(
                java.util.Locale.ROOT,
                "Boost overshoot warning: peaks %.0f mbar above plsol — review KFLDRL/KFLDIMX.",
                cm.maxOvershootMbar
            )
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
        val candFeedForward = OptimizerCalculator.detectBoostControlMode(
            candidate.kfldimx, candidate.kfldrl
        ) == OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
        if (cm.dominantBottleneck == Me7Simulator.ErrorSource.BOOST_SHORTFALL &&
            (cm.windupPctOfPull > 35.0 || (candFeedForward && cm.meanAbsBoostErrorMbar > 80.0))
        ) {
            if (candFeedForward) {
                out += "Feed-forward pre-control active (uniform KFLDIMX): adjust KFLDRL duty cells rather than raising KFLDIMX to reach target boost."
            } else {
                out += String.format(
                    java.util.Locale.ROOT,
                    "I-term clamped at KFLDIMX for %.0f%% of pull with boost shortfall — raise KFLDIMX or check turbo headroom.",
                    cm.windupPctOfPull
                )
            }
        }
        if (cm.worstLeanLambdaError > 0.04) {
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
