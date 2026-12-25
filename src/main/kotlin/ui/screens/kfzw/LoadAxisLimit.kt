package ui.screens.kfzw

import data.parser.xdf.TableDefinition
import domain.port.BinWriteGateway
import java.util.Locale

/**
 * Why a new target load is not passed on to [definition]'s load axis, or null where the axis can hold it. ME7's KFZW axis
 * is 8 bit and ends at 191.25 %: a map like that stays on its own axis, so that raising the target still writes the rest.
 */
internal fun BinWriteGateway.loadAxisLeftOut(definition: TableDefinition?, load: Double): String? {
    val axis = definition?.xAxis ?: return null
    val maximum = encodableRange(axis)?.endInclusive ?: return null
    if (load <= maximum + 1e-6) return null
    val name = definition.tableName.trim().substringBefore(" (")
    return "%s keeps its load axis: it ends at %.2f %%, and the target is %.2f %%.".format(Locale.ROOT, name, maximum, load)
}
