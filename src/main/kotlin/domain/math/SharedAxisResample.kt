package domain.math

import domain.math.map.Map3d
import domain.model.kfzw.Kfzw

/**
 * Resamples a map's values onto new breakpoints of its (possibly shared) axes.
 *
 * This is the single composition used both by the KFZWOP screen and by
 * SharedAxisBatch for shared-axis siblings. Byte identity between the
 * "write KFMIOP first" and "write KFZWOP first" orders depends on both paths
 * running exactly this code:
 *  - X dimension: row-wise linear interpolation with linear edge extrapolation
 *    (Kfzw.generateKfzw, −13.5 grad KW floor);
 *  - Y dimension (only when a new Y axis is supplied): AxisRescaler bilinear
 *    interpolation, edge-clamped.
 */
object SharedAxisResample {
    fun resample(
        input: Map3d,
        newXAxis: Array<Double>,
        newYAxis: Array<Double>? = null
    ): AxisRescaler.RescaleResult {
        val xRescaledZ = Kfzw.generateKfzw(input.xAxis, input.zAxis, newXAxis)
        val xRescaledMap = Map3d(newXAxis, input.yAxis, xRescaledZ)
        return if (newYAxis != null) {
            AxisRescaler.rescaleMap(xRescaledMap, newYAxis = newYAxis)
        } else {
            AxisRescaler.RescaleResult(
                rescaledMap = xRescaledMap,
                extrapolatedCells = Array(input.yAxis.size) { BooleanArray(newXAxis.size) },
                extrapolatedCount = 0,
                exactMatchCount = newXAxis.size * input.yAxis.size,
                totalCells = newXAxis.size * input.yAxis.size
            )
        }
    }
}
