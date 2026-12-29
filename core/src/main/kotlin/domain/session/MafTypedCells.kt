package domain.session

import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import domain.math.map.Map3d
import domain.model.openloopfueling.align.LogPairKey
import domain.port.ClosedLoopFilterSettings
import domain.port.OpenLoopFilterSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.abs

/** What a proposal of the MAF page was worked out from. Anything else is another proposal. */
data class MafProposalSource(
    /** The draft written into: its file, its parent and when it was made, so a draft made again is another one. */
    val draft: Draft,
    val logs: Set<List<Any>>,
    val widebandLogs: Set<List<Any>>,
    val closedSettings: ClosedLoopFilterSettings,
    val openSettings: OpenLoopFilterSettings,
    val manualOffsets: Map<LogPairKey, Double>,
    val housingMm: Double?,
) {
    companion object {
        fun file(file: File): List<Any> = listOf(file.absoluteFile, file.lastModified(), file.length())
    }
}

/** A cell typed over a proposal and written, with the value the map took. */
data class MafTypedCell(val address: Int, val row: Int, val column: Int, val stored: Double)

data class MafTypedRecord(val source: MafProposalSource, val cells: List<MafTypedCell>)

/**
 * The cells typed over the MAF page's proposal and written, for as long as the car is open. The page and its status
 * dot both ask here, so neither offers the calculation over what was typed. It is not saved: after a restart the
 * calculation is offered again.
 */
class MafTypedCells {
    private val _record = MutableStateFlow<MafTypedRecord?>(null)
    val record: StateFlow<MafTypedRecord?> = _record.asStateFlow()

    /** [cells] were typed and written into a proposal from [source]; those written earlier from it stay. */
    fun written(source: MafProposalSource, cells: List<MafTypedCell>) {
        if (cells.isEmpty()) return
        val places = cells.mapTo(HashSet()) { Triple(it.address, it.row, it.column) }
        val earlier = _record.value?.takeIf { it.source == source }?.cells.orEmpty()
            .filterNot { Triple(it.address, it.row, it.column) in places }
        _record.value = MafTypedRecord(source, earlier + cells)
    }

    /**
     * [proposed] with the typed cells of [definition] left as [file] has them, for as long as the proposal comes from
     * the same [source] and the file still holds what was written.
     */
    fun keep(source: MafProposalSource?, definition: TableDefinition, file: Map3d, proposed: Map3d): Map3d {
        val record = _record.value?.takeIf { it.source == source } ?: return proposed
        val held = record.cells.filter { cell ->
            cell.address == definition.zAxis.address &&
                proposed.zAxis.getOrNull(cell.row)?.getOrNull(cell.column) != null &&
                file.zAxis.getOrNull(cell.row)?.getOrNull(cell.column)?.let { abs(it - cell.stored) < 1e-9 } == true
        }
        if (held.isEmpty()) return proposed
        return Map3d(proposed).also { kept ->
            held.forEach { kept.zAxis[it.row][it.column] = file.zAxis[it.row][it.column] }
        }
    }
}
