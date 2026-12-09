package ui.screens.kfzw

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.abs

/**
 * Another definition of the KFZW values being written (#193): it reads the same z storage, and for an axis this write
 * changes it reads the breakpoints from other storage, which the write leaves as it is.
 *
 * The 2019 XDF has two such definitions over z 0x11C72: load at 0x100FF (u8) and load at 0x10032 (u16). The
 * definitions cannot say which of the two the ECU reads, so the write is confirmed, not refused.
 */
internal data class OtherAxisReader(
    val definition: TableDefinition,
    /** "load" (x) or "rpm" (y). */
    val axisName: String,
    /** The axis the other definition reads, and the one the written definition reads and this write changes. */
    val readsAxis: AxisDefinition,
    val writtenAxis: AxisDefinition
)

/**
 * The [OtherAxisReader]s of a write of [output] through [written]. [parsed] are the definitions as the parse
 * resolved them against the BIN (not the raw XDF list: on the stock 551M BIN the 16-bit definitions are resolved onto
 * the 8-bit axis, so they read the same storage and are no concern). [original] is the map as the BIN holds it.
 */
internal fun otherAxisReaders(
    parsed: List<TableDefinition>,
    written: TableDefinition,
    output: Map3d,
    original: Map3d?
): List<OtherAxisReader> {
    original ?: return emptyList()
    val changed = listOf(
        Triple("load", written.xAxis, !sameBreakpoints(output.xAxis, original.xAxis)),
        Triple("rpm", written.yAxis, !sameBreakpoints(output.yAxis, original.yAxis))
    )
    return buildList {
        for ((name, writtenAxis, isChanged) in changed) {
            if (!isChanged || writtenAxis == null || writtenAxis.address == 0) continue
            for (other in parsed) {
                if (other == written || !storesSameValues(written, other)) continue
                val readsAxis = (if (name == "load") other.xAxis else other.yAxis) ?: continue
                if (readsAxis.address == 0 || sameStorage(readsAxis, writtenAxis)) continue
                add(OtherAxisReader(other, name, readsAxis, writtenAxis))
            }
        }
    }.distinctBy { listOf(it.definition.tableName, it.definition.tableDescription, it.axisName, it.readsAxis.address) }
}

/** The sentence the write confirmation adds for [readers]; it does not say which axis the ECU reads. */
internal fun otherAxisWarning(readers: List<OtherAxisReader>): String = readers.joinToString("\n\n") { r ->
    val other = r.definition
    val title = if (other.tableDescription.isBlank()) "'${other.tableName}'"
    else "'${other.tableName}' (${other.tableDescription})"
    "$title reads these same values on its ${r.axisName} axis at ${hex(r.readsAxis.address)}. This write " +
        "resamples them onto the new breakpoints at ${hex(r.writtenAxis.address)} and leaves " +
        "${hex(r.readsAxis.address)} as it is. MxT can't tell from the definitions which ${r.axisName} axis " +
        "the ECU reads."
}

private fun hex(address: Int) = "0x${address.toString(16).uppercase()}"

private fun storesSameValues(a: TableDefinition, b: TableDefinition): Boolean {
    val x = a.zAxis
    val y = b.zAxis
    return x.address == y.address && x.rowCount == y.rowCount && x.columnCount == y.columnCount &&
        x.sizeBits == y.sizeBits && (x.sizeBits <= 8 || x.lsbFirst == y.lsbFirst)
}

private fun sameStorage(a: AxisDefinition, b: AxisDefinition) =
    a.address == b.address && a.sizeBits == b.sizeBits && a.indexCount == b.indexCount

private fun sameBreakpoints(a: Array<Double>, b: Array<Double>) =
    a.size == b.size && a.indices.all { abs(a[it] - b[it]) < 1e-9 }
