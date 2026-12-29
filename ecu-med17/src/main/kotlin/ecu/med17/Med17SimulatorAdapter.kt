package ecu.med17

import domain.math.map.Map3d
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
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulationConditions
import domain.model.simulator.plant.interpolateGrid
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.shared.BoschPidLaws
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Closed-loop simulator adapter for Bosch MED17.x.
 *
 * Implements MED17's torque ceiling (`KLMDMXNMOT`/`KFMDRLMXNMOT` -> `KFLMIRL`, `KFRLXTSRN`),
 * native `psrs_w = rl / fupsrls_w + pbrints_w` + DS1 direct boost targets + `KFVNTUXS`/`KFVVTVATU`/`PVDSRXABS`,
 * speed-density `rl_w` estimation, 100% max WGDC, and wideband closed-loop WOT lambda.
 */
object Med17SimulatorAdapter : EcuSimulatorAdapter, SimulatedEcu {

    override val boostControllerCycleMs: Double = 50.0

    override fun inputs(): List<SimulatorInput> = listOf(
            LDRXN, KFMIRL, KFMIOP, KLMDMXNMOT, KFMDRLMXNMOT, KFRLXTSRN, MDNORM,
            KFLDHBN, KFVNTUXS, KFVVTVATU, PVDSRXABS, DS1_BOOST_TARGET, KFURL, KFPRG, KFPBRK, FUPSRLS, PBRINTS, CAM_ANGLE,
            KFLDRL, KFLDIMX, LDIATA, KFLDIOPU, KFLDIWL, KFLDIBS, CWLDIMX, COOLANT_TEMPERATURE, BATTERY_VOLTAGE,
            LDDIMXN, LDDIMNN, TVLDMX, LIMIT_ADAPTATION,
            UMDYLDR, KFLDRQ0, KFLDRQ1, KFLDRQ2, LDRQ0S, LDRQ1ST,
            KRKTE, TVUB, RKW, PFI_SPLIT, INJECTION_TIME, LAMFA, KFLBTS, TABGBTS, EXHAUST_TEMPERATURE,
            KFZW, KFZW2, KFZWOP, KFZWOP2, TORQUE_INTERVENTIONS, LATE_LIMIT, EGR_LAMBDA_TIMING, BANK2_OFFSET, CONTINUOUS_CAM
        )

    /** The quasi-stationary gains stay coupled to the dynamic ones, and ignition is one KFZW lookup. */
    override fun unread(): Set<SimulatorInput> =
        setOf(SimulatorInput.LDRQ0S, SimulatorInput.LDRQ1ST, SimulatorInput.KFZW2, SimulatorInput.KFZWOP2)

    /** MED17's KFLDIOPU is large at sea level and KFLDIWL takes it off again. */
    override fun kfldiopuStandaloneAllowed(kfldiopu: Map3d): Boolean = false

    /**
     * With `fupsrls_w` the request comes from it and `pbrints_w`, not from KFURL, KFPRG and KFPBRK; without it from
     * those, not `pbrints_w`; and a DS1 boost target stands in for either.
     */
    override fun bypassedInputs(
        snapshot: EcuCalibrationSnapshot, fupsrlsOnEveryRow: Boolean, fupsrlsOnAnyRow: Boolean
    ): Set<SimulatorInput> {
        val modelled = setOf(SimulatorInput.KFURL, SimulatorInput.KFPRG, SimulatorInput.KFPBRK, SimulatorInput.CAM_ANGLE)
        return when {
            snapshot.ds1BoostTarget != null -> modelled + SimulatorInput.FUPSRLS + SimulatorInput.PBRINTS
            fupsrlsOnEveryRow -> modelled
            !fupsrlsOnAnyRow -> setOf(SimulatorInput.PBRINTS)
            else -> emptySet()
        }
    }

    override fun nameOf(input: SimulatorInput): String = when (input) {
        SimulatorInput.KFMIRL -> "KFLMIRL"
        SimulatorInput.KFMIOP -> "KFLMIOP"
        SimulatorInput.LDRQ0S -> "LDRQ0ST"
        // The port side is modelled from KRKATE; the direct side is not.
        SimulatorInput.INJECTION_TIME -> "injection time (direct)"
        else -> input.boschName
    }

