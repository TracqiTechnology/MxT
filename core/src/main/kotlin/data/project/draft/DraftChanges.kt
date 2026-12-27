package data.project.draft

import data.logs.FuelChangeBoundary
import data.parser.xdf.TableDefinition
import java.util.BitSet

/** Changed map names in definition order. Aliases sharing all ranges count once. */
internal fun changedMaps(
    parent: ByteArray,
    draft: ByteArray,
    definitions: List<TableDefinition>,
): List<String> {
    val sharedLength = minOf(parent.size, draft.size)
    val changed = BitSet()
    for (offset in 0 until sharedLength) {
        if (parent[offset] != draft[offset]) changed.set(offset)
    }
    changed.set(sharedLength, maxOf(parent.size, draft.size))
    if (changed.isEmpty) return emptyList()

    val seen = mutableSetOf<List<FuelChangeBoundary.ByteRange>>()
    return definitions.mapNotNull { definition ->
        val ranges = FuelChangeBoundary.byteRangesFor(listOf(definition))
        definition.tableName.takeIf {
            seen.add(ranges) && ranges.any { range ->
                val first = changed.nextSetBit(range.offset)
                first >= 0 && first.toLong() < range.offset.toLong() + range.length
            }
        }
    }
}
