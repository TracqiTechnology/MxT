package domain.model.sharedaxis

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import java.io.File

/**
 * Presentation-ready plan for writing a map whose axes may share binary storage with
 * sibling tables. Computed cleanly inside ViewModels using [domain.port.CalibrationRepository]
 * and [domain.port.BinWriteGateway] without touching global parser/writer singletons.
 */
data class SharedAxisWritePlan(
    val impacts: List<SharedAxisQuery.SharedAxisImpact>,
    val listEntries: List<String>,
    val listedMapsResampled: Boolean,
    val buildBatch: () -> List<Pair<TableDefinition, Map3d>>
) {
    /** This plan with [map] in the place of the resampled copy of it, or beside the others when the axes stay and it was [edited]. */
    fun with(map: Pair<TableDefinition, Map3d>, edited: Boolean): SharedAxisWritePlan = copy(buildBatch = {
        val (same, others) = buildBatch().partition { it.first.zAxis.address == map.first.zAxis.address }
        if (same.isEmpty() && !edited) others else others + map
    })
}

/**
 * Pure domain planner for shared-axis sibling resolution, KP reliability checks, and
 * dry-run writer verification (mirrors `ui.components.SharedAxisConfirmation` without
 * reading global `BinParser` / `BinFilePreferences` / `BinWriter` singletons).
 */
object SharedAxisWritePlanner {

    fun siblingPairs(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> =
        impacts.flatMap { impact ->
            val names = impact.affectedTables.toSet()
            tables.filter { (def, _) ->
                def.tableName in names && def.zAxis.address != impact.address &&
                    (def.xAxis?.address == impact.address || def.yAxis?.address == impact.address)
            }
        }.distinctBy { it.first.tableName to it.first.zAxis.address }

    /** The maps to name in the confirmation: not the ones in [written], and by address where a title alone does not tell. */
    fun listEntries(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>,
        written: Set<Pair<String, Int>> = emptySet()
    ): List<String> {
        val maps = siblingPairs(impacts, tables).map { it.first }.filter { (it.tableName to it.zAxis.address) !in written }
        return impacts.flatMap { it.affectedTables }.distinct().flatMap { title ->
            val zAddresses = maps.filter { it.tableName == title }.map { it.zAxis.address }.distinct().sorted()
            if (zAddresses.size > 1 || zAddresses.isNotEmpty() && written.any { it.first == title }) zAddresses.map { "$title (z 0x${it.toString(16)})" } else listOf(title)
        }
    }

    fun refuseUnreliableKpResample(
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

    /**
     * Build a [SharedAxisWritePlan] for writing [primary] (plus optional [extraWrites] such as
     * MDNORM) against the active calibration [tableDefinitions], [tables], and [binFile].
     */
    fun planSingleWithSiblings(
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        primary: Pair<TableDefinition, Map3d>,
        currentPrimary: Map3d?,
        extraWrites: List<Pair<TableDefinition, Map3d>> = emptyList(),
        refuseResampleClaim: Boolean = false,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        val (primaryDef, primaryMap) = primary
        val impacts = SharedAxisQuery.affectedTables(tableDefinitions, primaryDef, primaryMap, currentPrimary)
        val entries = listEntries(impacts, tables)
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val rawBatch = SharedAxisBatch.build(primary, siblingPairs(impacts, tables), currentPrimary = currentPrimary)
            val baseBatch = if (postProcessSibling == null) rawBatch else {
                rawBatch.mapIndexed { idx, (entryDef, entryMap) ->
                    if (idx == 0 && entryDef == primaryDef) {
                        entryDef to entryMap
                    } else {
                        val orig = findOriginalSiblingMap(tables, entryDef)
                        if (orig != null) entryDef to postProcessSibling(entryDef, orig, entryMap) else entryDef to entryMap
                    }
                }
            }
            val checked = refuseUnreliableKpResample(baseBatch, listOf(primaryDef))
            if (extraWrites.isEmpty()) checked else checked + extraWrites
        }
        val resampled = if (refuseResampleClaim) {
            false
        } else {
            confirmResamplesListedMaps(
                impacts = impacts,
                tables = tables,
                binFile = binFile,
                confirmBatch = buildBatch,
                checkBatch = checkBatch
            )
        }
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch
        )
    }

