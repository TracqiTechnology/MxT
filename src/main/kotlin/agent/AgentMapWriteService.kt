package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.dblList
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.objList
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.reqStr
import agent.AgentJson.str
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.model.range.RangeAxes
import domain.model.sharedaxis.HeldCells
import domain.model.sharedaxis.LeftAsIs
import ecu.registry.EcuModules
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.abs

/**
 * Map inspection and draft-safe shared-axis write planner for [MxTAgentEngine].
 *
 * All binary verification and writes route strictly through [MxTAgentEngine.binWriteGateway] and
 * [SharedAxisWritePlanner] (zero direct `BinWriter.checkBatch` / `BinWriter.writeBatch` calls).
 */
internal object AgentMapWriteService {

    internal data class CellDeltaSummary(val changedCells: Int, val minDelta: Double, val maxDelta: Double)

    fun inspectMap(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        require(engine.mapList.isNotEmpty()) { "No ECU maps loaded. Call mxt_load_ecu or mxt_project(action='open_car') first." }
        val action = args.str("action")?.lowercase(Locale.ROOT) ?: "get"
        return when (action) {
            "list" -> {
                val filter = args.str("filter")?.lowercase(Locale.ROOT)
                val limit = (args.int("limit") ?: 100).coerceIn(1, 2000)
                val matched = engine.mapList.filter { (d, _) ->
                    filter == null || d.tableName.lowercase(Locale.ROOT).contains(filter) ||
                        d.tableDescription.lowercase(Locale.ROOT).contains(filter)
                }
                okObj {
                    put("total_maps", engine.mapList.size)
                    put("matched_count", matched.size)
                    put("returned_count", minOf(matched.size, limit))
                    putJsonArray("maps") {
                        for ((d, m) in matched.take(limit)) {
                            addJsonObject {
                                put("name", d.tableName)
                                put("description", d.tableDescription)
                                put("rows", m.zAxis.size)
                                put("cols", m.zAxis.firstOrNull()?.size ?: 0)
                                put("unit", d.zAxis.unit)
                                put("address_hex", "0x${d.zAxis.address.toString(16)}")
                                put("size_bits", d.zAxis.sizeBits)
                                put("signed", d.zAxis.isSigned)
                            }
                        }
                    }
                }
            }

            "get", "read" -> {
                val name = args.reqStr("map_name")
                val addressHex = args.str("address_hex")
                val (def, map) = engine.findMap(name, addressHex) ?: throw IllegalArgumentException("Map not found: $name")
                val includeValues = args.bool("include_values", default = true)
                val maxRows = args.int("max_rows") ?: 64
                val sharedNames = listOfNotNull(def.xAxis, def.yAxis)
                    .flatMap { ax -> SharedAxisQuery.sharingTables(engine.definitionsInBin, ax, def.tableName) }
                    .distinct()
                okObj {
                    put("name", def.tableName)
                    put("description", def.tableDescription)
                    put("unit", def.zAxis.unit)
                    put("address_hex", "0x${def.zAxis.address.toString(16)}")
                    put("size_bits", def.zAxis.sizeBits)
                    put("signed", def.zAxis.isSigned)
                    put("equation", def.zAxis.equation)
                    put("rows", map.zAxis.size)
                    put("cols", map.zAxis.firstOrNull()?.size ?: 0)
                    put("x_unit", def.xAxis?.unit ?: "")
                    put("y_unit", def.yAxis?.unit ?: "")
                    put("x_axis", doubleArrayJson(map.xAxis, null))
                    put("y_axis", doubleArrayJson(map.yAxis, null))
                    if (includeValues) {
                        put("z_values", matrixJson(map.zAxis, null, maxRows = maxRows))
                        if (map.zAxis.size > maxRows) {
                            put("truncated_rows", map.zAxis.size - maxRows)
                        }
                    }
                    putJsonArray("shared_axis_tables") {
                        sharedNames.forEach { add(it) }
                    }
                }
            }

            "cell" -> {
                val name = args.reqStr("map_name")
                val addressHex = args.str("address_hex")
                val x = args.reqDbl("x")
                val y = args.dbl("y") ?: 0.0
                val (def, map) = engine.findMap(name, addressHex) ?: throw IllegalArgumentException("Map not found: $name")
                val col = nearestIdx(map.xAxis, x)
                val row = nearestIdx(map.yAxis, y)
                val v = map.zAxis.getOrNull(row)?.getOrNull(col)
                    ?: throw IllegalArgumentException("Cell ($row, $col) out of bounds for ${def.tableName}")
                okObj {
                    put("map", def.tableName)
                    put("row", row)
                    put("col", col)
                    put("x_breakpoint", num(map.xAxis.getOrNull(col), null))
                    put("y_breakpoint", num(map.yAxis.getOrNull(row), null))
                    put("value", num(v, null))
                    put("unit", def.zAxis.unit)
                }
            }

            "lookup" -> {
                val name = args.reqStr("map_name")
                val addressHex = args.str("address_hex")
                val x = args.reqDbl("x")
                val y = args.dbl("y") ?: 0.0
                val (def, map) = engine.findMap(name, addressHex) ?: throw IllegalArgumentException("Map not found: $name")
                val v = map.lookup(x, y)
                okObj {
                    put("map", def.tableName)
                    put("x", num(x, 4))
                    put("y", num(y, 4))
                    put("interpolated_value", num(v, 5))
                    put("unit", def.zAxis.unit)
                }
            }

            "axis" -> {
                val name = args.reqStr("map_name")
                val addressHex = args.str("address_hex")
                val (def, map) = engine.findMap(name, addressHex) ?: throw IllegalArgumentException("Map not found: $name")
                okObj {
                    put("map", def.tableName)
                    put("x_unit", def.xAxis?.unit ?: "")
                    put("x_address_hex", def.xAxis?.let { "0x${it.address.toString(16)}" })
                    put("x_size_bits", def.xAxis?.sizeBits)
                    put("x_axis", doubleArrayJson(map.xAxis, null))
                    put("y_unit", def.yAxis?.unit ?: "")
                    put("y_address_hex", def.yAxis?.let { "0x${it.address.toString(16)}" })
                    put("y_size_bits", def.yAxis?.sizeBits)
                    put("y_axis", doubleArrayJson(map.yAxis, null))
                }
            }

            else -> errorObj("Unknown inspect_map action '$action'. Use: list, get, cell, lookup, axis")
        }
    }

