package support

import kotlin.math.abs
import kotlin.math.max

/**
 * Independent oracle for shared-axis resampling expectations.
 *
 * Deliberately does NOT call Kfzw, AxisRescaler, SharedAxisResample, RescaleAxis or
 * BinWriter — it re-derives the expected bytes from first principles so a defect in
 * the production code cannot leak into the expectation:
 *
 *  - textbook row-wise linear interpolation between the bracketing stock breakpoints,
 *    linear extrapolation from the edge pair outside the stock range;
 *  - the ME7 minimum ignition angle floor of −13.5 grad KW (FR: zwmn; mirrored by
 *    the KFZWOP calculator);
 *  - quantization to the byte the writer must produce for a `A * X` XDF equation:
 *    raw = value / A, snapped to the nearest integer when within 8 ulp
 *    (floating-point noise), otherwise truncated toward zero.
 */
object SharedAxisResampleOracle {

    fun interpolateRow(xs: DoubleArray, zs: DoubleArray, x: Double, floor: Double = -13.5): Double {
        val i = when {
            x <= xs[0] -> 0
            x >= xs[xs.size - 2] -> xs.size - 2
            else -> {
                var k = 0
                while (!(xs[k] <= x && x <= xs[k + 1])) k++
                k
            }
        }
        val t = (x - xs[i]) / (xs[i + 1] - xs[i])
        return max(zs[i] + t * (zs[i + 1] - zs[i]), floor)
    }

    /** raw = value / scale with the writer's snap-or-truncate integer rule. */
    fun quantize(value: Double, scale: Double): Long {
        val raw = value / scale
        val nearest = Math.rint(raw)
        val snapped = if (abs(raw - nearest) <= 8 * Math.ulp(max(1.0, abs(raw)))) nearest else raw
        return snapped.toLong()
    }

    /**
     * Expected z bytes (one byte per cell, scale `zScale`) after resampling every row
     * of [stockZRaw] (raw bytes) from [stockAxis] onto [newAxis].
     */
    fun expectedResampledBytes(
        stockAxis: DoubleArray,
        stockZRaw: Array<IntArray>,
        newAxis: DoubleArray,
        zScale: Double
    ): Array<IntArray> = Array(stockZRaw.size) { r ->
        val engRow = DoubleArray(stockZRaw[r].size) { c -> stockZRaw[r][c] * zScale }
        IntArray(newAxis.size) { c ->
            (quantize(interpolateRow(stockAxis, engRow, newAxis[c]), zScale).toInt() and 0xFF)
        }
    }
}
