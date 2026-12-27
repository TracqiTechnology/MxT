package domain.model.range

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

enum class RangeQuantity { LOAD, RPM }

/** Which of its anchor maps' two axes a Range row stretches. */
enum class RangeAnchorAxis { X, Y }

/** What a change of a map's cells does to the engine, so that only comparable changes are compared. */
enum class RangeMapKind { IGNITION, LAMBDA_TARGET, FUEL_MASS, OTHER }

/**
 * One row of the Range page: an axis of this family's [anchors], found in the open file.
 * [missingMapName] names what the definition lacks when there is no anchor.
 */
data class RangeAxisSpec(
    val id: String,
    val label: String,
    val quantity: RangeQuantity,
    val unit: String,
    val anchorAxis: RangeAnchorAxis,
    val anchors: (List<Pair<TableDefinition, Map3d>>) -> List<Pair<TableDefinition, Map3d>>,
    val missingMapName: String,
    val previewTitle: String,
)

data class RangeSpec(
    val axes: List<RangeAxisSpec>,
    val kindOf: (TableDefinition) -> RangeMapKind,
)

/** One stored breakpoint row: two definitions with the same address, width and count read the same numbers. */
data class RangeStorageKey(val address: Int, val sizeBits: Int, val count: Int) {
    constructor(axis: AxisDefinition) : this(axis.address, axis.sizeBits, axis.indexCount)

    fun matches(axis: AxisDefinition?): Boolean =
        axis != null && axis.address == address && axis.sizeBits == sizeBits && axis.indexCount == count
}

/** A map that reads a storage, on its [along] axis. */
data class RangeReader(
    val definition: TableDefinition,
    val map: Map3d,
    val kind: RangeMapKind,
    val along: RangeAnchorAxis,
)

/** One storage of a row: its breakpoints as the file holds them, the anchor that owns it, and every map on it. */
data class RangeStorage(
    val axis: AxisDefinition,
    val breakpoints: List<Double>,
    val owner: Pair<TableDefinition, Map3d>,
    val readers: List<RangeReader>,
) {
    val key: RangeStorageKey = RangeStorageKey(axis)
    val top: Double get() = breakpoints.last()
}

/** A row of the Axes table. Without a storage, the definition has none of its maps. */
data class RangeAxis(
    val spec: RangeAxisSpec,
    val storages: List<RangeStorage>,
) {
    val id: String get() = spec.id
    val isMissing: Boolean get() = storages.isEmpty()

    /** Distinct maps (by their cells) on any storage of this row. */
    val mapsOnAxis: Int get() = storages.flatMap { it.readers }.distinctBy { it.definition.zAxis.address }.size

    /** The lowest last breakpoint among the storages: where the first of them ends. */
    val fileTop: Double? get() = storages.minOfOrNull { it.top }
}
