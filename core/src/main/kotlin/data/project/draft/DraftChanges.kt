package data.project.draft

import data.logs.FuelChangeBoundary
import data.parser.xdf.TableDefinition
import domain.model.me7settings.Me7Settings
import ecu.api.EcuWorkflowDescriptor.SettingsPage
import java.util.BitSet

/**
 * Changed map names in definition order. Aliases sharing all ranges count once. The constants of a settings page in
 * [pages] count as one entry for the page, naming those that changed, after the other maps.
 */
internal fun changedMaps(
    parent: ByteArray,
    draft: ByteArray,
    definitions: List<TableDefinition>,
    pages: List<SettingsPage> = emptyList(),
): List<String> {
    val sharedLength = minOf(parent.size, draft.size)
    val changed = BitSet()
    for (offset in 0 until sharedLength) {
        if (parent[offset] != draft[offset]) changed.set(offset)
    }
    changed.set(sharedLength, maxOf(parent.size, draft.size))
    if (changed.isEmpty) return emptyList()

    fun differs(ranges: List<FuelChangeBoundary.ByteRange>) = ranges.any { range ->
        val first = changed.nextSetBit(range.offset)
        first >= 0 && first.toLong() < range.offset.toLong() + range.length
    }

    val seen = mutableSetOf<List<FuelChangeBoundary.ByteRange>>()
    val owned = mutableSetOf<Pair<String, Int>>()
    val entries = pages.mapNotNull { page ->
        val names = Me7Settings.resolve(definitions, page).filter { (name, definition) ->
            owned += definition.tableName to definition.zAxis.address
            seen += FuelChangeBoundary.byteRangesFor(listOf(definition))
            // A curve's axis belongs to other maps too: only its values are the page's.
            val own = if (name in Me7Settings.CURVES) definition.copy(xAxis = null, yAxis = null) else definition
            differs(FuelChangeBoundary.byteRangesFor(listOf(own)))
        }.keys
        if (names.isEmpty()) null else "${page.title}: ${names.joinToString(", ")}"
    }

    return definitions.mapNotNull { definition ->
        if ((definition.tableName to definition.zAxis.address) in owned) return@mapNotNull null
        val ranges = FuelChangeBoundary.byteRangesFor(listOf(definition))
        definition.tableName.takeIf { seen.add(ranges) && differs(ranges) }
    } + entries
}
