package domain.model.closedloopfueling

import data.contract.Me7LogFileContract
import domain.derivative.Derivative
import domain.math.Index
import domain.math.map.Map3d
import domain.model.mlhfm.MlhfmCurve
import domain.util.Util
import org.apache.commons.math3.stat.StatUtils
import org.apache.commons.math3.stat.descriptive.moment.Mean

class ClosedLoopFuelingCorrectionManager(
    private val minThrottleAngle: Double,
    private val minRpm: Double,
    private val maxDerivative: Double,
    private val mlofsKgH: Double = 0.0,
    private val useRobustEstimator: Boolean = false
) {
    private val correctedMlhfm = Map3d()
    private val correctionsAfrMap = mutableMapOf<Double, MutableList<Double>>()
    private val filteredVoltageDt = mutableMapOf<Double, MutableList<Double>>()
    private val meanAfrMap = mutableMapOf<Double, Double>()
    private val modeAfrMap = mutableMapOf<Double, DoubleArray>()
    private val correctedAfrMap = mutableMapOf<Double, Double>()

    var closedLoopMlhfmCorrection: ClosedLoopFuelingCorrection? = null
        private set

    private var sampleFilterReports: List<SampleFilterReport> = emptyList()
    private var additiveAdaptationCorrected = false
    private var additiveNotSeparatedSamples = 0
    private val binLoadSamples = mutableMapOf<Double, MutableList<Double>>()
    private val acceptedSamples = mutableListOf<ClosedLoopSample>()

    fun correct(me7LogMap: Map<Me7LogFileContract.Header, List<Double>>, nativeMlhfm: Map3d) {
        val mlhfm = MlhfmCurve.toColumn(nativeMlhfm)
        val correctionErrorMap = mutableMapOf<Double, MutableList<Double>>()

        for (voltage in mlhfm.yAxis) {
            correctionErrorMap[voltage] = mutableListOf()
            filteredVoltageDt[voltage] = mutableListOf()
            correctionsAfrMap[voltage] = mutableListOf()
            meanAfrMap[voltage] = 0.0
            modeAfrMap[voltage] = doubleArrayOf()
            correctedAfrMap[voltage] = 0.0
        }

        for (voltage in mlhfm.yAxis) binLoadSamples[voltage] = mutableListOf()
        acceptedSamples.clear()
        calculateCorrections(correctionErrorMap, me7LogMap, mlhfm)
        // When rka_w is not logged, the additive adaptation cannot enter the
        // correction. Bins inside the FR's additive learn range (rl at or below
        // RLO3 — see LOW_LOAD_RL_PERCENT) are flagged instead of silently used.
        val uncorrectedBins = if (additiveAdaptationCorrected) emptySet() else
            binLoadSamples.filterValues { loads ->
                loads.isNotEmpty() && loads.average() <= LOW_LOAD_RL_PERCENT
            }.keys.toSet()
        val correctionErrorList = mutableListOf<Double>()
        val maxCorrectionIndex = processCorrections(correctionErrorList, correctionErrorMap, mlhfm)
        postProcessCorrections(correctionErrorList, maxCorrectionIndex)
        smooth(correctionErrorList)
        applyCorrections(correctionErrorList, mlhfm)

        closedLoopMlhfmCorrection = ClosedLoopFuelingCorrection(
            mlhfm, correctedMlhfm, correctedMlhfm, filteredVoltageDt, correctionsAfrMap,
            meanAfrMap, modeAfrMap, correctedAfrMap,
            sampleFilterReports, additiveAdaptationCorrected, uncorrectedBins,
            additiveNotSeparatedSamples, acceptedSamples.toList()
        )
    }

    private fun calculateCorrections(correctionError: MutableMap<Double, MutableList<Double>>, me7LogMap: Map<Me7LogFileContract.Header, List<Double>>, mlhfm: Map3d) {
        val me7Voltages = me7LogMap[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER] ?: return
        val me7Timestamps = me7LogMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] ?: return
        val me7voltageDt = Derivative.getDt(me7Voltages, me7Timestamps)
        val stft = me7LogMap[Me7LogFileContract.Header.STFT_COLUMN_HEADER] ?: return
        val ltft = me7LogMap[Me7LogFileContract.Header.LTFT_COLUMN_HEADER] ?: return
        val lambdaControl = me7LogMap[Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER] ?: return
        val throttleAngle = me7LogMap[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return
        val rpm = me7LogMap[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return
        val engineLoad = me7LogMap[Me7LogFileContract.Header.ENGINE_LOAD_HEADER].orEmpty()

        // Optional channels — each sample-quality filter applies only when the log
        // actually carries its channel (exact ME7Logger names from the repo's ME7
        // ECU definitions); a missing channel is reported as "not applied".
        val relFuelMass = me7LogMap[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER].orEmpty()
        val additiveAdaptation = me7LogMap[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER].orEmpty()
        val canisterPurge = me7LogMap[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER].orEmpty()
        val fullLoad = me7LogMap[Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER].orEmpty()
        val catHeating = me7LogMap[Me7LogFileContract.Header.CATALYST_HEATING_HEADER].orEmpty()
        val transient = me7LogMap[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER].orEmpty()
        val fuelCut = me7LogMap[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER].orEmpty()
        val lambdaTarget = me7LogMap[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER].orEmpty()
        val n = me7Voltages.size
        val hasAdditive = relFuelMass.size == n && additiveAdaptation.size == n
        fun hasFlag(values: List<Double>) = values.size == n && values.any { it.isFinite() }
        val hasPurge = hasFlag(canisterPurge)
        val hasFullLoad = hasFlag(fullLoad)
        val hasCatHeating = hasFlag(catHeating)
        val hasFuelCut = hasFlag(fuelCut)
        additiveAdaptationCorrected = hasAdditive

        var removedPurge = 0
        var removedFullLoad = 0
        var removedCatHeating = 0
        var removedTransient = 0
        var removedFuelCut = 0
        var additiveNotSeparated = 0
        var lastFuelCutEnd = Double.NEGATIVE_INFINITY

        for (i in me7voltageDt.indices) {
            val idx = i + 1
            // Multi-file concatenation: timestamp resets backwards at file boundaries.
            if (me7Timestamps[idx] < me7Timestamps[idx - 1]) {
                lastFuelCutEnd = Double.NEGATIVE_INFINITY
            }
            // Fuel-cut state must advance for every sample, before any filter skips it.
            // A NaN neighbour (whole-byte or absent B_sa in one file) neither starts nor ends the settle window.
            if (hasFuelCut && idx > 0 && fuelCut[idx] == 0.0 &&
                fuelCut[idx - 1].isFinite() && fuelCut[idx - 1] != 0.0
            ) {
                lastFuelCutEnd = me7Timestamps[idx]
            }
            if (lambdaControl[idx].isFinite() && lambdaControl[idx] != 0.0 &&
                throttleAngle[idx] > minThrottleAngle && rpm[idx] > minRpm && me7voltageDt[i] < maxDerivative
            ) {
                // Sample-quality filters (scope addition): canister purge shut, no
                // full-load enrichment, no catalyst heating, no transient fuelling
                // compensation, settle time after fuel cut.
                if (hasPurge && canisterPurge[idx].isFinite() && canisterPurge[idx] != 0.0) { removedPurge++; continue }
                if (hasFullLoad && fullLoad[idx].isFinite() && fullLoad[idx] != 0.0) { removedFullLoad++; continue }
                if (hasCatHeating && catHeating[idx].isFinite() && catHeating[idx] != 0.0) { removedCatHeating++; continue }
                if (transient.size == n && transient[idx] != 0.0) { removedTransient++; continue }
                if (hasFuelCut && fuelCut[idx].isFinite() && (fuelCut[idx] != 0.0 ||
                        me7Timestamps[idx] - lastFuelCutEnd < FUEL_CUT_SETTLE_SECONDS)) {
                    removedFuelCut++; continue
                }

                val me7Voltage = me7Voltages[idx]
                if (!me7Voltage.isFinite()) continue
                val mlhfmVoltageIndex = Index.getInsertIndex(mlhfm.yAxis.toList(), me7Voltage)
                val mlhfmVoltageKey = mlhfm.yAxis[mlhfmVoltageIndex]
                // Skip 0V dead-zone bin (or non-positive voltage keys) to prevent divide-by-zero NaN/Infinity poisoning
                if (!mlhfmVoltageKey.isFinite() || mlhfmVoltageKey <= 0.0) continue
                val voltageScaler = if (useRobustEstimator) 1.0 else me7Voltage / mlhfmVoltageKey

                // fr_w (STFT) and fra_w (LTFT) are multiplicative factors on the same fuel
                // mass (ME7 FR, me7-raw.txt: fr_w at 158184-158185, fra_w at
                // 158188-158189), so the combined deviation is their product minus one —
                // not the sum of the two deviations, which this used to compute. When the
                // log carries rk_w and rka_w, the additive adaptation is separated from
                // the logged rk_w per the FR chain (Me7FuelChain). The purge and
                // transient filters above have already dropped the samples the inversion
                // does not hold for, wherever the log carries B_te / rkukg_w. lamsbg_w is
                // the logged λ target; when the log does not carry it, 1.0 is assumed —
                // valid here only because every accepted sample is B_lr-active
                // closed-loop operation at λ 1. A sample whose rka_w cannot be separated
                // is excluded and counted: keeping fr·fra would bias the bin by the
                // missing rka share.
                val totalFactor = if (hasAdditive) {
                    val lamsbg = if (lambdaTarget.size == n) lambdaTarget[idx] else 1.0
                    val separated = Me7FuelChain.withAdditive(
                        stft[idx], ltft[idx], relFuelMass[idx], additiveAdaptation[idx], lamsbg
                    )
                    if (separated == null) { additiveNotSeparated++; continue }
                    separated
                } else Me7FuelChain.trims(stft[idx], ltft[idx])
                val afrCorrectionError = (totalFactor - 1) * voltageScaler
                if (!afrCorrectionError.isFinite()) continue

                correctionError[mlhfmVoltageKey]!!.add(afrCorrectionError)
                filteredVoltageDt[mlhfmVoltageKey]!!.add(me7voltageDt[i])
                correctionsAfrMap[mlhfmVoltageKey]!!.add(afrCorrectionError)
                if (engineLoad.size == n) {
                    binLoadSamples[mlhfmVoltageKey]!!.add(engineLoad[idx])
                    acceptedSamples.add(ClosedLoopSample(me7Voltage, rpm[idx], engineLoad[idx], totalFactor))
                }
            }
        }

        sampleFilterReports = listOf(
            SampleFilterReport("Canister purge shut", Me7LogFileContract.CANISTER_PURGE_ACTIVE_LABEL, hasPurge, removedPurge),
            SampleFilterReport("No full-load enrichment", Me7LogFileContract.FULL_LOAD_ENRICHMENT_LABEL, hasFullLoad, removedFullLoad),
            SampleFilterReport("No catalyst heating", Me7LogFileContract.CATALYST_HEATING_LABEL, hasCatHeating, removedCatHeating),
            SampleFilterReport("No transient fuelling compensation", Me7LogFileContract.TRANSIENT_COMPENSATION_LABEL, transient.size == n, removedTransient),
            SampleFilterReport("Settled after fuel cut", Me7LogFileContract.FUEL_CUT_ACTIVE_LABEL, hasFuelCut, removedFuelCut)
        )
        additiveNotSeparatedSamples = additiveNotSeparated
    }

    private fun processCorrections(correctionErrorList: MutableList<Double>, correctionErrorMap: Map<Double, MutableList<Double>>, mlhfm: Map3d): Int {
        var maxCorrectionIndex = 0
        var index = 0
        val mean = Mean()

        for (voltage in mlhfm.yAxis) {
            val corrections = correctionErrorMap[voltage]!!
            if (corrections.size > MIN_SAMPLES_THRESHOLD) {
                val arr = Util.toDoubleArray(corrections.toTypedArray())
                val meanValue = mean.evaluate(arr, 0, arr.size)
                val mode = StatUtils.mode(arr)

                meanAfrMap[voltage] = meanValue
                modeAfrMap[voltage] = mode

                val correction = if (useRobustEstimator) {
                    StatUtils.percentile(arr, 50.0)
                } else {
                    var c = meanValue
                    for (v in mode) c += v
                    c / (1 + mode.size)
                }

                if (!correction.isNaN()) maxCorrectionIndex = index
                correctionErrorList.add(correction)
            } else {
                correctionErrorList.add(if (useRobustEstimator) Double.NaN else 0.0)
            }
            index++
        }

        return maxCorrectionIndex
    }

    private fun postProcessCorrections(correctionErrorList: MutableList<Double>, maxCorrectionIndex: Int) {
        var foundStart = false
        var lastValidCorrectionIndex = -1

        for (i in correctionErrorList.indices) {
            val value = correctionErrorList[i]
            when {
                value.isNaN() && !foundStart -> correctionErrorList[i] = 0.0
                !value.isNaN() && !foundStart -> { foundStart = true; lastValidCorrectionIndex = i }
                value.isNaN() -> {
                    if (i < maxCorrectionIndex) {
                        if (useRobustEstimator) {
                            val nextValid = (i + 1..maxCorrectionIndex).firstOrNull { !correctionErrorList[it].isNaN() }
                            correctionErrorList[i] = if (nextValid != null && nextValid > lastValidCorrectionIndex) {
                                val t = (i - lastValidCorrectionIndex).toDouble() / (nextValid - lastValidCorrectionIndex)
                                correctionErrorList[lastValidCorrectionIndex] + t * (correctionErrorList[nextValid] - correctionErrorList[lastValidCorrectionIndex])
                            } else correctionErrorList[lastValidCorrectionIndex]
                        } else {
                            correctionErrorList[i] = correctionErrorList[lastValidCorrectionIndex]
                        }
                    } else {
                        correctionErrorList[i] = 0.0
                    }
                }
                else -> lastValidCorrectionIndex = i
            }
        }
    }

    private fun smooth(correctionErrorList: MutableList<Double>) {
        val mean = Mean()
        val meanTempCorrections = Util.toDoubleArray(correctionErrorList.toTypedArray())
        for (i in meanTempCorrections.indices) {
            if (i >= 2 && i < meanTempCorrections.size - 2) {
                correctionErrorList[i] = mean.evaluate(meanTempCorrections, i - 2, 5)
            }
        }
    }

    private fun applyCorrections(correctionErrorList: List<Double>, mlhfm: Map3d) {
        val totalCorrectionError = mutableMapOf<Double, Double>()
        val voltage = mlhfm.yAxis.toList()

        for (i in voltage.indices) {
            totalCorrectionError[voltage[i]] = correctionErrorList[i]
            correctedAfrMap[voltage[i]] = correctionErrorList[i]
        }

        correctedMlhfm.yAxis = voltage.toTypedArray()
        val oldKghr = mlhfm.zAxis.map { it[0] }
        val newKghr = Array(oldKghr.size) { i ->
            val old = oldKghr[i]
            val factor = totalCorrectionError[voltage[i]]!! + 1.0
            val updated = if (old <= mlofsKgH) {
                old
            } else {
                maxOf(mlofsKgH, (old - mlofsKgH) * factor + mlofsKgH)
            }
            arrayOf(updated)
        }
        correctedMlhfm.zAxis = newKghr
    }

    companion object {
        /** A voltage with no more samples than this takes no correction of its own. */
        internal const val MIN_SAMPLES_THRESHOLD = 5

        /**
         * Seconds the mixture must settle after a fuel cut (B_sa 1→0) before samples
         * count. The ECU itself re-enables mixture adaptation only after its enable
         * conditions have held for TVLRA (ME7 FR me7-raw.txt 172704-172708). 2.0 s
         * is the 551M STOCK CALIBRATION value (DAMOS C22mb31g TVLRA @0x818F6D,
         * raw 20 × 0.1 s decoded from example/me7/bin/8D0907551M-0002.bin); other
         * ME7 calibrations may differ.
         */
        const val FUEL_CUT_SETTLE_SECONDS = 2.0

        /**
         * Bins whose accepted samples average at or below this engine load (rl_w, %)
         * are flagged "uncorrected for additive adaptation" when rka_w is not
         * logged. The FR defines the additive learn ranges at low air mass/load:
         * B_rkaz requires rl between RLU3 and RLO3 (ME7 FR me7-raw.txt
         * 180098-180099; rkat range at 180103-180104). 48 % rl is the 551M STOCK
         * CALIBRATION value of RLO3 (raw 64 × 0.75, DAMOS C22mb31g @0x818CD8,
         * decoded from example/me7/bin/8D0907551M-0002.bin); other ME7
         * calibrations may differ.
         */
        const val LOW_LOAD_RL_PERCENT = 48.0
    }
}
