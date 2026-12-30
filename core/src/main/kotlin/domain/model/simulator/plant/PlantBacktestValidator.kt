package domain.model.simulator.plant

import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.coverage.LoggedInputs
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.fuel.InjectionReplayError
import domain.model.simulator.replay.EcuReplay
import domain.model.simulator.replay.EcuReplayRow
import domain.model.simulator.replay.EcuSignal
import domain.model.simulator.replay.EngineReplay
import domain.model.simulator.replay.ReplayErrors
import domain.model.simulator.replay.bandMaxRetard
import domain.model.simulator.replay.speedBand
import ecu.registry.EcuModules
import java.util.stream.Stream
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Quantitative accuracy report from holding out an unseen revision's real logged pull
 * and comparing it against what [ClosedLoopEngineSimulator] predicts using a plant
 * calibrated ONLY on an earlier revision's logs.
 */
data class BacktestReport(
    val trainLabel: String,
    val testLabel: String,
    val testPullRpmRange: Pair<Double, Double>,
    val sampleCount: Int,
    val boostRmseMbar: Double,
    val boostBiasMbar: Double,
    val wgdcRmsePct: Double,
    val loadRmsePct: Double,
    val stftRmsePct: Double,
    val loggedPeakBoostMbar: Double,
    val predictedPeakBoostMbar: Double,
    val loggedDurationSec: Double,
    val predictedDurationSec: Double,
    /** How far the replay is from the pull's logged injection time and MAF voltage. */
    val injectionError: InjectionReplayError? = null
)

/** How far the simulator was off on revisions it had not seen, each predicted from the ones before it. */
data class HeldOutAccuracy(
    val revisions: List<Int>,
    val pulls: Int,
    /** Median over the pulls of the RMS boost error after spool. */
    val boostErrorMbar: Double,
    /** The same for a prediction that every revision drives like the one before it. */
    val unchangedBoostErrorMbar: Double,
    val loadErrorPct: Double,
    val unchangedLoadErrorPct: Double,
    val wgdcErrorPct: Double? = null,
    val stftErrorPct: Double? = null,
    val lambdaError: Double? = null,
    val ignitionErrorDeg: Double? = null,
    val pullTimeErrorSec: Double? = null
)

/**
 * Validates simulator fidelity by calibrating [EnginePlantModel] on training logs/BIN
 * and predicting a held-out test pull (same revision or a different tuned revision!).
 */
object PlantBacktestValidator {

    /**
     * Fits the physical engine plant on [trainSamples] + [trainCalibration], then predicts
     * [testPull] using [testCalibration] without exposing [testPull] to the calibrator.
     */
    fun backtest(
        trainSamples: List<EngineLogSample>,
        trainCalibration: EcuCalibrationSnapshot,
        testPull: LoggedWotPull,
        testCalibration: EcuCalibrationSnapshot
    ): BacktestReport {
        val plant = EnginePlantCalibrator.calibrate(trainSamples, trainCalibration)
        return evaluateOnPull(plant, testPull, testCalibration, trainCalibration.label)
    }

