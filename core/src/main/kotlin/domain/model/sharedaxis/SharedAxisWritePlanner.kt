package domain.model.sharedaxis

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.range.RangeQuantity
import domain.model.range.RangeStorageKey
import java.io.File
import kotlin.math.abs

/**
 * Presentation-ready plan for writing a map whose axes may share binary storage with
 * sibling tables. Computed cleanly inside ViewModels using [domain.port.CalibrationRepository]
 * and [domain.port.BinWriteGateway] without touching global parser/writer singletons.
 */
data class SharedAxisWritePlan(
    val impacts: List<SharedAxisQuery.SharedAxisImpact>,
    val listEntries: List<String>,
    val listedMapsResampled: Boolean,
    val buildBatch: () -> List<Pair<TableDefinition, Map3d>>,
    /** The maps on a moved axis that only the families know: from another definition, or found in the file. */
    val familyMaps: List<AxisFamilyMap> = emptyList(),
    /** The slot pairs beside a moved axis's maps that are left alone, see [AxisFamilies]. */
    val gaps: List<AxisGap> = emptyList(),
    /** The maps extended past the old top that hold at the limit of their storage in some cells. */
    val heldAtLimit: () -> List<HeldCells> = { emptyList() },
    /** The tables on a moved axis that the file cannot judge, by definition. */
    val leftAsIs: List<LeftAsIs> = emptyList(),
) {
    /** This plan with [map] in the place of the resampled copy of it, or beside the others when the axes stay and it was [edited]. */
    fun with(map: Pair<TableDefinition, Map3d>, edited: Boolean): SharedAxisWritePlan = copy(buildBatch = {
        val (same, others) = buildBatch().partition { it.first.zAxis.address == map.first.zAxis.address }
        if (same.isEmpty() && !edited) others else others + map
    })
}

