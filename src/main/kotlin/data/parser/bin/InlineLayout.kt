package data.parser.bin

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Checks map definitions against the layout the ECU itself stores in the BIN.
 *
 * Bosch software keeps each axis's breakpoint count right in front of the axis:
 * a count byte before an 8-bit ME7 axis, a count word before a 16-bit one, and on
 * MED9 a `[nx][ny]` header in front of a map's x-axis, with the y-axis and the
 * values following straight after. Those headers are what the ECU reads, so when
 * a definition (usually an XDF) disagrees with them, the BIN is right.
 *
 * Only definitions whose own breakpoints are out of order in this BIN are looked
 * at; a definition that already reads a sensible axis is never changed. Two
 * corrections are made, and only when the BIN leaves exactly one answer:
 *
 * - [Kind.SHIFTED]: a table whose axes and values sit back to back in the
 *   definition, but at the wrong address. MxT moves the whole table to the one
 *   nearby position where the ECU's count header matches the definition's sizes
 *   and the axes read in order. Example: MED9 1K0907115 KFMIOPS and WDKUGDN in
 *   1K090711S.xdf, whose addresses are 4 bytes early (they point at the header).
 * - [Kind.AXIS_FROM_ALTERNATE]: an axis this BIN does not have (ME7 551M's
 *   16-bit KFZW load axis exists only in BINs with that code patch; elsewhere the
 *   bytes are blank). When another loaded definition of the same map (same values
 *   address and size) has an axis that does match the BIN's headers, that axis is
 *   used. Example: the 2019 551M XDF's 16-bit KFZW entries on an unpatched BIN
 *   take the 8-bit load axis from its 8-bit KFZW entry.
 *
 * Anything else is left exactly as defined, and [data.writer.BinWriter] keeps
 * refusing edits to it.
 */
object InlineLayout {

    enum class Kind { SHIFTED, AXIS_FROM_ALTERNATE }

    data class Adjustment(val tableName: String, val kind: Kind, val detail: String)

    data class Result(val definitions: List<TableDefinition>, val adjustments: List<Adjustment>)

    /** How far (in bytes, either way) a shifted table is searched for. */
    private const val MAX_SHIFT = 8

    fun resolve(bytes: ByteArray, definitions: List<TableDefinition>): Result {
        val adjustments = mutableListOf<Adjustment>()
        val resolved = definitions.map { def ->
            if (axesUsable(bytes, def)) return@map def
            shifted(bytes, def)?.let { (fixed, delta) ->
                adjustments += Adjustment(
                    def.tableName, Kind.SHIFTED,
                    "moved ${if (delta > 0) "+" else ""}$delta bytes to match the ECU's own " +
                        "count header (x-axis now at 0x${fixed.xAxis!!.address.toString(16)})"
                )
                return@map fixed
            }
            fromAlternate(bytes, def, definitions)?.let { (fixed, source) ->
                adjustments += Adjustment(
                    def.tableName, Kind.AXIS_FROM_ALTERNATE,
                    "this BIN has no axis where the definition puts it; using the axis of " +
                        "'${source.tableName}'${if (source.tableDescription.isNotEmpty()) " (${source.tableDescription})" else ""}, " +
                        "which matches the ECU's own count header"
                )
                return@map fixed
            }
            def
        }
        return Result(resolved, adjustments)
    }

    // ── Checks ───────────────────────────────────────────────────────────

    /** Real axes of a table: stored in the BIN, more than one breakpoint. */
    private fun storedAxes(def: TableDefinition): List<Pair<String, AxisDefinition>> =
        listOfNotNull(def.xAxis?.let { "x" to it }, def.yAxis?.let { "y" to it })
            .filter { (_, axis) -> !axis.isVirtual && axis.indexCount > 1 }

    private fun axesUsable(bytes: ByteArray, def: TableDefinition): Boolean =
        storedAxes(def).all { (_, axis) -> usable(readRaw(bytes, axis, axis.address)) }

