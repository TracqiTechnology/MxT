package replay

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import kotlin.math.abs
import kotlin.math.max

/**
 * Byte-level oracles for the whole-BIN sweep and the wiring samples. Kept apart
 * from ReplayHarness.kt, which the bug zoo overlays onto old commits and so may
 * only use APIs that existed in March 2026.
 */
object SweepOracles {
    /** The byte ranges a write of [def] may touch: its z cells and its own axes. */
    fun ownedRanges(def: TableDefinition): List<IntRange> =
        listOfNotNull(
            region(def.zAxis, max(def.zAxis.rowCount, 1) * max(def.zAxis.columnCount, 1), max(def.zAxis.rowCount, 1)),
            def.xAxis?.let { region(it, max(it.indexCount, 1), 1) },
            def.yAxis?.let { region(it, max(it.indexCount, 1), 1) }
        )

    private fun region(axis: AxisDefinition, elements: Int, rows: Int): IntRange? {
        if (axis.address <= 0) return null
        val size = max(1, axis.sizeBits / 8)
        val packed = elements * size
        val strided = rows * axis.majorStrideBits / 8 + elements * axis.minorStrideBits / 8
        return axis.address until axis.address + max(packed, strided)
    }

    /**
     * True when every z cell on disk is within one raw count of the raw value the
     * rotation moved into it. Null for float or strided layouts, which it can't model.
     */
    fun rotatedWithinOneCount(def: TableDefinition, before: ByteArray, after: ByteArray): Boolean? {
        val z = def.zAxis
        if (z.isFloat || z.majorStrideBits != 0 || z.minorStrideBits != 0) return null
        val rows = max(z.rowCount, 1)
        val cols = max(z.columnCount, 1)
        val size = max(1, z.sizeBits / 8)
        fun at(r: Int, c: Int) = z.address + size * (if (z.isColumnMajor) c * rows + r else r * cols + c)
        fun raw(b: ByteArray, offset: Int): Long = (0 until size).fold(0L) { acc, k ->
            val i = if (z.lsbFirst) offset + size - 1 - k else offset + k
            (acc shl 8) or (b[i].toLong() and 0xff)
        }
        val modulus = 1L shl (8 * size)
        for (r in 0 until rows) for (c in 0 until cols) {
            val (sr, sc) = if (cols > 1) r to (c + 1) % cols else (r + 1) % rows to c
            val diff = abs(raw(before, at(sr, sc)) - raw(after, at(r, c))).let { minOf(it, modulus - it) }
            if (diff > 1) return false
        }
        return true
    }

    /**
     * Splits the bytes an unchanged write changed into one-raw-count rounding in the
     * map's own z cells or axis breakpoints (the open round-trip bug class: the
     * writer truncates an inverse that lands a hair under the integer) and anything
     * else. Returns (cells off by one count, other changed byte offsets).
     */
    fun splitOneCountDrift(def: TableDefinition, before: ByteArray, after: ByteArray): Pair<Int, List<Int>> {
        val changed = ReplayOracles.changedOffsets(before, after).toMutableSet()
        var drift = 0
        val axes = listOfNotNull(
            def.zAxis to max(def.zAxis.rowCount, 1) * max(def.zAxis.columnCount, 1),
            def.xAxis?.let { it to max(it.indexCount, 1) },
            def.yAxis?.let { it to max(it.indexCount, 1) }
        )
        for ((axis, count) in axes) {
            if (axis.address <= 0 || axis.isFloat) continue
            val size = max(1, axis.sizeBits / 8)
            val step = size + axis.minorStrideBits / 8
            val modulus = 1L shl (8 * size)
            for (i in 0 until count) {
                val at = axis.address + i * step
                if (at + size > before.size) break
                val cell = at until at + size
                if (cell.none { it in changed }) continue
                val diff = abs(raw(axis, before, at, size) - raw(axis, after, at, size)).let { minOf(it, modulus - it) }
                if (diff <= 1) {
                    drift++
                    cell.forEach(changed::remove)
                }
            }
        }
        return drift to changed.sorted()
    }

    private fun raw(axis: AxisDefinition, b: ByteArray, offset: Int, size: Int): Long =
        (0 until size).fold(0L) { acc, k ->
            val i = if (axis.lsbFirst) offset + size - 1 - k else offset + k
            (acc shl 8) or (b[i].toLong() and 0xff)
        }

    /**
     * True when an edit that rotated the z values reads back within one raw count:
     * every z cell holds the raw value the rotation moved into it, give or take one,
     * and each axis breakpoint is unchanged or one count off.
     */
    fun editWithinOneCount(def: TableDefinition, before: ByteArray, after: ByteArray): Boolean {
        if (rotatedWithinOneCount(def, before, after) != true) return false
        val z = ownedRanges(def).firstOrNull() ?: return false
        return splitOneCountDrift(def, before, after).second.all { it in z }
    }
}
