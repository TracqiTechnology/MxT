package domain.model.med17.torque

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.math.storedAtOrAbove
import domain.math.storedAtOrBelow
import domain.model.range.RangeCodec
import domain.model.range.RangeRow
import domain.port.BinWriteGateway
import kotlin.math.abs

data class TorqueChange(val before: Double, val after: Double)

data class Med17TorqueFollowers(
    val normalization: List<Pair<TableDefinition, Map3d>>,
    val pedals: List<Pair<TableDefinition, Map3d>>,
    val limits: List<Pair<TableDefinition, Map3d>>,
    val monitor: List<Pair<TableDefinition, Map3d>>,
    val fullPedal: TorqueChange?,
    val limitChanges: List<Pair<TableDefinition, TorqueChange>>,
    val monitorMaximum: TorqueChange?,
    val missing: List<String>,
    val monitorOffsetHeldCells: Int,
) {
    val writes: List<Pair<TableDefinition, Map3d>>
        get() = normalization + pedals + limits + monitor
}

/** The MED17 Max Load write's followers. The page and agent use the same values and storage checks. */
object Med17TorquePlanner {
    private const val DRIVER_PEDAL_REFERENCE = "AccPed_trqEng1_MAP"
    private const val EXTENDED_MONITOR_PEDAL = "MoX_trqEngAPP_MAP"
    private const val EXTENDED_MONITOR_MAXIMUM = "MoX_trqEngAPPMax_C"
    private const val MONITOR_OFFSET = "MoX_trqOfs_MAP"
    private const val MONITOR_MAXIMUM = "MoF_trqEngAPPMax_C"
    const val OPTIMUM_TORQUE = "KFMIW_UM"

    private val monitorSymbols = listOf(EXTENDED_MONITOR_PEDAL, MONITOR_OFFSET, EXTENDED_MONITOR_MAXIMUM, MONITOR_MAXIMUM)

    private fun monitorTable(tables: List<Pair<TableDefinition, Map3d>>, label: String): Pair<TableDefinition, Map3d>? =
        when (label) {
            EXTENDED_MONITOR_PEDAL, MONITOR_OFFSET -> Med17TorqueMaps.findGrid(tables, label)
            else -> Med17TorqueMaps.find(tables, label)
        }

