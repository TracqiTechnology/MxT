package ui.screens.plsol

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/** The definition's table for [symbol], found by name as a tuner would, not through the app's resolver. */
internal fun List<Pair<TableDefinition, Map3d>>.sensorScalar(symbol: String): Pair<TableDefinition, Map3d> =
    single { Regex("\\b$symbol\\b").containsMatchIn("${it.first.tableName} ${it.first.tableDescription}") }

/**
 * A batch that leaves the file's sensors reading up to 2100 mbar: both pressure limits say 2100, and both sensor
 * lines are moved up by 500 mbar, so they reach past it and are no longer the factory pair's.
 */
internal fun List<Pair<TableDefinition, Map3d>>.sensorsReadingTo2100(): List<Pair<TableDefinition, Map3d>> {
    fun with(symbol: String, value: (Double) -> Double): Pair<TableDefinition, Map3d> {
        val (definition, map) = sensorScalar(symbol)
        return definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value(map.zAxis[0][0]))))
    }
    return listOf(
        with("PVDMX") { 2100.0 },
        with("PSRMX") { 2100.0 },
        with("PThrVlvUs_pCnvnOffsSentB1_C") { it + 500.0 },
        with("PIntkVUs_pCnvnOffsSentB1_C") { it + 500.0 },
    )
}

/** Whether the draft has been read back with [sensorsReadingTo2100] in it. */
internal fun List<Pair<TableDefinition, Map3d>>.sensorsReadTo2100(): Boolean =
    listOf("PVDMX", "PSRMX").all { sensorScalar(it).second.zAxis[0][0] == 2100.0 }
