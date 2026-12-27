package replay

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import kotlin.math.abs
import kotlin.math.max

/**
 * Byte-level oracles for the whole-BIN sweep and the wiring samples. Kept apart
 * from ReplayHarness.kt, which the bug zoo overlays onto old commits and so may
 * only use APIs that existed in March 2026.
 */
object SweepOracles {
    /**
     * Byte offsets that differ between [before] and [after] excluding the exact Bosch ME7 checksum
     * slots automatically maintained by [data.writer.BinWriter]. Whenever a supported ME7 binary
     * changed any non-checksum byte, also asserts that ALL ME7 checksums in [after] verify valid.
     */
    fun nonChecksumChangedOffsets(before: ByteArray, after: ByteArray): List<Int> {
        val allChanged = ReplayOracles.changedOffsets(before, after)
        val me7Ranges = Me7Checksum.checksumByteRanges(after)
        if (me7Ranges.isNotEmpty()) {
            val nonCs = allChanged.filter { o -> me7Ranges.none { o in it } }
            if (nonCs.isNotEmpty() || allChanged.isNotEmpty()) {
                val report = Me7Checksum.verify(after)
                check(report.allValid) { "ME7 checksums invalid after BIN write:\n${report.formatSummary()}" }
            }
            return nonCs
        }
        val med17Ranges = Med17Checksum.checksumByteRanges(after)
        if (med17Ranges.isNotEmpty()) {
            val nonCs = allChanged.filter { o -> med17Ranges.none { o in it } }
            if (nonCs.isNotEmpty() || allChanged.isNotEmpty()) {
                val report = Med17Checksum.verify(after)
                check(report.allValid) { "MED17 checksums invalid after BIN write (${report.invalidBlocks}/${report.totalBlocks} blocks invalid)" }
            }
            return nonCs
        }
        return allChanged
    }

    /** Returns [want] with Bosch ME7 / full-flash MED17 checksums recomputed when supported. */
    fun expectedChecksummedImage(want: ByteArray): ByteArray =
        when (val outcome = Me7Checksum.autoFixIfSupported(want)) {
            is Me7Checksum.AutoFixOutcome.Updated -> outcome.result.bytes
            else -> when (val med17 = Med17Checksum.autoFixIfSupported(want)) {
                is Med17Checksum.AutoFixOutcome.Updated -> med17.result.bytes
                else -> want
            }
        }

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

    /**
     * Names the axes of [def] whose breakpoints, as stored in [bin], are not in an
     * order an ECU can interpolate on: strictly ascending or descending raw values,
     * or ascending with a repeated breakpoint. Such an axis (constant placeholder
     * slots, a shifted address, linked bytes that belong to something else) means the
     * definition does not match this BIN, and the writer may refuse to edit the map.
     * Returns an empty list when every axis the map carries is usable.
     */
    fun axesOutOfOrder(def: TableDefinition, map: domain.math.map.Map3d, bin: ByteArray): List<String> {
        val result = mutableListOf<String>()
        listOf(Triple("x", def.xAxis, map.xAxis), Triple("y", def.yAxis, map.yAxis)).forEach { (label, axis, shown) ->
            if (axis == null || axis.address <= 0 || shown.isEmpty() || axis.indexCount < 2) return@forEach
            val size = max(1, axis.sizeBits / 8)
            if (axis.address + size * axis.indexCount > bin.size) return@forEach
            val values = (0 until axis.indexCount).map { i -> storedValue(axis, bin, axis.address + i * size, size) }
            val pairs = values.zipWithNext()
            val usable = pairs.all { (a, b) -> b > a } || pairs.all { (a, b) -> b < a } ||
                (pairs.all { (a, b) -> b >= a } && values.distinct().size > 1)
            if (!usable) result += "$label ${values.take(8)}"
        }
        return result
    }

    private fun storedValue(axis: AxisDefinition, b: ByteArray, offset: Int, size: Int): Double {
        val unsigned = raw(axis, b, offset, size)
        if (axis.isFloat && size == 4) return java.lang.Float.intBitsToFloat(unsigned.toInt()).toDouble()
        if (!axis.isSigned) return unsigned.toDouble()
        val bits = 8 * size
        return (if (unsigned >= (1L shl (bits - 1))) unsigned - (1L shl bits) else unsigned).toDouble()
    }
}
