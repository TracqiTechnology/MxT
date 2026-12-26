package data.logs

import java.io.File

/**
 * The bytes of the ME7Logger [log] with [column] renamed in its names row, so that no reader finds it. With
 * [required] false a log that never had the column is returned as it is.
 */
fun withoutColumn(log: File, column: String, required: Boolean = true): ByteArray {
    val lines = log.readText(Charsets.ISO_8859_1).split('\n').toMutableList()
    val names = lines.indexOfFirst { it.startsWith("TimeStamp") }
    require(names >= 0) { "${log.name} has no names row" }
    val cells = lines[names].split(',')
    require(!required || cells.any { it.trim() == column }) { "${log.name} has no column $column" }
    lines[names] = cells.joinToString(",") { if (it.trim() == column) "x_removed" else it }
    return lines.joinToString("\n").toByteArray(Charsets.ISO_8859_1)
}
