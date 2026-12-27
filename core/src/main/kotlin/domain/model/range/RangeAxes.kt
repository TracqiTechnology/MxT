package domain.model.range

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

object RangeAxes {

    /**
     * One [RangeAxis] per row of [spec]: the distinct storages of its anchors, each with every map the
     * [tableDefinitions] know to read it. [tables] are the file's parsed maps.
     */
    fun find(
        spec: RangeSpec,
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): List<RangeAxis> {
        val maps = tables.groupBy { it.first.tableName to it.first.zAxis.address }
        fun mapOf(definition: TableDefinition): Map3d? =
            maps[definition.tableName to definition.zAxis.address]?.firstOrNull { it.first == definition }?.second
                ?: maps[definition.tableName to definition.zAxis.address]?.firstOrNull()?.second

        return spec.axes.map { row ->
            val storages = LinkedHashMap<RangeStorageKey, RangeStorage>()
            for (anchor in row.anchors(tables)) {
                val (definition, map) = anchor
                val axis = axisOf(definition, row.anchorAxis) ?: continue
                if (axis.address == 0 || axis.indexCount <= 1) continue
                val breakpoints = (if (row.anchorAxis == RangeAnchorAxis.X) map.xAxis else map.yAxis).toList()
                if (breakpoints.size != axis.indexCount) continue
                val key = RangeStorageKey(axis)
                if (key in storages) continue

                val definitions = listOf(definition) +
                    SharedAxisQuery.sharingDefinitions(tableDefinitions, axis, definition)
                val readers = definitions.distinctBy { it.zAxis.address }.mapNotNull { reader ->
                    val readerMap = mapOf(reader) ?: return@mapNotNull null
                    val along = if (SharedAxisQuery.sameStorage(reader.xAxis, axis)) RangeAnchorAxis.X else RangeAnchorAxis.Y
                    RangeReader(reader, readerMap, spec.kindOf(reader), along)
                }
                storages[key] = RangeStorage(axis, breakpoints, anchor, readers)
            }
            RangeAxis(row, storages.values.toList())
        }
    }

    private fun axisOf(definition: TableDefinition, along: RangeAnchorAxis): AxisDefinition? =
        if (along == RangeAnchorAxis.X) definition.xAxis else definition.yAxis
}
