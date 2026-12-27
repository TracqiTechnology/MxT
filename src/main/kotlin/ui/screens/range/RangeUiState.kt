package ui.screens.range

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.range.RangeAxisChange
import domain.model.range.RangeStorageKey
import domain.port.BinWriteOutcome

/** One row of the Axes table. */
data class RangeAxisRowUi(
    val id: String,
    val label: String,
    val maps: Int,
    val fileTop: Double?,
    val logged: Double?,
    val newTop: Double?,
    val runsPast: Boolean,
    val tickable: Boolean,
    val ticked: Boolean,
    /** Set when the definition has none of this row's maps. */
    val missingMapName: String?,
)

/** A pair of breakpoint rows: the storages in [keys] hold the same numbers and take the same new ones. */
data class RangeBreakpointsUi(
    val keys: List<RangeStorageKey>,
    val owner: String,
    val old: List<Double>,
    val new: List<Double>,
)

/** The selected axis. */
data class RangeSelectionUi(
    val id: String,
    val label: String,
    val unit: String,
    val topText: String,
    val breakpointCount: Int,
    val mapsOnIt: Int,
    val breakpoints: List<RangeBreakpointsUi>,
    val change: RangeAxisChange?,
    val previewTitle: String,
    val preview: Map3d?,
    /** Cells past these, on the axes that move, are ringed; null for an axis that stays. */
    val ringAboveX: Double?,
    val ringAboveY: Double?,
)

/** What the write question asks, and the batch it writes. */
data class RangePendingWrite(
    val title: String,
    /** Per ticked axis, its name and what the write does to it. */
    val changes: List<Pair<String, RangeAxisChange>>,
    val target: WriteTarget,
    val batch: List<Pair<TableDefinition, Map3d>>,
    /** The maps the question was worked out from. */
    val tables: List<Pair<TableDefinition, Map3d>>,
)

data class RangeUiState(
    val rows: List<RangeAxisRowUi> = emptyList(),
    val selected: RangeSelectionUi? = null,
    val runPastCount: Int = 0,
    val axisCount: Int = 0,
    val mapCount: Int = 0,
    /** Why the write is refused, else null. */
    val reason: String? = null,
    /** The first map none of the rows found, when the definition has nothing to stretch. */
    val missingAll: String? = null,
    /** The BIN's maps are still being read. */
    val reading: Boolean = true,
    val readingLogs: Boolean = false,
    val unreadLogs: List<String> = emptyList(),
    val pending: RangePendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null,
) {
    val writeWhat: String
        get() = "${counted(axisCount, "axis", "axes")} · ${counted(mapCount, "map", "maps")}"

    private fun counted(count: Int, one: String, many: String) = "$count ${if (count == 1) one else many}"
}
