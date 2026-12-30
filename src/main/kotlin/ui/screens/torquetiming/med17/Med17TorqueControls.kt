package ui.screens.torquetiming.med17

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.torque.Med17TorqueAxes
import domain.model.med17.torque.Med17TorqueAxisPlan
import domain.model.med17.torque.Med17TorqueFollowers
import domain.model.med17.torque.Med17TorquePlanner
import domain.model.range.RangeQuantity
import domain.model.range.RangeRow
import domain.model.range.RangeStorage
import domain.model.range.RangeSpec
import domain.model.range.RangeStorageKey
import domain.port.BinWriteGateway
import domain.port.CalibrationState

enum class Med17TorqueTick { IGNITION, LAMBDA, MONITOR }

data class Med17TorqueControls(
    val ignition: Boolean,
    val lambda: Boolean,
    val monitor: Boolean?,
    val axes: Med17TorqueAxisPlan,
    val followers: Med17TorqueFollowers? = null,
    private val typedRows: Map<RangeStorageKey, List<Double>> = emptyMap(),
) {
    fun ignitionRow(definition: TableDefinition?, quantity: RangeQuantity): List<Double>? {
        val storage = ignitionStorage(definition, quantity) ?: return null
        return typedRows[storage.key] ?: axes.replacements[storage.key] ?: storage.breakpoints
    }

    /** The ignition axis [definition] reads for [quantity], where it is one that can be typed. */
    fun ignitionStorage(definition: TableDefinition?, quantity: RangeQuantity): RangeStorage? {
        val axis = if (quantity == RangeQuantity.LOAD) definition?.xAxis else definition?.yAxis
        val storages = if (quantity == RangeQuantity.LOAD) axes.rows.ignitionLoad else axes.rows.ignitionRpm
        return storages.firstOrNull { it.key.matches(axis) }
    }

    val notices: List<String> get() = buildList {
        addAll(axes.notices)
        val missing = followers?.missing.orEmpty()
        if (missing.isNotEmpty()) add("Missing ${missing.joinToString(", ")}")
        when (val held = followers?.monitorOffsetHeldCells ?: 0) {
            0 -> Unit
            1 -> add("1 cell held at its storage limit")
            else -> add("$held cells held at their storage limits")
        }
    }
}

/** Why [row] can't be stored as the breakpoints of this axis, or null. */
internal fun RangeStorage.refusalOf(row: List<Double>, gateway: BinWriteGateway): String? =
    if (row == breakpoints) null
    else RangeRow.validate(axis, breakpoints, row, owner.first.tableName, gateway).exceptionOrNull()?.message

/** Page-local requests, keyed to the BIN and the read definitions. */
internal class Med17TorqueEdits {
    private var loaded: CalibrationState? = null
    private var ignition: Boolean? = null
    private var lambda = false
    private var monitor: Boolean? = null
    private val typed = mutableMapOf<RangeStorageKey, List<Double>>()
    private var cached: Pair<List<Any?>, Med17TorqueControls>? = null

    fun reset() {
        ignition = null
        lambda = false
        monitor = null
        typed.clear()
        cached = null
    }

    fun toggle(tick: Med17TorqueTick, selected: Boolean) {
        when (tick) {
            Med17TorqueTick.IGNITION -> {
                ignition = selected
                if (!selected) typed.clear()
            }
            Med17TorqueTick.LAMBDA -> lambda = selected
            Med17TorqueTick.MONITOR -> monitor = selected
        }
        cached = null
    }

    fun type(key: RangeStorageKey, values: List<Double>) {
        typed[key] = values
        cached = null
    }

    fun controls(
        cal: CalibrationState,
        spec: RangeSpec?,
        fileMax: Double?,
        targetMax: Double?,
        mdnormChanged: Boolean,
        fileMdnorm: Double?,
        gateway: BinWriteGateway,
        selectedIgnition: List<Pair<TableDefinition, Map3d>> = emptyList(),
    ): Med17TorqueControls {
        val previous = loaded
        if (cal !== previous) {
            if (previous != null && (cal.binFile != previous.binFile || cal.xdfSource != previous.xdfSource ||
                    cal.mapSelectionVersion != previous.mapSelectionVersion || cal.axisFamilies !== previous.axisFamilies)
            ) reset()
            loaded = cal
            cached = null
        }
        val key = listOf(fileMax, targetMax, mdnormChanged, fileMdnorm, selectedIgnition.map { it.first })
        cached?.takeIf { it.first == key }?.let { return it.second }

        val rows = Med17TorqueAxes.rows(spec, cal, selectedIgnition)
        val monitorTick = when {
            mdnormChanged -> monitor ?: true
            fileMdnorm != null && (Med17TorquePlanner.monitorNormalization(cal.tables, gateway) ?: fileMdnorm) < fileMdnorm ->
                monitor ?: false
            else -> null
        }
        val ignitionKeys = (rows.ignitionLoad + rows.ignitionRpm).mapTo(HashSet()) { it.key }
        val typedRows = typed.filterKeys { it in ignitionKeys }
        // Typing ticks the ignition axes too, but a tick that only typing set moves nothing but the typed rows.
        val stretch = ignition ?: rows.ignitionDefault(fileMax, targetMax)
        val ignitionTick = stretch || typedRows.isNotEmpty()
        val axes = Med17TorqueAxes.plan(
            rows, cal, targetMax, ignitionTick, lambda, typedRows, gateway, stretchIgnition = stretch,
        )
        return Med17TorqueControls(ignitionTick, lambda, monitorTick, axes, typedRows = typedRows).also { cached = key to it }
    }
}
