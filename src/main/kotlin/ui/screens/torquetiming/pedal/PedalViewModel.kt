package ui.screens.torquetiming.pedal

import data.parser.me7log.PedalSensorLogReader
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.math.storedAtOrAbove
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.LoadConversion
import domain.model.boostrequest.LoadRequestFile
import domain.model.boostrequest.RequestConditions
import domain.model.boostrequest.valueOrNull
import domain.model.CalibrationDefaults
import domain.model.med17.torque.Med17TorqueMaps
import domain.model.pedal.Me7PedalRules
import domain.model.pedal.Med17PedalMonitor
import domain.model.pedal.PedalBoostNeed
import domain.model.pedal.PedalGrid
import domain.model.pedal.PedalSensorScaling
import domain.model.pedal.PedalShape
import domain.model.pedal.PedalTables
import domain.model.pedal.Table
import domain.model.pedal.shapePedalMap
import domain.port.AppProjectRepository
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.session.CarSession
import java.io.Closeable
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull

/** A cell of a table as it is shown: its row and column. */
typealias Cell = Pair<Int, Int>

/** One driver pedal map as the tab shows it. */
data class PedalMapState(
    val definition: TableDefinition,
    /** The definition's title, with the map's symbol where another map has the same title. */
    val label: String,
    /** What the write would leave in the file. */
    val shown: Map3d,
    val typed: Set<Cell> = emptySet(),
    /** The first cell of each engine speed that asks for boost. */
    val line: Set<Cell> = emptySet(),
    val changed: Set<Cell> = emptySet(),
    val applies: Boolean = true,
    /** The knobs moved it. */
    val calculated: Boolean = false,
)

/** A monitor map as it would be written. */
data class PedalMonitorState(val definition: TableDefinition, val shown: Map3d, val changed: Set<Cell>)

/** Boost from at one engine speed, % pedal. */
data class BoostFromState(val rpm: Double, val value: Double, val typed: Boolean)

data class PedalWriteQuestion(val target: WriteTarget, val what: String, val batch: List<Table>)

data class PedalUiState(
    val present: Boolean = false,
    /** Every driver pedal map in Nm (MED17), else the one KFPED in percent. */
    val manyMaps: Boolean = false,
    val maps: List<PedalMapState> = emptyList(),
    val monitors: List<PedalMonitorState> = emptyList(),
    val boostFrom: List<BoostFromState> = emptyList(),
    val response: String = "0",
    /** Full pedal, % of MDNORM; null where there is none. */
    val fullPedal: String? = null,
    /** ME7: the line by engine speed, and the file's once it has moved. */
    val lineNow: List<Pair<Double, Double>> = emptyList(),
    val lineFile: List<Pair<Double, Double>> = emptyList(),
    val tickOffered: Boolean = false,
    val tickOn: Boolean = false,
    val notices: List<String> = emptyList(),
    val title: String = "",
    val what: String = "",
    val canWrite: Boolean = false,
    val refusal: String? = null,
    val question: PedalWriteQuestion? = null,
    val outcome: BinWriteOutcome? = null,
    val edited: Boolean = false,
)

/**
 * The Pedal tab of Torque & Timing: the driver pedal maps typed over and reshaped with knobs, written as one batch with
 * the torque monitor behind its tick. Car-scoped: what was typed lives as long as the car is open.
 */
