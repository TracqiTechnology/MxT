package domain.model.maf

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver

/**
 * The maps beside MLHFM, found by name in what a definition holds. The MAF page writes them and the log comparison
 * reads KFKHFM, so both ask here and never look at two different tables.
 */
object MafMaps {
    /** The factor on the MAF sensor's reading, by load and rpm. */
    fun kfkhfm(tables: List<Pair<TableDefinition, Map3d>>) = find(tables, "KFKHFM", ::isMap)

    /** The airflow above which the sensor reads as failed, by throttle angle and rpm. */
    fun kfmldmx(tables: List<Pair<TableDefinition, Map3d>>) = find(tables, "KFMLDMX", ::isMap)

    fun mlmax(tables: List<Pair<TableDefinition, Map3d>>) = find(tables, "MLMAX", ::isScalar)

    fun mlofs(tables: List<Pair<TableDefinition, Map3d>>) = find(tables, "MLOFS", ::isScalar)

    private fun isMap(map: Map3d) = map.zAxis.size > 1 && map.zAxis.first().size > 1

    private fun isScalar(map: Map3d) = map.zAxis.size == 1 && map.zAxis.first().size == 1

    private fun find(
        tables: List<Pair<TableDefinition, Map3d>>,
        symbol: String,
        shaped: (Map3d) -> Boolean,
    ): Pair<TableDefinition, Map3d>? {
        val named = tables.filter { (definition, map) -> names(definition, symbol) && shaped(map) }
        // A definition may list the same bytes a second time in g/s.
        val kgH = named.filterNot { inGramsPerSecond(it.first) }.ifEmpty { named }
        val found = kgH.firstOrNull { it.first.tableName.trim().equals(symbol, ignoreCase = true) }
            ?: kgH.firstOrNull() ?: return null
        return MapSlotResolver.liveVariant(found, tables)
    }

    fun inGramsPerSecond(definition: TableDefinition): Boolean =
        listOf(definition.tableName, definition.tableDescription, definition.zAxis.unit)
            .any { it.contains("g/s", ignoreCase = true) }

    private fun names(definition: TableDefinition, symbol: String): Boolean {
        val title = definition.tableName.trim()
        return title.equals(symbol, ignoreCase = true) ||
            listOf("${symbol}_", "$symbol ", "$symbol(", "[$symbol]").any { title.startsWith(it, ignoreCase = true) } ||
            definition.tableDescription.trim().equals(symbol, ignoreCase = true)
    }
}