    fun writeMap(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        require(engine.mapList.isNotEmpty()) { "No ECU maps loaded." }
        val mapName = args.reqStr("map_name")
        val addressHex = args.str("address_hex")
        val dryRun = args.bool("dry_run", default = false)
        val allowSharedAxis = args.bool("confirm_shared_axes", default = true)

        val (def, currentMap) = engine.findMap(mapName, addressHex)
            ?: throw IllegalArgumentException("Map not found: $mapName")
        val updated = Map3d(currentMap)

        args.dblList("x_axis").takeIf { it.isNotEmpty() }?.let { newX ->
            require(newX.size == updated.xAxis.size) {
                "x_axis length (${newX.size}) must match ${def.tableName}'s xAxis length (${updated.xAxis.size})"
            }
            updated.xAxis = newX.toTypedArray()
        }
        args.dblList("y_axis").takeIf { it.isNotEmpty() }?.let { newY ->
            require(newY.size == updated.yAxis.size) {
                "y_axis length (${newY.size}) must match ${def.tableName}'s yAxis length (${updated.yAxis.size})"
            }
            updated.yAxis = newY.toTypedArray()
        }

        args.dbl("scalar_value")?.let { sVal ->
            if (updated.zAxis.isNotEmpty() && updated.zAxis[0].isNotEmpty()) {
                updated.zAxis[0][0] = sVal
            }
        }
        args.dbl("scale_factor")?.let { factor ->
            for (r in updated.zAxis.indices) {
                for (c in updated.zAxis[r].indices) {
                    updated.zAxis[r][c] = updated.zAxis[r][c] * factor
                }
            }
        }
        args.dbl("add_offset")?.let { delta ->
            for (r in updated.zAxis.indices) {
                for (c in updated.zAxis[r].indices) {
                    updated.zAxis[r][c] = updated.zAxis[r][c] + delta
                }
            }
        }
        args.objList("edits").forEach { edit ->
            val r = edit.int("row") ?: edit.dbl("y")?.let { nearestIdx(updated.yAxis, it) }
                ?: throw IllegalArgumentException("Each edit needs 'row' or 'y'")
            val c = edit.int("col") ?: edit.dbl("x")?.let { nearestIdx(updated.xAxis, it) }
                ?: throw IllegalArgumentException("Each edit needs 'col' or 'x'")
            val v = edit.reqDbl("value")
            require(r in updated.zAxis.indices && c in updated.zAxis[r].indices) {
                "Edit ($r, $c) out of bounds for ${def.tableName} (${updated.zAxis.size}x${updated.zAxis.firstOrNull()?.size ?: 0})"
            }
            updated.zAxis[r][c] = v
        }
        args["z_values"]?.takeIf { it is JsonArray }?.jsonArray?.let { rowsArr ->
            require(rowsArr.size == updated.zAxis.size) {
                "z_values row count (${rowsArr.size}) must match ${def.tableName} (${updated.zAxis.size})"
            }
            for (r in rowsArr.indices) {
                val colsArr = rowsArr[r].jsonArray
                require(colsArr.size == updated.zAxis[r].size) {
                    "z_values row $r col count (${colsArr.size}) must match ${def.tableName} (${updated.zAxis[r].size})"
                }
                for (c in colsArr.indices) {
                    updated.zAxis[r][c] = colsArr[c].jsonPrimitive.double
                }
            }
        }

        return commitOrPreviewBatch(
            engine = engine,
            primary = def to updated,
            currentPrimary = currentMap,
            dryRun = dryRun,
            confirmSharedAxes = allowSharedAxis,
        )
    }

