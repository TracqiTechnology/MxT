package domain.model.simulator.replay

import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.fuel.MafSensor
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.KnockHistory
import domain.model.simulator.plant.LoggedWotPull
import kotlin.math.roundToInt

/** The 500 rpm band index [KnockHistory] groups a pull's knock retard by. */
internal fun speedBand(rpm: Double): Int = (rpm / KnockHistory.CELL_RPM).roundToInt()

/** Peak logged knock retard per 500 rpm band in [pull]. */
internal fun bandMaxRetard(pull: LoggedWotPull): Map<Int, Double> =
    pull.samples.filter { it.knockLogged && it.maxKnockRetardDeg.isFinite() }
        .groupBy { speedBand(it.rpm) }
        .mapValues { (_, rows) -> rows.maxOf { it.maxKnockRetardDeg } }

/** What the engine half works out at one log row; NaN where a command it depends on is not logged. */
data class EngineReplayRow(
    /** Before the throttle, hPa abs. */
    val boostMbar: Double = Double.NaN,
    val loadPct: Double = Double.NaN,
    val airflowGs: Double = Double.NaN,
    val lambda: Double = Double.NaN,
    /** The most retard of a cylinder to expect, positive °KW. */
    val knockRetardDeg: Double = Double.NaN,
    val mafVoltage: Double = Double.NaN
)

/**
 * The engine half alone: the engine model fitted on earlier drives is given the duty, ignition and fuel the ECU commanded,
 * at the logged engine speed, time, throttle and ambient. Its pressure is seeded from the first row and from there on
 * follows from the duty, not from any sensor or controller.
 */
object EngineReplay {

    fun run(
        pull: LoggedWotPull,
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot
    ): List<EngineReplayRow> {
        val ecu = ecu.registry.EcuModules.forPlatform(calibration.platform).simulator as SimulatedEcu
        val samples = pull.samples
        // The seed is a state to start from, not a score: with the plate open the merged pressure will do where the one
        // before the throttle is not logged.
        var pressure = samples.firstOrNull()?.let { first ->
            first.observed.prePressureMbar.takeIf { it.isFinite() }
                ?: first.actualMapMbar.takeIf { first.throttleOpen } ?: Double.NaN
        } ?: Double.NaN

        return samples.mapIndexed { i, s ->
            // The first row is the seed: nothing is scored on it.
            if (i == 0) return@mapIndexed EngineReplayRow()
            val before = samples[i - 1]
            val dt = (s.timeSec - before.timeSec).coerceAtLeast(0.0)
            pressure = if (pressure.isFinite() && before.wgdcPct.isFinite()) {
                plant.turbo.nextAbsPressure(pressure, s.rpm, before.wgdcPct, s.baroMbar, s.iatC, dt)
            } else Double.NaN
            if (!pressure.isFinite()) return@mapIndexed EngineReplayRow(knockRetardDeg = Double.NaN)
            // At part throttle the cylinders do not see this pressure, so only the pressure is compared there.
            if (s.throttlePct.isFinite() && !s.throttleOpen) return@mapIndexed EngineReplayRow(boostMbar = pressure)

            val load = plant.airflow.trueLoadPct(s.rpm, pressure, s.baroMbar, s.iatC, s.coolantC, referenceBase)
            val airflowKgH = plant.airflow.trueAirflowKgH(s.rpm, load)
            EngineReplayRow(
                boostMbar = pressure,
                loadPct = load,
                airflowGs = airflowKgH / 3.6,
                lambda = lambda(s, plant, calibration, referenceBase, load, airflowKgH),
                knockRetardDeg = retard(s, plant, ecu, referenceBase, load),
                mafVoltage = MafSensor.voltage(referenceBase, s.rpm, load, airflowKgH)
            )
        }
    }

    /** The commanded target, off by what the engine needed more than the ECU and the BIN's change gave it. */
    private fun lambda(
        s: EngineLogSample,
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        load: Double,
        airflowKgH: Double
    ): Double {
        if (!s.targetLambda.isFinite() || !s.stftFactor.isFinite()) return Double.NaN
        val trim = s.stftFactor * (s.ltftFactor.takeIf { it.isFinite() } ?: 1.0)
        val changed = plant.fueling.commandedFuelRatio(
            base = referenceBase, candidate = calibration, rpm = s.rpm, loadPct = load, trueAirflowKgH = airflowKgH,
            targetLambda = s.targetLambda
        )
        return s.targetLambda * plant.fueling.baseTrimFactorAt(s.rpm, load) / (trim * changed)
    }

    private fun retard(
        s: EngineLogSample,
        plant: EnginePlantModel,
        ecu: SimulatedEcu,
        referenceBase: EcuCalibrationSnapshot,
        load: Double
    ): Double {
        if (!s.timingDeg.isFinite() || !s.knockLogged) return Double.NaN
        val commanded = s.timingDeg + s.meanKnockRetardDeg
        val base = ecu.ignition(
            IgnitionRequest(s.rpm, load, s.camFactor.takeIf { it.isFinite() }, s.iatC, s.coolantC, referenceBase)
        ).beforeKnockDeg
        return plant.knock.assess(s.rpm, load, base, commanded, s.iatC).expectedRetardDeg ?: Double.NaN
    }

    /** The pull's error per [EngineSignal.key]. */
    fun errors(pull: LoggedWotPull, rows: List<EngineReplayRow>): Map<String, Double> {
        val samples = pull.samples
        val bandMax = bandMaxRetard(pull)
        fun logged(signal: EngineSignal, s: EngineLogSample): Double = when (signal) {
            EngineSignal.BOOST -> s.observed.prePressureMbar
            EngineSignal.LOAD -> s.actualLoadPct
            EngineSignal.AIRFLOW -> s.observed.airflowGs
            EngineSignal.LAMBDA -> s.actualLambda
            EngineSignal.KNOCK_RETARD -> if (s.knockLogged) bandMax[speedBand(s.rpm)] ?: Double.NaN else Double.NaN
            EngineSignal.MAF_VOLTAGE -> s.mafVoltage
        }
        fun modelled(signal: EngineSignal, row: EngineReplayRow): Double = when (signal) {
            EngineSignal.BOOST -> row.boostMbar
            EngineSignal.LOAD -> row.loadPct
            EngineSignal.AIRFLOW -> row.airflowGs
            EngineSignal.LAMBDA -> row.lambda
            EngineSignal.KNOCK_RETARD -> row.knockRetardDeg
            EngineSignal.MAF_VOLTAGE -> row.mafVoltage
        }
        return EngineSignal.entries.mapNotNull { signal ->
            ReplayErrors.rmse(samples, { modelled(signal, rows[it]) }, { logged(signal, samples[it]) })?.let { signal.key to it }
        }.toMap()
    }
}
