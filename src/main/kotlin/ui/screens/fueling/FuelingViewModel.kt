package ui.screens.fueling

import data.logs.FuelChangeBoundary
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorTables
import domain.model.injector.TeminRecommendation
import domain.model.injector.TvubCurve
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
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
import ui.components.UnenteredText
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale

internal const val TVUB_AXIS_REASON = "TVUB needs a valid voltage axis."

/** Prepared confirmation dialog payloads for Fueling's TVUB, TEMIN/TEMINVA, and FKKVS writes. */
sealed interface FuelingPendingWrite {
    val target: WriteTarget
    val title: String
    val message: String

    data class Tvub(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val resampledMap: Map3d
    ) : FuelingPendingWrite

    data class Temin(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val batch: List<Pair<TableDefinition, Map3d>>
    ) : FuelingPendingWrite

    data class Fkkvs(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val zOnlyMap: Map3d
    ) : FuelingPendingWrite
}

/** The injector views and their proposals for the open BIN. */
data class FuelingUiState(
    val primaryTabLabel: String = "KRKTE",
    val tvubPair: Pair<TableDefinition, Map3d>? = null,
    val tvubText: String = "",
    val tvubInputInvalid: Boolean = false,
    val tvubCurve: TvubCurve? = null,
    val tvubTyping: UnenteredText<Map3d>? = null,
    val tvubWriteReason: String? = null,
    val teminPair: Pair<TableDefinition, Map3d>? = null,
    val teminVaPair: Pair<TableDefinition, Map3d>? = null,
    val currentBinKrkte: Double? = null,
    val idleLoadText: String = "20.0",
    val targetTeminText: String = "",
    val targetTeminEdited: Boolean = false,
    val alsoWriteTeminVa: Boolean = true,
    val teminSwitchEdited: Boolean = false,
    val teminRecommendation: TeminRecommendation? = null,
    val teminBatch: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val teminWriteReason: String? = null,
    val tvubWriteOutcome: BinWriteOutcome? = null,
    val teminWriteOutcome: BinWriteOutcome? = null,
    val fkkvsPair: Pair<TableDefinition, Map3d>? = null,
    val fkkvsMinSamplesText: String = "5",
    val fkkvsThresholdText: String = "1.5",
    val fkkvsDampingText: String = "1.0",
    val fkkvsAnalysis: FkkvsAnalysisResult? = null,
    val editedFkkvs: Map3d? = null,
    val fkkvsTyping: UnenteredText<Map3d>? = null,
    val isAnalyzingFkkvs: Boolean = false,
    val fkkvsDraftFuelDiffers: Boolean = false,
    val fkkvsWriteReason: String? = null,
    val fkkvsModifiedCount: Int = 0,
    val fkkvsWriteOutcome: BinWriteOutcome? = null,
    val pendingWrite: FuelingPendingWrite? = null,
) {
    val hasFkkvsTab: Boolean get() = fkkvsPair != null
    val tabTitles: List<String>
        get() = buildList {
            add(primaryTabLabel)
            if (tvubPair != null) add("TVUB")
            if (teminPair != null) add("TEMIN")
            if (hasFkkvsTab) add("FKKVS")
        }

    val parsedTargetTemin: Double?
        get() = targetTeminText.parseDecimalOrNull()?.takeIf { it >= 0.0 }

    val currentTeminMs: Double? get() = teminPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
    val currentTeminVaMs: Double? get() = teminVaPair?.second?.zAxis?.firstOrNull()?.firstOrNull()

    val effectiveFkkvs: Map3d?
        get() = if (isAnalyzingFkkvs) null else editedFkkvs ?: fkkvsAnalysis?.proposedFkkvs ?: fkkvsPair?.second

    // Keep the map passed to the editor stable while a cell is open. The write still sees its text.
    val tvubToWrite: Map3d? get() = tvubTyping?.data ?: tvubCurve?.proposed
    val fkkvsToWrite: Map3d? get() = if (isAnalyzingFkkvs) null else fkkvsTyping?.data ?: effectiveFkkvs
}

