package domain.model.range

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteGateway
import domain.port.CalibrationState

/** The one batch that moves every ticked axis, or why it cannot be written. */
data class RangeWritePlan(
    val batch: List<Pair<TableDefinition, Map3d>> = emptyList(),
    /** Storages that move. */
    val axisCount: Int = 0,
    /** Distinct maps in the batch. */
    val mapCount: Int = 0,
    val refusal: String? = null,
    /** By row id, what the write does at or below the old top. */
    val changes: Map<String, RangeAxisChange> = emptyMap(),
)

object RangeWritePlanner {

    /**
     * [choices] holds, per ticked row id and storage, the new breakpoints. Every map on a moved storage is put in one
     * batch: the owners here, the sharers by [SharedAxisWritePlanner], and every cell of both by [RangeResample],
     * from the map as the file holds it onto all its moved axes at once.
     */
    fun plan(
        axes: List<RangeAxis>,
        choices: Map<String, Map<RangeStorageKey, List<Double>>>,
        calibration: CalibrationState,
        gateway: BinWriteGateway,
    ): RangeWritePlan {
        val moved = LinkedHashMap<RangeStorageKey, List<Double>>()
        val owners = LinkedHashMap<Int, Pair<TableDefinition, Map3d>>()
        val movedByRow = LinkedHashMap<RangeAxis, List<RangeStorage>>()
        for (axis in axes) {
            val rows = choices[axis.id] ?: continue
            for (storage in axis.storages) {
                val row = rows[storage.key] ?: continue
                if (row == storage.breakpoints) continue
                val table = storage.owner.first.tableName
                val other = moved.put(storage.key, row)
                if (other != null && other != row) {
                    return RangeWritePlan(
                        refusal = "Refusing to write '$table': two rows give its axis different breakpoints"
                    )
                }
                owners.putIfAbsent(storage.owner.first.zAxis.address, storage.owner)
                movedByRow[axis] = movedByRow[axis].orEmpty() + storage
            }
        }
        if (moved.isEmpty()) return RangeWritePlan()

        val firstTable = owners.values.first().first.tableName
        val binFile = calibration.binFile
            ?: return RangeWritePlan(refusal = "Refusing to write '$firstTable': no BIN is loaded")

        fun newAxis(axis: AxisDefinition?): Array<Double>? =
            axis?.let { moved[RangeStorageKey(it)] }?.toTypedArray()

        var batch: List<Pair<TableDefinition, Map3d>> = emptyList()
        val refusal = try {
            val writes = owners.values.map { (definition, map) ->
                definition to RangeResample.onto(definition.zAxis, map, newAxis(definition.xAxis), newAxis(definition.yAxis))
            }
            val plan = SharedAxisWritePlanner.planBatchWithSiblings(
                tableDefinitions = calibration.definitionsInBin,
                tables = calibration.tables,
                binFile = binFile,
                writes = writes,
                postProcessSibling = { definition, original, resampled ->
                    RangeResample.onto(
                        definition.zAxis,
                        original,
                        resampled.xAxis.takeUnless { it.contentEquals(original.xAxis) },
                        resampled.yAxis.takeUnless { it.contentEquals(original.yAxis) },
                    )
                },
                checkBatch = gateway::checkBatch,
            )
            batch = plan.buildBatch()
            gateway.checkBatch(binFile, batch)
            if (plan.impacts.isNotEmpty() && !plan.listedMapsResampled) {
                val count = plan.listEntries.size
                "Refusing to write '$firstTable': $count maps on its axis cannot be resampled"
            } else null
        } catch (e: Exception) {
            e.message ?: "Refusing to write '$firstTable': ${e.javaClass.simpleName}"
        }

        val originals = calibration.tables.associate { (definition, map) -> definition to map }
        val changes = movedByRow.entries.associate { (axis, storages) ->
            val kinds = storages.flatMap { it.readers }.associate { it.definition.zAxis.address to it.kind }
            val rewrites = batch.mapNotNull { (definition, map) ->
                val kind = kinds[definition.zAxis.address] ?: return@mapNotNull null
                val original = originals[definition] ?: return@mapNotNull null
                RangeRewrite(definition, kind, original, map)
            }
            axis.id to RangeChange.of(rewrites)
        }

        return RangeWritePlan(
            batch = batch,
            axisCount = moved.size,
            mapCount = batch.distinctBy { it.first.zAxis.address }.size,
            refusal = refusal,
            changes = changes,
        )
    }
}
