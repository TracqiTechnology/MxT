package domain.model.med17.torque

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxes
import domain.model.range.RangeMapOnAxis
import domain.model.range.RangeQuantity
import domain.model.range.RangeRow
import domain.model.range.RangeSpec
import domain.model.range.RangeStorage
import domain.model.range.RangeStorageKey
import domain.model.sharedaxis.PastTop
import domain.port.BinWriteGateway
import domain.port.CalibrationState

data class Med17TorqueAxisRows(
    val ignitionLoad: List<RangeStorage>,
    val ignitionRpm: List<RangeStorage>,
    val lambdaLoad: List<RangeStorage>,
) {
    val ignitionCount: Int get() = mapCount(ignitionLoad + ignitionRpm)
    val lambdaCount: Int get() = mapCount(lambdaLoad)

    fun ignitionDefault(fileMax: Double?, target: Double?): Boolean =
        fileMax != null && target != null && fileMax != target &&
            ignitionLoad.isNotEmpty() && ignitionLoad.all { it.top + 1e-9 >= fileMax }

    private fun mapCount(storages: List<RangeStorage>): Int =
        storages.flatMap { it.readers }.distinctBy { it.definition.zAxis.address }.size
}

data class Med17TorqueAxisPlan(
    val rows: Med17TorqueAxisRows,
    val replacements: Map<RangeStorageKey, List<Double>>,
    val anchors: List<Pair<TableDefinition, Map3d>>,
    val quantities: Map<RangeStorageKey, RangeQuantity>,
    val notices: List<String>,
    val refusal: String? = null,
) {
    fun along(axis: AxisDefinition): RangeQuantity? = quantities[RangeStorageKey(axis)]

    /** Whether [definition] reads an axis this plan moves. */
    fun moves(definition: TableDefinition): Boolean =
        listOfNotNull(definition.xAxis, definition.yAxis).any { RangeStorageKey(it) in replacements }

    fun onMovedAxes(
        definition: TableDefinition,
        source: Map3d,
        ignition: Boolean,
    ): Map3d {
        val x = definition.xAxis?.let { replacements[RangeStorageKey(it)] }
        val y = definition.yAxis?.let { replacements[RangeStorageKey(it)] }
        if (x == null && y == null) return source

        // A pasted map stays on its own axes as a sampling source. A cleared ignition row targets the file's row.
        fun restoredRow(axis: AxisDefinition?, storages: List<RangeStorage>, sourceRow: Array<Double>): List<Double>? =
            if (ignition) storages.firstOrNull { it.key.matches(axis) }?.breakpoints
                ?.takeUnless { it == sourceRow.asList() }
            else null

        val targetX = x ?: restoredRow(definition.xAxis, rows.ignitionLoad, source.xAxis)
        val targetY = y ?: restoredRow(definition.yAxis, rows.ignitionRpm, source.yAxis)
        val method = PastTop.of(definition.xAxis?.let(::along), definition.yAxis?.let(::along), ignition)
        return SharedAxisBatch.atStorageLimit(
            definition, SharedAxisBatch.fill(source, targetX?.toTypedArray(), targetY?.toTypedArray(), method),
        ).first
    }
}

object Med17TorqueAxes {
    private const val IGNITION_LOAD = "ignition-load"
    private const val IGNITION_RPM = "ignition-rpm"
    private const val LAMBDA_LOAD = "lambda-target-load"

    fun rows(
        spec: RangeSpec?,
        calibration: CalibrationState,
        selectedIgnition: List<Pair<TableDefinition, Map3d>> = emptyList(),
    ): Med17TorqueAxisRows {
        if (spec == null) return Med17TorqueAxisRows(emptyList(), emptyList(), emptyList())
        val ignition = spec.axes.firstOrNull { it.id == IGNITION_LOAD }?.let { row ->
            row.copy(anchors = { tables -> row.anchors(tables) + selectedIgnition })
        }
        val rpmAxis = ignition?.copy(
            id = IGNITION_RPM, quantity = RangeQuantity.RPM, anchorAxis = RangeAnchorAxis.Y, unit = "rpm",
        )
        val relevant = spec.copy(
            axes = listOfNotNull(ignition, rpmAxis) + spec.axes.filter { it.id == LAMBDA_LOAD },
        )
        val rows = RangeAxes.find(relevant, calibration.definitionsInBin, calibration.tables, calibration.axisFamilies)
        fun storages(id: String) = rows.firstOrNull { it.id == id }?.storages.orEmpty()
        return Med17TorqueAxisRows(storages(IGNITION_LOAD), storages(IGNITION_RPM), storages(LAMBDA_LOAD))
    }

    /** [stretchIgnition]: an ignition load axis below [target] takes it as its top, unless [typed] holds that axis. */
    fun plan(
        rows: Med17TorqueAxisRows,
        calibration: CalibrationState,
        target: Double?,
        includeIgnition: Boolean,
        includeLambda: Boolean,
        typed: Map<RangeStorageKey, List<Double>>,
        gateway: BinWriteGateway,
        stretchIgnition: Boolean = true,
    ): Med17TorqueAxisPlan {
        val load = (if (includeIgnition) rows.ignitionLoad else emptyList()) +
            (if (includeLambda) rows.lambdaLoad else emptyList())
        val rpm = if (includeIgnition) rows.ignitionRpm else emptyList()
        val quantities = load.associate { it.key to RangeQuantity.LOAD } + rpm.associate { it.key to RangeQuantity.RPM }
        val moved = linkedMapOf<RangeStorageKey, List<Double>>()
        return runCatching {
            for (storage in (load + rpm).distinctBy { it.key }) {
                val (definition, _) = storage.owner
                val edited = typed[storage.key]
                val old = storage.breakpoints
                val proposed = when {
                    edited != null -> if (edited == old) old else
                        RangeRow.validate(storage.axis, old, edited, definition.tableName, gateway).getOrThrow()
                    storage in load && target != null && target > storage.top + 1e-9 &&
                        (stretchIgnition || storage in rows.lambdaLoad) -> {
                        val top = RangeRow.proposedTop(storage.axis, target, definition.tableName, gateway).getOrThrow()
                        val ranked = storage.readers.map { RangeMapOnAxis(it.kind, it.definition.zAxis, it.map, it.along) }
                        RangeRow.propose(old, top, storage.axis, definition.tableName, ranked).getOrThrow().row
                    }
                    else -> old
                }
                if (proposed != old) moved[storage.key] = proposed
            }
            val families = (load + rpm).map { calibration.axisFamilies.on(it.axis) }
            val notices = buildList {
                families.flatMap { it.leftAsIs }.distinct().forEach { add(it.line) }
                families.flatMap { it.leftOut }.distinct().forEach { add("${it.name}: ${it.reason}") }
                val gaps = families.flatMap { it.gaps }.distinctBy { it.address }
                if (gaps.isNotEmpty()) add("${gaps.size} unverified ignition slot pairs left as they are")
            }
            val plan = Med17TorqueAxisPlan(rows, moved, emptyList(), quantities, notices)
            val anchors = (load + rpm).filter { it.key in moved }.map { it.owner }.distinctBy { it.first.zAxis.address }
                .map { (definition, map) ->
                    definition to plan.onMovedAxes(definition, map, calibration.axisFamilies.isIgnition(definition))
                }
            plan.copy(anchors = anchors)
        }.getOrElse { Med17TorqueAxisPlan(rows, emptyMap(), emptyList(), quantities, emptyList(), it.message) }
    }
}
