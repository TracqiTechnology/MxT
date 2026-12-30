package ui.screens.axisrescaler

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.axisrescaler.Rescaler
import domain.model.axisrescaler.RescalerSource
import domain.model.axisrescaler.RescalerWrite
import domain.model.axisrescaler.TorqueMaps
import domain.model.axisrescaler.rescalerWrite
import domain.model.axisrescaler.tooLargeToRescale
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import domain.model.kfzw.CamTiming
import domain.model.range.RangeAxes
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.navigation.groupOf
import java.io.Closeable
import java.io.File

data class AxisRescalerUiState(
    val rescaler: Rescaler = Rescaler(),
    /** The car's maps with an axis to rescale. */
    val carMaps: List<TableDefinition> = emptyList(),
    /** Why the map last picked was not taken. */
    val pickError: String? = null,
    /** The car has a Torque & Timing step and a KFMIOP for it. */
    val hasTorqueTiming: Boolean = false,
    /** What the band offers for [writeFor]; null until it has been worked out. */
    val write: RescalerWrite? = null,
    val writeFor: Rescaler? = null,
    val target: WriteTarget? = null,
    val busy: Boolean = false,
    val outcome: BinWriteOutcome? = null,
    /** The open cells and the size fields whose text is not what the page holds. */
    val unentered: Set<String> = emptySet(),
) {
    /** The write for what is on the screen; null while it is being worked out. */
    val currentWrite: RescalerWrite? get() = write?.takeIf { writeFor == rescaler }

    /** Something on the page is typed and not entered: nothing is written meanwhile. */
    val typedNotEntered: Boolean get() = unentered.isNotEmpty()
}

/**
 * The Axis Rescaler of one car: what is typed, the car's maps to take a source from, and the write of a car map on its
 * new axes with the maps that follow them.
 */
