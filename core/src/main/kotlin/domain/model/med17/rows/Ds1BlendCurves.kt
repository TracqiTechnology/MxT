package domain.model.med17.rows

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/** The curves a DS1 file turns ethanol content into its blend factors with. A stock definition has none. */
object Ds1BlendCurves {
    private val TITLES = mapOf(
        BlendKind.FUEL to "Ethanol % to fuel blend",
        BlendKind.IGNITION to "Ethanol % to ignition blend",
        BlendKind.LOAD to "Ethanol % to load blend"
    )

    /** Each kind's curve from the definition's maps as read from a BIN, leaving out what cannot be read. */
    fun from(maps: List<Pair<TableDefinition, Map3d>>): Map<BlendKind, BlendCurve> =
        TITLES.mapNotNull { (kind, title) ->
            val map = maps.firstOrNull { it.first.tableName == title }?.second ?: return@mapNotNull null
            val blend = map.zAxis.singleOrNull() ?: return@mapNotNull null
            BlendCurve.of(map.xAxis.toList(), blend.toList())?.let { kind to it }
        }.toMap()
}