    /** Evaluates an already-calibrated [plant] against a held-out [testPull] on [testCalibration]. */
    fun evaluateOnPull(
        plant: EnginePlantModel,
        testPull: LoggedWotPull,
        testCalibration: EcuCalibrationSnapshot,
        trainLabel: String = plant.baseCalibration.label
    ): BacktestReport {
        val replayed = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(
            plant = plant,
            calibration = testCalibration,
            pull = testPull,
            referenceBase = plant.baseCalibration
        )

        var boostSq = 0.0
        var boostBias = 0.0
        var boostN = 0
        var wgdcSq = 0.0
        var wgdcN = 0
        var loadSq = 0.0
        var loadN = 0
        var stftSq = 0.0
        var stftN = 0

        val n = minOf(testPull.samples.size, replayed.steps.size)
        for (i in 0 until n) {
            val actual = testPull.samples[i]
            val sim = replayed.steps[i]
            if (actual.actualMapMbar.isFinite()) {
                val e = sim.pvdksMbar - actual.actualMapMbar
                boostSq += e * e
                boostBias += e
                boostN++
            }
            if (actual.wgdcPct.isFinite()) {
                val e = sim.wgdcPct - actual.wgdcPct
                wgdcSq += e * e
                wgdcN++
            }
            if (actual.actualLoadPct.isFinite()) {
                val e = sim.rlTruePct - actual.actualLoadPct
                loadSq += e * e
                loadN++
            }
            val actualStftPct = loggedStftPct(actual)
            if (actualStftPct.isFinite()) {
                val e = sim.predictedStftPct - actualStftPct
                stftSq += e * e
                stftN++
            }
        }

        val dynSim = dynamicPull(plant, testCalibration, testPull)

        val loggedPeakBoost = testPull.samples.map { it.relativeBoostMbar }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val predictedPeakBoost = replayed.steps.maxOfOrNull { it.relativeBoostMbar } ?: 0.0

        return BacktestReport(
            trainLabel = trainLabel,
            testLabel = testCalibration.label,
            testPullRpmRange = testPull.startRpm to testPull.peakRpm,
            sampleCount = n,
            boostRmseMbar = if (boostN > 0) sqrt(boostSq / boostN) else Double.NaN,
            boostBiasMbar = if (boostN > 0) boostBias / boostN else Double.NaN,
            wgdcRmsePct = if (wgdcN > 0) sqrt(wgdcSq / wgdcN) else Double.NaN,
            loadRmsePct = if (loadN > 0) sqrt(loadSq / loadN) else Double.NaN,
            stftRmsePct = if (stftN > 0) sqrt(stftSq / stftN) else Double.NaN,
            loggedPeakBoostMbar = loggedPeakBoost,
            predictedPeakBoostMbar = predictedPeakBoost,
            loggedDurationSec = testPull.durationSec,
            predictedDurationSec = dynSim.steps.lastOrNull()?.timeSec ?: 0.0,
            injectionError = replayed.injectionError
        )
    }

    private fun dynamicPull(
        plant: EnginePlantModel, calibration: EcuCalibrationSnapshot, testPull: LoggedWotPull,
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
    ): PullSimulationResult {
        val first = testPull.samples.first()
        val dynCond = SimulationConditions(
            startRpm = testPull.startRpm,
            endRpm = testPull.peakRpm,
            baroMbar = first.baroMbar,
            iatC = first.iatC,
            coolantC = first.coolantC,
            gear = if (testPull.gear in 1..7) testPull.gear else plant.dyno.calibratedGear,
            initialPressureMbar = if (first.actualMapMbar.isFinite()) first.actualMapMbar else null
        )
        return ClosedLoopEngineSimulator.simulatePullForBacktest(plant, calibration, dynCond, referenceBase, testPull)
    }

    /** What one held-out pull shows. NaN where the pull or the revision before it does not cover the speeds. */
    data class HeldOutPull(
        val revision: Int, val pull: LoggedWotPull, val replay: PullSimulationResult,
        val boostError: Double, val unchangedBoostError: Double, val loadError: Double, val unchangedLoadError: Double,
        val wgdcError: Double = Double.NaN,
        val stftError: Double = Double.NaN,
        val lambdaError: Double = Double.NaN,
        val ignitionError: Double = Double.NaN,
        val pullTimeError: Double = Double.NaN,
        /** The ECU half alone and the engine half alone, by signal. */
        val ecuErrors: Map<String, Double> = emptyMap(),
        val engineErrors: Map<String, Double> = emptyMap(),
        /** By signal, the defaulted inputs behind its ECU error. */
        val ecuDefaultedInputs: Map<EcuSignal, Set<SimulatorInput>> = emptyMap(),
        /** RMS knock retard error of repeating the revision before, scored against each 500 rpm band maximum. */
        val unchangedKnockRetardError: Double = Double.NaN
    )