class AxisRescalerViewModel(private val session: CarSession) : Closeable {
    private val repo = session.calibration
    private val gateway = session.binWriter
    private val workflow = session.ecuModule.workflow
    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.main)
    private val _uiState = MutableStateFlow(AxisRescalerUiState())
    val uiState = _uiState.asStateFlow()

    /** What a write needs beside its batch: the state it was planned from, and the file it goes over. */
    private class Plan(
        val calibration: CalibrationState,
        val target: WriteTarget,
        val commit: Long,
        val rescaler: Rescaler,
        val write: RescalerWrite.Ready,
        val file: File,
    )

    private var plan: Plan? = null

    init {
        scope.launch {
            combine(
                repo.state, gateway.writeTargetFlow, gateway.commitCount,
                _uiState.map { it.rescaler }.distinctUntilChanged(),
            ) { calibration, target, commit, rescaler -> Inputs(calibration, target, commit, rescaler) }
                .collectLatest(::refresh)
        }
    }

    private data class Inputs(
        val calibration: CalibrationState,
        val target: WriteTarget,
        val commit: Long,
        val rescaler: Rescaler,
    )

    fun edit(change: (Rescaler) -> Rescaler) {
        _uiState.update {
            val next = change(it.rescaler)
            if (next == it.rescaler) it else it.copy(rescaler = next, pickError = null, outcome = null)
        }
    }

    /** Whether [field] shows text that is not what the page holds. */
    fun setUnentered(field: String, unentered: Boolean) {
        _uiState.update { it.copy(unentered = if (unentered) it.unentered + field else it.unentered - field) }
    }

    /** Takes [definition], a map of [AxisRescalerUiState.carMaps], as the source. */
    fun pick(definition: TableDefinition) {
        val (found, map) = repo.state.value.tables.firstOrNull { it.first == definition } ?: return
        val tooLarge = tooLargeToRescale(shortName(found), map)
        if (tooLarge != null) {
            _uiState.update { it.copy(pickError = tooLarge) }
            return
        }
        edit { it.withSource(RescalerSource.FromCar(found, map)) }
        _uiState.update { it.copy(pickError = null) }
    }

    private suspend fun refresh(inputs: Inputs) {
        val (calibration, target, commit, rescaler) = inputs
        plan = null
        // The tables are the last read's until the file has been read again.
        if (calibration.isReading || calibration.isRereadPending) {
            _uiState.update { it.copy(write = null, writeFor = null, target = target) }
            return
        }
        _uiState.update { state ->
            state.copy(
                carMaps = calibration.tables.filter { (_, map) -> map.xAxis.size >= 2 || map.yAxis.size >= 2 }.map { it.first },
                hasTorqueTiming = offersTorqueTiming(calibration) && torqueMaps(calibration).kfmiop != null,
                target = target,
            )
        }
        val followed = follow(rescaler, calibration)
        if (followed != rescaler) {
            // The next round plans for what is now on the screen.
            _uiState.update { if (it.rescaler == rescaler) it.copy(rescaler = followed) else it }
            return
        }
        val source = rescaler.source as? RescalerSource.FromCar
        val rescaled = rescaler.result().getOrNull()?.rescaledMap
        if (source == null || rescaled == null) {
            _uiState.update { it.copy(write = RescalerWrite.Nothing, writeFor = rescaler) }
            return
        }
        val torque = torqueMaps(calibration)
        val (write, planned) = withContext(session.dispatchers.io) {
            val write = if (!offersTorqueTiming(calibration) && torque.writes(source.definition)) {
                RescalerWrite.Refused("MxT does not write ${shortName(source.definition)} on ${workflow.platform.displayName.substringBefore(' ')}")
            } else rescalerWrite(
                definition = source.definition,
                current = source.map,
                rescaled = rescaled,
                calibration = calibration,
                torque = torque,
                along = RangeAxes.quantities(workflow.range, calibration.definitionsInBin, calibration.tables),
                checkBatch = gateway::checkBatch,
            )
            if (write is RescalerWrite.Ready) prepare(inputs, write) else write to null
        }
        plan = planned
        _uiState.update { it.copy(write = write, writeFor = rescaler) }
    }

    /** [write] with the file it goes over and what that file holds of its maps, or why it cannot be written there. */
    private fun prepare(inputs: Inputs, write: RescalerWrite.Ready): Pair<RescalerWrite, Plan?> {
        val (calibration, target, commit, rescaler) = inputs
        val open = calibration.binFile ?: return RescalerWrite.Refused("No BIN is loaded") to null
        val file = when (target) {
            is WriteTarget.ToDraft -> target.draft.binFile
            is WriteTarget.ToNewDraft -> open
            // The band says why the target refuses, and its button stays off.
            is WriteTarget.Refused -> return write to null
        }
        if (file.absoluteFile != open.absoluteFile) {
            val reason =
                if (target is WriteTarget.ToDraft) "Open ${target.label} before writing"
                else "The open BIN changed before this write ran. Nothing was written."
            return RescalerWrite.Refused(reason) to null
        }
        return try {
            gateway.checkBatch(file, write.batch)
            requireUnchanged(file, write)
            write to Plan(calibration, target, commit, rescaler, write, file)
        } catch (e: Exception) {
            RescalerWrite.Refused(e.message ?: e.javaClass.simpleName) to null
        }
    }

    /** Throws unless [file] still holds of the maps of [write] what it was planned from. */
    private fun requireUnchanged(file: File, write: RescalerWrite.Ready) {
        val held = repo.readTablesFromBin(file, write.from.map { it.first }).getOrThrow()
        check(held.map { it.second } == write.from.map { it.second }) {
            "The file's values changed. Nothing was written."
        }
    }

    /** One batch into the draft, after the file still holds what the plan was made from. */
    fun write(asked: WriteTarget) {
        if (_uiState.value.busy || _uiState.value.typedNotEntered) return
        if (gateway.resolveWriteTarget() != asked) {
            _uiState.update { it.copy(outcome = BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)) }
            return
        }
        val candidate = plan ?: return
        if (candidate.target != asked || !isCurrent(candidate)) return
        plan = null
        _uiState.update { it.copy(busy = true, outcome = null) }
        scope.launch {
            val check = withContext(session.dispatchers.io) {
                runCatching {
                    requireUnchanged(candidate.file, candidate.write)
                    gateway.checkBatch(candidate.file, candidate.write.batch)
                }
            }
            ensureActive()
            val result = check.fold(
                onSuccess = {
                    if (!isCurrent(candidate)) BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
                    else gateway.writeBatchToDraft(candidate.write.batch, asked = asked)
                },
                onFailure = { BinWriteOutcome.Error(it.message ?: "Could not check the write") },
            )
            if (result is BinWriteOutcome.Error && isCurrent(candidate)) plan = candidate
            _uiState.update { it.copy(busy = false, outcome = result) }
        }
    }

    private fun isCurrent(candidate: Plan): Boolean =
        repo.state.value === candidate.calibration && gateway.commitCount.value == candidate.commit &&
            gateway.resolveWriteTarget() == candidate.target && _uiState.value.rescaler == candidate.rescaler

    /** [rescaler] with a car source as the file now holds it: other axes or values start the new axes over. */
    private fun follow(rescaler: Rescaler, calibration: CalibrationState): Rescaler {
        val source = rescaler.source as? RescalerSource.FromCar ?: return rescaler
        val now = calibration.tables.firstOrNull { it.first == source.definition }
            ?: return Rescaler(method = rescaler.method, past = rescaler.past, cap = rescaler.cap)
        return if (now.second == source.map) rescaler
        else rescaler.withSource(RescalerSource.FromCar(now.first, now.second))
    }

    private fun offersTorqueTiming(calibration: CalibrationState): Boolean =
        workflow.groupOf(CalibrationStepId.TORQUE_TIMING) != null &&
            workflow.offersStep(CalibrationStepId.TORQUE_TIMING, calibration.tables)

    private fun torqueMaps(calibration: CalibrationState): TorqueMaps {
        val kfzwop = repo.findMap(CalibrationMapSlot.KFZWOP)
        val switched =
            if (workflow.capabilities.hasCamSwitchedTiming) CamTiming.switched(kfzwop, calibration.tables) else null
        // A car with no map chosen for a slot still has the map by its name, and writing it alone is no safer.
        fun named(name: String) = calibration.tables.firstOrNull { shortName(it.first) == name }
        return TorqueMaps(
            kfmiop = repo.findMap(CalibrationMapSlot.KFMIOP) ?: named(workflow.nomenclature.kfmiopLabel),
            kfmirl = repo.findMap(CalibrationMapSlot.KFMIRL) ?: named(workflow.nomenclature.kfmirlLabel),
            optimumIgnition = listOfNotNull(kfzwop, switched),
        )
    }

    private fun shortName(definition: TableDefinition): String = definition.tableName.substringBefore(" (").trim()

    override fun close() {
        scope.cancel()
    }
}