    /**
     * Build a [SharedAxisWritePlan] for a multi-table write batch (e.g. KFZW DS1 switch maps),
     * collecting shared-axis sharers outside [writes] and appending resampled siblings through
     * [SharedAxisBatch.build].
     */
    fun planBatchWithSiblings(
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        writes: List<Pair<TableDefinition, Map3d>>,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
        /** Maps of [writes] that are calculated beside another of them: listed with the sharers of the axes it moves. */
        listedToo: Set<Pair<String, Int>> = emptySet(),
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        // A title can name several maps: the ones that are written are told apart by their cells.
        val inBatch = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address } - listedToo
        val merged = LinkedHashMap<Int, Pair<String, LinkedHashSet<String>>>()
        for ((def, map) in writes) {
            val current = tables.find { it.first == def }?.second
            for (impact in SharedAxisQuery.affectedTables(tableDefinitions, def, map, current)) {
                val axis = listOfNotNull(def.xAxis, def.yAxis).first { it.address == impact.address }
                val outside = SharedAxisQuery.sharingDefinitions(tableDefinitions, axis, def)
                    .filterNot { (it.tableName to it.zAxis.address) in inBatch }.map { it.tableName }
                if (outside.isEmpty()) continue
                merged.getOrPut(impact.address) { impact.axisLabel to LinkedHashSet() }.second += outside
            }
        }
        val impacts = merged.map { (address, entry) ->
            SharedAxisQuery.SharedAxisImpact(entry.first, address, entry.second.toList())
        }
        val entries = listEntries(impacts, tables, written = inBatch)
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val result = writes.toMutableList()
            if (impacts.isNotEmpty()) {
                val explicitKeys = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
                val stagedSiblings = LinkedHashMap<Pair<String, Int>, Pair<TableDefinition, Map3d>>()
                for (impact in impacts) {
                    val owner = writes.firstOrNull { (def, map) ->
                        val current = findOriginalSiblingMap(tables, def)
                        SharedAxisQuery.affectedTables(tableDefinitions, def, map, current).any { it.address == impact.address }
                    } ?: writes.firstOrNull { (def, _) ->
                        def.xAxis?.address == impact.address || def.yAxis?.address == impact.address
                    } ?: continue
                    val currentOwner = findOriginalSiblingMap(tables, owner.first)
                    val siblings = siblingPairs(listOf(impact), tables)
                        // Another definition of a map in [writes] (the KP's "KFZW2 16" beside the XDF's KFZW2) reads those bytes.
                        .filter { (def, _) -> (def.tableName to def.zAxis.address) !in explicitKeys && writes.none { it.first.zAxis.address == def.zAxis.address } }
                        .map { pair ->
                            val key = pair.first.tableName to pair.first.zAxis.address
                            stagedSiblings[key] ?: pair
                        }
                    SharedAxisBatch.build(owner, siblings, currentPrimary = currentOwner).drop(1).forEach { entry ->
                        val key = entry.first.tableName to entry.first.zAxis.address
                        stagedSiblings[key] = entry
                    }
                }
                for ((_, entry) in stagedSiblings) {
                    val processed = if (postProcessSibling != null) {
                        val orig = findOriginalSiblingMap(tables, entry.first)
                        if (orig != null) entry.first to postProcessSibling(entry.first, orig, entry.second) else entry
                    } else entry
                    result += processed
                }
            }
            refuseUnreliableKpResample(result, writes.map { it.first })
        }
        val resampled = confirmResamplesListedMaps(
            impacts = impacts,
            tables = tables,
            binFile = binFile,
            confirmBatch = buildBatch,
            checkBatch = checkBatch
        )
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch
        )
    }

    fun confirmResamplesListedMaps(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        confirmBatch: () -> List<Pair<TableDefinition, Map3d>>,
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): Boolean {
        val listed = impacts.flatMap { it.affectedTables }.distinct()
        if (listed.isEmpty()) return false
        val batch = runCatching { confirmBatch() }.getOrNull() ?: return false
        val batchMaps = batch.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
        fun written(impact: SharedAxisQuery.SharedAxisImpact, def: TableDefinition): Boolean {
            if ((def.tableName to def.zAxis.address) in batchMaps) return true
            val axis = listOfNotNull(def.xAxis, def.yAxis).firstOrNull { it.address == impact.address } ?: return false
            return batch.any { (w, _) -> SharedAxisQuery.storesSameData(w, def, axis) }
        }
        val siblings = impacts.flatMap { impact -> siblingPairs(listOf(impact), tables).map { impact to it.first } }
        val inBatch = batch.mapTo(HashSet()) { it.first.tableName }
        val everyListedMapWritten =
            listed.all { title -> title in inBatch || siblings.any { (_, def) -> def.tableName == title } } &&
                siblings.all { (impact, def) -> written(impact, def) }
        if (!everyListedMapWritten) return false
        return binFile != null && binFile.isFile && runCatching { checkBatch(binFile, batch) }.isSuccess
    }

    private fun findOriginalSiblingMap(
        tables: List<Pair<TableDefinition, Map3d>>,
        entryDef: TableDefinition
    ): Map3d? =
        tables.firstOrNull { (d, _) -> d == entryDef }?.second
            ?: tables.filter { (d, _) -> d.tableName == entryDef.tableName && d.zAxis.address == entryDef.zAxis.address }
                .takeIf { it.size == 1 }
                ?.single()
                ?.second

    private fun quotedNames(definitions: List<TableDefinition>): String =
        definitions.map { it.tableName }.distinct().joinToString { "'$it'" }
}
