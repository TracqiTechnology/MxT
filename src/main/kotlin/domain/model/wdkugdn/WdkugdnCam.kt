package domain.model.wdkugdn

import data.parser.me7log.WdkugdnLogParser

/**
 * The cam angle the calculation reads KFURL and KFPRG at, per WDKUGDN breakpoint, from the logs of the tool.
 *
 * A sample counts when it is a full-throttle sample (wdkba at least [WOT_MIN_THROTTLE], the MxT convention: Optimizer
 * `filterWotEntries(minThrottleAngle = 80.0)`) and carries a cam angle (the column Setup → Log Headers names). It belongs to the breakpoint whose bin holds its
 * nmot: bins end at the midpoints between neighbouring breakpoints, and the outer bins reach half the neighbouring gap
 * beyond the first and the last breakpoint (the 551M's 240 .. 6000 rpm: 100 .. 6500). A breakpoint's angle is the mean
 * angle of all its samples in all logs; the angle is averaged, and KFURL and KFPRG are read at the mean (outputs are
 * not averaged). A breakpoint without samples has no angle.
 */
object WdkugdnCam {
    const val WOT_MIN_THROTTLE = 80.0

    class Result(
        /** One entry per breakpoint, null where no WOT sample with a cam angle fell in its bin. */
        val angles: List<Double?>,
        /** The column the angles were read from: Setup → Log Headers' intake cam angle. */
        val column: String,
        /** How many logs the angles come from. */
        val logCount: Int,
    ) {
        val uncovered: List<Int> get() = angles.indices.filter { angles[it] == null }
    }

    /** The bin of [rpm] among the breakpoints [axis] (increasing), or null outside the outer bins. */
    fun binOf(axis: List<Double>, rpm: Double): Int? {
        if (axis.isEmpty() || !rpm.isFinite()) return null
        if (axis.size == 1) return 0
        val low = axis.first() - (axis[1] - axis[0]) / 2
        val high = axis.last() + (axis.last() - axis[axis.size - 2]) / 2
        if (rpm < low || rpm > high) return null
        for (i in 0 until axis.size - 1) {
            if (rpm < (axis[i] + axis[i + 1]) / 2) return i
        }
        return axis.size - 1
    }

    /** The mean cam angle per breakpoint of [axis] over the WOT samples of [logs]; [column] names where it was read. */
    fun bin(axis: List<Double>, logs: List<WdkugdnLogParser.Log>, column: String): Result {
        val sum = DoubleArray(axis.size)
        val count = IntArray(axis.size)
        for (log in logs) {
            for (sample in log.samples) {
                if (sample.throttle < WOT_MIN_THROTTLE) continue
                val at = binOf(axis, sample.rpm) ?: continue
                sum[at] += sample.cam
                count[at]++
            }
        }
        return Result(List(axis.size) { if (count[it] > 0) sum[it] / count[it] else null }, column, logs.size)
    }
}
