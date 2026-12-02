package ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.bin.BinParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * Resolves the prompt's affected-table names to their currently parsed
 * (definition, map) pairs — the siblings handed to SharedAxisBatch.build on
 * Confirm.
 */
internal fun sharedAxisSiblingPairs(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
): List<Pair<TableDefinition, Map3d>> =
    impacts.flatMap { it.affectedTables }.distinct().mapNotNull { name ->
        mapList.find { it.first.tableName == name }
    }

/**
 * Shared-axis impacts of a multi-table batch (e.g. the KFZW switch maps): for
 * each changed shared storage, the sharers NOT already in the batch, merged
 * across the batch's tables so a storage several written tables sit on is
 * listed once.
 */
internal fun batchSharedAxisImpacts(
    tableDefinitions: List<TableDefinition>,
    writes: List<Pair<TableDefinition, Map3d>>,
    mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
): List<SharedAxisQuery.SharedAxisImpact> {
    val inBatch = writes.map { it.first.tableName }.toSet()
    val merged = LinkedHashMap<Int, Pair<String, LinkedHashSet<String>>>()
    for ((def, map) in writes) {
        val current = mapList.find { it.first == def }?.second
        for (impact in SharedAxisQuery.affectedTables(tableDefinitions, def, map, current)) {
            val outside = impact.affectedTables.filterNot { it in inBatch }
            if (outside.isEmpty()) continue
            merged.getOrPut(impact.address) { impact.axisLabel to LinkedHashSet() }.second += outside
        }
    }
    return merged.map { (address, entry) ->
        SharedAxisQuery.SharedAxisImpact(entry.first, address, entry.second.toList())
    }
}

/**
 * The batch Confirm submits for a multi-table write: [writes] plus every
 * listed sibling at its current Z, built through the single
 * [data.writer.SharedAxisBatch.build] seam with the batch table that owns
 * each changed storage as the primary.
 */
internal fun batchWithSharedAxisSiblings(
    writes: List<Pair<TableDefinition, Map3d>>,
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
): List<Pair<TableDefinition, Map3d>> {
    if (impacts.isEmpty()) return writes
    val result = writes.toMutableList()
    val names = writes.mapTo(HashSet()) { it.first.tableName }
    for (impact in impacts) {
        val owner = writes.firstOrNull { (def, _) ->
            def.xAxis?.address == impact.address || def.yAxis?.address == impact.address
        } ?: continue
        val siblings = sharedAxisSiblingPairs(listOf(impact), mapList)
            .filter { it.first.tableName !in names }
        data.writer.SharedAxisBatch.build(owner, siblings).drop(1).forEach { entry ->
            if (names.add(entry.first.tableName)) result += entry
        }
    }
    return result
}

/**
 * True when the batch Confirm submits ([confirmBatch], the same call the Yes
 * button makes) holds every listed map. Every sibling SharedAxisBatch.build
 * returns is resampled onto the new breakpoints, so this is exactly when the
 * dialog may say so. False when the path refuses (build throws), leaves a listed
 * map out, or writes nothing ([confirmBatch] null).
 */
internal fun confirmResamplesListedMaps(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)?
): Boolean {
    val listed = impacts.flatMap { it.affectedTables }.distinct()
    if (listed.isEmpty() || confirmBatch == null) return false
    val batch = runCatching { confirmBatch() }.getOrNull() ?: return false
    val inBatch = batch.mapTo(HashSet()) { it.first.tableName }
    return listed.all { it in inBatch }
}

/**
 * Write-confirmation dialog body. When the write would change an axis other
 * maps share, the affected map names are listed so the user can decide
 * whether to proceed (bug #15). [listedMapsResampled] says what Confirm does
 * to them on the caller's path (see [confirmResamplesListedMaps]); the text
 * claims resampling only when it is true.
 */
@Composable
internal fun SharedAxisConfirmationText(
    baseText: String,
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    listedMapsResampled: Boolean
) {
    if (impacts.isEmpty()) {
        Text(baseText)
        return
    }
    Column {
        Text(baseText)
        Spacer(Modifier.height(8.dp))
        val totalAffected = impacts.flatMap { it.affectedTables }.distinct().size
        Text(
            text = "Warning: this write changes " +
                impacts.joinToString(" and ") { "the ${it.axisLabel}-axis" } +
                " stored at an address shared by $totalAffected other map(s). " +
                if (listedMapsResampled) {
                    "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"
                } else {
                    "Confirming does not resample the listed maps:"
                },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("shared-axis-warning")
        )
        Spacer(Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState())
                .testTag("shared-axis-affected-list")
        ) {
            impacts.flatMap { it.affectedTables }.distinct().forEach { name ->
                Text(
                    text = "• $name",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
