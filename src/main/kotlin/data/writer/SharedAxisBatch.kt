package data.writer

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * The single seam behind the shared-axis confirmation prompt (bug #15).
 *
 * [BinWriter.writeBatch] refuses a write that changes a shared axis unless
 * the batch includes every table on that axis
 * ([SharedAxisWriteRefusedException]). Confirm (Admiral-decided): resubmit
 * the batch with every listed sibling included at its currently parsed Z
 * values — no resampling; the ME7 KFZWOP task replaces [build] when it adds
 * resampling. Each sibling's shared axes are substituted with the primary's
 * newly written values so the batch encodes one consistent set of axis bytes.
 */
object SharedAxisBatch {

    /**
     * Builds the full write batch: [primary] plus every [siblings] entry at
     * its current Z, with axes on shared storage substituted for the
     * primary's new values.
     */
    fun build(
        primary: Pair<TableDefinition, Map3d>,
        siblings: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> {
        // ME7 KFZWOP/KFZWOP2 shared-axis fix: every sibling's current values are
        // resampled onto the new breakpoints (below).
        val (primaryDef, primaryMap) = primary

        data class WrittenAxis(val axis: data.parser.xdf.AxisDefinition, val values: Array<Double>)

        val writtenAxes = listOfNotNull(
            primaryDef.xAxis?.takeIf { it.address != 0 && primaryMap.xAxis.isNotEmpty() }
                ?.let { WrittenAxis(it, primaryMap.xAxis) },
            primaryDef.yAxis?.takeIf { it.address != 0 && primaryMap.yAxis.isNotEmpty() }
                ?.let { WrittenAxis(it, primaryMap.yAxis) }
        )
        if (writtenAxes.isEmpty()) return listOf(primary)

        fun sizeOf(axis: data.parser.xdf.AxisDefinition) = axis.indexCount * (axis.sizeBits / 8)
        fun intersects(a: data.parser.xdf.AxisDefinition, b: data.parser.xdf.AxisDefinition): Boolean =
            a.address < b.address + sizeOf(b) && b.address < a.address + sizeOf(a)
        fun sameGeometry(a: data.parser.xdf.AxisDefinition, b: data.parser.xdf.AxisDefinition): Boolean =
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

            fun hit(axis: data.parser.xdf.AxisDefinition?): WrittenAxis? {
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

            // #136: the sibling's own values on the moved breakpoints,
            // and nothing else. Linear interpolation inside the old axis range, the
            // edge value held outside it (no extrapolation: #20's validated default,
            // Bosch never extrapolates a map along an axis), no ignition floor
            // (Kfzw.generateKfzw's -13.5 grad KW minimum is the KFZWOP calculator's
            // rule, not a property of every map on the axis; 551M KFZWMS stores
            // -95.25), and an axis whose breakpoints did not move is not resampled.
            fun lookup(oldAxis: Array<Double>, values: List<Double>, point: Double): Double {
                if (point <= oldAxis.first()) return values.first()
                if (point >= oldAxis.last()) return values.last()
                val upper = oldAxis.indexOfFirst { it >= point }
                if (oldAxis[upper] == point) return values[upper]
                val lower = upper - 1
                val t = (point - oldAxis[lower]) / (oldAxis[upper] - oldAxis[lower])
                return values[lower] + t * (values[upper] - values[lower])
            }
            val xResampled = if (newX == null) current.zAxis else {
                Array(current.zAxis.size) { r ->
                    val row = current.zAxis[r].toList()
                    Array(newX.size) { c -> lookup(current.xAxis, row, newX[c]) }
                }
            }
            val resampledZ = if (newY == null) xResampled else {
                Array(newY.size) { r ->
                    Array(xResampled[0].size) { c -> lookup(current.yAxis, xResampled.map { it[c] }, newY[r]) }
                }
            }
            // A sibling's parsed values are encodable and the resample stays between
            // them, so this only guards against values a caller hands in outside what
            // the z equation can encode (and floating-point noise at the range ends):
            // saturate at the encodable range (BinWriter.encodableRange) instead of
            // refusing the whole batch.
            val bounds = BinWriter.encodableRange(def.zAxis)
            val clampedZ = if (bounds == null) resampledZ else {
                Array(resampledZ.size) { r ->
                    Array(resampledZ[r].size) { c ->
                        resampledZ[r][c].coerceIn(bounds.start, bounds.endInclusive)
                    }
                }
            }
            result += def to Map3d(newX ?: current.xAxis, newY ?: current.yAxis, clampedZ)
        }
        return result
    }
}
