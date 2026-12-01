package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * The single seam behind the shared-axis confirmation prompt (bug #15).
 *
 * [BinWriter.writeBatch] refuses a write that changes a shared axis unless
 * the batch includes every table on that axis
 * ([SharedAxisWriteRefusedException]). Confirm (Admiral-decided): resubmit
 * the batch with every listed sibling included at its currently parsed Z
 * values — no resampling; the ME7 KFZWOP task will replace [build] when it
 * adds resampling. Each sibling's shared axes are substituted with the newly
 * written values so the batch encodes one consistent set of axis bytes.
 */
object SharedAxisBatch {

    /**
     * Builds the full write batch: the written table plus every affected
     * sibling at its current Z (shared axes substituted). With no impacts,
     * the batch is just the written table.
     */
    fun build(
        written: TableDefinition,
        map: Map3d,
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
    ): List<Pair<TableDefinition, Map3d>> {
        if (impacts.isEmpty()) return listOf(written to map)
        val siblingNames = impacts.flatMap { it.affectedTables }.distinct()
        val siblings = siblingNames.mapNotNull { name ->
            mapList.find { it.first.tableName == name }
        }.map { (def, parsed) ->
            def to substituteSharedAxes(def, parsed, written, map)
        }
        return listOf(written to map) + siblings
    }

    /** The sibling keeps its current Z; axes on shared storage take the new values. */
    private fun substituteSharedAxes(
        siblingDef: TableDefinition,
        sibling: Map3d,
        written: TableDefinition,
        writtenMap: Map3d
    ): Map3d {
        fun newValuesFor(address: Int, sizeBits: Int, count: Int): Array<Double>? {
            written.xAxis?.let {
                if (it.address == address && it.sizeBits == sizeBits && it.indexCount == count &&
                    writtenMap.xAxis.isNotEmpty()
                ) return writtenMap.xAxis
            }
            written.yAxis?.let {
                if (it.address == address && it.sizeBits == sizeBits && it.indexCount == count &&
                    writtenMap.yAxis.isNotEmpty()
                ) return writtenMap.yAxis
            }
            return null
        }

        val newX = siblingDef.xAxis?.let { newValuesFor(it.address, it.sizeBits, it.indexCount) }
        val newY = siblingDef.yAxis?.let { newValuesFor(it.address, it.sizeBits, it.indexCount) }
        return Map3d(
            (newX ?: sibling.xAxis).copyOf(),
            (newY ?: sibling.yAxis).copyOf(),
            sibling.zAxis
        )
    }
}
