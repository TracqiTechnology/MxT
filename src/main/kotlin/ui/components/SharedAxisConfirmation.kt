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
import data.preferences.bin.BinFilePreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import ui.theme.TqTheme
import java.io.File

/**
 * Resolves the prompt's affected tables to their currently parsed
 * (definition, map) pairs — the siblings handed to SharedAxisBatch.build on
 * Confirm. Resolved by definition: every listed-title map whose x or y axis
 * reads the impacted storage (a title can name several maps; a variant that
 * reads other storage is not a sibling), one entry per map (title + z storage).
 */
internal fun sharedAxisSiblingPairs(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
): List<Pair<TableDefinition, Map3d>> =
    impacts.flatMap { impact ->
        val names = impact.affectedTables.toSet()
        mapList.filter { (def, _) ->
            def.tableName in names && def.zAxis.address != impact.address &&
                (def.xAxis?.address == impact.address || def.yAxis?.address == impact.address)
        }
    }.distinctBy { it.first.tableName to it.first.zAxis.address }

/**
 * The prompt's list entries: one per listed title, except that a title naming
 * more than one map on the impacted storage (same-title variants resolved by
 * [sharedAxisSiblingPairs]) is listed once per map as "<title> (z 0x<address>)",
 * so the user sees every map Confirm rewrites.
 */
internal fun sharedAxisListEntries(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    mapList: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value
): List<String> {
    val maps = sharedAxisSiblingPairs(impacts, mapList).map { it.first }
    return impacts.flatMap { it.affectedTables }.distinct().flatMap { title ->
        val zAddresses = maps.filter { it.tableName == title }.map { it.zAxis.address }.distinct().sorted()
        if (zAddresses.size > 1) zAddresses.map { "$title (z 0x${it.toString(16)})" } else listOf(title)
    }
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
    // One map per title + z storage (same-title variants are separate maps).
    val maps = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
    for (impact in impacts) {
        val owner = writes.firstOrNull { (def, _) ->
            def.xAxis?.address == impact.address || def.yAxis?.address == impact.address
        } ?: continue
        val siblings = sharedAxisSiblingPairs(listOf(impact), mapList)
            .filter { (it.first.tableName to it.first.zAxis.address) !in maps }
        data.writer.SharedAxisBatch.build(owner, siblings).drop(1).forEach { entry ->
            if (maps.add(entry.first.tableName to entry.first.zAxis.address)) result += entry
        }
    }
    return result
}

/**
 * [batch] as it is, unless it resamples a KP map whose layout still came from the legacy heuristic scan
 * ([TableDefinition.kpAddressNote]): MxT cannot trust that scan's guessed axes (#138, #197), so its resampled cells
 * could be wrong and nothing may be written. Counted v2 KP records (plain, RS4, and AR-annotated) as well as XDF, CSV
 * and A2L definitions do not carry the note. [written] are the maps the screen itself writes; every other entry of a
 * built batch is a sharer it resamples.
 *
 * Call it on the batch handed to [data.writer.BinWriter], not while listing the sharers: the dialog names them all.
 */
internal fun refuseUnreliableKpResample(
    batch: List<Pair<TableDefinition, Map3d>>,
    written: List<TableDefinition>
): List<Pair<TableDefinition, Map3d>> {
    val own = written.mapTo(HashSet()) { it.tableName to it.zAxis.address }
    val unreliable = batch.map { it.first }
        .filter { it.kpAddressNote && (it.tableName to it.zAxis.address) !in own }
    require(unreliable.isEmpty()) {
        "Refusing to write ${quotedNames(written)}: it would resample ${quotedNames(unreliable)} onto the new " +
            "breakpoints. MxT reads that KP map only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
    }
    return batch
}

private fun quotedNames(definitions: List<TableDefinition>): String =
    definitions.map { it.tableName }.distinct().joinToString { "'$it'" }

/**
 * True when the batch Confirm submits ([confirmBatch], the same call the Yes
 * button makes) writes every listed map and the writer accepts it. Every
 * sibling SharedAxisBatch.build returns is resampled onto the new breakpoints,
 * so this is exactly when the dialog may say so. A listed map the build leaves
 * out because a batch entry stores the same data ([SharedAxisQuery.storesSameData],
 * the writer's own rule) is written with that entry. False when the path refuses
 * (build throws), leaves any other listed map out, writes nothing
 * ([confirmBatch] null), or holds a batch the writer would refuse (#217): the
 * writer's own checks run on [binFile], the BIN the screens write (the shown
 * one), without writing it. No such file means no write, so no claim.
 */
internal fun confirmResamplesListedMaps(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)?
): Boolean = confirmResamplesListedMaps(impacts, BinFilePreferences.file.value, confirmBatch)

/** [confirmResamplesListedMaps] with the writer's checks run on [binFile] (the shown BIN, by default). */
internal fun confirmResamplesListedMaps(
    impacts: List<SharedAxisQuery.SharedAxisImpact>,
    binFile: File?,
    confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)?
): Boolean {
    val listed = impacts.flatMap { it.affectedTables }.distinct()
    if (listed.isEmpty() || confirmBatch == null) return false
    val batch = runCatching { confirmBatch() }.getOrNull() ?: return false
    // Every listed map, by definition (title + z storage), not just every title.
    val batchMaps = batch.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
    fun written(impact: SharedAxisQuery.SharedAxisImpact, def: TableDefinition): Boolean {
        if ((def.tableName to def.zAxis.address) in batchMaps) return true
        val axis = listOfNotNull(def.xAxis, def.yAxis).firstOrNull { it.address == impact.address } ?: return false
        return batch.any { (written, _) -> SharedAxisQuery.storesSameData(written, def, axis) }
    }
    val siblings = impacts.flatMap { impact -> sharedAxisSiblingPairs(listOf(impact)).map { impact to it.first } }
    val inBatch = batch.mapTo(HashSet()) { it.first.tableName }
    // A listed title is written when the batch holds it, or when it resolves to maps that are all written.
    val everyListedMapWritten =
        listed.all { title -> title in inBatch || siblings.any { (_, def) -> def.tableName == title } } &&
            siblings.all { (impact, def) -> written(impact, def) }
    if (!everyListedMapWritten) return false
    // The writer refuses a batch whose bytes conflict even when every listed map is in it (#216): ask it.
    return binFile != null && binFile.isFile && runCatching { BinWriter.checkBatch(binFile, batch) }.isSuccess
}

/**
 * Write-confirmation dialog body. When the write would change an axis other
 * maps share, the affected map names are listed so the user can decide
 * whether to proceed (bug #15). [listedMapsResampled] says what Confirm does
 * to them on the caller's path (see [confirmResamplesListedMaps]); the text
 * claims resampling only when it is true, which includes the writer accepting
 * the batch.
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
            color = TqTheme.colors.bad,
            modifier = Modifier.testTag("shared-axis-warning")
        )
        Spacer(Modifier.height(4.dp))
        Column(
            modifier = Modifier
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState())
                .testTag("shared-axis-affected-list")
        ) {
            sharedAxisListEntries(impacts).forEach { name ->
                Text(
                    text = "• $name",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
