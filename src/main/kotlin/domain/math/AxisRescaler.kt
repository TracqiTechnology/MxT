package domain.math

import domain.math.map.Map3d
import kotlin.math.abs

enum class ResamplingMethod {
    BILINEAR,
    MONOTONE_CUBIC
}

/**
 * How values at breakpoints outside the source axis range are filled (bug #20).
 */
enum class EdgeMode {
    /**
     * Hold the edge value outside the source range — what the ECU itself does
     * (Gruppenkennfeld lookup never extrapolates beyond the outermost
     * Stützstellen). Default.
     */
    CLAMP,

    /**
     * Linear extension from the two outermost source breakpoints on each axis,
     * with the final value bounded to the source map's global min/max.
     *
     * Corner rule (points beyond both axes): the X pass linearly extends each
     * source row, the Y pass then linearly extends each resulting column —
     * intermediates are unbounded; only the final flagged cells are bounded.
     * A starting guess for new calibration, not a calibrated value.
     */
    LINEAR_BOUNDED
}

/**
 * Rescales a 3D map to new axis breakpoints using bilinear interpolation by
 * default, with separable monotone cubic Hermite interpolation available when
 * preserving a non-linear surface shape is preferable.
 *
 * When axis breakpoints change, the Z-values are recomputed in two passes:
 * 1. Interpolate each original row along the X-axis to the new X breakpoints
 * 2. Interpolate each resulting column along the Y-axis to the new Y breakpoints
 *
 * Exact source-axis intersections are always copied without interpolation.
 */
object AxisRescaler {

    /**
     * Result of a rescale operation with diagnostics.
     */
    data class RescaleResult(
        val rescaledMap: Map3d,
        /** Per-cell flags: true if the new breakpoint lies outside the source axis range; filled per [edgeMode] */
        val extrapolatedCells: Array<BooleanArray>,
        /** Number of cells whose breakpoint lies outside the source axis range; filled per [edgeMode] */
        val extrapolatedCount: Int,
        /** Number of cells where the new breakpoint exactly matched an original breakpoint */
        val exactMatchCount: Int,
        /** Total cells in the output map */
        val totalCells: Int,
        val method: ResamplingMethod = ResamplingMethod.BILINEAR,
        /** How out-of-range cells were filled (bug #20). */
        val edgeMode: EdgeMode = EdgeMode.CLAMP,
        /**
         * Source edge breakpoints the new axis extends beyond without keeping
         * them: values inside the old range near that edge will shift, because
         * the ECU's interpolation no longer passes through the calibrated edge.
         */
        val droppedEdges: List<DroppedEdge> = emptyList()
    )

    enum class Axis { X, Y }
    enum class AxisEnd { MIN, MAX }

    /** A source edge breakpoint absent from a new axis that extends beyond it. */
    data class DroppedEdge(val axis: Axis, val end: AxisEnd, val value: Double)

    private const val EXACT_MATCH_TOLERANCE = 1e-9

