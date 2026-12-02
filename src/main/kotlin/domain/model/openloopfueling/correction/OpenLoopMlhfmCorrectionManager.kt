package domain.model.openloopfueling.correction

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.math.Index
import domain.math.map.Map3d
import domain.model.closedloopfueling.Me7FuelChain
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.util.AfrLogUtil
import domain.model.openloopfueling.util.Me7LogUtil
import org.apache.commons.math3.stat.StatUtils
import org.apache.commons.math3.stat.descriptive.moment.Mean

class OpenLoopMlhfmCorrectionManager(
    private val minThrottleAngle: Double,
    private val minRpm: Double,
    private val minPointsMe7: Int,
    private val minPointsAfr: Int,
    private val maxAfr: Double
) {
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

    fun correct(me7Log: Map<Me7LogFileContract.Header, List<Double>>, afrLog: Map<String, List<Double>>, nativeMlhfm: Map3d) {
        val mlhfm = MlhfmCurve.toColumn(nativeMlhfm)
        val me7LogList = Me7LogUtil.findMe7Logs(me7Log, minThrottleAngle, LAMBDA_CONTROL_ENABLED, minRpm, minPointsMe7)
        val afrLogList = AfrLogUtil.findAfrLogs(afrLog, minThrottleAngle, minRpm, maxAfr, minPointsAfr)
        generateMlhfm(mlhfm, me7LogList, afrLogList)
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

    private fun generateMlhfm(mlhfm: Map3d, me7LogList: List<Map<Me7LogFileContract.Header, List<Double>>>, afrLogList: List<Map<String, List<Double>>>) {
        val mlhfmVoltage = mlhfm.yAxis.toList()
        calculateCorrections(me7LogList, afrLogList, mlhfmVoltage)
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
            arrayOf(maxOf(0.0, oldKghr[i] * (totalCorrectionError[voltage[i]]!! + 1)))
        }
        correctedMlhfm.zAxis = newKghr
    }

    private fun smooth(correctedAfrList: ArrayList<Double>, window: Int) {
        val halfWindow = window / 2
        val meanTempCorrections = correctedAfrList.map { it }.toDoubleArray()
        val mean = Mean()
        for (i in meanTempCorrections.indices) {
            if (i > halfWindow && i < meanTempCorrections.size - halfWindow) {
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
            val corrections = correctionsAfrMap[voltage]!!
            val meanValue = mean.evaluate(corrections.toDoubleArray(), 0, corrections.size)
            meanAfrMap[voltage] = meanValue
            val mode = StatUtils.mode(corrections.toDoubleArray())
            modeAfrMap[voltage] = mode
            var correction = meanValue
            for (v in mode) correction += v
            correction /= 1 + mode.size
            correctedAfrList.add(correction)
        }
        return correctedAfrList
    }

    private fun calculateCorrections(me7LogList: List<Map<Me7LogFileContract.Header, List<Double>>>, afrLogList: List<Map<String, List<Double>>>, mlhfmVoltageList: List<Double>) {
        val size = minOf(me7LogList.size, afrLogList.size)
        if (me7LogList.size != afrLogList.size) {
            System.err.println("[OpenLoopMlhfmCorrectionManager] Warning: ME7 pull count (${me7LogList.size}) does not match AFR pull count (${afrLogList.size}). Only the first $size pulls will be used.")
        }

        for (mlhfmVoltage in mlhfmVoltageList) {
            correctionsAfrMap[mlhfmVoltage] = mutableListOf()
        }

        transientFilterApplied = false
        transientFilterRemoved = 0
        additiveAdaptationLogged = false
        additiveNotCorrectedSamples = 0

        for (i in 0 until size) {
            val me7Log = me7LogList[i]
            val afrLog = afrLogList[i]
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
                if (rka != 0.0 && purgeLogged && purgeInPull[k] != 0.0) return null
                val lamsbg = if (lamsbgInPull.size == pullSize) lamsbgInPull[k] else null
                return Me7FuelChain.withAdditive(stftInPull[k], ltftInPull[k], rkInPull[k], rka, lamsbg)
            }
            if (hasAdditive) {
                additiveAdaptationLogged = true
                additiveNotCorrectedSamples += (1 until pullSize - 1).count { k ->
                    !(transientActive && transientInPull[k] != 0.0) && chainFactor(k) == null
                }
            }

            for (j in mlhfmVoltageList.indices) {
                val mlhfmVoltage = mlhfmVoltageList[j]
                val me7VoltageList = me7Log[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!
                val me7VoltageIndices = getVoltageToMatchIndices(j, mlhfmVoltageList, me7VoltageList)

                for (me7Index in me7VoltageIndices) {
                    if (transientActive && transientInPull[me7Index] != 0.0) continue
                    if (me7Index != 0 && me7Index != me7VoltageList.size - 1) {
                        val rpm = me7Log[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!![me7Index]
                        val targetAfr = me7Log[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER]!![me7Index]

                        val afrIndex = Index.getInsertIndex(afrLog[AfrLogFileContract.RPM_HEADER]!!, rpm)
                        val afrList = afrLog[AfrLogFileContract.AFR_HEADER]!!
                        val afr = afrList[minOf(afrIndex, afrList.size - 1)] / 14.7
                        // rawAfr = afr · chain factor (see above). The old code computed
                        // afr / (1 − ((fr−1) + (ltft−1))) — a sum of the trim deviations,
                        // wrong beyond first order.
                        val totalFactor = chainFactor(me7Index) ?: continue
                        val rawAfr = afr * totalFactor
                        val afrCorrection = (rawAfr / targetAfr) - 1

                        correctionsAfrMap[mlhfmVoltage]!!.add(afrCorrection)
                    } else {
                        correctionsAfrMap[mlhfmVoltage]!!.add(Double.NaN)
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

    companion object {
        private const val LAMBDA_CONTROL_ENABLED = 0.0
    }
}
