package domain.model.range

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.abs

/** A change of one map at one point, at or below the old top. [storageStep] is one count of that map. */
data class RangeChangePoint(
    val delta: Double,
    val map: String,
    val x: Double,
    val y: Double,
    val storageStep: Double,
) {
    /** More than the rounding of the map's own storage. */
    val isWarning: Boolean get() = abs(delta) > storageStep + 1e-9
}

/**
 * The largest change over the maps of one kind and unit. [first] is the change that counts before a bigger one the
 * other way: the most added advance of ignition maps, the largest move toward lean of lambda targets.
 */
data class RangeKindChange(
    val kind: RangeMapKind,
    val unit: String,
    val first: RangeChangePoint?,
    val largest: RangeChangePoint?,
)

data class RangeAxisChange(val groups: List<RangeKindChange>)

/** A map as the file holds it beside what the write puts in its place. */
data class RangeRewrite(
    val definition: TableDefinition,
    val kind: RangeMapKind,
    val before: Map3d,
    val after: Map3d,
)

object RangeChange {

    private const val NO_CHANGE = 1e-9

    /** Grouped by kind and, so that no group mixes units, by the maps' unit; in the order of [RangeMapKind]. */
    fun of(rewrites: List<RangeRewrite>): RangeAxisChange = RangeAxisChange(
        rewrites.groupBy { it.kind to it.definition.zAxis.unit.trim() }
            .entries
            .sortedWith(compareBy({ it.key.first.ordinal }, { it.key.second }))
            .map { (group, maps) -> kindChange(group.first, group.second, maps) }
    )

    private fun kindChange(kind: RangeMapKind, unit: String, maps: List<RangeRewrite>): RangeKindChange {
        val signed = kind == RangeMapKind.IGNITION || kind == RangeMapKind.LAMBDA_TARGET
        var first: RangeChangePoint? = null
        var largest: RangeChangePoint? = null
        for (rewrite in maps) {
            val step = abs(RangeCodec.of(rewrite.definition.zAxis).step)
            val movedX = !rewrite.before.xAxis.contentEquals(rewrite.after.xAxis)
            val movedY = !rewrite.before.yAxis.contentEquals(rewrite.after.yAxis)
            RangeResample.forEachChange(rewrite.before, rewrite.after, movedX, movedY) { delta, x, y ->
                if (abs(delta) <= NO_CHANGE) return@forEachChange
                val point = RangeChangePoint(delta, rewrite.definition.tableName, x, y, step)
                if (signed && delta > 0 && delta > (first?.delta ?: 0.0)) first = point
                if (abs(delta) > abs(largest?.delta ?: 0.0)) largest = point
            }
        }
        return RangeKindChange(kind, unit, first, largest)
    }
}
