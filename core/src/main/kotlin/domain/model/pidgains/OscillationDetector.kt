package domain.model.pidgains

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Detects a sustained, roughly sinusoidal oscillation in one WOT pull's boost deviation signal.
 *
 * Citations:
 * - ME7 `me7/me7-raw.txt` 144459-144468
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108923-108931
 *
 * Threshold constants below are MxT's operational reading of "clearly sine-like"
 * (minimum cycle count, samples per period, period uniformity, and amplitude above the
 * logged sensor step). They are NOT numbers specified by the Funktionsrahmen.
 */
object OscillationDetector {
    const val MIN_CYCLES = 3
    const val MIN_SAMPLES_PER_PERIOD = 6.0
    const val MAX_PERIOD_CV = 0.15
    const val MAX_PERIOD_REL_DEVIATION = 0.20
    const val MIN_AMPLITUDE_STEPS = 3.0
    const val MIN_AMPLITUDE_HPA = 15.0
    const val DEFAULT_SIGNAL_STEP_HPA = 10.0
    const val REFUSED_MESSAGE = "No clear oscillation in these logs"

    data class Sample(val timeSec: Double, val deviationHpa: Double)

    sealed interface Result {
        data class Periodic(val periodSec: Double, val cycles: Int, val amplitudeHpa: Double) : Result
        data class Refused(val reason: String) : Result
    }

    /**
     * Checks whether [pull] contains a clearly periodic oscillation using mean-removed
     * upward zero crossings with linear interpolation and hysteresis.
     */
    fun detect(pull: List<Sample>, signalStepHpa: Double = DEFAULT_SIGNAL_STEP_HPA): Result {
        val minSamples = ceil(MIN_CYCLES * MIN_SAMPLES_PER_PERIOD).toInt()
        if (pull.size < minSamples) {
            return Result.Refused("Too few samples (${pull.size}, need at least $minSamples)")
        }
        for (i in pull.indices) {
            val s = pull[i]
            if (!s.timeSec.isFinite() || !s.deviationHpa.isFinite()) {
                return Result.Refused("Timestamps or deviation values are missing")
            }
            if (i > 0 && s.timeSec <= pull[i - 1].timeSec) {
                return Result.Refused("Timestamps are missing or not strictly increasing")
            }
        }

        val step = if (signalStepHpa.isFinite() && signalStepHpa > 0.0) signalStepHpa else DEFAULT_SIGNAL_STEP_HPA
        val minRequiredAmp = maxOf(MIN_AMPLITUDE_HPA, MIN_AMPLITUDE_STEPS * step)

        val mean = pull.sumOf { it.deviationHpa } / pull.size
        val centered = DoubleArray(pull.size) { pull[it].deviationHpa - mean }
        val minVal = centered.min()
        val maxVal = centered.max()
        val overallHalfP2p = (maxVal - minVal) / 2.0
        if (overallHalfP2p < minRequiredAmp) {
            return Result.Refused("Amplitude (${overallHalfP2p.toInt()} hPa) is at or near the sensor step")
        }

        val hysteresis = maxOf(0.5 * step, 0.1 * overallHalfP2p)
        val crossings = mutableListOf<Double>()
        var armedLow = centered[0] <= -hysteresis
        for (i in 1 until pull.size) {
            val y0 = centered[i - 1]
            val y1 = centered[i]
            if (!armedLow && y1 <= -hysteresis) {
                armedLow = true
            }
            if (armedLow && y0 <= 0.0 && y1 > 0.0) {
                val frac = -y0 / (y1 - y0)
                val tCross = pull[i - 1].timeSec + frac * (pull[i].timeSec - pull[i - 1].timeSec)
                crossings.add(tCross)
                armedLow = false
            }
        }

        val cycles = crossings.size - 1
        if (cycles < MIN_CYCLES) {
            return Result.Refused("Too few complete cycles ($cycles, need at least $MIN_CYCLES)")
        }

        val periods = DoubleArray(cycles) { crossings[it + 1] - crossings[it] }
        val meanPeriod = periods.average()
        if (!meanPeriod.isFinite() || meanPeriod <= 0.0) {
            return Result.Refused("Invalid oscillation period")
        }

        val variance = periods.sumOf { (it - meanPeriod) * (it - meanPeriod) } / cycles
        val cv = sqrt(variance) / meanPeriod
        val maxRelDev = periods.maxOf { abs(it - meanPeriod) / meanPeriod }
        if (cv > MAX_PERIOD_CV || maxRelDev > MAX_PERIOD_REL_DEVIATION) {
            return Result.Refused("Period is uneven across cycles")
        }

        val firstIdx = pull.indexOfFirst { it.timeSec >= crossings.first() }.coerceAtLeast(0)
        val lastIdx = pull.indexOfLast { it.timeSec <= crossings.last() }.coerceAtLeast(firstIdx)
        val coveredSpan = crossings.last() - crossings.first()
        val avgDt = if (lastIdx > firstIdx) {
            (pull[lastIdx].timeSec - pull[firstIdx].timeSec) / (lastIdx - firstIdx)
        } else {
            coveredSpan
        }
        val samplesPerPeriod = if (avgDt > 0.0) meanPeriod / avgDt else 0.0
        if (samplesPerPeriod < MIN_SAMPLES_PER_PERIOD) {
            return Result.Refused("Too few samples per period")
        }

        val cycleAmplitudes = DoubleArray(cycles) { c ->
            val tStart = crossings[c]
            val tEnd = crossings[c + 1]
            var cMin = Double.POSITIVE_INFINITY
            var cMax = Double.NEGATIVE_INFINITY
            for (i in pull.indices) {
                val t = pull[i].timeSec
                if (t in tStart..tEnd) {
                    val y = centered[i]
                    if (y < cMin) cMin = y
                    if (y > cMax) cMax = y
                }
            }
            if (cMax >= cMin) (cMax - cMin) / 2.0 else 0.0
        }
        if (cycleAmplitudes.any { it < minRequiredAmp }) {
            return Result.Refused("Oscillation decays or is not sustained across cycles")
        }
        val sortedAmps = cycleAmplitudes.sortedArray()
        val medianAmp = if (sortedAmps.size % 2 == 1) {
            sortedAmps[sortedAmps.size / 2]
        } else {
            (sortedAmps[sortedAmps.size / 2 - 1] + sortedAmps[sortedAmps.size / 2]) / 2.0
        }

        return Result.Periodic(periodSec = meanPeriod, cycles = cycles, amplitudeHpa = medianAmp)
    }

