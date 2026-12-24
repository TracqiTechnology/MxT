package domain.model.openloopfueling.align

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.model.openloopfueling.util.AfrLogUtil
import domain.model.openloopfueling.util.Me7LogUtil
import kotlin.math.abs

/** A wideband log on an ME7 log's time: wideband time = ME7 time + [offsetSeconds]. */
class AlignedWideband(val log: Map<String, List<Double>>, val offsetSeconds: Double)

/** An ME7 log and the wideband logs recorded with it, the best fit first. */
class AlignedLogs(val me7: Map<Me7LogFileContract.Header, List<Double>>, val widebands: List<AlignedWideband>) {
    constructor(me7: Map<Me7LogFileContract.Header, List<Double>>, wideband: Map<String, List<Double>>, offsetSeconds: Double) :
        this(me7, listOf(AlignedWideband(wideband, offsetSeconds)))
}

/**
 * One open-loop pull: the ME7 channels and the AFR the wideband read at each of their samples (null: no reading).
 * [widebandIndex] says which of [AlignedLogs.widebands] read it.
 */
class OpenLoopPull(
    val me7: Map<Me7LogFileContract.Header, List<Double>>,
    val measuredAfr: List<Double?>,
    val widebandIndex: Int,
)

/** What counts as an open-loop pull in either log. */
data class OpenLoopPullFilter(
    val minThrottleAngle: Double,
    val minRpm: Double,
    val minPointsMe7: Int,
    val minPointsAfr: Int,
    val maxAfr: Double,
    val transportLagMs: Double = 0.0,
    /** ME7.5 stays in lambda control during a pull (its own wideband), so B_lr does not mark one. */
    val widebandMe75Mode: Boolean = false,
)

object OpenLoopPulls {
    private const val LAMBDA_CONTROL_OFF = 0.0

    /** The nearest AFR sample counts up to this far away; further, the sensor has no reading for the moment. */
    private const val MAX_AFR_DISTANCE_SECONDS = 0.25

    /** The part of an ME7 pull that the wideband log must also show as a pull. */
    private const val MIN_COVERAGE = 0.5

    fun inMe7Log(
        log: Map<Me7LogFileContract.Header, List<Double>>,
        filter: OpenLoopPullFilter,
    ): List<Map<Me7LogFileContract.Header, List<Double>>> = Me7LogUtil.findMe7Logs(
        log, filter.minThrottleAngle, if (filter.widebandMe75Mode) null else LAMBDA_CONTROL_OFF, filter.minRpm, filter.minPointsMe7,
    )

    fun inWidebandLog(log: Map<String, List<Double>>, filter: OpenLoopPullFilter): List<Map<String, List<Double>>> =
        AfrLogUtil.findAfrLogs(log, filter.minThrottleAngle, filter.minRpm, filter.maxAfr, filter.minPointsAfr)

    /** The ME7 pulls of [logs] that a wideband log shows too, each with the AFR read at the same time. */
    fun measured(logs: AlignedLogs, filter: OpenLoopPullFilter): List<OpenLoopPull> {
        val widebands = logs.widebands.map { WidebandPulls(it, filter) }
        return inMe7Log(logs.me7, filter).mapNotNull { pull ->
            val times = pull[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
            if (times.isEmpty()) return@mapNotNull null
            val index = widebands.indexOfFirst { it.covers(times.first(), times.last()) }
            if (index < 0) null else OpenLoopPull(pull, times.map(widebands[index]::afrAt), index)
        }
    }

    private class WidebandPulls(wideband: AlignedWideband, filter: OpenLoopPullFilter) {
        private val offset = wideband.offsetSeconds
        private val lag = filter.transportLagMs / 1000.0
        private val times = wideband.log[AfrLogFileContract.TIMESTAMP].orEmpty().toDoubleArray()
        private val afr = wideband.log[AfrLogFileContract.AFR_HEADER].orEmpty().toDoubleArray()
        private val spans = if (times.isEmpty()) emptyList() else inWidebandLog(wideband.log, filter).mapNotNull {
            it[AfrLogFileContract.TIMESTAMP]?.takeIf { t -> t.isNotEmpty() }?.let { t -> t.first() to t.last() }
        }

        fun covers(start: Double, end: Double): Boolean {
            val shared = spans.sumOf { (from, to) -> (minOf(to, end + offset) - maxOf(from, start + offset)).coerceAtLeast(0.0) }
            return shared > 0.0 && shared >= MIN_COVERAGE * (end - start)
        }

        /**
         * Exhaust gas reaches the sensor [lag] after the ECU metered it. Only the wideband log's own pull counts: as the
         * throttle opens, the sensor still reads the lean gas from before.
         */
        fun afrAt(me7Time: Double): Double? {
            val t = me7Time + offset + lag
            val found = times.binarySearch(t)
            val next = if (found >= 0) found else -found - 1
            val nearest = listOf(next - 1, next).filter { it in times.indices }.minBy { abs(times[it] - t) }
            val read = times[nearest]
            if (abs(read - t) > MAX_AFR_DISTANCE_SECONDS || spans.none { (from, to) -> read in from..to + lag }) return null
            return afr[nearest].takeIf { it.isFinite() && it > 0.0 }
        }
    }
}
