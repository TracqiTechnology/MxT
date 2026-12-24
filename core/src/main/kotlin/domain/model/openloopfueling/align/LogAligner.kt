package domain.model.openloopfueling.align

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Engine speed over time, as one logger recorded it. Samples that are not a running engine (a dropout, the ignition
 * on with the engine off) are left out, and nothing is read across a hole longer than [MAX_GAP_SECONDS].
 */
class RpmTrace private constructor(private val times: DoubleArray, private val rpm: DoubleArray) {
    val isEmpty: Boolean get() = times.size < 2
    val start: Double get() = times.first()
    val end: Double get() = times.last()
    val size: Int get() = times.size

    fun time(i: Int): Double = times[i]
    fun rpm(i: Int): Double = rpm[i]

    /** The speed at [t], between its two neighbouring samples; NaN where the log has none. */
    fun at(t: Double): Double = interpolate(times, rpm, t, MAX_GAP_SECONDS)

    companion object {
        const val MAX_GAP_SECONDS = 1.0
        private const val MIN_RUNNING_RPM = 200.0

        fun of(times: List<Double>, rpm: List<Double>): RpmTrace {
            val t = ArrayList<Double>(times.size)
            val r = ArrayList<Double>(times.size)
            for (i in 0 until minOf(times.size, rpm.size)) {
                if (!times[i].isFinite() || !rpm[i].isFinite() || rpm[i] < MIN_RUNNING_RPM) continue
                if (t.isNotEmpty() && times[i] <= t.last()) continue
                t.add(times[i])
                r.add(rpm[i])
            }
            return RpmTrace(t.toDoubleArray(), r.toDoubleArray())
        }
    }
}

/** [values] at [t] on ascending [times]; NaN outside them or inside a hole longer than [maxGap]. */
private fun interpolate(times: DoubleArray, values: DoubleArray, t: Double, maxGap: Double): Double {
    if (times.isEmpty() || t < times.first() || t > times.last()) return Double.NaN
    val found = times.binarySearch(t)
    if (found >= 0) return values[found]
    val next = -found - 1
    val previous = next - 1
    val gap = times[next] - times[previous]
    if (gap > maxGap) return Double.NaN
    return values[previous] + (values[next] - values[previous]) * (t - times[previous]) / gap
}

/** Whether a wideband log was recorded with an ME7 log, and where it sits on the ME7 log's time. */
sealed interface LogAlignment {
    /**
     * The same drive: wideband time = ME7 time + [offsetSeconds]. [rpmDifference] is the RMS difference between the two
     * engine speeds over the [overlapSeconds] both logs cover.
     */
    data class Aligned(
        val offsetSeconds: Double,
        val rpmDifference: Double,
        val overlapSeconds: Double,
        val manual: Boolean = false,
    ) : LogAlignment

    /** Not shown to be the same drive, so no AFR is read from the wideband log. */
    data class Refused(val reason: Reason, val rpmDifference: Double? = null) : LogAlignment {
        val text: String
            get() = when (reason) {
                Reason.NO_ME7_RPM -> "the ME7 log has no RPM"
                Reason.NO_WIDEBAND_RPM -> "the Zeitronix log has no RPM"
                Reason.NO_OVERLAP -> "the logs don't overlap"
                Reason.TOO_SHORT -> "too short to match without matching clocks"
                Reason.RPM_DIFFERS -> "RPM differs by ${rpmDifference?.roundToLong() ?: "?"} rpm"
                Reason.SEVERAL_FITS -> "RPM fits at more than one time"
            }
    }

    enum class Reason { NO_ME7_RPM, NO_WIDEBAND_RPM, NO_OVERLAP, TOO_SHORT, RPM_DIFFERS, SEVERAL_FITS }
}

