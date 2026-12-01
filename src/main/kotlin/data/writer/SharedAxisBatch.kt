package data.writer

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.SharedAxisResample
import domain.math.map.Map3d

/**
 * Thrown by [BinWriter.writeBatch] when a batch changes breakpoint bytes that other
 * tables also use ([BinWriter.sharedAxisSiblings]) without carrying those tables
 * along. [missing] names them; the screens show that list for confirmation and, on
 * Yes, retry with [SharedAxisBatch.build]. Committing the write as asked would
 * silently shift the listed tables' values onto the moved breakpoints.
 */
class SharedAxisWriteRefusedException(
    val missing: List<TableDefinition>,
    message: String = "Refusing write: " + missing.joinToString { it.tableName } +
        " share the changed axis storage and are not part of the batch"
) : IllegalArgumentException(message)

/**
 * Builds the complete atomic batch implied by one table write: the [primary] write
 * itself plus, for every sibling whose breakpoints live in the written axis bytes,
 * a rewrite of its current values resampled onto the new breakpoints
 * ([SharedAxisResample] — the same composition the KFZWOP screen uses, so write
 * order never changes the resulting bytes).
 */
object SharedAxisBatch {

    fun build(
        primary: Pair<TableDefinition, Map3d>,
        siblings: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> {
        val (primaryDef, primaryMap) = primary

        data class WrittenAxis(val axis: AxisDefinition, val values: Array<Double>)

        val writtenAxes = listOfNotNull(
            primaryDef.xAxis?.takeIf { it.address != 0 && primaryMap.xAxis.isNotEmpty() }
                ?.let { WrittenAxis(it, primaryMap.xAxis) },
            primaryDef.yAxis?.takeIf { it.address != 0 && primaryMap.yAxis.isNotEmpty() }
                ?.let { WrittenAxis(it, primaryMap.yAxis) }
        )
        if (writtenAxes.isEmpty()) return listOf(primary)

        fun sizeOf(axis: AxisDefinition) = axis.indexCount * (axis.sizeBits / 8)
        fun intersects(a: AxisDefinition, b: AxisDefinition): Boolean =
            a.address < b.address + sizeOf(b) && b.address < a.address + sizeOf(a)
        fun sameGeometry(a: AxisDefinition, b: AxisDefinition): Boolean =
            a.address == b.address && a.indexCount == b.indexCount && a.sizeBits == b.sizeBits

        // Fail closed: any candidate whose breakpoint axis overlaps a written axis
        // region without matching it exactly cannot be resampled.
        val missing = siblings.map { it.first }.filter { def ->
            listOfNotNull(def.xAxis, def.yAxis).any { axis ->
                axis.address != 0 && axis.indexCount > 0 && writtenAxes.any { written ->
                    intersects(written.axis, axis) && !sameGeometry(written.axis, axis)
                }
            }
        }.distinct()
        if (missing.isNotEmpty()) {
            throw SharedAxisWriteRefusedException(
                missing,
                "Refusing shared-axis write: the breakpoint storage of " +
                    missing.joinToString { it.tableName } +
                    " overlaps the written axis with mismatched geometry, so it cannot be resampled"
            )
        }

        val result = mutableListOf(primary)
        for ((def, current) in siblings) {
            if (def.zAxis.address == primaryDef.zAxis.address) continue

            fun hit(axis: AxisDefinition?): WrittenAxis? {
                if (axis == null || axis.address == 0 || axis.indexCount <= 0) return null
                return writtenAxes.firstOrNull { sameGeometry(it.axis, axis) }
            }

            val newX = hit(def.xAxis)?.values?.takeIf { !it.contentEquals(current.xAxis) }
            val newY = hit(def.yAxis)?.values?.takeIf { !it.contentEquals(current.yAxis) }
            if (newX == null && newY == null) continue
            if (current.zAxis.isEmpty() || current.xAxis.isEmpty()) {
                System.err.println(
                    "WARNING: shared-axis sibling '${def.tableName}' could not be parsed " +
                        "from this BIN — skipping resample"
                )
                continue
            }

            val resampled = SharedAxisResample.resample(
                current,
                newX ?: current.xAxis,
                newYAxis = newY
            ).rescaledMap
            // Linear edge extrapolation can leave a sibling's values outside what its
            // z equation can encode (e.g. KFMIOP torque % beyond 100 when the load
            // axis is stretched past its old end). Saturate at the encodable range —
            // the physically meaningful limit — instead of refusing the whole batch.
            val bounds = BinWriter.encodableEngineeringRange(def.zAxis)
            val clampedZ = if (bounds == null) resampled.zAxis else {
                Array(resampled.zAxis.size) { r ->
                    Array(resampled.zAxis[r].size) { c ->
                        resampled.zAxis[r][c].coerceIn(bounds.first, bounds.second)
                    }
                }
            }
            result += def to Map3d(newX ?: current.xAxis, newY ?: current.yAxis, clampedZ)
        }
        return result
    }
}
