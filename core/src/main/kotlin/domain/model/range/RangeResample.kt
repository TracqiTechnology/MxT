package domain.model.range

import data.parser.xdf.AxisDefinition
import domain.math.AxisRescaler
import domain.math.EdgeMode
import domain.math.ResamplingMethod
import domain.math.map.Map3d

/**
 * A map on a stretched axis: every cell comes from [AxisRescaler], linear between the old breakpoints and the
 * last value held past them, then rounded to what the map stores.
 *
 * An axis that does not move is replaced by its row or column numbers while the map is resampled or looked up,
 * because a factory axis may repeat a breakpoint and both refuse that. The result along the moved axis is the same.
 */
object RangeResample {

    /** [original], whose cells are stored as [z] says, on [newX] and [newY]; null keeps that axis. */
    fun onto(z: AxisDefinition, original: Map3d, newX: Array<Double>?, newY: Array<Double>?): Map3d {
        if (newX == null && newY == null) return Map3d(original)
        val source = indexed(original, keepX = newX != null, keepY = newY != null)
        val result = AxisRescaler.rescaleMap(
            original = source,
            newXAxis = newX,
            newYAxis = newY,
            method = ResamplingMethod.BILINEAR,
            edgeMode = EdgeMode.CLAMP,
        ).rescaledMap
        val codec = RangeCodec.of(z)
        return Map3d(
            newX ?: original.xAxis,
            newY ?: original.yAxis,
            Array(result.zAxis.size) { r -> Array(result.zAxis[r].size) { c -> codec.nearest(result.zAxis[r][c]) } },
        )
    }

    /** [map] with row or column numbers in the place of the axes that are not looked up by value. */
    internal fun indexed(map: Map3d, keepX: Boolean, keepY: Boolean): Map3d = Map3d(
        if (keepX) map.xAxis else indices(map.xAxis.size),
        if (keepY) map.yAxis else indices(map.yAxis.size),
        map.zAxis,
    )

    /**
     * The change from [original] to [resampled] at every point of the old and new breakpoints, up to the old top, of
     * each moved axis, against every breakpoint of an axis that stays. [action] gets the change and the point.
     */
    internal fun forEachChange(
        original: Map3d,
        resampled: Map3d,
        movedX: Boolean,
        movedY: Boolean,
        action: (delta: Double, x: Double, y: Double) -> Unit,
    ) {
        val before = indexed(original, keepX = movedX, keepY = movedY)
        val after = indexed(resampled, keepX = movedX, keepY = movedY)
        val xs = points(original.xAxis, resampled.xAxis, movedX)
        val ys = points(original.yAxis, resampled.yAxis, movedY)
        for ((lookupY, y) in ys) {
            for ((lookupX, x) in xs) {
                action(after.lookup(lookupX, lookupY) - before.lookup(lookupX, lookupY), x, y)
            }
        }
    }

    /** Where to look an axis up, beside the breakpoint to report there. */
    private fun points(old: Array<Double>, new: Array<Double>, moved: Boolean): List<Pair<Double, Double>> {
        if (!moved) return old.indices.map { it.toDouble() to old[it] }
        val top = old.last() + TOP_TOLERANCE
        return (old.asList() + new.asList()).filter { it <= top }.distinct().sorted().map { it to it }
    }

    private const val TOP_TOLERANCE = 1e-9

    private fun indices(size: Int): Array<Double> = Array(size) { it.toDouble() }
}
