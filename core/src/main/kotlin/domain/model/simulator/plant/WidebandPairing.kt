package domain.model.simulator.plant

import data.contract.AfrLogFileContract
import data.parser.afrlog.AfrLogParser
import domain.model.openloopfueling.align.LogAligner
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.RpmTrace
import java.io.File
import kotlin.math.abs

/** An external wideband (Zeitronix) log. */
class WidebandLog private constructor(val name: String, val rpm: RpmTrace, private val times: DoubleArray, private val afr: DoubleArray) {

    /** Lambda at [t] on this log's clock; NaN where it has no reading. */
    fun lambdaAt(t: Double): Double {
        val found = times.binarySearch(t)
        val next = if (found >= 0) found else -found - 1
        val nearest = listOf(next - 1, next).filter { it in times.indices }.minByOrNull { abs(times[it] - t) } ?: return Double.NaN
        return if (abs(times[nearest] - t) <= MAX_DISTANCE_SECONDS) afr[nearest] / STOICH_AFR else Double.NaN
    }

    companion object {
        /** Zeitronix writes lambda as the AFR of gasoline, whatever the fuel. */
        private const val STOICH_AFR = 14.7
        private const val MAX_DISTANCE_SECONDS = 0.25

        fun read(file: File): WidebandLog? {
            val data = AfrLogParser.parseFile(file)
            val times = data[AfrLogFileContract.TIMESTAMP].orEmpty()
            val afr = data[AfrLogFileContract.AFR_HEADER].orEmpty()
            if (times.isEmpty()) return null
            val ascending = times.indices.filter { it == 0 || times[it] > times[it - 1] }
            return WidebandLog(
                file.name, RpmTrace.of(times, data[AfrLogFileContract.RPM_HEADER].orEmpty()),
                DoubleArray(ascending.size) { times[ascending[it]] }, DoubleArray(ascending.size) { afr[ascending[it]] }
            )
        }
    }
}

/** Gives the samples of an ECU log the lambda an external wideband measured on the same drive. */
object WidebandPairing {

    /**
     * [samples] of one ECU log with the lambda of the one of [widebands] recorded with it, or unchanged when none was.
     * [startClock] is the time the log says it started, in seconds past the hour.
     */
    fun withLambda(samples: List<EngineLogSample>, startClock: Double?, widebands: List<WidebandLog>): List<EngineLogSample> {
        if (widebands.isEmpty() || samples.none { it.isWot } || samples.any { it.isWot && it.actualLambda.isFinite() }) return samples
        val rpm = RpmTrace.of(samples.map { it.timeSec }, samples.map { it.rpm })
        val (log, fit) = widebands
            .mapNotNull { log -> (LogAligner.align(rpm, log.rpm, startClock) as? LogAlignment.Aligned)?.let { log to it } }
            .minByOrNull { (_, fit) -> fit.rpmDifference } ?: return samples
        return samples.map { it.copy(actualLambda = log.lambdaAt(it.timeSec + fit.offsetSeconds)) }
    }
}