    /**
     * Predicts the pulls of the newest [count] of [runs] (newest first), each from the revision before it and the history
     * before that, with the BIN it ran.
     */
    fun heldOut(
        runs: List<RevisionPulls>, count: Int, dynoProfile: VehicleDynoProfile? = null, calibrationOf: (Int) -> EcuCalibrationSnapshot?
    ): List<HeldOutPull> =
        (0 until min(count, runs.size - 1)).toList().parallelStream().flatMap { i ->
            val before = runs[i + 1]
            val trainCal = calibrationOf(before.revision)
            val testCal = calibrationOf(runs[i].revision)
            if (trainCal == null || testCal == null) return@flatMap Stream.empty<HeldOutPull>()
            val (base, candidate) = trainCal.reconcilePairForComparison(testCal)
            val plant = EnginePlantCalibrator.calibrate(before.pulls.flatMap { it.samples }, base, runs.drop(i + 2), dynoProfile)
            val ecu = EcuModules.forPlatform(candidate.platform).simulator as SimulatedEcu
            val boostBefore = curve(before.pulls) { it.relativeBoostMbar }
            val loadBefore = curve(before.pulls) { it.actualLoadPct }
            val targetBefore = curve(before.pulls) { it.targetLambda }
            val knockBefore = knockBandCurve(before.pulls)
            runs[i].pulls.stream().map { pull ->
                val replay = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(plant, candidate, pull, base)
                fun error(logged: (EngineLogSample) -> Double, predicted: (Int, EngineLogSample) -> Double): Double {
                    val squares = pull.samples.indices.filter { pull.samples[it].rpm >= AFTER_SPOOL_RPM }
                        .map { k -> (predicted(k, pull.samples[k]) - logged(pull.samples[k])).let { it * it } }.filter { it.isFinite() }
                    return if (squares.size >= 5) sqrt(squares.average()) else Double.NaN
                }
                // A pull run in another map slot than the revision's snapshot says nothing about either half.
                val slot = candidate.ds1MapSwitchLabel
                val ofThisSlot = slot == null || detectDs1MapSwitchLabel(listOf(pull.samples), slot) == slot
                val ecuRows = if (ofThisSlot) EcuReplay.run(pull, candidate, base, targetBefore) else emptyList()
                val pullBandMax = if (ofThisSlot) bandMaxRetard(pull) else emptyMap()
                val unchangedKnock = if (!ofThisSlot) Double.NaN else {
                    ReplayErrors.rmse(
                        pull.samples,
                        predicted = { k ->
                            val s = pull.samples[k]
                            if (k == 0 || (s.throttlePct.isFinite() && !s.throttleOpen)) Double.NaN else knockBefore(s.rpm)
                        },
                        logged = { k ->
                            val s = pull.samples[k]
                            if (s.knockLogged) pullBandMax[speedBand(s.rpm)] ?: Double.NaN else Double.NaN
                        }
                    ) ?: Double.NaN
                }
                HeldOutPull(
                    runs[i].revision, pull, replay,
                    boostError = error({ it.relativeBoostMbar }) { k, s -> replay.steps[k].pvdksMbar - s.baroMbar },
                    unchangedBoostError = error({ it.relativeBoostMbar }) { _, s -> boostBefore(s.rpm) },
                    loadError = error({ it.actualLoadPct }) { k, _ -> replay.steps[k].rlTruePct },
                    unchangedLoadError = error({ it.actualLoadPct }) { _, s -> loadBefore(s.rpm) },
                    wgdcError = error({ it.wgdcPct }) { k, _ -> replay.steps[k].wgdcPct },
                    stftError = error(::loggedStftPct) { k, _ -> replay.steps[k].predictedStftPct },
                    lambdaError = error({ it.actualLambda }) { k, _ -> replay.steps[k].predictedLambda },
                    ignitionError = error({ it.timingDeg }) { k, _ -> replay.steps[k].actualTimingDeg },
                    pullTimeError = dynamicPull(plant, candidate, pull, base).steps.lastOrNull()
                        ?.let { abs(it.timeSec - pull.durationSec) } ?: Double.NaN,
                    ecuErrors = if (!ofThisSlot) emptyMap() else EcuReplay.errors(pull, ecuRows),
                    engineErrors = if (!ofThisSlot) emptyMap()
                    else EngineReplay.errors(pull, EngineReplay.run(pull, plant, candidate, base)),
                    ecuDefaultedInputs = if (!ofThisSlot) emptyMap() else defaultedBehind(pull, ecuRows, candidate, ecu),
                    unchangedKnockRetardError = unchangedKnock
                )
            }
        }.toList()