    /**
     * Strictly ordered either way, or ascending with a repeated breakpoint but a
     * real range — the same rule [data.writer.BinWriter] applies before it edits.
     */
    internal fun usable(values: DoubleArray?): Boolean {
        if (values == null) return false
        if (values.size <= 1) return true
        val inc = (1 until values.size).all { values[it] > values[it - 1] }
        val dec = (1 until values.size).all { values[it] < values[it - 1] }
        if (inc || dec) return true
        val nonDecreasing = (1 until values.size).all { values[it] >= values[it - 1] }
        return nonDecreasing && values.distinct().size > 1
    }

    private fun simple(axis: AxisDefinition): Boolean =
        !axis.isFloat && axis.minorStrideBits == 0 && axis.sizeBits in setOf(8, 16, 32)

    private fun width(axis: AxisDefinition) = axis.sizeBits / 8

    /** The unsigned number stored [width] bytes before [address], as the ECU would read the count. */
    private fun countBefore(bytes: ByteArray, axis: AxisDefinition, address: Int): Long? {
        val w = width(axis)
        if (address - w < 0 || address > bytes.size) return null
        val buf = ByteBuffer.wrap(bytes).order(order(axis))
        return when (w) {
            1 -> (bytes[address - 1].toInt() and 0xFF).toLong()
            2 -> (buf.getShort(address - 2).toInt() and 0xFFFF).toLong()
            4 -> buf.getInt(address - 4).toLong() and 0xFFFF_FFFFL
            else -> null
        }
    }

    /** The axis's own count sits right in front of it. */
    private fun ownCountMatches(bytes: ByteArray, axis: AxisDefinition, address: Int): Boolean =
        countBefore(bytes, axis, address) == axis.indexCount.toLong()

    /** MED9 style: `[nx][ny]` in front of x, with y straight after x. */
    private fun mapHeaderMatches(bytes: ByteArray, x: AxisDefinition, y: AxisDefinition, xAddress: Int, yAddress: Int): Boolean =
        x.sizeBits == y.sizeBits && x.lsbFirst == y.lsbFirst &&
            yAddress == xAddress + x.indexCount * width(x) &&
            countBefore(bytes, x, xAddress - width(x)) == x.indexCount.toLong() &&
            countBefore(bytes, x, xAddress) == y.indexCount.toLong()

    private fun headersMatch(bytes: ByteArray, def: TableDefinition, delta: Int): Boolean {
        val axes = storedAxes(def).toMap()
        val x = axes["x"]
        val y = axes["y"]
        if (x != null && y != null && mapHeaderMatches(bytes, x, y, x.address + delta, y.address + delta)) return true
        return axes.values.all { ownCountMatches(bytes, it, it.address + delta) }
    }

    // ── Shifted inline tables ────────────────────────────────────────────

    private fun shifted(bytes: ByteArray, def: TableDefinition): Pair<TableDefinition, Int>? {
        val axes = storedAxes(def).map { it.second }
        if (axes.isEmpty() || !axes.all(::simple) || !simple(def.zAxis)) return null
        if (def.zAxis.majorStrideBits != 0 || def.zAxis.address == 0) return null
        // Only a table laid out back to back (axes, then values) is moved as a
        // whole: then the header in front of the first axis places all of it.
        var end = axes.first().address
        for (axis in axes) {
            if (axis.address != end) return null
            end = axis.address + axis.indexCount * width(axis)
        }
        if (def.zAxis.address != end) return null
        if (headersMatch(bytes, def, 0)) return null

        val step = width(axes.first())
        val zBytes = maxOf(def.zAxis.rowCount, 1) * maxOf(def.zAxis.columnCount, 1) * width(def.zAxis)
        val fits = (-MAX_SHIFT..MAX_SHIFT).filter { delta ->
            delta != 0 && delta % step == 0 &&
                axes.first().address + delta > 0 &&
                def.zAxis.address + delta + zBytes <= bytes.size &&
                headersMatch(bytes, def, delta) &&
                axes.all { usable(readRaw(bytes, it, it.address + delta)) }
        }
        val delta = fits.singleOrNull() ?: return null
        fun move(axis: AxisDefinition?) =
            axis?.let { if (it.isVirtual || it.indexCount <= 1) it else it.copy(address = it.address + delta) }
        return def.copy(
            xAxis = move(def.xAxis),
            yAxis = move(def.yAxis),
            zAxis = def.zAxis.copy(address = def.zAxis.address + delta)
        ) to delta
    }

