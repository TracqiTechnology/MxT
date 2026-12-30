package domain.model.carcheck

import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import java.util.Locale

/** One Setup entry, with a picker when the page reads a saved map assignment. */
data class SetupMapEntry(
    val title: String,
    val slot: CalibrationMapSlot? = null,
    val definition: TableDefinition? = null,
    val outcome: MapWriteBack? = null,
)

@ConsistentCopyVisibility
data class SetupMapInventory internal constructor(
    val entries: List<SetupMapEntry>,
    internal val unchosen: Set<TableDefinition>,
) {
    val writtenBack: Int = entries.count { it.outcome == MapWriteBack.WrittenBack }
    val total: Int = entries.count { it.definition == null || it.outcome != null }
}

internal fun setupMapInventory(
    picks: List<SetupMapEntry>,
    unchosen: Set<TableDefinition>,
    missingNames: List<String>,
    checked: CarCheckResult.Checked,
): SetupMapInventory {
    val selected = picks.mapNotNullTo(HashSet()) { it.definition }
    val named = checked.maps.filterKeys { it !in selected && it !in unchosen }
    val existingNames = (picks.map { it.title } + named.keys.map { it.tableName })
        .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    return SetupMapInventory(buildList {
        val counted = HashSet<TableDefinition>()
        for (pick in picks) {
            val outcome = pick.definition?.takeIf(counted::add)?.let(checked.maps::get)
            add(pick.copy(outcome = outcome))
        }
        for (name in missingNames) {
            if (existingNames.add(name.lowercase(Locale.ROOT))) add(SetupMapEntry(name))
        }
        for ((definition, outcome) in named) {
            add(SetupMapEntry(definition.tableName, definition = definition, outcome = outcome))
        }
    }, unchosen)
}