    /** A log row has its own signals, so what stands in for a missing one is behind only what is worked out at that row. */
    private fun defaultedBehind(
        pull: LoggedWotPull, rows: List<EcuReplayRow>, calibration: EcuCalibrationSnapshot, ecu: SimulatedEcu
    ): Map<EcuSignal, Set<SimulatorInput>> {
        val coverage = mutableMapOf<LoggedInputs, Set<SimulatorInput>>()
        val atRow = pull.samples.map { s ->
            val logs = LoggedInputs(
                camAngle = s.camAngleDeg.isFinite(),
                camFactor = s.camFactor.isFinite(),
                knockFallback = s.knockFallback == true,
                exhaustTemperature = s.egtC.isFinite(),
                fupsrls = hasFupsrls(s),
                pbrints = s.pbrintsMbar.isFinite(),
                coolant = s.coolantLogged
            )
            coverage.getOrPut(logs) { ecu.coverage(calibration, logs).defaultedInputs() } -
                ecu.bypassedInputs(calibration, s.rpm, logs.fupsrls)
        }
        return EcuReplay.rowsBehind(pull, rows).mapValues { (signal, behind) ->
            // Spark inputs outside this family's ignition path are not behind its spark.
            val read = if (signal == EcuSignal.SPARK) signal.inputs intersect ecu.ignitionInputs else signal.inputs
            behind.flatMapTo(mutableSetOf()) { atRow[it] } intersect read
        }
    }

    private fun hasFupsrls(sample: EngineLogSample): Boolean = sample.fupsrls.isFinite() && sample.fupsrls > 0.01

    fun accuracyOf(pulls: List<HeldOutPull>): HeldOutAccuracy? {
        val both = pulls.filter { it.boostError.isFinite() && it.unchangedBoostError.isFinite() }
        if (both.isEmpty()) return null
        fun median(of: (HeldOutPull) -> Double): Double = both.map(of).filter { it.isFinite() }.sorted().let {
            if (it.isEmpty()) Double.NaN else (it[(it.size - 1) / 2] + it[it.size / 2]) / 2
        }
        return HeldOutAccuracy(
            both.map { it.revision }.distinct().sorted(), both.size,
            median { it.boostError }, median { it.unchangedBoostError }, median { it.loadError }, median { it.unchangedLoadError },
            wgdcErrorPct = median { it.wgdcError }.takeIf { it.isFinite() },
            stftErrorPct = median { it.stftError }.takeIf { it.isFinite() },
            lambdaError = median { it.lambdaError }.takeIf { it.isFinite() },
            ignitionErrorDeg = median { it.ignitionError }.takeIf { it.isFinite() },
            pullTimeErrorSec = median { it.pullTimeError }.takeIf { it.isFinite() }
        )
    }

    private fun loggedStftPct(sample: EngineLogSample): Double =
        if (sample.stftFactor in 0.7..1.3 &&
            (sample.closedLoopActive == true || (sample.closedLoopActive == null && abs(sample.stftFactor - 1.0) > 1e-4))
        ) (sample.stftFactor - 1.0) * 100.0 else Double.NaN

    /** The median of [value] over engine speed in [pulls]; NaN where they do not reach. */
    private fun curve(pulls: List<LoggedWotPull>, value: (EngineLogSample) -> Double): (Double) -> Double {
        val bins = pulls.flatMap { it.samples }.filter { value(it).isFinite() }.groupBy { (it.rpm / CURVE_STEP_RPM).toInt() }
            .filterValues { it.size >= 2 }.toSortedMap()
        if (bins.isEmpty()) return { Double.NaN }
        val rpm = bins.keys.map { (it + 0.5) * CURVE_STEP_RPM }.toDoubleArray()
        val at = bins.values.map { rows -> rows.map(value).sorted()[rows.size / 2] }.toDoubleArray()
        return { if (it < rpm.first() - CURVE_STEP_RPM || it > rpm.last() + CURVE_STEP_RPM) Double.NaN else interpolateGrid(rpm, at, it) }
    }

    /** Per-500 rpm band two-middle median of peak knock retard across [pulls], interpolating only within ±500 rpm. */
    private fun knockBandCurve(pulls: List<LoggedWotPull>): (Double) -> Double {
        val byBand = pulls.flatMap { bandMaxRetard(it).entries }
            .groupBy({ it.key }, { it.value })
            .mapValues { (_, values) ->
                val sorted = values.sorted()
                (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
            }
            .toSortedMap()
        if (byBand.isEmpty()) return { Double.NaN }
        val bands = byBand.keys.toList()
        val rpms = bands.map { it * KnockHistory.CELL_RPM }.toDoubleArray()
        val values = bands.map { byBand.getValue(it) }.toDoubleArray()
        return { rpm ->
            byBand[speedBand(rpm)] ?: if (rpms.any { abs(it - rpm) <= KnockHistory.CELL_RPM }) {
                interpolateGrid(rpms, values, rpm)
            } else Double.NaN
        }
    }

    private const val AFTER_SPOOL_RPM = 3500.0
    private const val CURVE_STEP_RPM = 250.0
}
