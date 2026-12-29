package domain.model.simulator.replay

import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.fuel.PortInjection
import domain.model.simulator.plant.BoostController
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.LoggedWotPull
import ecu.api.EcuSimulatorAdapter

/** What the ECU half works out at one log row; NaN where the row or the BIN does not give what it takes. */
data class EcuReplayRow(
    val requestedLoadPct: Double = Double.NaN,
    val manifoldRequestMbar: Double = Double.NaN,
    val boostRequestMbar: Double = Double.NaN,
    val wgdcPct: Double = Double.NaN,
    /** Before knock retard. */
    val sparkDeg: Double = Double.NaN,
    val lambdaTarget: Double = Double.NaN,
    val portInjectionMs: Double = Double.NaN
)

/**
 * The ECU half alone: a logged pull's sensor readings go through the functions of one BIN, and what comes out is compared
 * with what the real ECU logged. No engine model takes part, and no logged output is fed back in.
 */
object EcuReplay {

    /** Logged duty under this all pull means the ECU does not drive the wastegate. */
    private const val DRIVEN_DUTY_PCT = 5.0

    /**
     * [calibration] is the BIN that ran [pull]. [referenceBase] is the revision before it and [earlierTarget] the lambda
     * target its logs show over engine speed, which a family without a target of its own in the BIN moves by the change.
     */
    fun run(
        pull: LoggedWotPull,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        earlierTarget: (rpm: Double) -> Double,
        adapter: EcuSimulatorAdapter = ecu.registry.EcuModules.forPlatform(calibration.platform).simulator
    ): List<EcuReplayRow> {
        val module = ecu.registry.EcuModules.forPlatform(calibration.platform)
        val ecu = adapter as SimulatedEcu
        val me7Cal = calibration.toMe7CalibrationSet()
        // A controller of its own for every pull, moving on by the log's time.
        val controller = BoostController(ecu.boostControllerCycleMs / 1000.0)
        var controlledAt = Double.NaN
        val dual = module.workflow.capabilities.hasDualInjection

        return pull.samples.map { s ->
            // The requests do not depend on the pressure; the boost controller does, and takes no stand-in for it.
            val pressure = s.observed.prePressureMbar
            val setpoints = adapter.setpointsFromSensors(
                EcuSimulatorAdapter.SensorInputs(
                    rpm = s.rpm,
                    baroMbar = s.baroMbar,
                    iatC = s.iatC,
                    coolantC = s.coolantC,
                    pressureMbar = pressure,
                    camAngleDeg = s.camAngleDeg.takeIf { it.isFinite() },
                    knockFallback = s.knockFallback == true,
                    fupsrls = s.fupsrls.takeIf { it.isFinite() && it > 0.01 },
                    pbrintsMbar = s.pbrintsMbar.takeIf { it.isFinite() },
                    gear = if (s.gear in 1..7) s.gear else 3
                ),
                calibration, referenceBase, me7Cal
            )
            val wgdc = if (setpoints == null || !pressure.isFinite()) Double.NaN else {
                val dt = if (controlledAt.isFinite()) (s.timeSec - controlledAt).coerceAtLeast(0.0) else 0.0
                controlledAt = s.timeSec
                ClosedLoopEngineSimulator.boostDuty(
                    controller, adapter, module.physics, calibration, s.rpm, setpoints.boostMbar, pressure, s.baroMbar,
                    s.iatC, s.coolantC, dt, externalBoostControl = false
                ).wgdcPct
            }

            val load = s.actualLoadPct
            var spark = Double.NaN
            var target = Double.NaN
            if (load.isFinite()) {
                spark = ecu.ignition(
                    IgnitionRequest(s.rpm, load, s.camFactor.takeIf { it.isFinite() }, s.iatC, s.coolantC, calibration)
                ).beforeKnockDeg
                if (calibration.kfzw == null) spark = Double.NaN
                val egt = s.egtC.takeIf { it.isFinite() } ?: SimulatorDefaults.estimatedExhaustTempC(s.rpm, load)
                val ofTheBin = calibration.targetLambdaAt(s.rpm, load, egt)
                target = if (adapter.lambdaTargetFromBin) ofTheBin ?: Double.NaN else {
                    val before = referenceBase.targetLambdaAt(s.rpm, load, egt)
                    earlierTarget(s.rpm) + if (ofTheBin != null && before != null) ofTheBin - before else 0.0
                }
            }

            EcuReplayRow(
                requestedLoadPct = setpoints?.requestedLoadPct ?: Double.NaN,
                manifoldRequestMbar = setpoints?.manifoldMbar ?: Double.NaN,
                boostRequestMbar = setpoints?.boostMbar ?: Double.NaN,
                wgdcPct = wgdc,
                sparkDeg = spark,
                lambdaTarget = target,
                portInjectionMs = if (ecu.injectsOnPort) portTime(s, calibration, target, dual) else Double.NaN
            )
        }
    }