/**
 * Finds the time offset between an ME7 log and a wideband log of the same drive.
 *
 * Both are normally recorded on one computer, so their clocks agree to a few seconds once whole time zones are taken
 * out (a Zeitronix export can be hours off). RPM then confirms the pair and fixes the offset to a few hundredths of a
 * second. Clocks alone never pair two logs, and RPM alone only does over [MIN_OVERLAP_BY_RPM] of a drive that fits at
 * one time: a single pull looks like any other pull in that gear.
 *
 * The limits come from 388 ME7 logs of one car compared with one Zeitronix export. The log recorded with it differs by
 * 41 rpm with its clock 0.2 s off. Of the others, the closest on the clock (10 s or more) differs by 152 rpm and the
 * closest by RPM alone (60 s or more) by 353 rpm.
 */
object LogAligner {
    const val MAX_RPM_DIFFERENCE = 120.0

    /** A shift set by hand says where the logs belong, so it only has to look like the same drive. */
    const val MAX_RPM_DIFFERENCE_MANUAL = 300.0
    const val CLOCK_TOLERANCE_SECONDS = 5.0
    const val MIN_OVERLAP_ON_CLOCK = 10.0
    const val MIN_OVERLAP_BY_RPM = 60.0
    private const val MIN_OVERLAP_MANUAL = 3.0

    /** Every UTC offset in use is a multiple of a quarter of an hour. */
    private const val TIME_ZONE_STEP = 900.0
    private const val STEP = 0.2
    private const val SAME_FIT_SECONDS = 5.0
    private const val REFINE_RANGE_STEPS = 15
    private const val REFINE_STEP = 0.02

    private class Fit(val offset: Double, val difference: Double, val overlap: Double)

    /** [me7StartClock] is the ME7 log's start in seconds on the computer's clock (any whole hours may be missing), if it states one. */
    fun align(me7: RpmTrace, wideband: RpmTrace, me7StartClock: Double?): LogAlignment {
        missingRpm(me7, wideband)?.let { return it }
        val fits = scan(me7, wideband)

        val onClock = me7StartClock?.let { clock ->
            fits.filter { abs(clockError(it.offset, clock)) <= CLOCK_TOLERANCE_SECONDS }
                .groupBy { ((it.offset - clock) / TIME_ZONE_STEP).roundToLong() }.values
                .map { zone -> refine(me7, wideband, zone.minBy { it.difference }) }
        }.orEmpty()
        val confirmed = onClock.filter { it.difference <= MAX_RPM_DIFFERENCE }
        // Where only the ends of the logs meet, both may idle: the drive itself decides, not the closest few seconds.
        val longest = confirmed.maxOfOrNull { it.overlap } ?: 0.0
        confirmed.filter { it.overlap >= longest / 2 }.minByOrNull { it.difference }?.let { return it.aligned() }

        val long = fits.filter { it.overlap >= MIN_OVERLAP_BY_RPM }
        val coarse = long.minByOrNull { it.difference }
            ?: return onClock.minByOrNull { it.difference }?.let(::differs) ?: LogAlignment.Refused(LogAlignment.Reason.TOO_SHORT)
        val best = refine(me7, wideband, coarse)
        if (best.difference > MAX_RPM_DIFFERENCE) return differs(best)
        val runnerUp = long.filter { abs(it.offset - coarse.offset) > SAME_FIT_SECONDS }.minOfOrNull { it.difference }
        if (runnerUp != null && runnerUp < maxOf(MAX_RPM_DIFFERENCE, 2 * best.difference)) {
            return LogAlignment.Refused(LogAlignment.Reason.SEVERAL_FITS)
        }
        return best.aligned()
    }

    /** The pair at an offset the user set. */
    fun alignManually(me7: RpmTrace, wideband: RpmTrace, offsetSeconds: Double): LogAlignment {
        missingRpm(me7, wideband)?.let { return it }
        val fit = fitAt(me7, wideband, offsetSeconds)
        return when {
            fit.overlap < MIN_OVERLAP_MANUAL -> LogAlignment.Refused(LogAlignment.Reason.NO_OVERLAP)
            fit.difference > MAX_RPM_DIFFERENCE_MANUAL -> differs(fit)
            else -> LogAlignment.Aligned(fit.offset, fit.difference, fit.overlap, manual = true)
        }
    }