/** A map that only follows its axis and, in [cells] cells, holds at the limit of what it stores. */
data class HeldCells(val definition: TableDefinition, val cells: Int)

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
     *
     * With [families], every map of a moved axis's family is written too. A map on an axis that [along] names load
     * follows its own slope past the old top ([PastTop]).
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
        families: AxisFamilies = AxisFamilies.NONE,
        along: (AxisDefinition) -> RangeQuantity? = { null },
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        val (primaryDef, primaryMap) = primary
        val family = withFamilies(tableDefinitions, tables, listOf(primaryDef), families)
        val impacts = SharedAxisQuery.affectedTables(family.definitions, primaryDef, primaryMap, currentPrimary)
        val entries = listEntries(impacts, family.tables, written = setOf(primaryDef.tableName to primaryDef.zAxis.address))
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val rawBatch = SharedAxisBatch.build(
                primary, siblingPairs(impacts, family.tables), currentPrimary = currentPrimary,
                pastTop = { pastTop(it, along, families) },
            )
            val baseBatch = if (postProcessSibling == null) rawBatch else {
                rawBatch.mapIndexed { idx, (entryDef, entryMap) ->
                    if (idx == 0 && entryDef == primaryDef) {
                        entryDef to entryMap
                    } else {
                        val orig = findOriginalSiblingMap(family.tables, entryDef)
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
                tables = family.tables,
                binFile = binFile,
                confirmBatch = buildBatch,
                checkBatch = checkBatch
            )
        }
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch,
            familyMaps = family.onMoved(impacts),
            gaps = family.gapsOnMoved(impacts),
            heldAtLimit = { heldCells(buildBatch(), listOf(primaryDef), family.tables, along, families) },
            leftAsIs = family.leftAsIsOn(movedAxes(primaryDef, primaryMap, currentPrimary)),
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
        families: AxisFamilies = AxisFamilies.NONE,
        along: (AxisDefinition) -> RangeQuantity? = { null },
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        val family = withFamilies(tableDefinitions, tables, writes.map { it.first }, families)
        // A title can name several maps: the ones that are written are told apart by their cells.
        val inBatch = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address } - listedToo
        val merged = LinkedHashMap<Int, Pair<String, LinkedHashSet<String>>>()
        for ((def, map) in writes) {
            val current = family.tables.find { it.first == def }?.second
            for (impact in SharedAxisQuery.affectedTables(family.definitions, def, map, current)) {
                val axis = listOfNotNull(def.xAxis, def.yAxis).first { it.address == impact.address }
                val outside = SharedAxisQuery.sharingDefinitions(family.definitions, axis, def)
                    .filterNot { (it.tableName to it.zAxis.address) in inBatch }.map { it.tableName }
                if (outside.isEmpty()) continue
                merged.getOrPut(impact.address) { impact.axisLabel to LinkedHashSet() }.second += outside
            }
        }
        val impacts = merged.map { (address, entry) ->
            SharedAxisQuery.SharedAxisImpact(entry.first, address, entry.second.toList())
        }
        val entries = listEntries(impacts, family.tables, written = inBatch)
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val result = writes.toMutableList()
            if (impacts.isNotEmpty()) {
                val explicitKeys = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
                val stagedSiblings = LinkedHashMap<Pair<String, Int>, Pair<TableDefinition, Map3d>>()
                for (impact in impacts) {
                    val owner = writes.firstOrNull { (def, map) ->
                        val current = findOriginalSiblingMap(family.tables, def)
                        SharedAxisQuery.affectedTables(family.definitions, def, map, current).any { it.address == impact.address }
                    } ?: writes.firstOrNull { (def, _) ->
                        def.xAxis?.address == impact.address || def.yAxis?.address == impact.address
                    } ?: continue
                    val currentOwner = findOriginalSiblingMap(family.tables, owner.first)
                    val siblings = siblingPairs(listOf(impact), family.tables)
                        // Another definition of a map in [writes] (the KP's "KFZW2 16" beside the XDF's KFZW2) reads those bytes.
                        .filter { (def, _) -> (def.tableName to def.zAxis.address) !in explicitKeys && writes.none { it.first.zAxis.address == def.zAxis.address } }
                        .map { pair ->
                            val key = pair.first.tableName to pair.first.zAxis.address
                            stagedSiblings[key] ?: pair
                        }
                    SharedAxisBatch.build(
                        owner, siblings, currentPrimary = currentOwner, pastTop = { pastTop(it, along, families) },
                    ).drop(1).forEach { entry ->
                        val key = entry.first.tableName to entry.first.zAxis.address
                        stagedSiblings[key] = entry
                    }
                }
                for ((_, entry) in stagedSiblings) {
                    val processed = if (postProcessSibling != null) {
                        val orig = findOriginalSiblingMap(family.tables, entry.first)
                        if (orig != null) entry.first to postProcessSibling(entry.first, orig, entry.second) else entry
                    } else entry
                    result += processed
                }
            }
            refuseUnreliableKpResample(result, writes.map { it.first })
        }
        val resampled = confirmResamplesListedMaps(
            impacts = impacts,
            tables = family.tables,
            binFile = binFile,
            confirmBatch = buildBatch,
            checkBatch = checkBatch
        )
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch,
            familyMaps = family.onMoved(impacts),
            gaps = family.gapsOnMoved(impacts),
            heldAtLimit = { heldCells(buildBatch(), writes.map { it.first }, family.tables, along, families) },
            leftAsIs = family.leftAsIsOn(
                writes.flatMapTo(HashSet()) { (definition, map) ->
                    movedAxes(definition, map, family.tables.find { it.first == definition }?.second)
                },
            ),
        )
    }

    /** The addresses of the axes [requested] moves from [current], as [SharedAxisQuery.affectedTables] judges it. */
    private fun movedAxes(definition: TableDefinition, requested: Map3d, current: Map3d?): Set<Int> {
        fun moved(axis: AxisDefinition?, wanted: Array<Double>, now: Array<Double>?): Int? =
            axis?.address?.takeIf { address ->
                address != 0 && wanted.isNotEmpty() &&
                    (now == null || now.size != wanted.size || now.indices.any { abs(now[it] - wanted[it]) >= 1e-9 })
            }
        return setOfNotNull(
            moved(definition.xAxis, requested.xAxis, current?.xAxis),
            moved(definition.yAxis, requested.yAxis, current?.yAxis),
        )
    }

    /** The maps a plan looks through: the definition's, and those only the [families] of the written axes add. */
    private class WithFamilies(
        val definitions: List<TableDefinition>,
        val tables: List<Pair<TableDefinition, Map3d>>,
        private val families: List<Pair<AxisDefinition, AxisFamily>>,
        private val added: List<AxisFamilyMap>,
    ) {
        fun onMoved(impacts: List<SharedAxisQuery.SharedAxisImpact>): List<AxisFamilyMap> {
            val moved = impacts.mapTo(HashSet()) { it.address }
            return added.filter { it.definition.xAxis?.address in moved || it.definition.yAxis?.address in moved }
        }

        fun gapsOnMoved(impacts: List<SharedAxisQuery.SharedAxisImpact>): List<AxisGap> {
            val moved = impacts.mapTo(HashSet()) { it.address }
            return families.filter { it.first.address in moved }.flatMap { it.second.gaps }.distinct()
        }

        /** By axis and not by impact: a table left as it is counts also where no listed map shares the axis. */
        fun leftAsIsOn(moved: Set<Int>): List<LeftAsIs> =
            families.filter { it.first.address in moved }.flatMap { it.second.leftAsIs }
                .groupBy { it.id }
                .map { (_, same) ->
                    same.first().copy(tables = same.flatMap { it.tables }.distinctBy { CellStorage(it.zAxis) })
                }
    }

    private fun withFamilies(
        definitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        written: List<TableDefinition>,
        families: AxisFamilies,
    ): WithFamilies {
        val found = written.flatMap { listOfNotNull(it.xAxis, it.yAxis) }
            .filter { it.address != 0 && it.indexCount > 1 }
            .distinctBy { RangeStorageKey(it) }
            .map { it to families.on(it) }
        val have = (tables.map { it.first } + written).mapTo(HashSet()) { CellStorage(it.zAxis) }
        val added = found.flatMap { it.second.maps }.filter { have.add(CellStorage(it.definition.zAxis)) }
        return WithFamilies(
            definitions + added.map { it.definition },
            tables + added.map { it.definition to it.map },
            found,
            added,
        )
    }

    private fun pastTop(
        definition: TableDefinition,
        along: (AxisDefinition) -> RangeQuantity?,
        families: AxisFamilies,
    ): PastTop =
        PastTop.of(definition.xAxis?.let(along), definition.yAxis?.let(along), families.isIgnition(definition))

    /** Of the maps in [batch] that only follow the axis, those whose extension leaves what they store. */
    private fun heldCells(
        batch: List<Pair<TableDefinition, Map3d>>,
        written: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        along: (AxisDefinition) -> RangeQuantity?,
        families: AxisFamilies,
    ): List<HeldCells> {
        val own = written.mapTo(HashSet()) { CellStorage(it.zAxis) }
        return batch.mapNotNull { (definition, map) ->
            if (CellStorage(definition.zAxis) in own) return@mapNotNull null
            val rule = pastTop(definition, along, families)
            if (!rule.slopeX && !rule.slopeY) return@mapNotNull null
            val original = findOriginalSiblingMap(tables, definition) ?: return@mapNotNull null
            val extended = SharedAxisBatch.fill(
                original,
                map.xAxis.takeUnless { it.contentEquals(original.xAxis) },
                map.yAxis.takeUnless { it.contentEquals(original.yAxis) },
                rule,
            )
            val cells = SharedAxisBatch.atStorageLimit(definition, extended).second
            if (cells == 0) null else HeldCells(definition, cells)
        }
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
