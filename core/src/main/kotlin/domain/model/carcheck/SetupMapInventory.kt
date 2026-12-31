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
) {
    val writtenBack: Int = entries.count { it.outcome == MapWriteBack.WrittenBack }
    val total: Int = entries.size
}

/** Setup's rows, which are the same whatever is chosen: only the maps the picks hold and the results differ. */
internal data class SetupRows(
    val picks: List<SetupMapEntry>,
    val missingNames: List<String>,
    /** The maps the steps use that no picker row stands for. */
    val others: List<TableDefinition>,
) {
    /** Every map a row holds, each of which needs a write-back result. */
    val maps: List<TableDefinition> get() = (picks.mapNotNull { it.definition } + others).distinct()

    fun checked(checked: CarCheckResult.Checked): SetupMapInventory {
        val existingNames = (picks.map { it.title } + others.map { it.tableName })
            .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        return SetupMapInventory(buildList {
            for (pick in picks) add(pick.copy(outcome = pick.definition?.let(checked.maps::get)))
            for (name in missingNames) {
                if (existingNames.add(name.lowercase(Locale.ROOT))) add(SetupMapEntry(name))
            }
            for (definition in others) {
                add(SetupMapEntry(mapSymbol(definition), definition = definition, outcome = checked.maps[definition]))
            }
        })
    }
}
