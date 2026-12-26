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

/** The bytes of the ME7Logger [log] as a 5120 sensor's unscaled `.ecu` writes it: `pvdks_w` and `pus_w` halved. */
fun halved5120(log: File): ByteArray {
    val lines = log.readText(Charsets.ISO_8859_1).split('\n').toMutableList()
    val names = lines.indexOfFirst { it.startsWith("TimeStamp") }
    require(names >= 0) { "${log.name} has no names row" }
    val columns = lines[names].split(',').map { it.trim() }
    val pressures = listOf("pvdks_w", "pus_w").map(columns::indexOf)
    require(pressures.all { it >= 0 }) { "${log.name} has no pvdks_w and pus_w" }
    // The names row is followed by the units row and the descriptions row.
    for (i in names + 3 until lines.size) {
        val cells = lines[i].split(',').toMutableList()
        for (column in pressures) {
            val value = cells.getOrNull(column)?.trim()?.toDoubleOrNull() ?: continue
            cells[column] = "%.3f".format(java.util.Locale.ROOT, value / 2.0)
        }
        lines[i] = cells.joinToString(",")
    }
    return lines.joinToString("\n").toByteArray(Charsets.ISO_8859_1)
}