    /**
     * The offset the two clocks give on their own: a shift of zero. Of the time zones it takes the one nearest [near],
     * or without one the zone in which the logs overlap most. Without clocks that overlap, both logs start together.
     */
    fun clockOffset(me7: RpmTrace, wideband: RpmTrace, me7StartClock: Double?, near: Double? = null): Double {
        if (me7.isEmpty || wideband.isEmpty) return 0.0
        val together = wideband.start - me7.start
        if (me7StartClock == null) return together
        if (near != null) return near - clockError(near, me7StartClock)
        val first = wideband.start - me7.end
        val last = wideband.end - me7.start
        return generateSequence(first - floorMod(first - me7StartClock) + TIME_ZONE_STEP) { it + TIME_ZONE_STEP }
            .takeWhile { it < last }
            .maxByOrNull { minOf(me7.end + it, wideband.end) - maxOf(me7.start + it, wideband.start) }
            ?: together
    }

    private fun missingRpm(me7: RpmTrace, wideband: RpmTrace): LogAlignment.Refused? = when {
        me7.isEmpty -> LogAlignment.Refused(LogAlignment.Reason.NO_ME7_RPM)
        wideband.isEmpty -> LogAlignment.Refused(LogAlignment.Reason.NO_WIDEBAND_RPM)
        else -> null
    }

    private fun Fit.aligned() = LogAlignment.Aligned(offset, difference, overlap)

    private fun differs(fit: Fit) = LogAlignment.Refused(LogAlignment.Reason.RPM_DIFFERS, fit.difference)

    private fun floorMod(seconds: Double): Double = seconds - floor(seconds / TIME_ZONE_STEP) * TIME_ZONE_STEP

    /** How far [offset] is from the clocks agreeing in some time zone. */
    private fun clockError(offset: Double, me7StartClock: Double): Double =
        floorMod(offset - me7StartClock + TIME_ZONE_STEP / 2) - TIME_ZONE_STEP / 2

    /** The RPM difference at every offset, a [STEP] apart, at which the logs share at least [MIN_OVERLAP_ON_CLOCK]. */
    private fun scan(me7: RpmTrace, wideband: RpmTrace): List<Fit> {
        val a = resample(me7)
        val b = resample(wideband)
        val minSamples = (MIN_OVERLAP_ON_CLOCK / STEP).roundToLong().toInt()
        val fits = ArrayList<Fit>()
        for (lag in -(a.size - minSamples)..(b.size - minSamples)) {
            var sum = 0.0
            var n = 0
            for (k in maxOf(0, -lag) until minOf(a.size, b.size - lag)) {
                val d = a[k] - b[k + lag]
                if (d.isNaN()) continue
                sum += d * d
                n++
            }
            if (n >= minSamples) fits.add(Fit(wideband.start - me7.start + lag * STEP, sqrt(sum / n), n * STEP))
        }
        return fits
    }

    private fun resample(trace: RpmTrace): DoubleArray =
        DoubleArray(((trace.end - trace.start) / STEP).toInt() + 1) { trace.at(trace.start + it * STEP) }

    private fun refine(me7: RpmTrace, wideband: RpmTrace, coarse: Fit): Fit =
        (-REFINE_RANGE_STEPS..REFINE_RANGE_STEPS)
            .map { fitAt(me7, wideband, coarse.offset + it * REFINE_STEP) }
            .filter { it.difference.isFinite() }
            .minByOrNull { it.difference } ?: coarse

    private fun fitAt(me7: RpmTrace, wideband: RpmTrace, offset: Double): Fit {
        var sum = 0.0
        var n = 0
        var overlap = 0.0
        for (i in 0 until me7.size) {
            val other = wideband.at(me7.time(i) + offset)
            if (other.isNaN()) continue
            val d = me7.rpm(i) - other
            sum += d * d
            n++
            if (i > 0) overlap += (me7.time(i) - me7.time(i - 1)).coerceAtMost(RpmTrace.MAX_GAP_SECONDS)
        }
        return Fit(offset, if (n == 0) Double.POSITIVE_INFINITY else sqrt(sum / n), overlap)
    }
}