    private fun portTime(s: EngineLogSample, calibration: EcuCalibrationSnapshot, target: Double, dual: Boolean): Double {
        // Every input of the pulse has to be in the log: a stood-in trim or battery would be scored as the ECU's.
        if (!target.isFinite() || !s.stftFactor.isFinite() || !s.batteryVolts.isFinite() || !s.actualLoadPct.isFinite()) return Double.NaN
        val share = if (!dual) 1.0
        else s.pfiShareFrac.takeIf { it.isFinite() } ?: calibration.pfiShareAt(s.rpm, s.actualLoadPct) ?: return Double.NaN
        return PortInjection.at(
            calibration = calibration,
            krkteMsPerPct = if (dual) calibration.krktePfi else calibration.effectiveKrkte,
            rpm = s.rpm,
            loadPct = s.actualLoadPct,
            targetLambda = target,
            trimFactor = s.stftFactor * (s.ltftFactor.takeIf { it.isFinite() } ?: 1.0),
            batteryVolts = s.batteryVolts,
            share = share,
            useFkkvs = !dual
        ).timeMs
    }

    /** The pull's error per [EcuSignal.key]. */
    fun errors(pull: LoggedWotPull, rows: List<EcuReplayRow>): Map<String, Double> {
        val logged = logged(pull)
        return EcuSignal.entries.mapNotNull { signal ->
            ReplayErrors.rmse(pull.samples, { modelled(signal, rows[it]) }, { logged(signal, pull.samples[it]) })
                ?.let { signal.key to it }
        }.toMap()
    }

    /**
     * The rows each signal's error rests on; a signal without an error has no entry. The duty also rests on the rows the
     * boost controller ran over before its last scored one, whose I-part it carries.
     */
    fun rowsBehind(pull: LoggedWotPull, rows: List<EcuReplayRow>): Map<EcuSignal, List<Int>> {
        val logged = logged(pull)
        return EcuSignal.entries.mapNotNull { signal ->
            val scored = ReplayErrors.scoredRows(pull.samples, { modelled(signal, rows[it]) }, { logged(signal, pull.samples[it]) })
            if (scored.size < ReplayErrors.MIN_PAIRS) return@mapNotNull null
            signal to if (signal != EcuSignal.WASTEGATE_DUTY) scored
            else (0..scored.last()).filter { modelled(signal, rows[it]).isFinite() }
        }.toMap()
    }

    private fun logged(pull: LoggedWotPull): (EcuSignal, EngineLogSample) -> Double {
        val driven = pull.samples.any { it.wgdcPct > DRIVEN_DUTY_PCT }
        return { signal, s ->
            when (signal) {
                EcuSignal.REQUESTED_LOAD -> s.observed.requestedLoadPct.takeIf { it.isFinite() } ?: s.observed.limitLoadPct
                EcuSignal.MANIFOLD_REQUEST -> s.observed.manifoldRequestMbar
                EcuSignal.BOOST_REQUEST -> s.observed.boostRequestMbar
                EcuSignal.WASTEGATE_DUTY -> if (driven) s.wgdcPct else Double.NaN
                EcuSignal.SPARK -> if (s.knockLogged) s.timingDeg + s.meanKnockRetardDeg else Double.NaN
                EcuSignal.LAMBDA_TARGET -> s.targetLambda
                EcuSignal.PORT_INJECTION -> s.observed.portPulseMs
            }
        }
    }

    private fun modelled(signal: EcuSignal, row: EcuReplayRow): Double = when (signal) {
        EcuSignal.REQUESTED_LOAD -> row.requestedLoadPct
        EcuSignal.MANIFOLD_REQUEST -> row.manifoldRequestMbar
        EcuSignal.BOOST_REQUEST -> row.boostRequestMbar
        EcuSignal.WASTEGATE_DUTY -> row.wgdcPct
        EcuSignal.SPARK -> row.sparkDeg
        EcuSignal.LAMBDA_TARGET -> row.lambdaTarget
        EcuSignal.PORT_INJECTION -> row.portInjectionMs
    }
}
