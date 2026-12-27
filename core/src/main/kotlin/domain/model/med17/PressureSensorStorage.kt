package domain.model.med17

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition

/**
 * The shared writer's checks exempt z-only writes. Check against the parsed storage map,
 * including linked physical axes and definitions excluded by the calibration strategy.
 */
fun pressureSensorStorageRefusal(
    targets: List<TableDefinition>,
    known: List<TableDefinition>,
): String? {
    val targetSpans = targets.map { target ->
        val span = target.zAxis.storageSpan(z = true)
            ?: return "Cannot establish storage for ${target.tableName}"
        target to span
    }
    for ((index, entry) in targetSpans.withIndex()) {
        val (target, span) = entry
        if (targetSpans.take(index).any { (_, other) -> span.intersects(other) }) {
            return "Pressure sensor constants share storage at ${target.tableName}"
        }
        for (definition in known) {
            for ((axis, isZ) in listOfNotNull(
                definition.xAxis?.let { it to false },
                definition.yAxis?.let { it to false },
                definition.zAxis to true,
            )) {
                if (axis.isVirtual || (isZ && definition == target) || axis.address > span.last) continue
                if (!isZ && axis.indexCount == 0) continue
                val stored = axis.storageSpan(isZ)
                    ?: return "Cannot establish storage for ${definition.tableName}"
                if (span.intersects(stored)) {
                    return "${target.tableName} overlaps ${definition.tableName} ${axis.id} storage"
                }
            }
        }
    }
    return null
}

private fun LongRange.intersects(other: LongRange): Boolean = first <= other.last && other.first <= last

private fun AxisDefinition.storageSpan(z: Boolean): LongRange? {
    if (address <= 0 || sizeBits !in setOf(8, 16, 32) || minorStrideBits < 0 ||
        minorStrideBits % 8 != 0 || majorStrideBits % 8 != 0 ||
        rowCount < 0 || columnCount < 0 || indexCount < 0) return null
    val element = sizeBits / 8L
    val step = element + minorStrideBits / 8L
    return runCatching {
        val rows = maxOf(rowCount, 1).toLong()
        val columns = maxOf(columnCount, 1).toLong()
        val lastElement = when {
            !z -> Math.multiplyExact(indexCount - 1L, step)
            isColumnMajor -> Math.multiplyExact(rows * columns - 1, step)
            else -> {
                val rowBytes = maxOf(columns * step, majorStrideBits / 8L)
                Math.addExact(Math.multiplyExact(rows - 1, rowBytes), (columns - 1) * step)
            }
        }
        address.toLong() until Math.addExact(address + element, lastElement)
    }.getOrNull()?.takeUnless { it.isEmpty() }
}
