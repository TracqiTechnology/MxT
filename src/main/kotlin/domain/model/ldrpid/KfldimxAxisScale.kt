package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/**
 * Another definition that reads the storage of KFLDIMX's load axis through a different equation (#173).
 *
 * The 551M XDFs define 0x12B26 twice: as KFLDIMX's load axis (0.039063 * X, the 2550 sensor's scale) and as the
 * table SPL08LDUW (0.078126 * X, the 5120 sensor's). The same eight words read as 250..1000 hPa on the stock
 * BIN through the first and as 125..500 hPa on the 5120 BINs, and the other way round through the second. The
 * Funktionsrahmen fixes what the axis is, the relative boost setpoint in hPa, not the sensor scale, and the
 * definitions cannot say which of the two the ECU uses, so MxT tells the tuner and asks.
 */
data class KfldimxAxisConflict(
    /** The other definition. */
    val other: TableDefinition,
    /** Where it reads the words from. */
    val address: Int,
    /** The words as KFLDIMX's own axis reads them, and as [other] does. */
    val ownReading: List<Double>,
    val otherReading: List<Double>,
    val unit: String
) {
    /** What the KFLDIMX tab says. */
    val notice: String
        get() = "KFLDIMX's own axis reads ${hex(address)} as ${range(ownReading)} $unit; '${other.tableName}' " +
            "reads it as ${range(otherReading)} $unit. MxT can't tell from the definitions which the ECU uses."

    /** The sentence the write confirmation adds while this conflict exists; [writesOther] says which scale is written. */
    fun writeWarning(writesOther: Boolean): String {
        val written = if (writesOther) otherReading else ownReading
        val whose = if (writesOther) "'${other.tableName}'" else "KFLDIMX's own axis"
        return "'${other.tableName}' also defines KFLDIMX's load axis at ${hex(address)}: it reads it as " +
            "${range(otherReading)} $unit where KFLDIMX reads ${range(ownReading)} $unit. This write stores the " +
            "breakpoints on $whose scale (${range(written)} $unit). MxT can't tell from the definitions which the ECU uses."
    }

    companion object {
        private val format = DecimalFormat("#.#", DecimalFormatSymbols(Locale.ROOT))

        internal fun hex(address: Int) = "0x${address.toString(16).uppercase()}"

        internal fun range(values: List<Double>) =
            "${format.format(values.min())}–${format.format(values.max())}"
    }
}

/**
 * The definitions in [mapList] that read the storage of [kfldimx]'s x axis (same address, element size and byte
 * order, at least as many elements) and so read its words as another series than [kfldimx] does. [kfldimx] itself,
 * and definitions that give the same series, are not among them.
 */
fun kfldimxAxisConflicts(
    mapList: List<Pair<TableDefinition, Map3d>>,
    kfldimx: Pair<TableDefinition, Map3d>
): List<KfldimxAxisConflict> {
    val axis = kfldimx.first.xAxis ?: return emptyList()
    if (axis.isVirtual) return emptyList()
    val own = kfldimx.second.xAxis.toList()
    if (own.isEmpty() || own.size != axis.indexCount) return emptyList()
    return mapList.mapNotNull { (definition, map) ->
        if (definition.sameAs(kfldimx.first)) return@mapNotNull null
        val reading = storageReading(definition, map, axis, own.size) ?: return@mapNotNull null
        if (reading.indices.all { abs(reading[it] - own[it]) < 1e-9 }) return@mapNotNull null
        KfldimxAxisConflict(definition, axis.address, own, reading, axis.unit)
    }.distinctBy { it.other.tableName to it.other.tableDescription }
}

private fun TableDefinition.sameAs(other: TableDefinition) =
    tableName == other.tableName && tableDescription == other.tableDescription && zAxis.address == other.zAxis.address

/** The first [count] values [definition] reads from [axis]'s storage, or null when it reads other storage. */
private fun storageReading(definition: TableDefinition, map: Map3d, axis: AxisDefinition, count: Int): List<Double>? {
    val candidates = listOf(
        definition.xAxis to map.xAxis.toList(),
        definition.yAxis to map.yAxis.toList(),
        definition.zAxis to map.zAxis.flatMap { it.toList() }
    )
    for ((candidate, values) in candidates) {
        candidate ?: continue
        if (candidate.isVirtual || candidate.address != axis.address || candidate.sizeBits != axis.sizeBits) continue
        if (axis.sizeBits > 8 && candidate.lsbFirst != axis.lsbFirst) continue
        if (candidate.isFloat != axis.isFloat || candidate.isSigned != axis.isSigned) continue
        if (values.size < count) continue
        return values.take(count)
    }
    return null
}
