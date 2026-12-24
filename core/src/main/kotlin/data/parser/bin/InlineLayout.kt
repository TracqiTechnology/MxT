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
 * One correction is made for a known software: [Kind.KNOWN_AXIS], an axis that
 * some ME7 551M definitions take from another place than the ECU's code
 * ([Me7Axes551M]).
 *
 * Otherwise only definitions whose own breakpoints are out of order in this BIN
 * are looked at; a definition that already reads a sensible axis is never
 * changed. Three corrections are made, and only when the BIN leaves exactly one
 * answer:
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
 * - [Kind.AXIS_FROM_BLOCK]: the same missing axis when no other definition of
 *   the map is loaded, but the definition file does carry the axis on its own,
 *   as a one-row table. Bosch stores a function's breakpoint distributions one
 *   after another, each behind its count, so MxT walks that run from the map's
 *   other (good) axis. The one axis table with the right count and unit that
 *   the walk reaches is the map's axis. Example: the 2017 551M XDF's
 *   "KFZW (16-bit load)" on an unpatched BIN. The walk from its rpm axis
 *   (count at 0x100C1) reaches the count at 0x100FE in front of the 12-point
 *   load axis that the XDF's own "Axis: Load (timing)" table points at. The XDF's other 12-point load axis
 *   (EGT enrichment, 0x182B7) sits in another block and is not taken.
 *
 * Anything else is left exactly as defined, and [data.writer.BinWriter] keeps
 * refusing edits to it.
 */
object InlineLayout {

    enum class Kind { KNOWN_AXIS, SHIFTED, AXIS_FROM_ALTERNATE, AXIS_FROM_BLOCK }

    data class Adjustment(val tableName: String, val kind: Kind, val detail: String)

    data class Result(val definitions: List<TableDefinition>, val adjustments: List<Adjustment>)

    /** How far (in bytes, either way) a shifted table is searched for. */
    private const val MAX_SHIFT = 8

    /** How many axes of a block are walked, at most, and the largest count an axis may have. */
    private const val MAX_BLOCK_STEPS = 64
    private const val MAX_AXIS_POINTS = 64

    /**
     * [definitions] with the [Kind.KNOWN_AXIS] corrections alone, which hold for every BIN of that software. For the list
     * that says which maps share an axis: with the axes as written, a write would leave out maps that the ECU reads there.
     */
    fun onEcuAxes(bytes: ByteArray, definitions: List<TableDefinition>): List<TableDefinition> =
        if (Me7Axes551M.isIn(bytes)) definitions.map { Me7Axes551M.corrected(it) ?: it } else definitions

