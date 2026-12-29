package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header
import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeMapKind
import domain.model.range.RangeMapOnAxis
import domain.model.range.RangeQuantity
import domain.model.range.RangeResample
import domain.model.range.RangeRow
import domain.model.range.RangeStorageKey
import domain.model.sharedaxis.PastTop
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteGateway
import domain.port.CalibrationState

data class FuelTrimAxisKey(val quantity: RangeQuantity, val original: List<Double>)

data class FuelTrimAxisRow(
    val key: FuelTrimAxisKey,
    val proposed: List<Double>,
    val values: List<Double>,
    val problem: String?,
)

data class FuelTrimAxes(
    val rows: List<FuelTrimAxisRow>,
    val writes: List<Pair<TableDefinition, Map3d>>,
    val problem: String? = null,
    val heldAtLimit: Map<Int, Int> = emptyMap(),
) {
    companion object {
        fun plan(
            calibration: CalibrationState,
            tables: List<RkwTableWithData>,
            logData: Map<Header, List<Double>>?,
            fileMaxLoad: Double?,
            gateway: BinWriteGateway,
            edits: Map<FuelTrimAxisKey, List<Double>> = emptyMap(),
        ): FuelTrimAxes {
            val bin = calibration.binFile ?: return FuelTrimAxes(emptyList(), emptyList())
            val loggedLoad = logData?.get(Header.ENGINE_LOAD_HEADER)?.maxFinite()
            val logRpm = logData?.get(Header.RPM_COLUMN_HEADER)?.maxFinite()
            val topByQuantity = mapOf(
                RangeQuantity.LOAD to listOfNotNull(loggedLoad, fileMaxLoad).maxFinite(),
                RangeQuantity.RPM to logRpm,
            )
            val storage = axisStorage(tables)
            val axisWrites = linkedMapOf<RangeStorageKey, List<Double>>()
            val rows = storage.groupBy {
                FuelTrimAxisKey(it.quantity, it.breakpoints)
            }.map { (key, group) ->
                val first = group.first()
                val old = key.original
                val top = topByQuantity[key.quantity]
                val proposal = runCatching {
                    if (top == null || top <= old.last()) old else {
                        val readers = group.flatMap { axis -> readersOn(calibration, axis.axis) }
                            .distinctBy { it.definition.zAxis.address to it.along }
                        val newTop = RangeRow.proposedTop(first.axis, top, first.owner.first.tableName, gateway).getOrThrow()
                        RangeRow.propose(
                            old, newTop, first.axis, first.owner.first.tableName,
                            readers.map { RangeMapOnAxis(it.kind, it.definition.zAxis, it.map, it.along) },
                        ).getOrThrow().row
                    }
                }
                val proposed = proposal.getOrDefault(old)
                val typed = edits[key]
                val values = typed ?: proposed
                val validated = runCatching {
                    if (values == old) emptyMap() else group.associate { axis ->
                        RangeStorageKey(axis.axis) to
                            RangeRow.validate(axis.axis, old, values, axis.owner.first.tableName, gateway).getOrThrow()
                    }.filterValues { it != old }
                }
                axisWrites.putAll(validated.getOrDefault(emptyMap()))
                val problem = validated.exceptionOrNull()?.message ?: proposal.exceptionOrNull()?.message?.takeIf { typed == null }
                FuelTrimAxisRow(key, proposed, values, problem)
            }
            if (axisWrites.isEmpty()) return FuelTrimAxes(rows, emptyList())

            val quantities = storage.associate { RangeStorageKey(it.axis) to it.quantity }
            fun along(axis: AxisDefinition): RangeQuantity? = quantities[RangeStorageKey(axis)]
            fun replacement(axis: AxisDefinition?) = axis?.let { axisWrites[RangeStorageKey(it)]?.toTypedArray() }
            val heldAtLimit = mutableMapOf<Int, Int>()
            fun follow(definition: TableDefinition, map: Map3d): Map3d {
                val x = replacement(definition.xAxis)
                val y = replacement(definition.yAxis)
                val mode = PastTop.of(
                    definition.xAxis?.let(::along), definition.yAxis?.let(::along),
                    calibration.axisFamilies.isIgnition(definition),
                )
                val (resampled, heldCells) = SharedAxisBatch.atStorageLimit(
                    definition, RangeResample.onto(definition.zAxis, map, x, y, mode),
                )
                if (heldCells > 0) heldAtLimit[definition.zAxis.address] = heldCells
                return resampled
            }

            val owners = storage.filter { RangeStorageKey(it.axis) in axisWrites }
                .map { it.owner }.distinctBy { it.first.zAxis.address }
            return runCatching {
                val plan = SharedAxisWritePlanner.planBatchWithSiblings(
                    tableDefinitions = calibration.definitionsInBin,
                    tables = calibration.tables,
                    binFile = bin,
                    writes = owners.map { (def, map) -> def to follow(def, map) },
                    postProcessSibling = { def, current, _ -> follow(def, current) },
                    families = calibration.axisFamilies,
                    along = ::along,
                    checkBatch = gateway::checkBatch,
                )
                val batch = plan.buildBatch()
                gateway.checkBatch(bin, batch)
                FuelTrimAxes(rows, batch, heldAtLimit = heldAtLimit)
            }.getOrElse { FuelTrimAxes(rows, emptyList(), it.message ?: "Fuel trim axes cannot be written") }
        }

        private fun axisStorage(tables: List<RkwTableWithData>): List<AxisStorage> =
            RangeQuantity.entries.flatMap { quantity ->
                tables.mapNotNull { table ->
                    val definition = table.tableDefinition
                    val load = quantity == RangeQuantity.LOAD
                    val axis = (if (load) definition.xAxis else definition.yAxis) ?: return@mapNotNull null
                    val values = if (load) table.map.xAxis else table.map.yAxis
                    if (axis.address == 0 || values.size <= 1 || axis.indexCount != values.size) return@mapNotNull null
                    AxisStorage(quantity, axis, values.toList(), definition to table.map)
                }
            }.distinctBy { RangeStorageKey(it.axis) }

        private fun readersOn(calibration: CalibrationState, axis: AxisDefinition): List<AxisReader> {
            val tables = calibration.axisFamilies.on(axis).maps.map { it.definition to it.map } + calibration.tables
            return tables.mapNotNull { (def, map) ->
                val side = when {
                    SharedAxisQuery.sameStorage(def.xAxis, axis) -> RangeAnchorAxis.X
                    SharedAxisQuery.sameStorage(def.yAxis, axis) -> RangeAnchorAxis.Y
                    else -> return@mapNotNull null
                }
                val kind = when {
                    calibration.axisFamilies.isIgnition(def) -> RangeMapKind.IGNITION
                    def.tableDescription.contains("RelMCor", ignoreCase = true) ||
                        RkwTableMetadata.isRkwTable(def.tableName, def.tableDescription) -> RangeMapKind.FUEL_MASS
                    def.tableName.startsWith("KFLBTS", ignoreCase = true) ||
                        def.tableDescription.startsWith("KFLBTS", ignoreCase = true) -> RangeMapKind.LAMBDA_TARGET
                    else -> RangeMapKind.OTHER
                }
                AxisReader(def, map, kind, side)
            }
        }
    }
}

private data class AxisStorage(
    val quantity: RangeQuantity,
    val axis: AxisDefinition,
    val breakpoints: List<Double>,
    val owner: Pair<TableDefinition, Map3d>,
)

private data class AxisReader(
    val definition: TableDefinition,
    val map: Map3d,
    val kind: RangeMapKind,
    val along: RangeAnchorAxis,
)

private fun List<Double>.maxFinite(): Double? = filter { it.isFinite() }.maxOrNull()