    /**
     * Rescale a map to new X-axis and/or Y-axis breakpoints.
     *
     * For each new grid point, the value is computed by first interpolating
     * along X for each original row, then interpolating those intermediate
     * values along Y with the selected [method].
     *
     * Points outside the original axis range are filled per [edgeMode]:
     * clamped to the nearest edge value by default (the ECU's own behavior),
     * or linearly extended from the two outermost source breakpoints and
     * bounded to the source map's min/max with [EdgeMode.LINEAR_BOUNDED].
     * A single-breakpoint axis always clamps (no slope to extend).
     *
     * @param original The source map to rescale
     * @param newXAxis New X-axis breakpoints (load, pressure, etc). Pass null to keep original.
     * @param newYAxis New Y-axis breakpoints (RPM, etc). Pass null to keep original.
     * @param method Bilinear by default; monotone cubic is available explicitly.
     * @param edgeMode How breakpoints outside the source range are filled (bug #20).
     * @return RescaleResult with the rescaled map and diagnostics
     * @throws IllegalArgumentException if axes are not strictly monotonically increasing
     */
    fun rescaleMap(
        original: Map3d,
        newXAxis: Array<Double>? = null,
        newYAxis: Array<Double>? = null,
        method: ResamplingMethod = ResamplingMethod.BILINEAR,
        edgeMode: EdgeMode = EdgeMode.CLAMP
    ): RescaleResult {
        require(isStrictlyIncreasing(original.xAxis)) {
            "Source X-axis must be finite and strictly monotonically increasing"
        }
        require(isStrictlyIncreasing(original.yAxis)) {
            "Source Y-axis must be finite and strictly monotonically increasing"
        }
        require(
            original.zAxis.size == original.yAxis.size &&
                original.zAxis.all { row ->
                    row.size == original.xAxis.size && row.all(Double::isFinite)
                }
        ) {
            "Source Z-data must be finite and match the source axis dimensions"
        }
        val xAxis = newXAxis ?: original.xAxis
        val yAxis = newYAxis ?: original.yAxis

        require(isStrictlyIncreasing(xAxis)) {
            "X-axis must be finite and strictly monotonically increasing"
        }
        require(isStrictlyIncreasing(yAxis)) {
            "Y-axis must be finite and strictly monotonically increasing"
        }

        // Compute extrapolation/exact-match diagnostics
        val extrapolated = Array(yAxis.size) { BooleanArray(xAxis.size) }
        var extrapolatedCount = 0
        var exactMatchCount = 0

        for (rowIdx in yAxis.indices) {
            for (colIdx in xAxis.indices) {
                val x = xAxis[colIdx]
                val y = yAxis[rowIdx]

                val outsideX = x < original.xAxis.first() || x > original.xAxis.last()
                val outsideY = y < original.yAxis.first() || y > original.yAxis.last()
                if (outsideX || outsideY) {
                    extrapolated[rowIdx][colIdx] = true
                    extrapolatedCount++
                }

                val exactX = original.xAxis.any { abs(it - x) < EXACT_MATCH_TOLERANCE }
                val exactY = original.yAxis.any { abs(it - y) < EXACT_MATCH_TOLERANCE }
                if (exactX && exactY) exactMatchCount++
            }
        }

        val zAxis = when (method) {
            ResamplingMethod.BILINEAR -> resampleBilinear(original, xAxis, yAxis, edgeMode)
            ResamplingMethod.MONOTONE_CUBIC -> resampleMonotoneCubic(original, xAxis, yAxis, edgeMode)
        }

        // LINEAR_BOUNDED: bound the out-of-range cells to the source map's
        // global min/max. In-range cells never exceed it (bilinear is a convex
        // combination; Fritsch–Carlson is monotone), so bounding flagged cells
        // only is sufficient and never alters exact intersections.
        if (edgeMode == EdgeMode.LINEAR_BOUNDED && extrapolatedCount > 0) {
            var sourceMin = Double.POSITIVE_INFINITY
            var sourceMax = Double.NEGATIVE_INFINITY
            for (row in original.zAxis) {
                for (v in row) {
                    if (v < sourceMin) sourceMin = v
                    if (v > sourceMax) sourceMax = v
                }
            }
            for (row in yAxis.indices) {
                for (col in xAxis.indices) {
                    if (extrapolated[row][col]) {
                        zAxis[row][col] = zAxis[row][col].coerceIn(sourceMin, sourceMax)
                    }
                }
            }
        }

        // Preserve exact source intersections byte-for-byte instead of relying on
        // an interpolator to reproduce them approximately.
        for (row in yAxis.indices) {
            val sourceRow = original.yAxis.indexOfFirst { abs(it - yAxis[row]) < EXACT_MATCH_TOLERANCE }
            if (sourceRow < 0) continue
            for (col in xAxis.indices) {
                val sourceCol = original.xAxis.indexOfFirst { abs(it - xAxis[col]) < EXACT_MATCH_TOLERANCE }
                if (sourceCol >= 0) zAxis[row][col] = original.zAxis[sourceRow][sourceCol]
            }
        }

        return RescaleResult(
            rescaledMap = Map3d(xAxis, yAxis, zAxis),
            extrapolatedCells = extrapolated,
            extrapolatedCount = extrapolatedCount,
            exactMatchCount = exactMatchCount,
            totalCells = xAxis.size * yAxis.size,
            method = method,
            edgeMode = edgeMode,
            droppedEdges = droppedEdges(original.xAxis, xAxis, Axis.X) +
                droppedEdges(original.yAxis, yAxis, Axis.Y)
        )
    }

    /**
     * Rescale only the X-axis (convenience method).
     */
    fun rescaleXAxis(
        original: Map3d,
        newXAxis: Array<Double>,
        method: ResamplingMethod = ResamplingMethod.BILINEAR,
        edgeMode: EdgeMode = EdgeMode.CLAMP
    ): RescaleResult = rescaleMap(original, newXAxis = newXAxis, method = method, edgeMode = edgeMode)

    /**
     * Rescale only the Y-axis (convenience method).
     */
    fun rescaleYAxis(
        original: Map3d,
        newYAxis: Array<Double>,
        method: ResamplingMethod = ResamplingMethod.BILINEAR,
        edgeMode: EdgeMode = EdgeMode.CLAMP
    ): RescaleResult = rescaleMap(original, newYAxis = newYAxis, method = method, edgeMode = edgeMode)

