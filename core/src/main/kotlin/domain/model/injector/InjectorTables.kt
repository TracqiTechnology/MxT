package domain.model.injector

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/** Match the whole symbol, including definitions with a bracketed symbol or a descriptive title. */
object InjectorTables {
    fun find(
        tables: List<Pair<TableDefinition, Map3d>>,
        vararg names: String,
    ): Pair<TableDefinition, Map3d>? {
        val readable = tables.filter { it.second.zAxis.firstOrNull()?.isNotEmpty() == true }
        for (name in names) {
            readable.firstOrNull { it.first.tableName.equals(name, ignoreCase = true) }?.let { return it }
        }
        return readable.firstOrNull { (definition, _) -> names.any { matches(definition, it) } }
    }

    fun matches(definition: TableDefinition, name: String): Boolean =
        listOf(definition.tableName, definition.tableDescription).any { text ->
            val title = text.trimStart()
            title.equals(name, ignoreCase = true) || title.startsWith("[$name]", ignoreCase = true) ||
                title.startsWith("$name ", ignoreCase = true)
        }
}