    // ── Axis from another definition of the same map ────────────────────

    private fun sameValues(a: AxisDefinition, b: AxisDefinition) =
        a.address == b.address && a.sizeBits == b.sizeBits &&
            maxOf(a.rowCount, 1) == maxOf(b.rowCount, 1) && maxOf(a.columnCount, 1) == maxOf(b.columnCount, 1)

    private fun fromAlternate(
        bytes: ByteArray,
        def: TableDefinition,
        all: List<TableDefinition>
    ): Pair<TableDefinition, TableDefinition>? {
        if (def.zAxis.address == 0) return null
        val bad = storedAxes(def).filter { (_, axis) ->
            !usable(readRaw(bytes, axis, axis.address)) && !ownCountMatches(bytes, axis, axis.address)
        }.toMap()
        if (bad.isEmpty()) return null

        fun axisOf(d: TableDefinition, id: String) = if (id == "x") d.xAxis else d.yAxis
        val candidates = all.filter { other ->
            other !== def && sameValues(other.zAxis, def.zAxis) &&
                bad.all { (id, axis) ->
                    val alt = axisOf(other, id)
                    alt != null && !alt.isVirtual && alt.address != axis.address &&
                        alt.indexCount == axis.indexCount && simple(alt) &&
                        ownCountMatches(bytes, alt, alt.address) &&
                        usable(readRaw(bytes, alt, alt.address))
                }
        }
        // Several definitions may carry the same replacement axis; they agree.
        val choices = candidates.distinctBy { other -> bad.keys.map { axisOf(other, it)!!.address } }
        val source = choices.singleOrNull() ?: return null
        val fixed = def.copy(
            xAxis = if ("x" in bad) source.xAxis else def.xAxis,
            yAxis = if ("y" in bad) source.yAxis else def.yAxis
        )
        // The axes this definition kept must still read correctly.
        return if (axesUsable(bytes, fixed)) fixed to source else null
    }

    // ── Raw reads ────────────────────────────────────────────────────────

    private fun order(axis: AxisDefinition) = if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN

    /** The stored numbers of an axis at [address], before its equation; null if out of range. */
    internal fun readRaw(bytes: ByteArray, axis: AxisDefinition, address: Int): DoubleArray? {
        val w = width(axis)
        val skip = axis.minorStrideBits / 8
        val n = axis.indexCount
        if (w !in setOf(1, 2, 4) || address < 0 || address.toLong() + n.toLong() * (w + skip) > bytes.size) return null
        val buf = ByteBuffer.wrap(bytes).order(order(axis))
        return DoubleArray(n) { i ->
            val offset = address + i * (w + skip)
            when {
                axis.isFloat && w == 4 -> buf.getFloat(offset).toDouble()
                w == 4 -> if (axis.isSigned) buf.getInt(offset).toDouble() else (buf.getInt(offset).toLong() and 0xFFFF_FFFFL).toDouble()
                w == 2 -> if (axis.isSigned) buf.getShort(offset).toDouble() else (buf.getShort(offset).toInt() and 0xFFFF).toDouble()
                else -> if (axis.isSigned) buf.get(offset).toDouble() else (buf.get(offset).toInt() and 0xFF).toDouble()
            }
        }
    }
}