    fun commitOrPreviewBatch(
        engine: MxTAgentEngine,
        primary: Pair<TableDefinition, Map3d>,
        currentPrimary: Map3d?,
        dryRun: Boolean,
        confirmSharedAxes: Boolean = true,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
        complete: (List<Pair<TableDefinition, Map3d>>) -> List<Pair<TableDefinition, Map3d>> = { it },
    ): JsonObject {
        val (def, newMap) = primary
        val draftBin = engine.writableDraftBin()
        if (!dryRun && draftBin == null) {
            return errorObj(
                "Refusing to write '${def.tableName}': no open draft BIN. " +
                    "Call mxt_project(action='create_draft') first so flashed/base revisions are never modified.",
                code = "draft_required",
            )
        }
        val targetFile = draftBin ?: engine.activeBinFile
            ?: return errorObj("No BIN file loaded", code = "no_bin")

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = engine.definitionsInBin,
            tables = engine.mapList,
            binFile = targetFile,
            primary = primary,
            currentPrimary = currentPrimary,
            postProcessSibling = postProcessSibling,
            families = engine.axisFamilies,
            along = axisQuantities(engine),
            checkBatch = engine.binWriteGateway::checkBatch,
        )
        val siblingNames = plan.listEntries
        if (siblingNames.isNotEmpty() && !confirmSharedAxes) {
            return errorObj(
                "Shared axis write affects siblings: ${siblingNames.joinToString()}. " +
                    "Re-run with confirm_shared_axes=true to resample and write them atomically.",
                code = "shared_axis_confirmation_required",
            )
        }

        val batch = complete(plan.buildBatch())
        val held = plan.heldAtLimit()

        // Always validate encode + round-trip via gateway BEFORE touching disk.
        val beforeBytes = targetFile.readBytes()
        engine.binWriteGateway.checkBatch(targetFile, batch)

        val cellDelta = summarizeMapDelta(currentPrimary, newMap)

        if (dryRun) {
            return okObj {
                put("dry_run", true)
                put("written", false)
                put("target_bin", targetFile.absolutePath)
                put("primary_map", def.tableName)
                put("batch_maps", JsonArray(batch.map { JsonPrimitive(it.first.tableName) }))
                put("shared_axis_siblings", JsonArray(siblingNames.map { JsonPrimitive(it) }))
                put("changed_cells", cellDelta.changedCells)
                put("min_delta", num(cellDelta.minDelta, 4))
                put("max_delta", num(cellDelta.maxDelta, 4))
                put("round_trip_valid", true)
                putHeldAtLimit(held)
                putLeftAsIs(plan.leftAsIs)
            }
        }

        engine.binWriteGateway.writeBatchToFile(targetFile, batch)
        val csStatus = engine.binWriteGateway.lastChecksumStatus.value
        val afterBytes = targetFile.readBytes()
        var bytesChanged = 0
        for (i in beforeBytes.indices) if (beforeBytes[i] != afterBytes[i]) bytesChanged++
        AgentProjectService.reparseActiveBin(engine)