    override fun defaultTextOf(input: SimulatorInput): String? = when (input) {
        SimulatorInput.KFLDIMX, SimulatorInput.TVLDMX -> "${SimulatorDefaults.MED17_MAX_WGDC_PCT} %"
        SimulatorInput.KFLDRQ0 -> "${SimulatorDefaults.MED17_Q0} %/100 hPa"
        SimulatorInput.KFLDRQ1 -> "${SimulatorDefaults.MED17_Q1} %/100 hPa"
        SimulatorInput.KFLDRQ2 -> "${SimulatorDefaults.MED17_Q2} %/100 hPa"
        else -> input.defaultText
    }

    override fun ignition(request: IgnitionRequest): IgnitionAngles {
        val base = request.calibration.kfzwAt(request.rpm, request.loadPct) ?: SimulatorDefaults.KFZW_DEG
        return IgnitionAngles(base, SimulatorDefaults.WARM_UP_DEG, base, request.calibration.kfzwopAt(request.rpm, request.loadPct))
    }

    override val supported: Boolean = true
    override val wotWidebandClosedLoop: Boolean = true
    override val maxWgdcPct: Double = SimulatorDefaults.MED17_MAX_WGDC_PCT
    override val defaultProfileResourcePath: String = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    override val defaultLogPlotterPreset: VehicleDynoProfile = VehicleDynoProfile.RS3_8V

    override fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double? =
        snapshot.krktePfi ?: snapshot.krkteGdi ?: snapshot.krkte

    override fun defaultGearRatios(): DoubleArray = Med17PhysicsModel.defaultGearRatios

    override fun baseLoadCeilingPct(
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        refIatC: Double,
        gear: Int
    ): Double? {
        val tqLim = calibration.med17MaxTorquePctAt(rpm, gear)
        val fromTq = tqLim?.let { calibration.kfmirlAt(rpm, it) }
        val fromTemp = calibration.kfrlxtsrnAt(rpm, refIatC)
        return listOfNotNull(fromTq, fromTemp).minOrNull()
    }

