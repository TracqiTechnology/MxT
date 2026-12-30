package domain.model.ldrpid

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Checks that `KFVPLGU` (basic boost pressure ratio) is flat 1.0 in a calibration file.
 *
 * Shared by Boost Control and Boost Request: if `KFVPLGU` is absent from the definition, nothing is refused;
 * if present, every cell must lie within half a stored step of 1.0 (e.g. raw count 128 reads 1.000064).
 */
object BaseBoostRatio {
    const val SYMBOL = "KFVPLGU"
    const val NOT_FLAT_ONE_REFUSAL = "KFVPLGU is not 1.0 in this file."
    const val UNREADABLE_REFUSAL = "Cannot read KFVPLGU in this file."

    private const val EPSILON = 1e-12

    fun matches(def: TableDefinition): Boolean {
        val name = def.tableName.trim().uppercase(Locale.ROOT)
        val description = def.tableDescription.trim()
        return name == SYMBOL || name.startsWith("${SYMBOL}_") || name.startsWith("$SYMBOL ") ||
            name.startsWith("[$SYMBOL]") ||
            description.takeWhile { !it.isWhitespace() }.equals(SYMBOL, ignoreCase = true)
    }

    fun definitionIn(definitions: List<TableDefinition>): TableDefinition? =
        definitions.firstOrNull { matches(it) && !Me7ProtectionMaps.isAxisOrPointerTable(it) }

    fun find(tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { (def, map) ->
            matches(def) && !Me7ProtectionMaps.isAxisOrPointerTable(def) && map.zAxis.any { it.isNotEmpty() }
        }

    fun refusal(
        tables: List<Pair<TableDefinition, Map3d>>,
        definitions: List<TableDefinition> = tables.map { it.first },
    ): String? {
        val found = find(tables)
        if (found == null) {
            return if (definitionIn(definitions) != null) UNREADABLE_REFUSAL else null
        }
        val (def, map) = found
        val halfStep = (Hack5120Mode.linearSlope(def.zAxis) ?: 0.0) * 0.5
        for (row in map.zAxis) {
            for (cell in row) {
                if (!cell.isFinite()) return UNREADABLE_REFUSAL
                if (abs(cell - 1.0) > halfStep + EPSILON) return NOT_FLAT_ONE_REFUSAL
            }
        }
        return null
    }

    /**
     * Reads `KFVPLGU` directly from [file] (the BIN a write targets) when the definition contains it,
     * returning `null` if the definition has no `KFVPLGU` or every cell is flat 1.0.
     */
    fun refusalForFile(
        file: File?,
        definitions: List<TableDefinition>,
        readTables: (File, List<TableDefinition>) -> List<Pair<TableDefinition, Map3d>>?,
    ): String? {
        val def = definitionIn(definitions) ?: return null
        val bin = file ?: return UNREADABLE_REFUSAL
        val read = readTables(bin, listOf(def)) ?: return UNREADABLE_REFUSAL
        return refusal(read, listOf(def))
    }
}