        return okObj {
            put("dry_run", false)
            put("written", true)
            put("target_bin", targetFile.absolutePath)
            put("primary_map", def.tableName)
            put("batch_maps", JsonArray(batch.map { JsonPrimitive(it.first.tableName) }))
            put("shared_axis_siblings", JsonArray(siblingNames.map { JsonPrimitive(it) }))
            put("changed_cells", cellDelta.changedCells)
            put("bytes_changed", bytesChanged)
            put("min_delta", num(cellDelta.minDelta, 4))
            put("max_delta", num(cellDelta.maxDelta, 4))
            put("round_trip_valid", true)
            put("checksum", checksumStatusJson(csStatus))
            putHeldAtLimit(held)
            putLeftAsIs(plan.leftAsIs)
        }
    }

    fun commitMultiTableBatch(
        engine: MxTAgentEngine,
        writes: List<Pair<TableDefinition, Map3d>>,
        dryRun: Boolean,
        postProcessSibling: ((TableDefinition, Map3d, Map3d) -> Map3d)? = null,
    ): JsonObject {
        val draftBin = engine.writableDraftBin()
        if (!dryRun && draftBin == null) {
            return errorObj(
                "Refusing to write ${writes.size} table(s): no open draft BIN. Call mxt_project(action='create_draft') first.",
                code = "draft_required",
            )
        }
        val targetFile = draftBin ?: engine.activeBinFile ?: return errorObj("No BIN file loaded", code = "no_bin")
        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = engine.definitionsInBin,
            tables = engine.mapList,
            binFile = targetFile,
            writes = writes,
            postProcessSibling = postProcessSibling,
            families = engine.axisFamilies,
            along = axisQuantities(engine),
            checkBatch = engine.binWriteGateway::checkBatch,
        )
        val fullBatch = plan.buildBatch()
        val held = plan.heldAtLimit()
        val beforeBytes = targetFile.readBytes()
        engine.binWriteGateway.checkBatch(targetFile, fullBatch)
        if (dryRun) {
            return okObj {
                put("dry_run", true)
                put("written", false)
                put("tables_checked", fullBatch.size)
                put("shared_axis_siblings", JsonArray(plan.listEntries.map { JsonPrimitive(it) }))
                put("round_trip_valid", true)
                putHeldAtLimit(held)
            }
        }
        engine.binWriteGateway.writeBatchToFile(targetFile, fullBatch)
        val csStatus = engine.binWriteGateway.lastChecksumStatus.value
        val afterBytes = targetFile.readBytes()
        var bytesChanged = 0
        for (i in beforeBytes.indices) if (beforeBytes[i] != afterBytes[i]) bytesChanged++
        AgentProjectService.reparseActiveBin(engine)
        return okObj {
            put("dry_run", false)
            put("written", true)
            put("tables_written", fullBatch.size)
            put("shared_axis_siblings", JsonArray(plan.listEntries.map { JsonPrimitive(it) }))
            put("bytes_changed", bytesChanged)
            put("target_bin", targetFile.absolutePath)
            put("round_trip_valid", true)
            put("checksum", checksumStatusJson(csStatus))
            putHeldAtLimit(held)
        }
    }

    private fun axisQuantities(engine: MxTAgentEngine) = RangeAxes.quantities(
        EcuModules.forPlatform(engine.platform).workflow.range, engine.definitionsInBin, engine.mapList,
    )

    /** The maps that hold at the limit of what they store past an axis' old top, when there are any. */
    private fun JsonObjectBuilder.putHeldAtLimit(held: List<HeldCells>) {
        if (held.isEmpty()) return
        put("held_at_limit", JsonArray(held.map { JsonPrimitive("${it.definition.tableName}: ${it.cells} cells") }))
    }

    private fun JsonObjectBuilder.putLeftAsIs(leftAsIs: List<LeftAsIs>) {
        if (leftAsIs.isNotEmpty()) put("tables_left_as_they_are", JsonArray(leftAsIs.map { JsonPrimitive(it.line) }))
    }

    fun checksumStatusJson(status: BinWriter.ChecksumWriteStatus?): JsonObject = buildJsonObject {
        when (status) {
            is BinWriter.ChecksumWriteStatus.Updated -> {
                put("status", "UPDATED")
                put("all_valid", true)
                put("total_blocks", status.totalBlocks)
                put("fixed_blocks", status.fixedBlocks)
                put("bytes_modified", status.bytesModified)
            }
            is BinWriter.ChecksumWriteStatus.SkippedUnsupported -> {
                put("status", "SKIPPED_UNSUPPORTED")
                put("all_valid", false)
                put("reason", status.reason)
            }
            BinWriter.ChecksumWriteStatus.NotApplicable, null -> {
                put("status", "NOT_APPLICABLE")
            }
        }
    }

    fun summarizeMapDelta(before: Map3d?, after: Map3d): CellDeltaSummary {
        if (before == null) return CellDeltaSummary(after.zAxis.sumOf { it.size }, 0.0, 0.0)
        var changed = 0
        var minD = Double.POSITIVE_INFINITY
        var maxD = Double.NEGATIVE_INFINITY
        for (r in after.zAxis.indices) {
            if (r >= before.zAxis.size) break
            for (c in after.zAxis[r].indices) {
                if (c >= before.zAxis[r].size) break
                val d = after.zAxis[r][c] - before.zAxis[r][c]
                if (d.isFinite() && abs(d) > 1e-6) {
                    changed++
                    if (d < minD) minD = d
                    if (d > maxD) maxD = d
                }
            }
        }
        return CellDeltaSummary(
            changedCells = changed,
            minDelta = if (minD.isFinite()) minD else 0.0,
            maxDelta = if (maxD.isFinite()) maxD else 0.0,
        )
    }

    fun nearestIdx(axis: Array<Double>, target: Double): Int {
        if (axis.isEmpty()) return 0
        var best = 0
        var bestD = abs(axis[0] - target)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - target)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }
}
