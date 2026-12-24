package ecu.shared

import domain.model.logplotter.VehicleDynoProfile
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.SimulationConditions
import domain.model.simulator.plant.interpolateGrid
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import kotlin.math.max
import kotlin.math.min

/**
 * Reusable ME7-style closed-loop simulator adapter (`LDRXN * KFTARX` load ceiling,
 * `KFMIOP <-> KFMIRL` torque cap, `KFURL`/`KFPRG`/`KFPBRK` pressure conversion,
 * `KFLDHBN` compressor ratio cap, and MAF `MLHFM`-scaled `rl_w` measurement) shared by
 * `:ecu-me7`, `:ecu-med9`, and `:ecu-motronic`.
 */
open class Me7StyleSimulatorAdapter(
    override val defaultProfileResourcePath: String = "/profiles/MBox.mxtprofile.json",
    override val defaultLogPlotterPreset: VehicleDynoProfile = VehicleDynoProfile.B5_S4,
    private val applyKftarx: Boolean = true
) : EcuSimulatorAdapter {

    override val supported: Boolean = true
    override val wotWidebandClosedLoop: Boolean = false
    override val maxWgdcPct: Double = 95.0

    override fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double? =
        snapshot.krkte ?: snapshot.krktePfi ?: snapshot.krkteGdi

    override fun defaultGearRatios(): DoubleArray = BoschPidLaws.B5_S4_01E_GEAR_RATIOS

    override fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): EcuSimulatorAdapter.TargetLoadResult {
        val rawCandLdrxn = calibration.ldrxnAt(rpm)
        val candLdrxn = if (rawCandLdrxn != null && applyKftarx) {
            val kftarxScale = calibration.kftarxAt(rpm, iatC) ?: 1.0
            rawCandLdrxn * kftarxScale
        } else rawCandLdrxn

        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)

        var torqueCapped = false
        val uncappedTarget = when {
            conditions.targetLoadOverridePct != null -> conditions.targetLoadOverridePct
            candLdrxn != null -> candLdrxn
            plant.airflow.hasLoggedWotRlsol -> {
                val baseWot = plant.airflow.baselineWotLoadAt(rpm)
                val irlScale = if (baseIrlMax != null && candIrlMax != null && baseIrlMax > 20.0) {
                    (candIrlMax / baseIrlMax).coerceIn(0.6, 1.8)
                } else 1.0
                baseWot * irlScale
            }
            candIrlMax != null -> candIrlMax
            else -> 185.0
        }.coerceIn(40.0, 480.0)

        val enforceMe7TorqueCap = candLdrxn != null ||
            conditions.targetLoadOverridePct != null ||
            (baseIrlMax != null && candIrlMax != null && candIrlMax < baseIrlMax * 0.98)

        var rlsol = uncappedTarget
        if (enforceMe7TorqueCap && candIrlMax != null && candIrlMax < uncappedTarget * 0.97 && rpm >= 3000.0) {
            rlsol = candIrlMax
            torqueCapped = true
        }
        val iopMaxAxis = calibration.kfmiopMaxLoadAxis()
        if (enforceMe7TorqueCap && iopMaxAxis != null && calibration.kfmiop != null && calibration.kfmirl != null && rpm >= 3200.0) {
            val maxTqFromIop = calibration.kfmiopAt(rpm, min(uncappedTarget, iopMaxAxis))
            if (maxTqFromIop != null && maxTqFromIop > 0.0) {
                val loadFromIopTq = calibration.kfmirlAt(rpm, maxTqFromIop)
                if (loadFromIopTq != null && loadFromIopTq < rlsol * 0.95) {
                    rlsol = loadFromIopTq
                    torqueCapped = true
                }
            }
        }

        return EcuSimulatorAdapter.TargetLoadResult(
            rlsol = rlsol,
            uncappedTarget = uncappedTarget,
            torqueCapped = torqueCapped
        )
    }

    override fun computeTargetPressures(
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
    ): EcuSimulatorAdapter.TargetPressureResult {
        val veScale = interpolateGrid(plant.airflow.rpmGrid, plant.airflow.veScaleByRpm, rpm).coerceIn(0.50, 1.85)
        val ecuKfurl = if (calibration.kfurl != null) {
            me7Cal.kfurlAt(rpm)
        } else {
            me7Cal.kfurlAt(rpm) * veScale
        }
        val rawPssol = Plsol.pssol(
            pu = baroMbar,
            ps = pvdksIn.coerceAtLeast(100.0),
            tans = iatC,
            tmot = cltC,
            kfurl = ecuKfurl,
            rlsol = rlsol,
            kfprg = me7Cal.kfprgAt(rpm),
            fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm),
            ftbr = calibration.ftbrAt(rpm, rlsol, iatC, cltC)
        ).coerceIn(baroMbar, 5500.0)
        // plsol = pssol / vpsspls_w, and vpsspls_w comes from KFVPDKSD/E: 1 with the throttle open under boost
        // (logs: pssol_w / plsol_w 1.000, 10th to 90th percentile 1.000 to 1.003).
        var plsol = rawPssol

        if (conditions.targetLoadOverridePct == null) {
            var pressureCeiling = 5500.0
            calibration.kfldhbnAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            if (plsol > pressureCeiling) {
                plsol = pressureCeiling.coerceAtLeast(baroMbar)
            }
        }
        return EcuSimulatorAdapter.TargetPressureResult(plsol = plsol, pssol = plsol, ecuKfurl = ecuKfurl)
    }

    override fun computeEcuMeasuredLoad(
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
    ): EcuSimulatorAdapter.MeasuredLoadResult {
        val mlhfmRatio = plant.fueling.mlhfmAirflowRatio(referenceBase, calibration, airflowKgH)
        val baseModelRl = Rlsol.rlsol(
            pu = baroMbar,
            ps = actualPressureMbar.coerceAtLeast(100.0),
            tans = iatC,
            tmot = cltC,
            kfurl = ecuKfurl,
            plsol = actualPressureMbar.coerceAtLeast(100.0),
            kfprg = me7Cal.kfprgAt(rpm),
            fpbrkds = me7Cal.kfpbrkAt(trueLoadPct.coerceIn(0.0, 480.0), rpm),
            ftbr = calibration.ftbrAt(rpm, trueLoadPct, iatC, cltC),
            vpsspls = 1.0
        )
        return EcuSimulatorAdapter.MeasuredLoadResult(
            rlEcu = (baseModelRl * mlhfmRatio).coerceIn(5.0, 500.0),
            mlhfmRatio = mlhfmRatio
        )
    }

    override fun computeClosedLoopPidStep(
        pidMode: PidSimulator.PidMode,
        timeSec: Double,
        dtSec: Double,
        rpm: Double,
        lde: Double,
        prevLde: Double,
        dynamicThreshold: Double,
        calibration: EcuCalibrationSnapshot,
        physics: EcuPhysicsModel
    ): EcuPhysicsModel.PidStepResult {
        // Always read dynamic Q0/Q1 (2D KFLDRQ0/1 or 1D LDRQ0DY/LDRQ1DY) separately from stationary
        // LDRQ0S/LDRQ1ST so stationary fallbacks and LDEIAU overboost pullback stay coupled to dynamic gains.
        val q0DynRaw = calibration.pidGainAt(calibration.kfldrq0, rpm, lde)
            ?: calibration.me7Pid1dGain(true, 'P', rpm)
        val q1DynRaw = calibration.pidGainAt(calibration.kfldrq1, rpm, lde)
            ?: calibration.me7Pid1dGain(true, 'I', rpm)
        val q2Raw = calibration.pidGainAt(calibration.kfldrq2, rpm, lde)

        val q0Per100 = BoschPidLaws.normalizePidGain(q0DynRaw, default = 5.5, maxGain = 60.0)
        val q1DynPer100 = BoschPidLaws.normalizePidGain(q1DynRaw, default = 4.5, maxGain = 40.0)
        val q2Native = BoschPidLaws.normalizePidGain(q2Raw, default = 0.6, maxGain = 60.0)

        val ldrq0s = if (calibration.kfldrq0 == null && calibration.ldrq0s != null) {
            BoschPidLaws.normalizePidGain(calibration.ldrq0s, default = q0Per100 * 0.35, maxGain = 30.0)
        } else {
            q0Per100 * 0.35
        }
        val ldrq1st = if (calibration.kfldrq1 == null && calibration.ldrq1st != null) {
            BoschPidLaws.normalizePidGain(
                calibration.me7Pid1dGain(false, 'I', rpm),
                default = q1DynPer100 * 0.35,
                maxGain = 20.0
            )
        } else {
            q1DynPer100 * 0.35
        }
        // Bosch FR LDEIAU overboost pullback: once prevLde <= 0 and overshoot exceeds -dynamicThreshold,
        // unwind lditv using dynamic Q1 instead of staying pinned on gentle stationary LDRQ1ST.
        val effectiveStatI = if (pidMode == PidSimulator.PidMode.QUASI_STATIONARY && lde < -dynamicThreshold && prevLde <= 0.0) {
            max(ldrq1st, q1DynPer100 * 0.5)
        } else ldrq1st

        // Velocity-form ME7: keep D-term full q2Native while preventing (Q0 - Q2) P-term inversion
        // on stock BINs where KFLDRQ2 exceeds LDRQ0DY at mid-RPM.
        val clampedQ2ForVelocityP = min(q2Native, q0Per100 * 0.6)
        val baseStep = physics.computePidStep(
            mode = pidMode,
            stepIndex = if (timeSec > 0.0) 1 else 0,
            lde = lde,
            previousLde = if (timeSec > 0.0) prevLde else lde,
            q0 = q0Per100,
            q1 = q1DynPer100,
            q2 = clampedQ2ForVelocityP,
            ldrq0s = ldrq0s,
            ldrq1st = effectiveStatI,
            dtMs = dtSec * 1000.0,
            referenceCycleMs = 20.0
        )
        val fullD = if (pidMode == PidSimulator.PidMode.DYNAMIC && timeSec > 0.0 && q2Native > clampedQ2ForVelocityP) {
            val dtScale = (20.0 / (dtSec * 1000.0)).coerceIn(0.1, 4.0)
            q2Native * (lde - prevLde) * dtScale / 100.0
        } else baseStep.ldrdtv
        return EcuPhysicsModel.PidStepResult(baseStep.ldptv, baseStep.deltaLditv, fullD)
    }
}
