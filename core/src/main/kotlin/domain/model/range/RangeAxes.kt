package domain.model.range

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.sharedaxis.AxisFamilies

object RangeAxes {

    /**
     * What an axis is measured in, for the storages [spec] names; null for every other axis. A write that is not the
     * Range page's own takes it from here, so that the maps on a load axis go on along their slope there too.
     */
    fun quantities(
        spec: RangeSpec?,
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): (AxisDefinition) -> RangeQuantity? {
        if (spec == null) return { null }
        val byStorage = find(spec, tableDefinitions, tables)
            .flatMap { axis -> axis.storages.map { RangeStorageKey(it.axis) to axis.spec.quantity } }
            .toMap()
        return { byStorage[RangeStorageKey(it)] }
    }

    /**
     * One [RangeAxis] per row of [spec]: the distinct storages of its anchors, each with every map the
     * [tableDefinitions] know to read it, and every other map of its family in [families]. [tables] are the file's
     * parsed maps.
     */
    fun find(
        spec: RangeSpec,
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        families: AxisFamilies = AxisFamilies.NONE,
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
                val listed = definitions.mapNotNull { reader -> mapOf(reader)?.let { reader to it } }
                val family = families.on(axis).maps.map { it.definition to it.map }
                val readers = (listed + family).distinctBy { it.first.zAxis.address }.map { (reader, readerMap) ->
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