class PedalViewModel(
    private val session: CarSession,
    private val projects: AppProjectRepository,
    private val logs: CarLogLibraryRepository,
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val lock = Any()
    private val writer = session.binWriter

    private val typed = mutableMapOf<Int, MutableMap<Pair<Int, Int>, Double>>()
    private val boostFrom = mutableMapOf<Double, Double>()
    private var response = 0.0
    private var responseText: String? = null
    private var fullPedal: Double? = null
    private var fullPedalText: String? = null
    private val leftOut = mutableSetOf<Int>()
    private var tick: Boolean? = null
    private var outcome: BinWriteOutcome? = null
    private var question: PedalWriteQuestion? = null

    private var loaded: Any? = null
    private var scaling: PedalSensorScaling? = null
    private var scalingJob: Job? = null
    private var scalingOf: Any? = null
    private var referenceCache: Pair<Any, List<Table>?>? = null
    private var batch: List<Table> = emptyList()
    private var knobLines = emptyMap<Double, KnobLine>()

    /** The line Boost from stands on at one engine speed, on the pedal axis it can be moved along. */
    private class KnobLine(val pedal: DoubleArray, val position: Double)

    private val _uiState = MutableStateFlow(PedalUiState())
    val uiState: StateFlow<PedalUiState> = _uiState.asStateFlow()

    init {
        listOf(
            session.calibration.state,
            session.workspace.state,
            session.settings.plsolSettings,
            session.settings.hack5120,
            logs.changes,
        ).forEach { flow ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { rebuild() } }
        }
    }

    // ── What the tuner does ──────────────────────────────────────────────

    /** [edited] is the table of the map at [address] as it stands after typing or pasting over it. */
    fun editMap(address: Int, edited: Map3d) = change {
        val state = _uiState.value.maps.firstOrNull { it.definition.zAxis.address == address } ?: return@change
        val grid = PedalGrid(state.shown)
        val cells = typed.getOrPut(address) { mutableMapOf() }
        for (row in edited.zAxis.indices) for (column in edited.zAxis[row].indices) {
            val value = edited.zAxis[row][column]
            if (value != state.shown.zAxis.getOrNull(row)?.getOrNull(column)) cells[grid.cellOf(row, column)] = value
        }
    }

    /** Takes back what was typed over the map at [address]. The knobs stay. */
    fun resetMap(address: Int) = change { typed.remove(address) }

    /**
     * A number the line at that speed cannot be moved to is not taken, and neither is an emptied field: the speed
     * stands at the file's line again.
     */
    fun setBoostFrom(rpm: Double, text: String) = change {
        val value = text.parseDecimalOrNull()
        val line = knobLines[rpm]
        if (value != null && line != null && PedalShape.canMove(line.pedal, line.position, value)) boostFrom[rpm] = value
        else boostFrom.remove(rpm)
    }

    fun setResponse(text: String) = change {
        responseText = text
        val value = text.parseDecimalOrNull() ?: 0.0
        if (abs(value) <= CalibrationDefaults.PEDAL_RESPONSE_RANGE) response = value else responseText = null
    }

    fun setFullPedal(text: String) = change {
        fullPedalText = text
        fullPedal = text.parseDecimalOrNull()?.takeIf { it > 0.0 }
    }

    fun setApplies(address: Int, applies: Boolean) = change {
        if (applies) leftOut.remove(address) else leftOut.add(address)
    }

    fun setTick(on: Boolean) = change { tick = on }

    /** Takes back what was typed and puts the knobs at rest. */
    fun reset() = change { forgetEdits() }

    fun requestWrite(target: WriteTarget) = synchronized(lock) {
        val state = _uiState.value
        if (!state.canWrite || batch.isEmpty()) return@synchronized
        outcome = null
        question = PedalWriteQuestion(target, state.what, batch)
        rebuildLocked()
    }

    fun dismissWrite() = synchronized(lock) {
        question = null
        rebuildLocked()
    }

    /**
     * The write runs without this view model's lock. It makes the repositories emit under theirs, and an emission
     * of theirs on another thread waits for this lock.
     */
    fun confirmWrite(): BinWriteOutcome? {
        val asked = synchronized(lock) { question.also { question = null } } ?: return null
        val result = try {
            writer.writeBatchToDraft(asked.batch, asked = asked.target)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        synchronized(lock) {
            if (result is BinWriteOutcome.Success) forgetEdits()
            outcome = result
            rebuildLocked()
        }
        return result
    }

    fun clearSuccessOutcome() = synchronized(lock) {
        if (outcome is BinWriteOutcome.Success) {
            outcome = null
            rebuildLocked()
        }
    }

    override fun close() = scope.cancel()

    private fun change(edit: () -> Unit) = synchronized(lock) {
        edit()
        outcome = null
        question = null
        rebuildLocked()
    }

    private fun forgetEdits() {
        typed.clear()
        boostFrom.clear()
        response = 0.0
        responseText = null
        fullPedal = null
        fullPedalText = null
        leftOut.clear()
        tick = null
    }

    private val edited: Boolean
        get() = typed.values.any { it.isNotEmpty() } || boostFrom.isNotEmpty() || response != 0.0 || fullPedal != null

    // ── Working it out ───────────────────────────────────────────────────

    private fun rebuild() = synchronized(lock) { rebuildLocked() }

    private fun rebuildLocked() {
        val calibration = session.calibration.state.value
        val tables = if (session.ecuModule.workflow.capabilities.hasPedalMaps) PedalTables.find(calibration.tables) else null
        if (tables == null) {
            batch = emptyList()
            knobLines = emptyMap()
            _uiState.value = PedalUiState()
            return
        }
        // Another file, or other bytes in these maps: what was typed was typed over something else.
        val now: Any = listOf(calibration.binFile, tables.referenced)
        if (loaded != null && loaded != now) {
            forgetEdits()
            question = null
        }
        loaded = now
        val state = when (tables) {
            is PedalTables.Me7 -> me7(tables, calibration)
            is PedalTables.Med17 -> med17(tables, calibration)
        }
        _uiState.value = state.copy(
            present = true,
            response = responseText ?: whole(response),
            question = question,
            outcome = outcome,
            edited = edited,
            refusal = if (calibration.binFile == null) "Load a BIN file to write." else state.refusal,
        )
    }

    /**
     * The same tables as the car's lowest-numbered revision holds them, the BIN it arrived with. Null where that cannot
     * be read or lays them out another way.
     */
    private fun reference(tables: PedalTables): List<Table>? {
        val workspace = session.workspace.state.value
        val carId = workspace.openCarId ?: return null
        val first = workspace.revisions.minByOrNull { it.number } ?: return null
        if (!first.hasOpenDefinition) return null
        val file = session.calibration.findRevisionBin(carId, first.number) ?: return null
        val definitions = tables.referenced.map { it.first }
        val key: Any = listOf(file, file.lastModified(), file.length(), definitions)
        referenceCache?.takeIf { it.first == key }?.let { return it.second }
        val read = session.calibration.readTablesFromBin(file, definitions).getOrNull()
        val found = read?.let { held ->
            tables.referenced.map { (definition, current) ->
                val old = held.firstOrNull { it.first == definition }?.second
                old?.takeIf {
                    it.xAxis.contentEquals(current.xAxis) && it.yAxis.contentEquals(current.yAxis) &&
                        it.zAxis.size == current.zAxis.size
                }?.let { definition to it }
            }
        }?.takeIf { list -> list.all { it != null } }?.filterNotNull()
        referenceCache = key to found
        return found
    }

    private fun me7(tables: PedalTables.Me7, calibration: CalibrationState): PedalUiState {
        val (definition, file) = tables.kfped
        val address = definition.zAxis.address
        val grid = PedalGrid(file)
        val need = me7Need(calibration)
        val shaped = shapePedalMap(file, need, { rpm, _ -> boostFrom[rpm] }, response)
        val output = withTyped(definition, shaped)
        val stored = PedalGrid(stored(definition, output))
        val reference = reference(tables)
        fun referenced(table: Table) = reference?.firstOrNull { it.first == table.first }?.second

        knobLines = grid.rpm.indices.mapNotNull { r ->
            val rpm = grid.rpm[r]
            if (rpm < CalibrationDefaults.PEDAL_KNOBS_FROM_RPM) return@mapNotNull null
            PedalShape.crossing(grid.pedal, grid.curve(r), need(rpm))?.let { rpm to KnobLine(grid.pedal, it) }
        }.toMap()
        val knobs = knobLines.map { (rpm, line) -> BoostFromState(rpm, boostFrom[rpm] ?: line.position, rpm in boostFrom) }
        val typedSpeeds = typed[address].orEmpty().keys.mapTo(HashSet()) { it.first }
        val lineNow = grid.rpm.indices.mapNotNull { r ->
            val rpm = grid.rpm[r]
            // A typed Boost from is where the warped curve crosses; between the rows the grid only comes close to it.
            val position = boostFrom[rpm]?.takeIf { r !in typedSpeeds }
                ?: PedalShape.crossing(stored.pedal, stored.curve(r), need(rpm))
            position?.let { rpm to it }
        }
        val lineFile = grid.rpm.indices.mapNotNull { r ->
            PedalShape.crossing(grid.pedal, grid.curve(r), need(grid.rpm[r]))?.let { grid.rpm[r] to it }
        }
        val pedal = mapState(definition, file, output, shaped, need, applies = true)

        val notices = mutableListOf<String>()
        val referencePedal = referenced(tables.kfped)?.let(::PedalGrid)
        if (referencePedal != null) {
            for ((name, table) in tables.below) {
                val count = Me7PedalRules.notBelow(stored, referencePedal, PedalGrid(table.second))
                if (count > 0) notices += "$name above KFPED at ${points(count)}"
            }
            tables.filter?.let { filter ->
                val count = Me7PedalRules.filterCaps(stored, referencePedal, filter.second, tables.offset?.second)
                if (count > 0) notices += "KFMIZUFIL caps at ${points(count)}"
            }
        }

        var monitor: PedalMonitorState? = null
        var offered = false
        var on = false
        val monitorTable = tables.monitor
        if (monitorTable != null) {
            readScaling()
            // The raise is measured from the car's first revision; where that cannot be read, from the file.
            val from = referencePedal ?: grid
            val raisedPedal = grid.rpm.indices.any { r ->
                grid.pedal.indices.any { p -> stored.value(r, p) > from.value(r, p) + 1e-6 }
            }
            val sensor = scaling
            if (sensor == null) {
                if (raisedPedal) notices += "Pedal sensor voltage not in the logs"
            } else {
                val (monitorDefinition, monitorFile) = monitorTable
                val axis = monitorDefinition.zAxis
                val raise = Me7PedalRules.raise(
                    monitor = monitorFile,
                    monitorReference = referenced(monitorTable) ?: monitorFile,
                    kfped = stored,
                    reference = from,
                    scaling = sensor,
                    ceiling = writer.encodableRange(axis)?.endInclusive ?: Double.MAX_VALUE,
                    step = abs(writer.decodeRaw(axis, 1) - writer.decodeRaw(axis, 0)),
                    roundUp = { value -> storedAtOrAbove(axis, value) { writer.storedValue(axis, it) } },
                )
                offered = raise.points > 0
                on = offered && tick == true
                if (on) {
                    monitor = PedalMonitorState(monitorDefinition, raise.written, changedCells(monitorDefinition, monitorFile, raise.written))
                } else if (offered && referencePedal != null) {
                    notices += "Torque monitor not raised at ${points(raise.points)}"
                }
            }
        }

        batch = listOfNotNull(
            (definition to output).takeIf { pedal.changed.isNotEmpty() },
            monitor?.let { it.definition to it.shown },
        )
        val labels = listOfNotNull("KFPED".takeIf { pedal.changed.isNotEmpty() }, "KFMPED_UM".takeIf { monitor != null })
        return PedalUiState(
            maps = listOf(pedal),
            monitors = listOfNotNull(monitor),
            boostFrom = knobs,
            lineNow = lineNow,
            lineFile = if (lineFile.sameLine(lineNow)) emptyList() else lineFile,
            tickOffered = offered,
            tickOn = on,
            notices = notices,
            title = labels.joinToString(" · ").ifEmpty { "KFPED" },
            what = if (labels.size > 1) "${labels.size} maps" else labels.firstOrNull() ?: "KFPED",
            canWrite = batch.isNotEmpty(),
        )
    }

    /** What KFPED has to ask for at each engine speed before boost comes in; nothing where a map for it is missing. */
    private fun me7Need(calibration: CalibrationState): (Double) -> Double? {
        val selected = session.calibration.selectedMapAssignments()
        val kfmiop = PedalTables.torqueMap(calibration.tables, selected, CalibrationMapSlot.KFMIOP, "KFMIOP") ?: return { null }
        val kfmirl = PedalTables.torqueMap(calibration.tables, selected, CalibrationMapSlot.KFMIRL, "KFMIRL") ?: return { null }
        val request = LoadRequestFile.resolve(
            session.context.family, calibration.tables, selected, session.settings.hack5120.value,
        )
        val curve = request.ldrxn.valueOrNull() ?: return { null }
        val conditions = conditions()
        val conversion = LoadConversion(request, conditions)
        val load = Map3d(curve.rpm.toTypedArray(), arrayOf(0.0), arrayOf(curve.values.toTypedArray()))
        return PedalBoostNeed.me7(kfmiop, kfmirl, { load.lookup(it, 0.0) }, { conversion.loadAt(conditions.baroMbar, it) })
    }

    private fun conditions(): RequestConditions = session.settings.plsolSettings.value.let {
        RequestConditions(it.barometricPressure, it.intakeAirTemperature, it.kfurl, useTableKfurl = true)
    }

    private fun med17(tables: PedalTables.Med17, calibration: CalibrationState): PedalUiState {
        val mdnorm = Med17TorqueMaps.primaryNormalization(Med17TorqueMaps.normalization(calibration.tables))
            ?.second?.zAxis?.firstOrNull()?.firstOrNull()
        val need = med17Need(calibration, mdnorm)
        val grids = tables.driver.map { PedalGrid(it.second) }
        val applied = tables.driver.indices.filter { tables.driver[it].first.zAxis.address !in leftOut }

        // The knobs stand on the first map's engine speeds; Boost from opens on the earliest line of any applied map.
        fun earliest(rpm: Double): KnobLine? = applied.mapNotNull { i ->
            val grid = grids[i]
            val curve = DoubleArray(grid.pedal.size) { grid.at(grid.pedal[it], rpm) }
            PedalShape.crossing(grid.pedal, curve, need(rpm))?.let { KnobLine(grid.pedal, it) }
        }.minByOrNull { it.position }
        val speeds = grids.first().rpm.filter { it >= CalibrationDefaults.PEDAL_KNOBS_FROM_RPM }
        knobLines = speeds.mapNotNull { rpm -> earliest(rpm)?.let { rpm to it } }.toMap()
        val lines = knobLines.map { (rpm, line) -> rpm to line.position }
        val factors = lines.map { (rpm, line) -> boostFrom[rpm]?.takeIf { line > 0.0 }?.div(line) ?: 1.0 }
        val factor: (Double) -> Double =
            if (lines.isEmpty()) { _ -> 1.0 } else {
                val curve = Map3d(
                    lines.map { it.first }.toTypedArray(), arrayOf(0.0), arrayOf(factors.toTypedArray()),
                )
                ({ rpm: Double -> curve.lookup(rpm, 0.0) })
            }
        val top = fullPedal?.let { share -> mdnorm?.let { share / 100.0 * it } }

        val shaped = tables.driver.mapIndexed { i, (_, file) ->
            if (i !in applied) file
            else shapePedalMap(file, need, { rpm, line -> if (boostFrom.isEmpty()) null else line * factor(rpm) }, response, top)
        }
        val outputs = tables.driver.mapIndexed { i, (definition, _) -> withTyped(definition, shaped[i]) }
        val titles = tables.driver.groupingBy { it.first.tableName }.eachCount()
        val maps = tables.driver.mapIndexed { i, (definition, file) ->
            val state = mapState(definition, file, outputs[i], shaped[i], need, applies = i in applied)
            if (titles.getValue(definition.tableName) == 1) state
            else state.copy(label = "${definition.tableName} · ${symbol(DRIVER_SYMBOL, definition)}")
        }

        val reference = reference(tables)
        fun referenced(table: Table) = reference?.first { it.first == table.first }?.second
        fun propose(ticked: Boolean) = Med17PedalMonitor.propose(
            tables.monitor,
            now = tables.driver.mapIndexed { i, (definition, _) -> stored(definition, outputs[i]) },
            file = tables.driver.map { it.second },
            reference = reference?.let { tables.driver.map { table -> referenced(table)!! } },
            ticked = ticked,
            stored = { definition, value -> writer.storedValue(definition.zAxis, value) },
        )
        var proposal = propose(ticked = false)
        val offered = proposal.points > 0
        val on = offered && (tick ?: proposal.fromThisSession)
        if (on) proposal = propose(ticked = true)

        val monitors = if (!on) emptyList() else proposal.writes.map { (definition, map) ->
            val file = (tables.monitor.pedals + tables.monitor.maxima).first { it.first == definition }.second
            PedalMonitorState(definition, map, changedCells(definition, file, map))
        }
        // Boost from moves every map's line by one ratio, which can put a line past the end of its pedal: that one stays.
        val stayed = if (boostFrom.isEmpty()) 0 else applied.sumOf { i ->
            val grid = grids[i]
            grid.rpm.indices.count { r ->
                val rpm = grid.rpm[r]
                if (rpm < CalibrationDefaults.PEDAL_KNOBS_FROM_RPM) return@count false
                val line = PedalShape.crossing(grid.pedal, grid.curve(r), need(rpm)) ?: return@count false
                val ratio = factor(rpm)
                abs(ratio - 1.0) > 1e-9 && !PedalShape.canMove(grid.pedal, line, line * ratio)
            }
        }
        val notices = buildList {
            if (stayed > 0) add("Boost from not moved at ${points(stayed)}")
            if (reference != null) {
                if (!on && offered) add("Torque monitor not raised at ${points(proposal.points)}")
                if (proposal.sportCapped > 0) add("Sport mode caps at ${points(proposal.sportCapped)}")
            }
            proposal.maximaBehind.forEach { add("$it stays behind") }
        }

        val written = tables.driver.indices.filter { maps[it].changed.isNotEmpty() }
        batch = written.map { tables.driver[it].first to outputs[it] } + monitors.map { it.definition to it.shown }
        val labels = listOfNotNull("Pedal maps × ${written.size}".takeIf { written.isNotEmpty() }) +
            monitors.map { symbol(MONITOR_SYMBOL, it.definition) }

        val highest = mdnorm?.takeIf { it > 0.0 }?.let { norm ->
            grids.maxOf { grid -> grid.rpm.indices.maxOf { grid.value(it, grid.pedal.lastIndex) } } / norm * 100.0
        }
        return PedalUiState(
            manyMaps = true,
            maps = maps,
            monitors = monitors,
            boostFrom = lines.map { (rpm, line) -> BoostFromState(rpm, boostFrom[rpm] ?: line, rpm in boostFrom) },
            fullPedal = fullPedalText ?: highest?.let(::oneDecimal),
            tickOffered = offered,
            tickOn = on,
            notices = notices,
            title = labels.joinToString(" · ").ifEmpty { "Pedal maps" },
            what = if (batch.size > 1) "${batch.size} maps" else labels.firstOrNull() ?: "Pedal maps",
            canWrite = batch.isNotEmpty(),
        )
    }

    private fun med17Need(calibration: CalibrationState, mdnorm: Double?): (Double) -> Double? {
        val kfmirl = PedalTables.torqueMap(
            calibration.tables, session.calibration.selectedMapAssignments(), CalibrationMapSlot.KFMIRL, "KFMIRL",
        ) ?: return { null }
        if (mdnorm == null) return { null }
        val ambient = CalibrationDefaults.PEDAL_MED17_AMBIENT_LOAD_PCT
        val baro = session.settings.plsolSettings.value.barometricPressure
        // Boost can be asked for where the boost request's limit is above ambient pressure on some map switch.
        val limits = Ds1LimitFile.resolve(calibration.tables).boost.values
        val allowed: (Double) -> Boolean = if (limits.isEmpty()) { _ -> true } else { rpm ->
            limits.any { table ->
                val ratios = Map3d(
                    table.rpm.toTypedArray(), table.ambientMbar.toTypedArray(),
                    Array(table.ambientMbar.size) { a -> Array(table.rpm.size) { r -> table.ratios[r][a] } },
                )
                ratios.lookup(rpm, baro) > 1.0
            }
        }
        return PedalBoostNeed.med17(kfmirl, mdnorm, ambient, allowed)
    }

    private fun readScaling() {
        val car = projects.openCar.value
        val key: Any = listOf(car?.id, logs.changes.value)
        if (key == scalingOf) return
        scalingOf = key
        scalingJob?.cancel()
        if (car == null) {
            scaling = null
            return
        }
        scalingJob = scope.launch {
            val fitted = withContext(session.dispatchers.io) {
                PedalSensorScaling.fit(logs.listCar(car).values.flatten().map { PedalSensorLogReader.read(it.file) })
            }
            synchronized(lock) {
                if (scaling != fitted) {
                    scaling = fitted
                    rebuildLocked()
                }
            }
        }
    }

    private fun withTyped(definition: TableDefinition, shaped: Map3d): Map3d {
        val cells = typed[definition.zAxis.address].orEmpty()
        if (cells.isEmpty()) return shaped
        val grid = PedalGrid(shaped)
        return grid.replaced { r, p -> cells[r to p] ?: grid.value(r, p) }
    }

    /** [map] as the file will hold it. A value the cell cannot store stays as typed: the write refuses it. */
    private fun stored(definition: TableDefinition, map: Map3d): Map3d = Map3d(
        map.xAxis, map.yAxis,
        Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> writer.storedValue(definition.zAxis, map.zAxis[r][c]) } },
    )

    private fun changedCells(definition: TableDefinition, file: Map3d, proposed: Map3d): Set<Cell> = buildSet {
        for (r in proposed.zAxis.indices) for (c in proposed.zAxis[r].indices) {
            val before = writer.storedValue(definition.zAxis, file.zAxis[r][c])
            if (abs(writer.storedValue(definition.zAxis, proposed.zAxis[r][c]) - before) > 1e-6) add(r to c)
        }
    }

    private fun mapState(
        definition: TableDefinition,
        file: Map3d,
        output: Map3d,
        shaped: Map3d,
        need: (Double) -> Double?,
        applies: Boolean,
    ): PedalMapState {
        val shown = stored(definition, output)
        val grid = PedalGrid(shown)
        val line = grid.rpm.indices.mapNotNullTo(HashSet()) { r ->
            PedalShape.firstAsking(grid.curve(r), need(grid.rpm[r]))?.let { grid.tableCell(r, it) }
        }
        // A cell typed to what the calculation gives anyway is not one typed by hand.
        val calculated = PedalGrid(stored(definition, shaped))
        val cells = typed[definition.zAxis.address].orEmpty().filter { (cell, value) ->
            abs(writer.storedValue(definition.zAxis, value) - calculated.value(cell.first, cell.second)) > 1e-6
        }.keys.mapTo(HashSet()) { grid.tableCell(it.first, it.second) }
        return PedalMapState(
            definition = definition,
            label = definition.tableName,
            shown = shown,
            typed = cells,
            line = line,
            changed = changedCells(definition, file, output),
            applies = applies,
            calculated = changedCells(definition, file, shaped).isNotEmpty(),
        )
    }

    private fun List<Pair<Double, Double>>.sameLine(other: List<Pair<Double, Double>>): Boolean =
        size == other.size && indices.all { this[it].first == other[it].first && abs(this[it].second - other[it].second) < 0.05 }

    private fun points(count: Int) = if (count == 1) "1 point" else "$count points"

    private fun symbol(pattern: Regex, definition: TableDefinition): String =
        pattern.find(definition.tableName)?.value
            ?: pattern.find(definition.tableDescription)?.value
            ?: definition.tableName

    private fun oneDecimal(value: Double) = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

    private fun whole(value: Double) = oneDecimal(value)

    private companion object {
        val MONITOR_SYMBOL = Regex("""Mo[FX]_trqEngAPP\w*""")
        val DRIVER_SYMBOL = Regex("""AccPed_\w+(\[\d+])?""")
    }
}