/** Owns the injector editors and serializes analysis, rereads, and user edits. */
class FuelingViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val workflow = session.ecuModule.workflow
    private val caps = workflow.capabilities

    private val stateLock = Any()
    private var fkkvsGeneration = 0L
    private var fkkvsJob: Job? = null
    private var lastFkkvsFiles: List<File> = emptyList()
    private var manuallyPickedFkkvsFiles: Set<File> = emptySet()
    private var lastFkkvsInput: FkkvsInput? = null

    /** What an FKKVS result is worked out from; files by path, size and time of last change. */
    private data class FkkvsInput(
        val files: List<Triple<String, Long, Long>>,
        val manuallyPicked: Set<File>,
        val definition: TableDefinition?,
        val base: Map3d?,
        val draft: FkkvsDraftInput?,
        val settings: Triple<Int, Double, Double>?,
    )

    private data class FkkvsDraftInput(
        val file: File,
        val parent: File?,
        // The published values let a calibration reread invalidate just the relevant inputs.
        // Eligibility itself is determined by the raw bytes.
        val otherFueling: List<Pair<TableDefinition, Map3d?>>,
    ) {
        fun fuelDiffers(): Boolean {
            val parentFile = parent ?: return true
            val definitions = otherFueling.map { it.first }
            if (definitions.isEmpty()) return false
            val current = FuelChangeBoundary.fingerprintBin(file, definitions) ?: return false
            val previous = FuelChangeBoundary.fingerprintBin(parentFile, definitions) ?: return false
            return current != previous
        }
    }

    private val _uiState = MutableStateFlow(projectWrites(projectCalibration(
        FuelingUiState(primaryTabLabel = workflow.nomenclature.fuelingPrimaryTabLabel)
    )))
    val uiState: StateFlow<FuelingUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                synchronized(stateLock) {
                    updateState(::projectCalibration)
                    refreshFkkvsAnalysisLocked()
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect { synchronized(stateLock) { refreshFkkvsAnalysisLocked() } }
        }
    }

    fun updateTvubAt14V(text: String) = updateState { state ->
        val value = text.parseDecimalOrNull()?.takeIf { it >= 0.0 }
        val curve = state.tvubCurve
        val invalid = value == null && (text.isNotBlank() || curve?.hasVoltageAxis == true)
        state.copy(tvubText = text, tvubInputInvalid = invalid, tvubCurve = curve?.fill(value), tvubTyping = null)
    }

    fun editTvub(updated: Map3d) = updateState { state ->
        if (state.tvubInputInvalid) state else state.copy(tvubCurve = state.tvubCurve?.edit(updated))
    }

    fun typeTvubCell(draft: UnenteredText<Map3d>?) = updateState { it.copy(tvubTyping = draft) }

    fun resetTvubEdits() = updateState { state ->
        state.copy(tvubCurve = state.tvubCurve?.copy(edits = null), tvubTyping = null)
    }

    fun updateIdleLoadText(v: String) = updateState { projectTeminRecommendation(it.copy(idleLoadText = v)) }

    fun updateTargetTeminText(v: String) = updateState { it.copy(targetTeminText = v, targetTeminEdited = true) }

    fun setAlsoWriteTeminVa(enabled: Boolean) = updateState {
        it.copy(alsoWriteTeminVa = enabled, teminSwitchEdited = true)
    }

    fun applySuggestedTemin() = updateState { state ->
        val rec = state.teminRecommendation ?: return@updateState state
        state.copy(targetTeminText = formatMs(rec.recommendedTeminMs), targetTeminEdited = true)
    }

    // ── FKKVS Analysis ────────────────────────────────────────────────────

    fun updateFkkvsMinSamples(v: String) = synchronized(stateLock) {
        updateState { it.copy(fkkvsMinSamplesText = v) }
        refreshFkkvsAnalysisLocked()
    }

    fun updateFkkvsThreshold(v: String) = synchronized(stateLock) {
        updateState { it.copy(fkkvsThresholdText = v) }
        refreshFkkvsAnalysisLocked()
    }

    fun updateFkkvsDamping(v: String) = synchronized(stateLock) {
        updateState { it.copy(fkkvsDampingText = v) }
        refreshFkkvsAnalysisLocked()
    }

    fun refreshFkkvsAnalysis(files: List<File>, manuallyPicked: Set<File> = emptySet()) {
        synchronized(stateLock) {
            lastFkkvsFiles = files
            manuallyPickedFkkvsFiles = manuallyPicked
            refreshFkkvsAnalysisLocked()
        }
    }

    private fun refreshFkkvsAnalysisLocked() {
        val files = lastFkkvsFiles
        val manuallyPicked = manuallyPickedFkkvsFiles
        val state = _uiState.value
        val definition = state.fkkvsPair?.first
        val baseMap = state.fkkvsPair?.second
        val cal = session.calibration.state.value
        val draft = if (files.isNotEmpty() && baseMap != null) fkkvsDraftInput() else null
        val minSamples = state.fkkvsMinSamplesText.trim().toIntOrNull()?.coerceAtLeast(1) ?: 5
        val threshold = state.fkkvsThresholdText.parseDecimalOrNull()?.coerceAtLeast(0.0) ?: 1.5
        val damping = state.fkkvsDampingText.parseDecimalOrNull()?.coerceIn(0.1, 1.0) ?: 1.0
        val settings = Triple(minSamples, threshold, damping).takeIf { files.isNotEmpty() }
        val input = FkkvsInput(
            files = files.map { Triple(it.path, it.length(), it.lastModified()) },
            manuallyPicked = manuallyPicked,
            definition = definition,
            base = if (draft != null && baseMap != null) Map3d(baseMap.xAxis, baseMap.yAxis, emptyArray()) else baseMap,
            draft = draft,
            settings = settings,
        )
        if (input == lastFkkvsInput && (files.isEmpty() || state.isAnalyzingFkkvs ||
                state.fkkvsAnalysis != null || state.fkkvsDraftFuelDiffers)) return

        lastFkkvsInput = input
        val gen = ++fkkvsGeneration
        fkkvsJob?.cancel()
        val analyse = definition != null && baseMap != null && files.isNotEmpty() && !cal.isReading
        // A changed input withdraws its former proposal and any confirmation for it.
        updateState {
            it.copy(
                fkkvsAnalysis = null,
                editedFkkvs = null,
                fkkvsTyping = null,
                isAnalyzingFkkvs = analyse,
                fkkvsDraftFuelDiffers = false,
                pendingWrite = it.pendingWrite.takeUnless { write -> write is FuelingPendingWrite.Fkkvs },
            )
        }
        if (!analyse) return

        fkkvsJob = viewModelScope.launch {
            try {
                val fuelDiffers = draft != null && withContext(session.dispatchers.io) { draft.fuelDiffers() }
                val accepted = if (fuelDiffers) files.filter { it in manuallyPicked } else files
                val base = if (accepted.isEmpty()) null else if (draft == null) baseMap else withContext(session.dispatchers.io) {
                    draft.parent?.let { session.calibration.readTablesFromBin(it, listOf(definition)).getOrNull() }
                        ?.singleOrNull()?.second?.let { FkkvsAnalyzer.onEcuTimes(definition, it) }
                        ?.takeIf { it.xAxis.contentEquals(baseMap.xAxis) && it.yAxis.contentEquals(baseMap.yAxis) }
                }
                val result = base?.let {
                    val raw = session.logs.analyzeFkkvsFiles(accepted, it, minSamples, threshold, damping)
                    val skipped = withContext(session.dispatchers.io) { FkkvsAnalyzer.findSkippedFileWarnings(accepted) }
                    raw.copy(warnings = raw.warnings + skipped)
                }
                updateState { current ->
                    if (gen != fkkvsGeneration) current else current.copy(
                        fkkvsAnalysis = result,
                        isAnalyzingFkkvs = false,
                        fkkvsDraftFuelDiffers = fuelDiffers,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateState { if (gen == fkkvsGeneration) it.copy(fkkvsAnalysis = null, isAnalyzingFkkvs = false) else it }
            }
        }
    }

    private fun fkkvsDraftInput(): FkkvsDraftInput? {
        val workspace = session.workspace.state.value
        val cal = session.calibration.state.value
        val draft = workspace.openDraft?.takeIf { it.binFile == cal.mapSource } ?: return null
        val family = workspace.openCarFamily ?: return null
        val parentFile = workspace.revisions.firstOrNull { it.number == draft.parent && it.hasOpenDefinition }?.file
        val assignments = session.calibration.selectedMapAssignments()
        val tables = cal.tables
        val fuelDefs = FuelChangeBoundary.selectFuelDefinitions(family, tables, assignments, cal.allTableDefinitions)
        val mlhfm = session.calibration.findMapByStorageKey(CalibrationMapSlot.MLHFM.storageKey, tables)
            ?: InjectorTables.find(tables, "MLHFM")?.let { MapSlotResolver.liveVariant(it, tables) }
        val kfkhfm = InjectorTables.find(tables, "KFKHFM")?.let { MapSlotResolver.liveVariant(it, tables) }
        val corrections = listOfNotNull(mlhfm?.first, kfkhfm?.first)
        val fkkvs = _uiState.value.fkkvsPair?.first
        val tableMaps = tables.toMap()
        val otherFueling = (fuelDefs + corrections).distinct().filter { it != fkkvs && !InjectorTables.matches(it, "FKKVS") }
            .map { it to tableMaps[it] }
        return FkkvsDraftInput(draft.binFile, parentFile, otherFueling)
    }

    fun editFkkvs(updated: Map3d): Unit = synchronized(stateLock) {
        if (_uiState.value.isAnalyzingFkkvs) return
        val base = _uiState.value.fkkvsPair?.second ?: return
        if (updated.zAxis.size != base.zAxis.size ||
            (updated.zAxis.firstOrNull()?.size ?: 0) != (base.zAxis.firstOrNull()?.size ?: 0)
        ) return
        updateState { it.copy(editedFkkvs = updated) }
    }

    fun pasteFkkvs(pasted: Map3d): String? = synchronized(stateLock) {
        if (_uiState.value.isAnalyzingFkkvs) return "The logs are still being read."
        val base = _uiState.value.fkkvsPair?.second ?: return "FKKVS is not in this definition."
        val expectedRows = base.zAxis.size
        val expectedCols = base.zAxis.firstOrNull()?.size ?: 0
        val actualRows = pasted.zAxis.size
        val actualCols = pasted.zAxis.firstOrNull()?.size ?: 0
        if (actualRows != expectedRows || actualCols != expectedCols) {
            return "Pasted table size ($actualRows×$actualCols) does not match FKKVS ($expectedRows×$expectedCols)."
        }
        val cells = Array(expectedRows) { r ->
            Array(expectedCols) { c -> pasted.zAxis[r][c] }
        }
        updateState { it.copy(editedFkkvs = Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), cells)) }
        return null
    }

    fun typeFkkvsCell(draft: UnenteredText<Map3d>?) = updateState { it.copy(fkkvsTyping = draft) }

    fun resetEditedFkkvs() {
        updateState { it.copy(editedFkkvs = null, fkkvsTyping = null) }
    }

    // ── Writes ────────────────────────────────────────────────────────────

    fun requestTvubWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) = updateState { state ->
        val (definition, current) = state.tvubPair ?: return@updateState state
        val proposed = state.tvubToWrite?.zOnly() ?: return@updateState state
        if (state.tvubWriteReason != null || changedCells(definition, current, proposed) == 0) return@updateState state
        state.copy(pendingWrite = FuelingPendingWrite.Tvub(
            target = writeTarget,
            title = writeTarget.writeQuestion("TVUB"),
            message = "Write TVUB dead time to the draft?",
            definition = definition,
            resampledMap = proposed,
        ))
    }

    fun requestTeminWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) = updateState { state ->
        val batch = state.teminBatch
        if (state.teminWriteReason != null || batch.isEmpty()) return@updateState state
        val label = batch.joinToString(" · ") { it.first.tableName }
        state.copy(pendingWrite = FuelingPendingWrite.Temin(
            target = writeTarget,
            title = writeTarget.writeQuestion(if (batch.size > 1) "${batch.size} maps" else label),
            message = "Write ${state.targetTeminText} ms to $label?",
            batch = batch,
        ))
    }

    fun requestFkkvsWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) = updateState { state ->
        val definition = state.fkkvsPair?.first ?: return@updateState state
        val effective = state.fkkvsToWrite ?: return@updateState state
        if (session.calibration.state.value.isRereadPending ||
            state.fkkvsWriteReason != null || state.fkkvsModifiedCount == 0) return@updateState state
        state.copy(pendingWrite = FuelingPendingWrite.Fkkvs(
            target = writeTarget,
            title = writeTarget.writeQuestion("FKKVS"),
            message = "Write ${state.fkkvsModifiedCount} updated FKKVS cells to the draft?",
            definition = definition,
            zOnlyMap = effective.zOnly(),
        ))
    }

    fun dismissWrite() = updateState { it.copy(pendingWrite = null) }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = synchronized(stateLock) {
            val current = _uiState.value
            _uiState.value = current.copy(pendingWrite = null)
            current.pendingWrite
        } ?: return null

        return when (pending) {
            is FuelingPendingWrite.Tvub -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.resampledMap, asked = pending.target)
                updateState { it.copy(tvubWriteOutcome = out) }
                out
            }
            is FuelingPendingWrite.Temin -> {
                val out = session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
                updateState { it.copy(teminWriteOutcome = out) }
                out
            }
            is FuelingPendingWrite.Fkkvs -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.zOnlyMap, asked = pending.target)
                updateState { it.copy(fkkvsWriteOutcome = out) }
                out
            }
        }
    }

    fun clearTvubSuccessOutcome() {
        updateState { if (it.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(tvubWriteOutcome = null) else it }
    }

    fun clearTeminSuccessOutcome() {
        updateState { if (it.teminWriteOutcome is BinWriteOutcome.Success) it.copy(teminWriteOutcome = null) else it }
    }

    fun clearFkkvsSuccessOutcome() {
        updateState { if (it.fkkvsWriteOutcome is BinWriteOutcome.Success) it.copy(fkkvsWriteOutcome = null) else it }
    }

    override fun close() {
        synchronized(stateLock) { ++fkkvsGeneration }
        viewModelScope.cancel()
    }

    private fun updateState(transform: (FuelingUiState) -> FuelingUiState) {
        synchronized(stateLock) {
            _uiState.value = projectWrites(transform(_uiState.value))
        }
    }

    private fun projectCalibration(state: FuelingUiState): FuelingUiState {
        val cal = session.calibration.state.value
        val tables = cal.tables
        val tvubPair = if (caps.hasDualInjection) {
            session.calibration.findMapByStorageKey(CalibrationMapSlot.TVUB_PFI.storageKey, tables)
                ?: InjectorTables.find(tables, "TVUB_PFI", "TVUBAT", "TVUB")
        } else InjectorTables.find(tables, "TVUB", "TVUBAT")
        val teminPair = InjectorTables.find(tables, "TEMIN")
        val teminVaPair = InjectorTables.find(tables, "TEMINVA")
        val fkkvsPair = InjectorTables.find(tables, "FKKVS")?.let { (def, map) -> def to FkkvsAnalyzer.onEcuTimes(def, map) }
        val assignedKrkte = session.calibration.findMapByStorageKey(CalibrationMapSlot.KRKTE.storageKey, tables)
            ?.takeUnless { caps.usesFgat0InsteadOfKrkte }
        val currentKrkte = (assignedKrkte ?: InjectorTables.find(tables, "KRKTE", "KRKATE"))
            ?.second?.zAxis?.firstOrNull()?.firstOrNull()

        val tvubChanged = tvubPair != state.tvubPair
        val tvubCurve = if (tvubChanged) tvubPair?.second?.let(::TvubCurve) else state.tvubCurve
        val teminChanged = teminPair != state.teminPair || teminVaPair != state.teminVaPair
        val next = state.copy(
            tvubPair = tvubPair,
            tvubCurve = tvubCurve,
            tvubText = if (tvubChanged) tvubCurve?.originalAt14V?.let(::formatMs).orEmpty() else state.tvubText,
            tvubInputInvalid = !tvubChanged && state.tvubInputInvalid,
            tvubTyping = state.tvubTyping.takeUnless { tvubChanged },
            teminPair = teminPair,
            teminVaPair = teminVaPair,
            currentBinKrkte = currentKrkte,
            fkkvsPair = fkkvsPair,
            fkkvsTyping = state.fkkvsTyping.takeIf { fkkvsPair == state.fkkvsPair },
            targetTeminEdited = !teminChanged && state.targetTeminEdited,
            teminSwitchEdited = !teminChanged && state.teminSwitchEdited,
        )
        return projectTeminRecommendation(
            if (teminChanged) next.copy(targetTeminText = next.currentTeminMs?.let(::formatMs).orEmpty()) else next
        )
    }

    private fun projectTeminRecommendation(state: FuelingUiState): FuelingUiState {
        val idleLoad = state.idleLoadText.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val krkte = state.currentBinKrkte?.takeIf { it.isFinite() && it > 0.0 }
        return state.copy(teminRecommendation = if (idleLoad != null && krkte != null) {
            InjectorScalingSolver.computeTemin(idleLoad, krkte, state.currentTeminMs)
        } else null)
    }

    private fun projectWrites(state: FuelingUiState): FuelingUiState {
        val tvub = state.tvubToWrite
        val tvubReason = when {
            state.tvubInputInvalid -> "Enter a non-negative dead time."
            state.tvubTyping != null && state.tvubTyping.data == null -> "Enter a number for TVUB."
            state.tvubCurve != null && tvub == null -> TVUB_AXIS_REASON
            else -> rangeReason(state.tvubPair?.first, tvub)
        }

        val targetTemin = if (state.targetTeminEdited) state.parsedTargetTemin else state.currentTeminMs
        val teminMap = targetTemin?.let { Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(it))) }
        val teminTargets = if (state.teminPair == null) emptyList() else listOfNotNull(
            state.teminPair,
            state.teminVaPair?.takeIf { state.alsoWriteTeminVa },
        )
        val teminReason = when {
            state.targetTeminEdited && targetTemin == null -> "Enter a non-negative TEMIN."
            else -> teminTargets.firstNotNullOfOrNull { rangeReason(it.first, teminMap) }
        }
        val teminBatch = if (teminReason == null && teminMap != null && (state.targetTeminEdited || state.teminSwitchEdited)) {
            teminTargets.filter { (def, before) -> changedCells(def, before, teminMap) != 0 }
                .map { it.first to teminMap }
        } else emptyList()

        val fkkvs = state.fkkvsToWrite
        val fkkvsReason = if (state.fkkvsTyping != null && state.fkkvsTyping.data == null) "Enter a number for FKKVS."
            else rangeReason(state.fkkvsPair?.first, fkkvs)
        val fkkvsCount = if (fkkvs != null && fkkvsReason == null) {
            state.fkkvsPair?.let { (definition, current) -> changedCells(definition, current, fkkvs) } ?: 0
        } else 0
        return state.copy(
            tvubWriteReason = tvubReason,
            teminWriteReason = teminReason,
            teminBatch = teminBatch,
            fkkvsWriteReason = fkkvsReason,
            fkkvsModifiedCount = fkkvsCount,
        )
    }

    private fun rangeReason(definition: TableDefinition?, map: Map3d?): String? {
        if (definition == null || map == null) return null
        val range = session.binWriter.encodableRange(definition.zAxis)
        return if (map.zAxis.any { row -> row.any { !it.isFinite() || (range != null && it !in range) } }) {
            "${definition.tableName} is outside the storable range."
        } else null
    }

    private fun changedCells(definition: TableDefinition, current: Map3d, proposed: Map3d): Int =
        proposed.zAxis.withIndex().sumOf { (row, values) ->
            values.withIndex().count { (column, value) ->
                val before = current.zAxis[row][column]
                value != before && session.binWriter.storedValue(definition.zAxis, value) != before
            }
        }

    private fun Map3d.zOnly(): Map3d = Map3d(emptyArray(), emptyArray(), zAxis)

    private fun formatMs(value: Double): String = String.format(Locale.ROOT, "%.3f", value)
}
