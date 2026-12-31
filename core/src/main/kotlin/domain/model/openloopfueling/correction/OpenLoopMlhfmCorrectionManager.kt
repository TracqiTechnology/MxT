package domain.model.openloopfueling.correction

import data.contract.Me7LogFileContract
import domain.math.Index
import domain.math.map.Map3d
import domain.model.closedloopfueling.Me7FuelChain
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.align.OpenLoopPull
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.align.OpenLoopPulls
import org.apache.commons.math3.stat.StatUtils
import org.apache.commons.math3.stat.descriptive.moment.Mean

class OpenLoopMlhfmCorrectionManager(
    minThrottleAngle: Double,
    minRpm: Double,
    minPointsMe7: Int,
    minPointsAfr: Int,
    maxAfr: Double,
    private val mlofsKgH: Double = 0.0,
    private val stoichAfr: Double = 14.7,
    transportLagMs: Double = 0.0,
    widebandMe75Mode: Boolean = false,
    private val cleanBinning: Boolean = false
) {
    private val filter =
        OpenLoopPullFilter(minThrottleAngle, minRpm, minPointsMe7, minPointsAfr, maxAfr, transportLagMs, widebandMe75Mode)
    private val correctedMlhfm = Map3d()
    private val correctionsAfrMap = mutableMapOf<Double, MutableList<Double>>()
    val meanAfrMap = mutableMapOf<Double, Double>()
    val modeAfrMap = mutableMapOf<Double, DoubleArray>()
    val correctedAfrMap = mutableMapOf<Double, Double>()

    var openLoopCorrection: OpenLoopMlhfmCorrection? = null
        private set

    private var transientFilterApplied = false
    private var transientFilterRemoved = 0
    private var additiveAdaptationLogged = false
    private var additiveNotCorrectedSamples = 0

    /** Corrects [nativeMlhfm] from every measured pull of [logs]; no correction when a wideband measured none of them. */
    fun correct(logs: List<AlignedLogs>, nativeMlhfm: Map3d) {
        openLoopCorrection = null
        val pulls = logs.flatMap { OpenLoopPulls.measured(it, filter) }
        if (pulls.isEmpty()) return
        val mlhfm = MlhfmCurve.toColumn(nativeMlhfm)
        generateMlhfm(mlhfm, pulls)
        openLoopCorrection = OpenLoopMlhfmCorrection(
            mlhfm, correctedMlhfm, correctedMlhfm, correctionsAfrMap, meanAfrMap,
            modeAfrMap, correctedAfrMap,
            domain.model.closedloopfueling.SampleFilterReport(
                "No transient fuelling compensation",
                Me7LogFileContract.TRANSIENT_COMPENSATION_LABEL,
                transientFilterApplied, transientFilterRemoved
            ),
            additiveAdaptationLogged, additiveNotCorrectedSamples
        )
    }

    private fun generateMlhfm(mlhfm: Map3d, pulls: List<OpenLoopPull>) {
        val mlhfmVoltage = mlhfm.yAxis.toList()
        calculateCorrections(pulls, mlhfmVoltage)
        val correctedAfrList = processCorrections(mlhfmVoltage)
        postProcessCorrections(correctedAfrList)
        smooth(correctedAfrList, 5)
        applyCorrections(mlhfm, correctedAfrList)
    }

    private fun applyCorrections(mlhfm: Map3d, correctedAfrList: ArrayList<Double>) {
        val totalCorrectionError = mutableMapOf<Double, Double>()
        val voltage = mlhfm.yAxis.toList()
        for (i in voltage.indices) {
            totalCorrectionError[voltage[i]] = correctedAfrList[i]
            correctedAfrMap[voltage[i]] = correctedAfrList[i]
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

    private fun smooth(correctedAfrList: ArrayList<Double>, window: Int) {
        val halfWindow = window / 2
        val meanTempCorrections = correctedAfrList.map { it }.toDoubleArray()
        val mean = Mean()
        for (i in meanTempCorrections.indices) {
            if (i >= halfWindow && i < meanTempCorrections.size - halfWindow) {
                correctedAfrList[i] = mean.evaluate(meanTempCorrections, i - halfWindow, window)
            }
        }
    }

    private fun postProcessCorrections(correctedAfrList: ArrayList<Double>) {
        var foundStart = false
        var lastValidCorrectionIndex = -1
        for (i in correctedAfrList.indices) {
            val value = correctedAfrList[i]
            when {
                value.isNaN() && !foundStart -> correctedAfrList[i] = 0.0
                !value.isNaN() && !foundStart -> { foundStart = true; lastValidCorrectionIndex = i }
                value.isNaN() -> correctedAfrList[i] = correctedAfrList[lastValidCorrectionIndex]
                else -> lastValidCorrectionIndex = i
            }
        }
    }

    private fun processCorrections(mlhfmVoltage: List<Double>): ArrayList<Double> {
        val correctedAfrList = arrayListOf<Double>()
        val mean = Mean()
        for (voltage in mlhfmVoltage) {
            val rawCorrections = correctionsAfrMap[voltage]!!
            val corrections = if (cleanBinning) rawCorrections.filter { it.isFinite() } else rawCorrections
            val arr = corrections.toDoubleArray()
            val meanValue = mean.evaluate(arr, 0, arr.size)
            meanAfrMap[voltage] = meanValue
            val mode = StatUtils.mode(arr)
            modeAfrMap[voltage] = mode
            val correction = if (cleanBinning) {
                if (arr.isEmpty()) Double.NaN else StatUtils.percentile(arr, 50.0)
            } else {
                var c = meanValue
                for (v in mode) c += v
                c / (1 + mode.size)
            }
            correctedAfrList.add(correction)
        }
        return correctedAfrList
    }

    private fun calculateCorrections(pulls: List<OpenLoopPull>, mlhfmVoltageList: List<Double>) {
        for (mlhfmVoltage in mlhfmVoltageList) {
            correctionsAfrMap[mlhfmVoltage] = mutableListOf()
        }

        transientFilterApplied = false
        transientFilterRemoved = 0
        additiveAdaptationLogged = false
        additiveNotCorrectedSamples = 0

        for (pull in pulls) {
            val me7Log = pull.me7
            // Tip-in transient compensation (rkukg_w != 0, typically at the start of a
            // pull) biases the measured AFR: drop those samples when the channel is
            // logged (ME7 FR me7-raw.txt 158187, 163437). Counted once per sample.
            val transientInPull = me7Log[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER].orEmpty()
            val pullSize = me7Log[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!.size
            val transientActive = transientInPull.size == pullSize
            if (transientActive) {
                transientFilterApplied = true
                transientFilterRemoved += (1 until pullSize - 1).count { transientInPull[it] != 0.0 }
            }

            // ME7 GK fuel chain (ME7 FR, me7-raw.txt 158173-158191; see Me7FuelChain):
            // the injected fuel is the pre-additive pilot fuel mass times the chain
            // factor, so the lambda the base calibration alone would have produced is
            // the measured lambda times that factor. With rk_w and rka_w logged, rka_w
            // is separated from rk_w using the pull's own lamsbg_w (never an assumed
            // 1.0). The inversion holds only without transient compensation (dropped
            // above) and with the purge share at zero: a sample with rka_w ≠ 0 while
            // B_te is active cannot be inverted. Samples that cannot be inverted are
            // excluded from the correction and counted: keeping fr_w · fra_w would bias
            // the bin by the missing rka share.
            val stftInPull = me7Log[Me7LogFileContract.Header.STFT_COLUMN_HEADER]!!
            val ltftInPull = me7Log[Me7LogFileContract.Header.LTFT_COLUMN_HEADER]!!
            val rkInPull = me7Log[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER].orEmpty()
            val rkaInPull = me7Log[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER].orEmpty()
            val hasAdditive = rkInPull.size == pullSize && rkaInPull.size == pullSize
            val purgeInPull = me7Log[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER].orEmpty()
            val purgeLogged = purgeInPull.size == pullSize
            val lamsbgInPull = me7Log[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER].orEmpty()
            fun chainFactor(k: Int): Double? {
                if (!hasAdditive) return Me7FuelChain.trims(stftInPull[k], ltftInPull[k])
                val rka = rkaInPull[k]
                if (rka != 0.0 && purgeLogged && purgeInPull[k].isFinite() && purgeInPull[k] != 0.0) return null
                val lamsbg = if (lamsbgInPull.size == pullSize) lamsbgInPull[k] else null
                return Me7FuelChain.withAdditive(stftInPull[k], ltftInPull[k], rkInPull[k], rka, lamsbg)
            }
            if (hasAdditive) {
                additiveAdaptationLogged = true
                additiveNotCorrectedSamples += (1 until pullSize - 1).count { k ->
                    !(transientActive && transientInPull[k] != 0.0) && chainFactor(k) == null
                }
            }

            val me7VoltageList = me7Log[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!
            val me7ReqLambdaList = me7Log[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!!
            val safeStoich = if (stoichAfr.isFinite() && stoichAfr > 0.0) stoichAfr else 14.7

            fun measuredLambda(me7Index: Int): Double? = pull.measuredAfr[me7Index]?.let { it / safeStoich }

            if (cleanBinning) {
                for (me7Index in 1 until me7VoltageList.size - 1) {
                    if (transientActive && transientInPull[me7Index] != 0.0) continue
                    val targetAfr = me7ReqLambdaList[me7Index]
                    if (!targetAfr.isFinite() || targetAfr <= 0.0) continue
                    val lambda = measuredLambda(me7Index) ?: continue
                    val totalFactor = chainFactor(me7Index) ?: continue
                    val rawLambda = lambda * totalFactor
                    val afrCorrection = (rawLambda / targetAfr) - 1.0
                    if (!afrCorrection.isFinite()) continue
                    val nearestIdx = Index.getInsertIndex(mlhfmVoltageList, me7VoltageList[me7Index])
                    correctionsAfrMap[mlhfmVoltageList[nearestIdx]]!!.add(afrCorrection)
                }
            } else {
                for (j in mlhfmVoltageList.indices) {
                    val mlhfmVoltage = mlhfmVoltageList[j]
                    val me7VoltageIndices = getVoltageToMatchIndices(j, mlhfmVoltageList, me7VoltageList)

                    for (me7Index in me7VoltageIndices) {
                        if (transientActive && transientInPull[me7Index] != 0.0) continue
                        if (me7Index != 0 && me7Index != me7VoltageList.size - 1) {
                            val targetAfr = me7ReqLambdaList[me7Index]
                            if (!targetAfr.isFinite() || targetAfr <= 0.0) continue

                            val afr = measuredLambda(me7Index) ?: continue
                            // rawAfr = afr · chain factor (see above).
                            val totalFactor = chainFactor(me7Index) ?: continue
                            val rawAfr = afr * totalFactor
                            val afrCorrection = (rawAfr / targetAfr) - 1
                            if (!afrCorrection.isFinite()) continue

                            correctionsAfrMap[mlhfmVoltage]!!.add(afrCorrection)
                        } else {
                            correctionsAfrMap[mlhfmVoltage]!!.add(Double.NaN)
                        }
                    }
                }
            }
        }
    }

    private fun getVoltageToMatchIndices(mlhfmVoltageToMatchIndex: Int, mlhfmVoltageList: List<Double>, me7VoltageList: List<Double>): List<Int> {
        val previousIndex = mlhfmVoltageToMatchIndex - 1
        val nextIndex = mlhfmVoltageToMatchIndex + 1

        val lowValue = if (previousIndex >= 0) mlhfmVoltageList[previousIndex] else mlhfmVoltageList[mlhfmVoltageToMatchIndex] - 0.0001
        val highValue = if (nextIndex <= mlhfmVoltageList.size - 1) mlhfmVoltageList[nextIndex] else mlhfmVoltageList[mlhfmVoltageToMatchIndex] + 0.0001

        return me7VoltageList.indices.filter { me7VoltageList[it] in (lowValue + Double.MIN_VALUE)..highValue }
    }
}
