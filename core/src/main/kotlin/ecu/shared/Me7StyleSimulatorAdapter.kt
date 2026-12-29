package ecu.shared

import domain.model.logplotter.VehicleDynoProfile
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.IgnitionAngles
import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.coverage.SimulatorInput.*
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
    private val applyKftarx: Boolean = true,
    /** 20 ms for a family whose function description has not been read (Motronic). */
    override val boostControllerCycleMs: Double = 20.0
) : EcuSimulatorAdapter, SimulatedEcu {

    override fun inputs(): List<SimulatorInput> = SHARED_INPUTS.filter { applyKftarx || it != SimulatorInput.KFTARX }

    /** Listed, but not read from the BIN: no function description of this family has been checked for them. */
    override fun unread(): Set<SimulatorInput> = UNCHECKED_INPUTS

    override fun ignition(request: IgnitionRequest): IgnitionAngles {
        val base = request.calibration.kfzwAt(request.rpm, request.loadPct) ?: SimulatorDefaults.KFZW_DEG
        return IgnitionAngles(base, SimulatorDefaults.WARM_UP_DEG, base, request.calibration.kfzwopAt(request.rpm, request.loadPct))
    }

    override val supported: Boolean = true
    override val wotWidebandClosedLoop: Boolean = false
    override val maxWgdcPct: Double = SimulatorDefaults.ME7_MAX_WGDC_PCT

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
    ): EcuSimulatorAdapter.TargetLoadResult = loadCeiling(
        rpm, iatC, calibration, referenceBase, plant.airflow.knockFallbackAt(rpm), conditions.targetLoadOverridePct,
        if (plant.airflow.hasLoggedWotRlsol) plant.airflow.baselineWotLoadAt(rpm) else null
    )

    private fun candidateLoadTarget(rpm: Double, iatC: Double, calibration: EcuCalibrationSnapshot, fallback: Boolean): Double? {
        // Under the knock fallback LDRXNZK and KFTARXZK stand in for LDRXN and KFTARX (me7-raw.txt:141860-141892).
        val rawCandLdrxn = (if (fallback) calibration.ldrxnzkAt(rpm) else null) ?: calibration.ldrxnAt(rpm)
        return if (rawCandLdrxn != null && applyKftarx) {
            val kftarxScale = (if (fallback) calibration.kftarxzkAt(rpm, iatC) else null)
                ?: calibration.kftarxAt(rpm, iatC) ?: SimulatorDefaults.KFTARX
            rawCandLdrxn * kftarxScale
        } else rawCandLdrxn
    }

    private fun loadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        fallback: Boolean,
        overridePct: Double?,
        loggedBaselineLoad: Double?
    ): EcuSimulatorAdapter.TargetLoadResult {
        val candLdrxn = candidateLoadTarget(rpm, iatC, calibration, fallback)
        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)

        var torqueCapped = false
        val uncappedTarget = when {
            overridePct != null -> overridePct
            candLdrxn != null -> candLdrxn
            loggedBaselineLoad != null -> {
                val irlScale = if (baseIrlMax != null && candIrlMax != null && baseIrlMax > 20.0) {
                    (candIrlMax / baseIrlMax).coerceIn(0.6, 1.8)
                } else 1.0
                loggedBaselineLoad * irlScale
            }
            candIrlMax != null -> candIrlMax
            else -> SimulatorDefaults.TARGET_LOAD_PCT
        }.coerceIn(40.0, 480.0)

        val enforceMe7TorqueCap = candLdrxn != null ||
            overridePct != null ||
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
        return pressures(
            rpm, rlsol, pvdksIn, baroMbar, iatC, cltC, calibration, me7Cal, plant.airflow.camAngleAt(rpm), veScale,
            conditions.targetLoadOverridePct == null
        )
    }

    private fun pressures(
        rpm: Double,
        rlsol: Double,
        pvdksIn: Double,
        baroMbar: Double,
        iatC: Double,
        cltC: Double,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        camDeg: Double?,
        /** What stands in for KFURL where the BIN has none. */
        veScale: Double,
        applyCeiling: Boolean
    ): EcuSimulatorAdapter.TargetPressureResult {
        val ecuKfurl = if (calibration.kfurl != null) {
            me7Cal.kfurlAt(rpm, camDeg)
        } else {
            me7Cal.kfurlAt(rpm, camDeg) * veScale
        }
        val rawPssol = Plsol.pssol(
            pu = baroMbar,
            ps = pvdksIn.coerceAtLeast(100.0),
            tans = iatC,
            tmot = cltC,
            kfurl = ecuKfurl,
            rlsol = rlsol,
            kfprg = me7Cal.kfprgAt(rpm, camDeg),
            fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm),
            ftbr = calibration.ftbrAt(rpm, rlsol, iatC, cltC)
        ).coerceIn(baroMbar, 5500.0)
        // plsol = pssol / vpsspls_w, and vpsspls_w comes from KFVPDKSD/E: 1 with the throttle open under boost
        // (logs: pssol_w / plsol_w 1.000, 10th to 90th percentile 1.000 to 1.003).
        var plsol = rawPssol

        if (applyCeiling) {
            var pressureCeiling = 5500.0
            calibration.kfldhbnAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            if (plsol > pressureCeiling) {
                plsol = pressureCeiling.coerceAtLeast(baroMbar)
            }
        }
        return EcuSimulatorAdapter.TargetPressureResult(plsol = plsol, pssol = plsol, ecuKfurl = ecuKfurl)
    }

    override fun setpointsFromSensors(
        inputs: EcuSimulatorAdapter.SensorInputs,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet
    ): EcuSimulatorAdapter.Setpoints? {
        if (candidateLoadTarget(inputs.rpm, inputs.iatC, calibration, inputs.knockFallback) == null) return null
        val load = loadCeiling(inputs.rpm, inputs.iatC, calibration, referenceBase, inputs.knockFallback, null, null).rlsol
        val pressure = pressures(
            inputs.rpm, load, inputs.pressureMbar, inputs.baroMbar, inputs.iatC, inputs.coolantC, calibration, me7Cal,
            inputs.camAngleDeg, 1.0, true
        )
        return EcuSimulatorAdapter.Setpoints(load, pressure.pssol, pressure.plsol)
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
            kfprg = me7Cal.kfprgAt(rpm, plant.airflow.camAngleAt(rpm)),
            fpbrkds = me7Cal.kfpbrkAt(trueLoadPct.coerceIn(0.0, 480.0), rpm),
            ftbr = calibration.ftbrAt(rpm, trueLoadPct, iatC, cltC),
            vpsspls = 1.0
        )
        // These families measure load with the MAF: rl_w is what the manifold model makes of the HFM's air (BGSRM,
        // me7-raw.txt:54297, 60101), so it is the air taken in as MLHFM and KFKHFM read it. rlEcu is the pressure model.
        return EcuSimulatorAdapter.MeasuredLoadResult(
            rlEcu = (baseModelRl * mlhfmRatio).coerceIn(5.0, 500.0),
            mlhfmRatio = mlhfmRatio,
            meteredLoadPct = trueLoadPct * mlhfmRatio * plant.fueling.kfkhfmRatio(referenceBase, calibration, rpm, trueLoadPct)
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

        val q0Per100 = BoschPidLaws.normalizePidGain(q0DynRaw, default = SimulatorDefaults.ME7_Q0, maxGain = 60.0)
        val q1DynPer100 = BoschPidLaws.normalizePidGain(q1DynRaw, default = SimulatorDefaults.ME7_Q1, maxGain = 40.0)
        val q2Native = BoschPidLaws.normalizePidGain(q2Raw, default = SimulatorDefaults.ME7_Q2, maxGain = 60.0)

        val ldrq0s = if (calibration.kfldrq0 == null && calibration.ldrq0s != null) {
            BoschPidLaws.normalizePidGain(calibration.ldrq0s, default = q0Per100 * SimulatorDefaults.STATIONARY_SHARE, maxGain = 30.0)
        } else {
            q0Per100 * SimulatorDefaults.STATIONARY_SHARE
        }
        val ldrq1st = if (calibration.kfldrq1 == null && calibration.ldrq1st != null) {
            BoschPidLaws.normalizePidGain(
                calibration.me7Pid1dGain(false, 'I', rpm),
                default = q1DynPer100 * SimulatorDefaults.STATIONARY_SHARE,
                maxGain = 20.0
            )
        } else {
            q1DynPer100 * SimulatorDefaults.STATIONARY_SHARE
        }
        // Past [dynamicThreshold] on overshoot the I-term is unwound by at least a share of the dynamic gain. The
        // function description has no such floor (me7-raw.txt:144361-144363): the coverage list shows it as a default.
        val effectiveStatI = if (pidMode == PidSimulator.PidMode.QUASI_STATIONARY && lde < -dynamicThreshold && prevLde <= 0.0) {
            max(ldrq1st, q1DynPer100 * SimulatorDefaults.OVERSHOOT_I_SHARE)
        } else ldrq1st

        // P = (LDRQ0 - KFLDRQ2) * lde and D = KFLDRQ2 * (change of lde), with no bound between the two gains
        // (me7-raw.txt:144361-144363).
        return physics.computePidStep(
            mode = pidMode,
            stepIndex = if (timeSec > 0.0) 1 else 0,
            lde = lde,
            previousLde = if (timeSec > 0.0) prevLde else lde,
            q0 = q0Per100,
            q1 = q1DynPer100,
            q2 = q2Native,
            ldrq0s = ldrq0s,
            ldrq1st = effectiveStatI,
            dtMs = dtSec * 1000.0,
            referenceCycleMs = boostControllerCycleMs
        )
    }

    companion object {
        /** What the shared ME7-style chain reads. */
        val SHARED_INPUTS: List<SimulatorInput> = listOf(
                LDRXN, KFTARX, KFMIRL, KFMIOP, LDRXNZK, KFTARXZK,
                KFLDHBN, KFURL, KFPRG, KFPBRK, KFFWTBR, FWFTBRTA, KFVPDKSD, CAM_ANGLE,
                KFLDRL, KFLDIMX, LDIATA, KFLDIOPU, LDDIMXN, LDDIMNN, TVLDMX, LIMIT_ADAPTATION,
                UMDYLDR, KFLDRQ0, KFLDRQ1, KFLDRQ2, LDRQ0S, LDRQ1ST, OVERSHOOT_I_FLOOR, KFDLULS, TULV1,
                MLHFM, KRKTE, TVUB, FKKVS, KFKHFM, LAMFA, KFLBTS, TABGBTS, EXHAUST_TEMPERATURE,
                KFZW, KFZW2, KFZWOP, KFZWOP2, KFZWWLNM, KFZWWLRL, FZWWLRLN, CAM_FACTOR,
                TORQUE_INTERVENTIONS, LATE_LIMIT, EGR_LAMBDA_TIMING, BANK2_OFFSET, CONTINUOUS_CAM
            )

        private val UNCHECKED_INPUTS: Set<SimulatorInput> = setOf(
                LDRXNZK, KFTARXZK, UMDYLDR, KFLDIOPU, LDDIMXN, LDDIMNN, TVLDMX, KFDLULS, TULV1,
                KFZW2, KFZWOP2, KFZWWLNM, KFZWWLRL, FZWWLRLN
            )
    }
}