    /**
     * Flag a source edge breakpoint as dropped iff the new axis extends
     * strictly beyond that end AND the source edge breakpoint itself is absent
     * from the new axis (within [EXACT_MATCH_TOLERANCE]). A new axis that
     * stays inside the old range is a deliberate range reduction — no warning.
     */
    private fun droppedEdges(
        sourceAxis: Array<Double>,
        newAxis: Array<Double>,
        axis: Axis
    ): List<DroppedEdge> {
        val result = mutableListOf<DroppedEdge>()
        fun kept(edge: Double) = newAxis.any { abs(it - edge) < EXACT_MATCH_TOLERANCE }
        if (newAxis.first() < sourceAxis.first() && !kept(sourceAxis.first())) {
            result.add(DroppedEdge(axis, AxisEnd.MIN, sourceAxis.first()))
        }
        if (newAxis.last() > sourceAxis.last() && !kept(sourceAxis.last())) {
            result.add(DroppedEdge(axis, AxisEnd.MAX, sourceAxis.last()))
        }
        return result
    }

    private fun resampleBilinear(
        original: Map3d,
        xAxis: Array<Double>,
        yAxis: Array<Double>,
        edgeMode: EdgeMode
    ): Array<Array<Double>> {
        val intermediate = Array(original.yAxis.size) { row ->
            DoubleArray(xAxis.size) { col ->
                interpolateLinear(original.xAxis, original.zAxis[row], xAxis[col], edgeMode)
            }
        }
        return Array(yAxis.size) { row ->
            Array(xAxis.size) { col ->
                val column = Array(original.yAxis.size) { sourceRow -> intermediate[sourceRow][col] }
                interpolateLinear(original.yAxis, column, yAxis[row], edgeMode)
            }
        }
    }

    private fun resampleMonotoneCubic(
        original: Map3d,
        xAxis: Array<Double>,
        yAxis: Array<Double>,
        edgeMode: EdgeMode
    ): Array<Array<Double>> {
        val origXs = original.xAxis.toDoubleArray()
        val origYs = original.yAxis.toDoubleArray()
        val intermediate = Array(original.yAxis.size) { row ->
            val rowValues = DoubleArray(original.xAxis.size) { col -> original.zAxis[row][col] }
            DoubleArray(xAxis.size) { col ->
                interpolateCubic(origXs, rowValues, xAxis[col], edgeMode)
            }
        }
        return Array(yAxis.size) { row ->
            Array(xAxis.size) { col ->
                val columnValues = DoubleArray(original.yAxis.size) { sourceRow -> intermediate[sourceRow][col] }
                interpolateCubic(origYs, columnValues, yAxis[row], edgeMode)
            }
        }
    }

    /** v on the line through (x0, v0) and (x1, v1) at point p. */
    private fun extendLinearly(x0: Double, x1: Double, v0: Double, v1: Double, p: Double): Double =
        v0 + (p - x0) * (v1 - v0) / (x1 - x0)

    private fun interpolateLinear(
        axis: Array<Double>,
        values: Array<Double>,
        point: Double,
        edgeMode: EdgeMode
    ): Double {
        if (edgeMode == EdgeMode.LINEAR_BOUNDED && axis.size >= 2) {
            if (point < axis.first()) {
                return extendLinearly(axis[0], axis[1], values[0], values[1], point)
            }
            if (point > axis.last()) {
                val n = axis.size
                return extendLinearly(axis[n - 2], axis[n - 1], values[n - 2], values[n - 1], point)
            }
        }
        return interpolateLinearClamped(axis, values, point)
    }

    /**
     * Out-of-range points are handled here, before delegating — the
     * interpolator's own internal clamp must not change (LDRPID, Optimizer
     * and Inverse depend on it).
     */
    private fun interpolateCubic(
        axis: DoubleArray,
        values: DoubleArray,
        point: Double,
        edgeMode: EdgeMode
    ): Double {
        if (edgeMode == EdgeMode.LINEAR_BOUNDED && axis.size >= 2) {
            if (point < axis.first()) {
                return extendLinearly(axis[0], axis[1], values[0], values[1], point)
            }
            if (point > axis.last()) {
                val n = axis.size
                return extendLinearly(axis[n - 2], axis[n - 1], values[n - 2], values[n - 1], point)
            }
        }
        return MonotoneCubicInterpolator.interpolate(axis, values, point)
    }

    private fun interpolateLinearClamped(
        axis: Array<Double>,
        values: Array<Double>,
        point: Double
    ): Double {
        require(axis.size == values.size && axis.isNotEmpty())
        if (axis.size == 1 || point <= axis.first()) return values.first()
        if (point >= axis.last()) return values.last()
        val upper = axis.indexOfFirst { it >= point }
        if (abs(axis[upper] - point) < EXACT_MATCH_TOLERANCE) return values[upper]
        val lower = upper - 1
        val fraction = (point - axis[lower]) / (axis[upper] - axis[lower])
        return values[lower] + fraction * (values[upper] - values[lower])
    }

    private fun isStrictlyIncreasing(axis: Array<Double>): Boolean =
        axis.isNotEmpty() &&
            axis.all(Double::isFinite) &&
            (1 until axis.size).all { axis[it] > axis[it - 1] }
}