    /** Detects across one or more pulls; picks the periodic result with the most cycles (breaking ties by amplitude). */
    fun detectBestPull(pulls: List<List<Sample>>, signalStepHpa: Double = DEFAULT_SIGNAL_STEP_HPA): Result =
        detectBestPullWithIndex(pulls, signalStepHpa).second

    /** Same as [detectBestPull], also returning the winning pull index (or -1 when refused). */
    fun detectBestPullWithIndex(
        pulls: List<List<Sample>>,
        signalStepHpa: Double = DEFAULT_SIGNAL_STEP_HPA
    ): Pair<Int, Result> {
        if (pulls.isEmpty()) return -1 to Result.Refused(REFUSED_MESSAGE)
        var bestIndex = -1
        var best: Result.Periodic? = null
        var firstRefusal: Result.Refused? = null
        for ((idx, pull) in pulls.withIndex()) {
            when (val r = detect(pull, signalStepHpa)) {
                is Result.Periodic -> {
                    val prev = best
                    if (prev == null || r.cycles > prev.cycles || (r.cycles == prev.cycles && r.amplitudeHpa > prev.amplitudeHpa)) {
                        best = r
                        bestIndex = idx
                    }
                }
                is Result.Refused -> if (firstRefusal == null) firstRefusal = r
            }
        }
        return if (best != null) bestIndex to best else -1 to (firstRefusal ?: Result.Refused(REFUSED_MESSAGE))
    }
}
