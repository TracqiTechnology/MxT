package domain.model.krkte

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.BinWriteGateway

/** The consumption display constant that follows effective injector flow. */
object InjectorConsumption {
    fun find(tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { (definition, map) ->
            definition.tableName.equals("KVB", ignoreCase = true) &&
                definition.xAxis == null && definition.yAxis == null &&
                map.zAxis.size == 1 && map.zAxis[0].size == 1
        }

    data class Proposal(
        val definition: TableDefinition,
        val before: Double,
        val flow: Double,
        val stored: Double,
    ) {
        val changed: Boolean get() = before != stored
        fun write(): Pair<TableDefinition, Map3d> =
            definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(flow)))
    }

    fun propose(table: Pair<TableDefinition, Map3d>, effectiveFlow: Double, writer: BinWriteGateway): Proposal? {
        val (definition, current) = table
        if (!effectiveFlow.isFinite() || effectiveFlow <= 0.0) return null
        val range = writer.encodableRange(definition.zAxis)
        if (range != null && effectiveFlow !in range) return null
        // me7-internal/me7/me7-raw.txt:257420-257430,257589-257591. FKVA is a separate factor.
        return Proposal(definition, current.zAxis[0][0], effectiveFlow, writer.storedValue(definition.zAxis, effectiveFlow))
    }
}