    fun resolve(bytes: ByteArray, definitions: List<TableDefinition>): Result {
        val adjustments = mutableListOf<Adjustment>()
        val known = Me7Axes551M.takeIf { it.isIn(bytes) }
        val corrected = LinkedHashSet<String>()
        val resolved = definitions.map { def ->
            known?.corrected(def)?.let { fixed ->
                corrected += def.tableName
                return@map fixed
            }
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
            fromAxisBlock(bytes, def, definitions)?.let { (fixed, source) ->
                adjustments += Adjustment(
                    def.tableName, Kind.AXIS_FROM_BLOCK,
                    "this BIN has no axis where the definition puts it; using the axis table " +
                        "'${source.tableName}', which the ECU stores in the same run of axes as " +
                        "this map's other axis, behind a matching count"
                )
                return@map fixed
            }
            def
        }
        if (corrected.isNotEmpty()) adjustments += Adjustment(corrected.joinToString(), Kind.KNOWN_AXIS, "the definition names another map's axis; using the one the ECU reads")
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
    fun usable(values: DoubleArray?): Boolean {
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

    /** Whether ME7 can be reading [axis] where the definition puts it: the count it takes the size from is in front. */
    fun hasEcuCount(bytes: ByteArray, axis: AxisDefinition): Boolean = simple(axis) && ownCountMatches(bytes, axis, axis.address)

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

    // ── Axis from an axis table in the same ECU axis block ──────────────

    /** A table that is just a list of breakpoints: one row (or column), no axes of its own. */
    private fun asAxisTable(def: TableDefinition): AxisDefinition? {
        val z = def.zAxis
        if (z.address == 0 || z.majorStrideBits < 0 || !simple(z) || storedAxes(def).isNotEmpty()) return null
        val rows = maxOf(z.rowCount, 1)
        val cols = maxOf(z.columnCount, 1)
        if (minOf(rows, cols) != 1 || rows * cols < 2) return null
        return z.copy(indexCount = rows * cols)
    }

    /**
     * True when the ECU keeps [a] and [b] in one run of axes: from the earlier
     * one, each step over a count and its breakpoints lands on the next count,
     * every axis on the way reads in order, and the walk reaches the later one.
     */
    fun sameAxisBlock(bytes: ByteArray, a: AxisDefinition, b: AxisDefinition): Boolean {
        if (!simple(a) || !simple(b) || a.sizeBits != b.sizeBits || a.lsbFirst != b.lsbFirst) return false
        if (a.isSigned != b.isSigned) return false
        val (first, second) = if (a.address <= b.address) a to b else b to a
        val w = width(first)
        var at = first.address
        repeat(MAX_BLOCK_STEPS) {
            if (at == second.address) return true
            if (at > second.address) return false
            val count = countBefore(bytes, first, at) ?: return false
            if (count < 2 || count > MAX_AXIS_POINTS) return false
            if (!usable(readRaw(bytes, first.copy(indexCount = count.toInt()), at))) return false
            at += count.toInt() * w + w
        }
        return false
    }

    private fun unitsAgree(a: String, b: String) =
        a.isBlank() || b.isBlank() || a.trim().equals(b.trim(), ignoreCase = true)

    private fun fromAxisBlock(
        bytes: ByteArray,
        def: TableDefinition,
        all: List<TableDefinition>
    ): Pair<TableDefinition, TableDefinition>? {
        if (def.zAxis.address == 0) return null
        val stored = storedAxes(def)
        val (badId, bad) = stored.filter { (_, axis) ->
            !usable(readRaw(bytes, axis, axis.address)) && !ownCountMatches(bytes, axis, axis.address)
        }.singleOrNull() ?: return null
        // The map's other axis anchors the walk; it has to be a real, readable ECU axis.
        val anchor = stored.map { it.second }.singleOrNull { it !== bad }
            ?.takeIf { simple(it) && ownCountMatches(bytes, it, it.address) && usable(readRaw(bytes, it, it.address)) }
            ?: return null

        val candidates = all.filter { other ->
            if (other === def) return@filter false
            val table = asAxisTable(other) ?: return@filter false
            table.indexCount == bad.indexCount && unitsAgree(table.unit, bad.unit) &&
                ownCountMatches(bytes, table, table.address) &&
                usable(readRaw(bytes, table, table.address)) &&
                sameAxisBlock(bytes, anchor, table)
        }
        // The same axis table may come from more than one loaded file; they agree.
        val source = candidates.distinctBy { it.zAxis.address }.singleOrNull() ?: return null
        val table = asAxisTable(source)!!
        val replacement = table.copy(
            id = bad.id,
            unit = bad.unit.ifBlank { table.unit },
            decimalPl = bad.decimalPl,
            axisValues = emptyList(),
            categories = bad.categories
        )
        val fixed = if (badId == "x") def.copy(xAxis = replacement) else def.copy(yAxis = replacement)
        return if (axesUsable(bytes, fixed)) fixed to source else null
    }

    // ── Raw reads ────────────────────────────────────────────────────────

    private fun order(axis: AxisDefinition) = if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN

    /** The stored numbers of an axis at [address], before its equation; null if out of range. */
    fun readRaw(bytes: ByteArray, axis: AxisDefinition, address: Int): DoubleArray? {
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