    fun monitorTables(tables: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        (Med17TorqueMaps.monitorPedals(tables) + monitorSymbols.mapNotNull { monitorTable(tables, it) })
            .distinctBy { it.first.zAxis.address }

    fun storableMaxLoad(
        definition: TableDefinition,
        normalized: Map3d,
        storedRpmOnX: Boolean,
        requested: Double?,
        gateway: BinWriteGateway,
    ): Double {
        val loadAxis = if (normalized.xAxis.isEmpty()) definition.zAxis
            else if (storedRpmOnX) definition.yAxis else definition.xAxis
        val minimum = normalized.xAxis.firstOrNull() ?: 0.0
        require(requested != null && requested.isFinite() && requested > minimum) {
            "Refusing to write '${definition.tableName}': Max Load must exceed $minimum %"
        }
        val stored = checked(definition, requireNotNull(loadAxis), requested, gateway)
        require(stored > minimum) { "Refusing to write '${definition.tableName}': stored Max Load must exceed $minimum %" }
        return stored
    }

    fun normalizationTarget(
        copies: List<Pair<TableDefinition, Map3d>>,
        fileMaxLoad: Double,
        targetMaxLoad: Double,
        gateway: BinWriteGateway,
    ): Double? {
        val (primary, map) = Med17TorqueMaps.primaryNormalization(copies) ?: return null
        val fileNm = map.zAxis.single().single()
        if (targetMaxLoad == fileMaxLoad) return fileNm
        require(fileMaxLoad.isFinite() && fileMaxLoad > 0 && targetMaxLoad.isFinite() && targetMaxLoad > 0) {
            "Refusing to write '${primary.tableName}': Max Load must be a finite positive percentage"
        }
        // FR:1846884 and FR:1852555–1852575: Nm and torque percentage follow the normalization torque.
        val proposed = fileNm * (targetMaxLoad / fileMaxLoad)
        val common = copies.maxBy { abs(RangeCodec.of(it.first.zAxis).step) }.first
        val stored = checked(common, common.zAxis, proposed, gateway)
        for ((definition, _) in copies) {
            RangeRow.storable(definition.zAxis, proposed, definition.tableName, gateway).getOrThrow()
            require(abs(checked(definition, definition.zAxis, stored, gateway) - stored) < 1e-6) {
                "Refusing to write '${definition.tableName}': normalization scalars cannot store the same torque"
            }
        }
        require(stored > 0) { "Refusing to write '${primary.tableName}': MDNORM must be positive" }
        return stored
    }

    /** Lifting the torque limits exposes the request cells that the inverse otherwise preserves above reachable torque. */
    fun limitGeneratedInverse(
        definition: TableDefinition,
        file: Map3d,
        generated: Map3d,
        torque: Map3d,
        maxLoad: Double,
        gateway: BinWriteGateway,
    ): Map3d {
        if (torque.xAxis.isEmpty() || torque.yAxis.isEmpty()) return generated
        val storageMax = gateway.encodableRange(definition.zAxis)?.endInclusive ?: maxLoad
        val ceiling = storedAtOrBelow(definition.zAxis, minOf(maxLoad, storageMax)) {
            gateway.storedValue(definition.zAxis, it)
        }
        return Map3d(generated).apply {
            for ((r, rpm) in yAxis.withIndex()) {
                val peak = if (rpm in torque.yAxis.first()..torque.yAxis.last()) {
                    torque.xAxis.maxOf { load -> torque.lookup(load, rpm) }
                } else Double.NEGATIVE_INFINITY
                var runningMaximum = 0.0
                for (c in 1 until zAxis[r].size) {
                    val value = if (xAxis[c] > peak) maxOf(runningMaximum, file.zAxis[r][c]) else zAxis[r][c]
                    zAxis[r][c] = minOf(value, ceiling)
                    runningMaximum = maxOf(runningMaximum, zAxis[r][c])
                }
            }
        }
    }

    /** The monitor's current normalization, inferred from the full-pedal requests at its own engine speeds. */
    fun monitorNormalization(tables: List<Pair<TableDefinition, Map3d>>, gateway: BinWriteGateway): Double? {
        val (definition, normalization) = Med17TorqueMaps.primaryNormalization(Med17TorqueMaps.normalization(tables)) ?: return null
        val current = normalization.zAxis.single().single()
        val driver = Med17TorqueMaps.findGrid(tables, DRIVER_PEDAL_REFERENCE)?.second ?: return current
        val monitor = Med17TorqueMaps.findGrid(tables, EXTENDED_MONITOR_PEDAL)?.second ?: return current
        val driverTop = driver.xAxis.lastOrNull() ?: return current
        val monitorTop = monitor.xAxis.lastOrNull() ?: return current
        // FR:2026575, FR:1572345: the driver and the extended monitor's requests are functions of pedal and RPM.
        val samples = monitor.yAxis.mapNotNull { rpm ->
            val driverNm = driver.lookup(driverTop, rpm)
            val monitorNm = monitor.lookup(monitorTop, rpm)
            (driverNm to monitorNm).takeIf { driverNm.isFinite() && monitorNm.isFinite() && driverNm > 0 && monitorNm > 0 }
        }
        if (samples.isEmpty()) return current
        // Fit one normalization against all RPM points, then compare the two adjacent storable values.
        val inferred = current * samples.sumOf { (driverNm, monitorNm) -> driverNm * monitorNm } /
            samples.sumOf { (driverNm, _) -> driverNm * driverNm }
        val step = abs(RangeCodec.of(definition.zAxis).step)
        val nearest = gateway.storedValue(definition.zAxis, minOf(current, inferred))
        return listOf(nearest, nearest - step, nearest + step, current)
            .filter { it > 0.0 && it <= current }
            .minBy { nm -> samples.sumOf { (driverNm, monitorNm) ->
                val residual = driverNm * (nm / current) - monitorNm
                residual * residual
            } }
    }

    fun followers(
        tables: List<Pair<TableDefinition, Map3d>>,
        normalizedKfmiop: Map3d?,
        targetMaxLoad: Double?,
        maxLoadChanged: Boolean,
        targetMdnorm: Double?,
        topKfmirl: Double?,
        includeMonitor: Boolean,
        optimumTorque: Pair<TableDefinition, Map3d>?,
        gateway: BinWriteGateway,
    ): Med17TorqueFollowers {
        val copies = Med17TorqueMaps.normalization(tables)
        val fileMd = Med17TorqueMaps.primaryNormalization(copies)?.second?.zAxis?.single()?.single()
        val mdChanged = fileMd != null && targetMdnorm != null && fileMd != targetMdnorm
        val normalization = if (mdChanged) copies.mapNotNull { (definition, map) ->
            replaceCells(definition, map, gateway) { targetMdnorm!! }
        } else emptyList()

        val pedalTables = Med17TorqueMaps.driverPedals(tables)
        val pedals = if (mdChanged) pedalTables.mapNotNull { (definition, map) ->
            replaceCells(definition, map, gateway) { it * (targetMdnorm!! / fileMd!!) }
        } else emptyList()
        val fullPedal = fullPedal(pedalTables)?.let { before ->
            val changed = pedals.associateBy { it.first }
            val after = fullPedal(pedalTables.map { changed[it.first] ?: it }) ?: before
            TorqueChange(before, after)
        }

        val limitChanges = mutableListOf<Pair<TableDefinition, TorqueChange>>()
        val limits = if (maxLoadChanged && topKfmirl != null) Med17TorqueMaps.torqueLimits(tables).mapNotNull { (definition, map) ->
            val oldTop = maximum(map) ?: return@mapNotNull null
            if (map.zAxis.all { row -> row.all { it >= topKfmirl - 1e-9 } }) return@mapNotNull null
            val highEnough = storedAtOrAbove(definition.zAxis, topKfmirl) { gateway.storedValue(definition.zAxis, it) }
            replaceCells(definition, map, gateway) { value -> if (value < topKfmirl - 1e-9) highEnough else value }
                ?.also { limitChanges += definition to TorqueChange(oldTop, maximum(it.second)!!) }
        } else emptyList()

        // FR:1534237 and FR:1572345: both monitors take their pedal-map maximum from the same request.
        val extendedMaximum = Med17TorqueMaps.find(tables, EXTENDED_MONITOR_MAXIMUM)
        val maximum = extendedMaximum ?: Med17TorqueMaps.find(tables, MONITOR_MAXIMUM)
        val missing = mutableListOf<String>()
        if (maxLoadChanged && fileMd == null) missing += "MDNORM"
        if (mdChanged) {
            if (copies.size < 3) {
                for (label in listOf("MoF_trqNorm_C", "MoX_trqNorm_C")) {
                    if (Med17TorqueMaps.find(copies, label) == null) missing += label
                }
            }
            if (pedalTables.isEmpty()) missing += DRIVER_PEDAL_REFERENCE
        }
        var monitorOffsetHeldCells = 0
        val monitorWrites = if (includeMonitor) {
            val factor = monitorNormalization(tables, gateway)?.let { (targetMdnorm ?: fileMd ?: it) / it } ?: 1.0
            buildList {
                if (Med17TorqueMaps.monitorPedals(tables).isEmpty()) missing += "MoF_trqEngAPP_1_MAP"
                missing += monitorSymbols.filter { monitorTable(tables, it) == null }
                for ((definition, map) in monitorTables(tables)) {
                    // FR:1570290–1570350, 1570833–1570847: this absolute Nm allowance follows the
                    // normalization, including the same reduction curve. Its cells may hold at their storage limit.
                    val offsetMax = gateway.encodableRange(definition.zAxis)?.endInclusive
                        .takeIf { Med17TorqueMaps.hasSymbol(definition, MONITOR_OFFSET) }
                    var held = 0
                    replaceCells(definition, map, gateway) { cell ->
                        val scaled = cell * factor
                        if (offsetMax != null && scaled > offsetMax) {
                            held++
                            offsetMax
                        } else scaled
                    }?.let {
                        monitorOffsetHeldCells += held
                        add(it)
                    }
                }
                if (optimumTorque == null) missing += OPTIMUM_TORQUE
                if (optimumTorque != null && targetMaxLoad != null && normalizedKfmiop != null) {
                    optimum(optimumTorque, targetMaxLoad, normalizedKfmiop, gateway)?.let(::add)
                }
            }
        } else emptyList()
        val monitorMaximum = maximum?.let { (definition, map) ->
            val before = maximum(map) ?: return@let null
            val after = monitorWrites.firstOrNull { it.first == definition }?.second?.let(::maximum) ?: before
            TorqueChange(before, after)
        }
        return Med17TorqueFollowers(
            normalization, pedals, limits, monitorWrites, fullPedal, limitChanges, monitorMaximum, missing, monitorOffsetHeldCells,
        )
    }

    private fun optimum(
        original: Pair<TableDefinition, Map3d>,
        targetLoad: Double,
        kfmiop: Map3d,
        gateway: BinWriteGateway,
    ): Pair<TableDefinition, Map3d>? {
        val (definition, source) = original
        val loadAxis = definition.yAxis ?: return null
        val oldTop = source.yAxis.lastOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val loads = source.yAxis.map { checked(definition, loadAxis, it * (targetLoad / oldTop), gateway) }
        require(RangeRow.rises(loads)) { "Refusing to write '${definition.tableName}': the load breakpoints do not rise" }
        val maxZ = gateway.encodableRange(definition.zAxis)?.endInclusive
        val values = loads.map { load ->
            source.xAxis.map { rpm ->
                val torque = kfmiop.lookup(load, rpm)
                // This percentage grid's maximum is one count short of 100%.
                val candidate = if (maxZ != null && torque > maxZ && torque <= 100.0 + 1e-9 &&
                    100.0 - maxZ in 0.0..(abs(RangeCodec.of(definition.zAxis).step) + 1e-6)
                ) maxZ else torque
                checked(definition, definition.zAxis, candidate, gateway)
            }.toTypedArray()
        }.toTypedArray()
        val candidate = Map3d(source.xAxis, loads.toTypedArray(), values)
        return (definition to candidate).takeUnless { candidate == source }
    }

    private fun replaceCells(
        definition: TableDefinition,
        map: Map3d,
        gateway: BinWriteGateway,
        change: (Double) -> Double,
    ): Pair<TableDefinition, Map3d>? {
        val output = with(map) {
            Map3d(xAxis, yAxis, zAxis.map { row ->
                row.map { cell ->
                    val desired = change(cell)
                    if (desired == cell) cell else checked(definition, definition.zAxis, desired, gateway)
                }.toTypedArray()
            }.toTypedArray())
        }
        return (definition to output).takeUnless { output == map }
    }

    private fun checked(definition: TableDefinition, axis: AxisDefinition, value: Double, gateway: BinWriteGateway): Double {
        require(value.isFinite()) { "Refusing to write '${definition.tableName}': a value is not finite" }
        RangeRow.storable(axis, value, definition.tableName, gateway).getOrThrow()
        return gateway.storedValue(axis, value)
    }

    fun fileMaximum(map: Map3d): Double? =
        map.xAxis.lastOrNull() ?: map.zAxis.singleOrNull()?.singleOrNull()

    private fun maximum(map: Map3d): Double? = map.zAxis.mapNotNull { it.maxOrNull() }.maxOrNull()

    private fun fullPedal(tables: List<Pair<TableDefinition, Map3d>>): Double? =
        tables.maxOfOrNull { (_, map) -> map.zAxis.mapNotNull { it.lastOrNull() }.maxOrNull() ?: 0.0 }
}
