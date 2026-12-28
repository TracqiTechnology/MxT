package data.writer

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.sharedaxis.PastTop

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
        siblings: List<Pair<TableDefinition, Map3d>>,
        currentPrimary: Map3d? = null,
        /** How a sibling goes on past the old top of a moved axis; by default the last value holds. */
        pastTop: (TableDefinition) -> PastTop = { PastTop.HOLD },
    ): List<Pair<TableDefinition, Map3d>> {
        // ME7 KFZWOP/KFZWOP2 shared-axis fix: every sibling's current values are
        // resampled onto the new breakpoints (below).
        val (primaryDef, primaryMap) = primary

        data class WrittenAxis(val axis: data.parser.xdf.AxisDefinition, val values: Array<Double>)

        fun axisChanged(
            axisDef: data.parser.xdf.AxisDefinition,
            newValues: Array<Double>,
            oldValues: Array<Double>?
        ): Boolean {
            if (oldValues == null || oldValues.size != newValues.size) return true
            return newValues.indices.any { i ->
                val storedNew = runCatching { BinWriter.storedValue(axisDef, newValues[i]) }
                    .getOrNull()?.takeIf { it.isFinite() } ?: newValues[i]
                val storedOld = runCatching { BinWriter.storedValue(axisDef, oldValues[i]) }
                    .getOrNull()?.takeIf { it.isFinite() } ?: oldValues[i]
                !close(storedNew, storedOld)
            }
        }

        val writtenAxes = listOfNotNull(
            primaryDef.xAxis?.takeIf {
                it.address != 0 && primaryMap.xAxis.isNotEmpty() &&
                    axisChanged(it, primaryMap.xAxis, currentPrimary?.xAxis)
            }?.let { WrittenAxis(it, primaryMap.xAxis) },
            primaryDef.yAxis?.takeIf {
                it.address != 0 && primaryMap.yAxis.isNotEmpty() &&
                    axisChanged(it, primaryMap.yAxis, currentPrimary?.yAxis)
            }?.let { WrittenAxis(it, primaryMap.yAxis) }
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

        fun sameEncoding(a: data.parser.xdf.AxisDefinition, b: data.parser.xdf.AxisDefinition) =
            a.equation.trim() == b.equation.trim() && a.varId == b.varId && a.sizeBits == b.sizeBits &&
                a.isSigned == b.isSigned && a.lsbFirst == b.lsbFirst && a.isFloat == b.isFloat
        // A sibling that reads the written storage through the primary's own definition goes first: when two
        // siblings store the same z bytes, that one is the one resampled (below), so the bytes are the ones the
        // primary's counts decode and encode to without a rounding step through another scale (#216).
        val ordered = siblings.sortedBy { (def, _) ->
            val identical = listOfNotNull(def.xAxis, def.yAxis).all { axis ->
                writtenAxes.none { sameGeometry(it.axis, axis) } ||
                    writtenAxes.filter { sameGeometry(it.axis, axis) }.all { sameEncoding(it.axis, axis) }
            }
            if (identical) 0 else 1
        }

        val result = mutableListOf(primary)
        for ((def, current) in ordered) {
            if (def.zAxis.address == primaryDef.zAxis.address) continue

            fun hit(axis: data.parser.xdf.AxisDefinition?): WrittenAxis? {
                if (axis == null || axis.address == 0 || axis.indexCount <= 0) return null
                return writtenAxes.firstOrNull { sameGeometry(it.axis, axis) }
            }

            // #216: an axis is moved when the counts written to its storage change, not when its parsed values
            // differ: the XDF and the KP can scale the same storage differently.
            val newX = hit(def.xAxis)?.let { movedAxis(def, def.xAxis!!, it.axis, it.values, current.xAxis) }
            val newY = hit(def.yAxis)?.let { movedAxis(def, def.yAxis!!, it.axis, it.values, current.yAxis) }
            if (newX == null && newY == null) continue
            // #216: two siblings over the same z storage (KFZW2 and "KFZW2 16") are resampled against differently
            // scaled axes, so their interpolation fractions differ and a cell near a count boundary truncates one
            // count apart. The entry already in the batch writes those bytes (the writer's own rule), so this
            // sibling adds nothing and is left out.
            if (result.drop(1).any { (written, _) ->
                    writtenAxes.any { w ->
                        SharedAxisQuery.readsStorage(def, w.axis) && SharedAxisQuery.storesSameData(written, def, w.axis)
                    }
                }
            ) continue
            if (current.zAxis.isEmpty() ||
                (newX != null && current.xAxis.isEmpty()) ||
                (newY != null && current.yAxis.isEmpty())
            ) {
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
            // A caller that knows an axis is load extends the sibling past its old top ([pastTop]).
            val resampledZ = fill(current, newX, newY, pastTop(def)).zAxis
            // A map that only follows the axis holds at the limit of its storage (BinWriter.encodableRange) where
            // its extension leaves it, instead of refusing the whole batch (docs/architecture-rules.md W5).
            val held = atStorageLimit(def, Map3d(newX ?: current.xAxis, newY ?: current.yAxis, resampledZ))
            result += def to held.first
        }
        return result
    }

    /** [map] with every cell [definition] cannot store held at the limit of its storage, and how many those are. */
    fun atStorageLimit(definition: TableDefinition, map: Map3d): Pair<Map3d, Int> {
        val bounds = BinWriter.encodableRange(definition.zAxis) ?: return map to 0
        var cells = 0
        val z = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c ->
                val value = map.zAxis[r][c]
                val held = value.coerceIn(bounds.start, bounds.endInclusive)
                if (kotlin.math.abs(held - value) > LIMIT_TOLERANCE) cells++
                held
            }
        }
        return Map3d(map.xAxis, map.yAxis, z) to cells
    }

    private const val LIMIT_TOLERANCE = 1e-9

    /**
     * [current] on moved breakpoints, as a map that only shares an axis takes them (#136): linear inside the old range, the
     * edge value held outside it, and past the old top as [pastTop] says. A null axis stays as it is. The batch writes
     * these values, and a page whose map follows another's axis shows them.
     */
    fun fill(current: Map3d, newX: Array<Double>?, newY: Array<Double>?, pastTop: PastTop = PastTop.HOLD): Map3d {
        fun lookup(oldAxis: Array<Double>, values: List<Double>, point: Double, slope: Boolean): Double {
            val descending = oldAxis.size >= 2 && oldAxis.first() > oldAxis.last()
            if (descending) {
                if (point >= oldAxis.first()) return values.first()
                if (point <= oldAxis.last()) return values.last()
                val upper = oldAxis.indexOfFirst { it <= point }
                if (upper <= 0) return values.first()
                if (oldAxis[upper] == point) return values[upper]
                val lower = upper - 1
                val denom = oldAxis[upper] - oldAxis[lower]
                if (denom == 0.0) return values[lower]
                val t = (point - oldAxis[lower]) / denom
                return values[lower] + t * (values[upper] - values[lower])
            }
            if (point <= oldAxis.first()) return values.first()
            if (point > oldAxis.last() && slope) return pastTop.beyond(oldAxis, values, point)
            if (point >= oldAxis.last()) return values.last()
            val upper = oldAxis.indexOfFirst { it >= point }
            if (upper <= 0) return values.first()
            if (oldAxis[upper] == point) return values[upper]
            val lower = upper - 1
            val denom = oldAxis[upper] - oldAxis[lower]
            if (denom == 0.0) return values[lower]
            val t = (point - oldAxis[lower]) / denom
            return values[lower] + t * (values[upper] - values[lower])
        }
        val xResampled = if (newX == null) current.zAxis else {
            Array(current.zAxis.size) { r ->
                val row = current.zAxis[r].toList()
                Array(newX.size) { c -> lookup(current.xAxis, row, newX[c], pastTop.slopeX) }
            }
        }
        val z = if (newY == null) xResampled else {
            Array(newY.size) { r ->
                Array(xResampled[0].size) { c ->
                    lookup(current.yAxis, xResampled.map { it[c] }, newY[r], pastTop.slopeY)
                }
            }
        }
        return Map3d(newX ?: current.xAxis, newY ?: current.yAxis, z)
    }

    /**
     * The values [sibling] reads on its [axis] after the primary writes [requested] over [written] (the same
     * storage), or null when the written counts leave [current], the sibling's parsed axis, as the BIN holds it.
     *
     * The primary's definition decides the stored counts and every sibling reads those counts through its own
     * definition (#216). A sibling whose definition encodes [requested] to the same counts keeps [requested]; one
     * that would encode other counts (the KP's 0.0234375 per count against the XDF's 0.023438) takes the values
     * those counts decode to under its own scale, so its own encoding stores exactly the primary's bytes.
     * Refuses when the counts cannot be read through the sibling's definition (a different byte order or float-ness).
     */
    private fun movedAxis(
        sibling: TableDefinition,
        axis: data.parser.xdf.AxisDefinition,
        written: data.parser.xdf.AxisDefinition,
        requested: Array<Double>,
        current: Array<Double>
    ): Array<Double>? {
        val sameEncoding = axis.equation.trim() == written.equation.trim() && axis.varId == written.varId &&
            axis.sizeBits == written.sizeBits && axis.isSigned == written.isSigned &&
            axis.lsbFirst == written.lsbFirst && axis.isFloat == written.isFloat
        // What the sibling reads at each breakpoint once the primary has stored [requested].
        val read: Array<Double>
        val chosen: Array<Double>
        if (sameEncoding) {
            read = Array(requested.size) { BinWriter.storedValue(written, requested[it]) }
            chosen = requested
        } else {
            if (written.isFloat || axis.isFloat || written.lsbFirst != axis.lsbFirst) {
                throw SharedAxisWriteRefusedException(
                    listOf(sibling),
                    "Refusing shared-axis write: '${sibling.tableName}' reads the written axis at 0x" +
                        "${written.address.toString(16)} with a different byte order or number format, so the " +
                        "counts written for it cannot be carried over"
                )
            }
            val zero = BinWriter.decodeRaw(written, 0)
            val step = BinWriter.decodeRaw(written, 1) - zero
            val counts = LongArray(requested.size) { i ->
                val raw = Math.rint((BinWriter.storedValue(written, requested[i]) - zero) / step).toLong()
                // The same bit pattern, read as the sibling's signedness (an 8-bit 0xFF is 255, or -1).
                val span = 1L shl axis.sizeBits
                val half = span shr 1
                when {
                    written.isSigned == axis.isSigned -> raw
                    axis.isSigned && raw >= half -> raw - span
                    !axis.isSigned && raw < 0 -> raw + span
                    else -> raw
                }
            }
            read = Array(requested.size) { BinWriter.decodeRaw(axis, counts[it]) }
            // Per breakpoint: a breakpoint whose counts did not change keeps the value the sibling already has (the
            // primary's scale would resample the sibling along it), one whose counts changed takes [requested] when
            // the sibling's scale encodes it to the same counts (so siblings over the same z storage resample at the
            // same point) and otherwise its own reading of the counts.
            chosen = Array(requested.size) { i ->
                when {
                    i < current.size && close(read[i], current[i]) -> current[i]
                    close(BinWriter.storedValue(axis, requested[i]), read[i]) -> requested[i]
                    else -> read[i]
                }
            }
        }
        val unchanged = read.size == current.size && read.indices.all { close(read[it], current[it]) }
        return if (unchanged) null else chosen
    }

    private fun close(a: Double, b: Double): Boolean = Math.abs(a - b) <= 1e-9 * maxOf(1.0, Math.abs(a), Math.abs(b))
}
