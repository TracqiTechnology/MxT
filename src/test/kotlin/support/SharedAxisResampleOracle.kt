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
 *  - textbook row-wise linear interpolation between the bracketing stock breakpoints;
 *    outside the stock range, linear extrapolation from the edge pair (the KFZWOP
 *    calculator) or the edge value held (`holdEdges`: a shared-axis sibling resampled
 *    by SharedAxisBatch.build, #136; Bosch never extrapolates a map along an axis);
 *  - the ME7 minimum ignition angle floor of −13.5 grad KW (FR: zwmn; mirrored by
 *    the KFZWOP calculator; a sibling has none: pass Double.NEGATIVE_INFINITY);
 *  - quantization to the byte the writer must produce for a `A * X` XDF equation:
 *    raw = value / A, snapped to the nearest integer when within 8 ulp
 *    (floating-point noise), otherwise truncated toward zero.
 */
object SharedAxisResampleOracle {

    fun interpolateRow(
        xs: DoubleArray,
        zs: DoubleArray,
        x: Double,
        floor: Double = -13.5,
        holdEdges: Boolean = false
    ): Double {
        if (holdEdges && x <= xs[0]) return max(zs[0], floor)
        if (holdEdges && x >= xs[xs.size - 1]) return max(zs[zs.size - 1], floor)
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
     * Expected z values (engineering units) after resampling every row of [stockZ]
     * from [stockAxis] onto [newAxis] (x dimension only). [floor] is the KFZWOP
     * calculator's −13.5 grad KW minimum; a map resampled as a shared-axis sibling
     * (SharedAxisBatch.build) has none and holds its edge values: pass
     * Double.NEGATIVE_INFINITY and holdEdges = true.
     */
    fun expectedResampledValues(
        stockAxis: DoubleArray,
        stockZ: Array<DoubleArray>,
        newAxis: DoubleArray,
        floor: Double = -13.5,
        holdEdges: Boolean = false
    ): Array<DoubleArray> = Array(stockZ.size) { r ->
        DoubleArray(newAxis.size) { c -> interpolateRow(stockAxis, stockZ[r], newAxis[c], floor, holdEdges) }
    }

    /**
     * Largest difference allowed between [expectedResampledValues] on a re-parsed
     * (quantized) axis and the stored resample of one row: one raw step of the z
     * encoding (the writer truncates) plus the row's steepest slope times one raw
     * step of the axis encoding (the batch resampled onto the unquantized axis).
     */
    fun rowTolerance(stockAxis: DoubleArray, stockRow: DoubleArray, zStep: Double, axisStep: Double): Double {
        val slope = (0 until stockAxis.size - 1).maxOf { i ->
            abs(stockRow[i + 1] - stockRow[i]) / (stockAxis[i + 1] - stockAxis[i])
        }
        return zStep + slope * axisStep + 1e-9
    }

    /**
     * Expected z bytes (one byte per cell, scale `zScale`) after resampling every row
     * of [stockZRaw] (raw bytes) from [stockAxis] onto [newAxis] ([floor] and
     * [holdEdges] as for [expectedResampledValues]).
     */
    fun expectedResampledBytes(
        stockAxis: DoubleArray,
        stockZRaw: Array<IntArray>,
        newAxis: DoubleArray,
        zScale: Double,
        floor: Double = -13.5,
        holdEdges: Boolean = false
    ): Array<IntArray> = Array(stockZRaw.size) { r ->
        val engRow = DoubleArray(stockZRaw[r].size) { c -> stockZRaw[r][c] * zScale }
        IntArray(newAxis.size) { c ->
            (quantize(interpolateRow(stockAxis, engRow, newAxis[c], floor, holdEdges), zScale).toInt() and 0xFF)
        }
    }
}