    override fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): EcuSimulatorAdapter.TargetLoadResult = loadCeiling(
        rpm, iatC, calibration, referenceBase, conditions.gear, conditions.targetLoadOverridePct,
        if (plant.airflow.hasLoggedWotRlsol) plant.airflow.baselineWotLoadAt(rpm) else null
    )

    private fun loadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        gear: Int,
        overridePct: Double?,
        loggedBaselineLoad: Double?
    ): EcuSimulatorAdapter.TargetLoadResult {
        val candLdrxn = calibration.ldrxnAt(rpm)
        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)
        val med17TqLimPct = calibration.med17MaxTorquePctAt(rpm, gear)
        val med17RlFromTorque = if (med17TqLimPct != null) {
            calibration.kfmirlAt(rpm, med17TqLimPct) ?: candIrlMax
        } else null
        val med17RlFromTemp = calibration.kfrlxtsrnAt(rpm, iatC)

        var torqueCapped = false
        val overrideLoad = overridePct
        var rlsol = when {
            overrideLoad != null -> overrideLoad
            med17RlFromTorque != null || med17RlFromTemp != null -> {
                val tqRl = med17RlFromTorque ?: Double.POSITIVE_INFINITY
                val tempRl = med17RlFromTemp ?: Double.POSITIVE_INFINITY
                if (med17RlFromTorque != null && med17RlFromTemp != null && tqRl < tempRl * 0.96 && rpm >= 2800.0) {
                    torqueCapped = true
                }
                min(tqRl, tempRl)
            }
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

        val uncappedTarget = rlsol

        // Enforce KFLMIOP <-> KFLMIRL torque-structure consistency ceiling (catches unextended KFLMIOP
        // load axes or KFLMIOP rescaled for a new MDNORM without synchronizing KFLMIRL).
        if (overrideLoad == null && rpm >= 3200.0) {
            val iopCappedLoad = applyKfmiopRoundTripCap(calibration, rpm, uncappedTarget, rlsol)
            if (iopCappedLoad != null) {
                rlsol = iopCappedLoad
                torqueCapped = true
            }
        }

        return EcuSimulatorAdapter.TargetLoadResult(
            rlsol = rlsol,
            uncappedTarget = uncappedTarget,
            torqueCapped = torqueCapped
        )
    }

    private fun applyKfmiopRoundTripCap(
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        uncappedTarget: Double,
        currentRlsol: Double
    ): Double? {
        val iopMaxAxis = calibration.kfmiopMaxLoadAxis() ?: return null
        if (calibration.kfmiop == null || calibration.kfmirl == null) return null
        val maxTqFromIop = calibration.kfmiopAt(rpm, min(uncappedTarget, iopMaxAxis)) ?: return null
        if (maxTqFromIop <= 0.0) return null
        val loadFromIopTq = calibration.kfmirlAt(rpm, maxTqFromIop) ?: return null
        return if (loadFromIopTq < currentRlsol * 0.95) loadFromIopTq.coerceIn(40.0, 480.0) else null
    }

    private fun applyPressureCeilings(
        calibration: EcuCalibrationSnapshot,
        rpm: Double,
        baroMbar: Double,
        iatC: Double,
        rawPressureMbar: Double
    ): Double {
        var pressureCeiling = 5500.0
        calibration.kfldhbnAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
        calibration.kfvntuxsAt(rpm, baroMbar)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
        calibration.kfvvtvatuAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
        calibration.pvdsrxabs?.takeIf { it in 1200.0..5500.0 }?.let { absMax ->
            pressureCeiling = min(pressureCeiling, absMax)
        }
        return min(rawPressureMbar, pressureCeiling).coerceAtLeast(baroMbar)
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
            plant.airflow.med17FupsrlsAt(rpm), plant.airflow.med17PbrintsAt(rpm) ?: 0.0,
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
        veScale: Double,
        med17Fups: Double?,
        med17Pbrints: Double,
        asCalibrated: Boolean
    ): EcuSimulatorAdapter.TargetPressureResult {
        val ecuKfurl = me7Cal.kfurlAt(rpm, camDeg) * veScale

        var plsol = if (med17Fups != null) {
            val ds1Direct = if (asCalibrated) calibration.ds1BoostTargetAt(rpm) else null
            val rawMed17Ps = (rlsol / med17Fups + med17Pbrints).coerceIn(baroMbar, 5500.0)
            (ds1Direct ?: rawMed17Ps).coerceIn(baroMbar, 5500.0)
        } else {
            Plsol.pssol(
                pu = baroMbar,
                ps = pvdksIn.coerceAtLeast(100.0),
                tans = iatC,
                tmot = cltC,
                kfurl = ecuKfurl,
                rlsol = rlsol,
                kfprg = me7Cal.kfprgAt(rpm, camDeg),
                fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm)
            ).coerceIn(baroMbar, 5500.0)
        }

        if (asCalibrated) {
            plsol = applyPressureCeilings(calibration, rpm, baroMbar, iatC, plsol)
        }

        return EcuSimulatorAdapter.TargetPressureResult(plsol = plsol, pssol = plsol, ecuKfurl = ecuKfurl)
    }

    override val lambdaTargetFromBin: Boolean = true

    override fun setpointsFromSensors(
        inputs: EcuSimulatorAdapter.SensorInputs,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet
    ): EcuSimulatorAdapter.Setpoints? {
        val rpm = inputs.rpm
        val inTheBin = calibration.ldrxnAt(rpm) != null || calibration.kfrlxtsrnAt(rpm, inputs.iatC) != null ||
            calibration.med17MaxTorquePctAt(rpm, inputs.gear)?.let { calibration.kfmirlAt(rpm, it) } != null
        if (!inTheBin) return null
        val load = loadCeiling(rpm, inputs.iatC, calibration, referenceBase, inputs.gear, null, null).rlsol
        val pressure = pressures(
            rpm, load, inputs.pressureMbar, inputs.baroMbar, inputs.iatC, inputs.coolantC, calibration, me7Cal,
            inputs.camAngleDeg, 1.0, inputs.fupsrls, inputs.pbrintsMbar ?: 0.0, true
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
        val med17Fups = plant.airflow.med17FupsrlsAt(rpm)
        val med17Pbrints = plant.airflow.med17PbrintsAt(rpm) ?: 0.0
        val rlEcu = if (med17Fups != null) {
            ((actualPressureMbar.coerceAtLeast(100.0) - med17Pbrints).coerceAtLeast(0.0) * med17Fups).coerceIn(5.0, 500.0)
        } else {
            Rlsol.rlsol(
                pu = baroMbar,
                ps = actualPressureMbar.coerceAtLeast(100.0),
                tans = iatC,
                tmot = cltC,
                kfurl = ecuKfurl,
                plsol = actualPressureMbar.coerceAtLeast(100.0),
                kfprg = me7Cal.kfprgAt(rpm, plant.airflow.camAngleAt(rpm)),
                fpbrkds = me7Cal.kfpbrkAt(trueLoadPct.coerceIn(0.0, 480.0), rpm)
            ).coerceIn(5.0, 500.0)
        }
        return EcuSimulatorAdapter.MeasuredLoadResult(rlEcu = rlEcu, mlhfmRatio = 1.0)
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
        // Bosch MED17.1.62 FR (LDRPID 4.5.2): KFLDRQ0, KFLDRQ1, and KFLDRQ2 are 16-bit unsigned
        // (X * 0.005, max 327.675). Never apply ME7 <1.0 ×100 auto-scaling (small low-lde cells are
        // genuinely <1.0). KFLDRQ0 and KFLDRQ1 are in %/100 hPa (×10 into Med17PhysicsModel's /1000
        // parallel step) with T0 = 50 ms integration period; KFLDRQ2 stays unsaturated in native units.
        val maxGain = Med17PhysicsModel.defaultMaxPidGain
        val q0Native = BoschPidLaws.normalizePidGain(
            calibration.pidGainAt(calibration.kfldrq0, rpm, lde), default = SimulatorDefaults.MED17_Q0, maxGain = maxGain
        )
        val q1Native = BoschPidLaws.normalizePidGain(
            calibration.pidGainAt(calibration.kfldrq1, rpm, lde), default = SimulatorDefaults.MED17_Q1, maxGain = maxGain
        )
        val q2Native = BoschPidLaws.normalizePidGain(
            calibration.pidGainAt(calibration.kfldrq2, rpm, lde), default = SimulatorDefaults.MED17_Q2, maxGain = maxGain
        )
        return physics.computePidStep(
            mode = pidMode,
            stepIndex = if (timeSec > 0.0) 1 else 0,
            lde = lde,
            previousLde = if (timeSec > 0.0) prevLde else lde,
            q0 = q0Native * 10.0,
            q1 = q1Native * 10.0,
            q2 = q2Native,
            ldrq0s = q0Native * SimulatorDefaults.MED17_STATIONARY_FACTOR,
            ldrq1st = q1Native * SimulatorDefaults.MED17_STATIONARY_FACTOR,
            dtMs = dtSec * 1000.0,
            referenceCycleMs = boostControllerCycleMs
        )
    }

    override fun simulateStaticPoint(
        request: EcuSimulatorAdapter.StaticPointRequest
    ): EcuSimulatorAdapter.StaticPointResult {
        if (!request.useNativeModel) return super.simulateStaticPoint(request)
        val snap = request.snapshot
        val rpm = request.rpm
        val tqLimPct = snap.med17MaxTorquePctAt(rpm, request.gear)
        val rlFromTorque = tqLimPct?.let { snap.kfmirlAt(rpm, it) ?: snap.kfmirlMaxLoadAt(rpm) }
        val rlFromTemp = snap.kfrlxtsrnAt(rpm, request.iatC)
        var targetCeiling = listOfNotNull(rlFromTorque, rlFromTemp).minOrNull()
            ?: snap.kfmirlMaxLoadAt(rpm)
            ?: 191.0
        if (rpm >= 3200.0) {
            applyKfmiopRoundTripCap(snap, rpm, targetCeiling, targetCeiling)?.let { targetCeiling = it }
        }
        val effectiveLoad = minOf(request.requestedLoadPct, targetCeiling)
        val torqueLimited = effectiveLoad < request.requestedLoadPct - 0.5

        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = request.baroMbar,
            intakeTempC = request.iatC,
            coolantTempC = 96.0,
            fupsrls = request.fupsrls,
            pbrintsMbar = request.pbrintsMbar,
            useNativeMed17Model = true
        )
        val rawPsrs = (snap.ds1BoostTargetAt(rpm) ?: request.physics.loadToPressure(effectiveLoad, params))
            .coerceAtLeast(request.baroMbar)
        val plsol = applyPressureCeilings(snap, rpm, request.baroMbar, request.iatC, rawPsrs)
        val relSetpoint = (plsol - request.baroMbar).coerceAtLeast(0.0)
        val imxDuty = snap.kfldimxAt(rpm, relSetpoint, plsol)?.coerceIn(0.0, maxWgdcPct) ?: 50.0
        val predWgdc = snap.kfldrlAt(rpm, imxDuty)?.coerceIn(0.0, maxWgdcPct) ?: imxDuty
        val predLoad = request.physics.pressureToLoad(plsol, params).coerceAtLeast(0.0)
        val dominant = if (torqueLimited) Me7Simulator.ErrorSource.TORQUE_CAPPED else Me7Simulator.ErrorSource.ON_TARGET

        return EcuSimulatorAdapter.StaticPointResult(
            ldrxnTarget = targetCeiling,
            torqueLimited = torqueLimited,
            simulatedPssol = rawPsrs,
            simulatedPlsol = plsol,
            predictedWgdc = predWgdc,
            simulatedRlFromPressure = predLoad,
            kfpbrkCorrectionFactor = 1.0,
            dominantError = dominant
        )
    }

    override fun checkCalibrationWarnings(
        base: EcuCalibrationSnapshot,
        refEthanolPct: Double?
    ): List<String> {
        val eth = refEthanolPct ?: return emptyList()
        val sw = base.ds1MapSwitchLabel ?: return emptyList()
        val out = mutableListOf<String>()
        // Match Ds1MapWriteTargetPolicy thresholds (>=60% Ethanol / <=20% Gasoline; E21..E59 mid-blend silent).
        if (eth >= 60.0 && sw.startsWith("Gasoline", ignoreCase = true)) {
            out += "Logged fuel is E${String.format(Locale.ROOT, "%.0f", eth)} but simulator map switch is '$sw' — select the matching Ethanol switch slot."
        } else if (eth <= 20.0 && sw.startsWith("Ethanol", ignoreCase = true)) {
            out += "Logged fuel is E${String.format(Locale.ROOT, "%.0f", eth)} but simulator map switch is '$sw' — select the matching Gasoline switch slot."
        }
        return out
    }

    override fun formatBottleneck(source: Me7Simulator.ErrorSource): String = when (source) {
        Me7Simulator.ErrorSource.TORQUE_CAPPED -> "Torque capped (KLMDMXNMOT/KFLMIOP/KFLMIRL)"
        Me7Simulator.ErrorSource.PSSOL_WRONG -> "VE forward error (psrs_w / fupsrls_w)"
        Me7Simulator.ErrorSource.BOOST_SHORTFALL -> "Boost shortfall (KFLDRL/KFLDIMX)"
        Me7Simulator.ErrorSource.VE_MISMATCH -> "VE mismatch (fupsrls_w / pbrints_w)"
        Me7Simulator.ErrorSource.ON_TARGET -> "On target"
    }

    override fun formatTorqueCapHighlight(torqueCappedSteps: Int): String =
        "Torque structure cap detected: KLMDMXNMOT/KFLMIOP/KFLMIRL caps requested load below target on $torqueCappedSteps steps."

    override fun buildPlatformHighlights(
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        baseResult: PullSimulationResult,
        candidateResult: PullSimulationResult
    ): List<String> {
        val out = mutableListOf<String>()
        val baseMdnorm = base.mdnorm?.takeIf { it.isFinite() && it > 100.0 }
        val candMdnorm = candidate.mdnorm?.takeIf { it.isFinite() && it > 100.0 }
        if (baseMdnorm != null && candMdnorm != null && base.kfmiop != null && candidate.kfmiop != null) {
            val refLoad = minOf(
                200.0,
                base.kfmiopMaxLoadAxis() ?: 200.0,
                candidate.kfmiopMaxLoadAxis() ?: 200.0
            ).coerceAtLeast(80.0)
            val baseIop = base.kfmiopAt(5000.0, refLoad)
            val candIop = candidate.kfmiopAt(5000.0, refLoad)
            if (baseIop != null && candIop != null && baseIop > 5.0 && candIop > 5.0) {
                val baseNm = baseIop / 100.0 * baseMdnorm
                val candNm = candIop / 100.0 * candMdnorm
                val driftRatio = (candNm / baseNm) - 1.0
                if (abs(driftRatio) > 0.12) {
                    out += String.format(
                        Locale.ROOT,
                        "MDNORM/KFLMIOP torque-model mismatch: ECU modeled torque shifts %+.0f%% (%.0f -> %.0f Nm at %.0f%% load) — rescale KFLMIOP and KFLMIRL together with MDNORM to preserve DSG/torque-monitor calibration.",
                        driftRatio * 100.0, baseNm, candNm, refLoad
                    )
                }
            }
        }
        return out
    }
}
