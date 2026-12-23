package ui.screens.me7maps

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.intaketemp.IntakeTempCalibrator
import domain.model.intaketemp.IntakeTempResult
import domain.model.intaketemp.IntakeTempRow
import domain.model.intaketemp.IntakeTempTables
import domain.model.intaketemp.ProposedTable
import domain.model.me7.Hack5120Mode
import domain.model.me7.MapSensorScalingResult
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Pending confirmation dialog for ME7 MAP sensor wizard or table/scalar protection map writes. */
sealed interface Me7ProtectionPendingWrite {
    val title: String
    val message: String

    data class MapSensor(
        override val title: String,
        override val message: String,
        val batch: List<Pair<TableDefinition, Map3d>>
    ) : Me7ProtectionPendingWrite

    data class TableMap(
        override val title: String,
        override val message: String,
        val isFuelingGroup: Boolean,
        val definition: TableDefinition,
        val map: Map3d
    ) : Me7ProtectionPendingWrite

    data class IntakeTemp(
        override val title: String,
        override val message: String,
        val batch: List<Pair<TableDefinition, Map3d>>
    ) : Me7ProtectionPendingWrite
}

/** Per-group editor state (Boost & Protection vs WOT Fueling). */
data class Me7EditorGroupState(
    val specs: List<Me7MapSpec>,
    val resolvedBySpec: Map<Me7MapSpec, Pair<TableDefinition, Map3d>?> = emptyMap(),
    val selectedSpec: Me7MapSpec = specs.first(),
    val editedMap: Map3d? = null,
    val scalarText: String = "",
    val scaleFactorText: String = "1.05",
    val capValueText: String = "",
    val encodableRange: ClosedFloatingPointRange<Double>? = null,
    val writeOutcome: BinWriteOutcome? = null
) {
    val activePair: Pair<TableDefinition, Map3d>? get() = resolvedBySpec[selectedSpec]
    val isScalar: Boolean
        get() = editedMap != null && editedMap.zAxis.size == 1 && (editedMap.zAxis.firstOrNull()?.size ?: 0) == 1
    val validScalar: Boolean
        get() = !isScalar || scalarText.parseDecimalOrNull()?.isFinite() == true
}

/** The Intake Temp tab: the tuner's peak load (empty for LDRXN's own), the proposal and the tables left out of the write. */
data class IntakeTempUiState(
    val peakLoadText: String = "",
    val result: IntakeTempResult? = null,
    val isAnalyzing: Boolean = false,
    /** Why there is no [result] for the open file. */
    val failure: String? = null,
    val leftOut: Set<String> = emptySet(),
    val writeOutcome: BinWriteOutcome? = null
) {
    val validPeakLoad: Boolean get() = peakLoadText.isBlank() || (peakLoadText.parseDecimalOrNull() ?: 0.0) in 50.0..480.0
    val toWrite: List<ProposedTable>
        get() = if (validPeakLoad && !isAnalyzing) result?.changed.orEmpty().filter { it.definition.tableName !in leftOut } else emptyList()
}

/**
 * Immutable UI state rendered by [Me7ProtectionScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinFilePreferences`, `CurrentProject`, or `BinWriter`.
 */
data class Me7ProtectionUiState(
    val selectedTab: Int = 0,
    val hack5120: Boolean = false,
    val binLoaded: Boolean = false,
    // MAP Sensor Wizard tab
    val dslgradPair: Pair<TableDefinition, Map3d>? = null,
    val dslofsPair: Pair<TableDefinition, Map3d>? = null,
    val binHint: String? = null,
    val selectedPresetIdx: Int? = 0,
    val v1Text: String = String.format(Locale.ROOT, "%.2f", MapSensorWizard.PRESETS[0].v1),
    val p1Text: String = String.format(Locale.ROOT, "%.1f", MapSensorWizard.PRESETS[0].p1Hpa),
    val v2Text: String = String.format(Locale.ROOT, "%.2f", MapSensorWizard.PRESETS[0].v2),
    val p2Text: String = String.format(Locale.ROOT, "%.1f", MapSensorWizard.PRESETS[0].p2Hpa),
    val calcResult: MapSensorScalingResult? = null,
    val mapSensorWriteOutcome: BinWriteOutcome? = null,
    // Protection & Fueling editor tabs
    val protectionEditor: Me7EditorGroupState = Me7EditorGroupState(
        specs = Me7MapSpec.entries.filter { !it.isFuelingGroup }
    ),
    val fuelingEditor: Me7EditorGroupState = Me7EditorGroupState(
        specs = Me7MapSpec.entries.filter { it.isFuelingGroup }
    ),
    val intakeTemp: IntakeTempUiState = IntakeTempUiState(),
    /** Changes whenever the open file's tables, their slots or 5120 mode do. */
    val calibrationKey: List<Any?> = emptyList(),
    val pendingWrite: Me7ProtectionPendingWrite? = null
)

/**
 * Presentation ViewModel for ME7 MAP Sensor Linearization (DSLGRAD/DSLOFS), Boost & Protection
 * maps (LDRXN, KFLDHBN, KFMIZUFIL, ...), and WOT Fueling maps — scoped to [CarSession].
 */
class Me7ProtectionViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val stateLock = Any()
    private var lastProtectionSourceMap: Map3d? = null
    private var lastFuelingSourceMap: Map3d? = null
    private var protectionInitialized = false
    private var fuelingInitialized = false

    private val intakeTempGeneration = AtomicLong()
    private var intakeTempJob: Job? = null
    private var intakeTempFiles: List<File> = emptyList()
    private var intakeTempRows: Pair<List<Any>, List<IntakeTempRow>>? = null

    private val _uiState: MutableStateFlow<Me7ProtectionUiState>
    val uiState: StateFlow<Me7ProtectionUiState>

    init {
        _uiState = MutableStateFlow(projectStateLocked(Me7ProtectionUiState(hack5120 = session.settings.hack5120.value)))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { enabled ->
                rebuildState { it.copy(hack5120 = enabled) }
            }
        }
    }

    fun setInitialTab(tab: Int) {
        val clamped = tab.coerceIn(0, 3)
        _uiState.update { it.copy(selectedTab = clamped) }
    }

    fun selectTab(tab: Int) {
        _uiState.update { it.copy(selectedTab = tab.coerceIn(0, 3)) }
    }

    fun setHack5120(enabled: Boolean) {
        session.settings.setHack5120(enabled)
        rebuildState { it.copy(hack5120 = enabled) }
    }

    // ── MAP Sensor Wizard ─────────────────────────────────────────────────

    fun selectMapPreset(index: Int) {
        val preset = MapSensorWizard.PRESETS.getOrNull(index) ?: return
        rebuildState {
            it.copy(
                selectedPresetIdx = index,
                v1Text = String.format(Locale.ROOT, "%.2f", preset.v1),
                p1Text = String.format(Locale.ROOT, "%.1f", preset.p1Hpa),
                v2Text = String.format(Locale.ROOT, "%.2f", preset.v2),
                p2Text = String.format(Locale.ROOT, "%.1f", preset.p2Hpa)
            )
        }
    }

    fun updateV1(value: String) = rebuildState { it.copy(v1Text = value, selectedPresetIdx = null) }
    fun updateP1(value: String) = rebuildState { it.copy(p1Text = value, selectedPresetIdx = null) }
    fun updateV2(value: String) = rebuildState { it.copy(v2Text = value, selectedPresetIdx = null) }
    fun updateP2(value: String) = rebuildState { it.copy(p2Text = value, selectedPresetIdx = null) }

    fun requestMapSensorWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val s = _uiState.value
        val calc = s.calcResult ?: return
        val (gradDef, gradMap) = s.dslgradPair ?: return
        val (ofsDef, ofsMap) = s.dslofsPair ?: return
        val (gradWriteVal, ofsWriteVal) = MapSensorWizard.writeValuesForDefinitions(calc, gradDef, ofsDef)
        val xdfIs5120Scaled = MapSensorWizard.is5120ScaledDslgrad(gradDef) || MapSensorWizard.is5120ScaledDslofs(ofsDef)
        val scaleNote = when {
            calc.hack5120 && xdfIs5120Scaled -> "5120-hack (2x-scaled XDF — writing physical values to avoid double-halving)"
            xdfIs5120Scaled -> "stock scaling, but the XDF shows this sensor doubled: the ECU reads DSLGRAD = %.3f, DSLOFS = %.3f"
                .format(Locale.ROOT, calc.ecuDslgradHpaPerV, calc.ecuDslofsHpa)
            calc.hack5120 -> "5120-hack halved"
            else -> "native scaling"
        }
        val gradWrite = Map3d(gradMap.xAxis.copyOf(), gradMap.yAxis.copyOf(), arrayOf(arrayOf(gradWriteVal)))
        val ofsWrite = Map3d(ofsMap.xAxis.copyOf(), ofsMap.yAxis.copyOf(), arrayOf(arrayOf(ofsWriteVal)))
        _uiState.update {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.MapSensor(
                    title = writeTarget.writeQuestion("DSLGRAD + DSLOFS"),
                    message = String.format(
                        Locale.ROOT,
                        "Write DSLGRAD = %.3f hPa/V and DSLOFS = %.3f hPa (%s) to the draft BIN?",
                        gradWriteVal,
                        ofsWriteVal,
                        scaleNote
                    ),
                    batch = listOf(gradDef to gradWrite, ofsDef to ofsWrite)
                )
            )
        }
    }

    // ── Protection / Fueling Map Editors ──────────────────────────────────

    fun selectSpec(isFuelingGroup: Boolean, spec: Me7MapSpec) {
        synchronized(stateLock) {
            _uiState.update { current ->
                val group = if (isFuelingGroup) current.fuelingEditor else current.protectionEditor
                val pair = group.resolvedBySpec[spec]
                val nextGroup = group.copy(
                    selectedSpec = spec,
                    editedMap = pair?.second?.let { Map3d(it) },
                    scalarText = formatScalar(pair?.second),
                    scaleFactorText = "1.05",
                    capValueText = "",
                    encodableRange = pair?.first?.zAxis?.let { session.binWriter.encodableRange(it) },
                    writeOutcome = null
                )
                if (isFuelingGroup) {
                    lastFuelingSourceMap = pair?.second
                    current.copy(fuelingEditor = nextGroup)
                } else {
                    lastProtectionSourceMap = pair?.second
                    current.copy(protectionEditor = nextGroup)
                }
            }
        }
    }

    fun resetToBin(isFuelingGroup: Boolean) {
        updateEditorGroup(isFuelingGroup) { group ->
            val pair = group.activePair ?: return@updateEditorGroup group
            group.copy(
                editedMap = Map3d(pair.second),
                scalarText = formatScalar(pair.second)
            )
        }
    }

    fun updateScalarText(isFuelingGroup: Boolean, text: String) {
        updateEditorGroup(isFuelingGroup) { group ->
            val origMap = group.activePair?.second
            val parsed = text.parseDecimalOrNull()?.takeIf { it.isFinite() }
            val nextEdited = if (origMap != null && parsed != null) {
                Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), arrayOf(arrayOf(parsed)))
            } else group.editedMap
            group.copy(scalarText = text, editedMap = nextEdited)
        }
    }

    fun updateScaleFactorText(isFuelingGroup: Boolean, text: String) {
        updateEditorGroup(isFuelingGroup) { it.copy(scaleFactorText = text) }
    }

    fun applyScaleTable(isFuelingGroup: Boolean) {
        updateEditorGroup(isFuelingGroup) { group ->
            val factor = group.scaleFactorText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                ?: return@updateEditorGroup group
            val cur = group.editedMap ?: return@updateEditorGroup group
            val maxEnc = group.encodableRange?.endInclusive ?: Double.POSITIVE_INFINITY
            val minEnc = group.encodableRange?.start ?: Double.NEGATIVE_INFINITY
            val scaledZ = Array(cur.zAxis.size) { r ->
                Array(cur.zAxis[r].size) { c ->
                    (cur.zAxis[r][c] * factor).coerceIn(minEnc, maxEnc)
                }
            }
            group.copy(editedMap = Map3d(cur.xAxis.copyOf(), cur.yAxis.copyOf(), scaledZ))
        }
    }

    fun updateCapValueText(isFuelingGroup: Boolean, text: String) {
        updateEditorGroup(isFuelingGroup) { it.copy(capValueText = text) }
    }

    fun applyFillTable(isFuelingGroup: Boolean) {
        updateEditorGroup(isFuelingGroup) { group ->
            val v = group.capValueText.parseDecimalOrNull()?.takeIf { it.isFinite() }
                ?: return@updateEditorGroup group
            val cur = group.editedMap ?: return@updateEditorGroup group
            val clamped = group.encodableRange?.let { v.coerceIn(it.start, it.endInclusive) } ?: v
            val filledZ = Array(cur.zAxis.size) { r ->
                Array(cur.zAxis[r].size) { clamped }
            }
            group.copy(editedMap = Map3d(cur.xAxis.copyOf(), cur.yAxis.copyOf(), filledZ))
        }
    }

    fun updateEditedMap(isFuelingGroup: Boolean, updated: Map3d) {
        updateEditorGroup(isFuelingGroup) { group ->
            val origMap = group.activePair?.second ?: return@updateEditorGroup group
            // Always preserve original BIN axes so writes are strictly Z-only.
            group.copy(editedMap = Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), updated.zAxis))
        }
    }

    fun requestTableWrite(
        isFuelingGroup: Boolean,
        writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()
    ) {
        val group = if (isFuelingGroup) _uiState.value.fuelingEditor else _uiState.value.protectionEditor
        val (def, origMap) = group.activePair ?: return
        val edited = group.editedMap ?: return
        val mapToWrite = if (group.isScalar) {
            val v = group.scalarText.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return
            Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), arrayOf(arrayOf(v)))
        } else {
            Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), edited.zAxis)
        }
        _uiState.update {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.TableMap(
                    title = writeTarget.writeQuestion(def.tableName),
                    message = "Write updated ${def.tableName} values to the draft BIN? Axes remain untouched.",
                    isFuelingGroup = isFuelingGroup,
                    definition = def,
                    map = mapToWrite
                )
            )
        }
    }

    // ── Intake temperature ────────────────────────────────────────────────

    fun updateIntakeTempPeakLoad(text: String) {
        updateIntakeTemp { it.copy(peakLoadText = text) }
        refreshIntakeTemp(intakeTempFiles)
    }

    fun setIntakeTempTableIncluded(tableName: String, included: Boolean) {
        updateIntakeTemp { it.copy(leftOut = if (included) it.leftOut - tableName else it.leftOut + tableName) }
        // The load the others ask for rests on the filling curve that will be in the file.
        if (tableName == _uiState.value.intakeTemp.result?.fwftbrta?.definition?.tableName) refreshIntakeTemp(intakeTempFiles)
    }

    /** Works the proposal out again from the open file and [files]; the files are only read again when they change. */
    fun refreshIntakeTemp(files: List<File>) {
        intakeTempFiles = files
        val generation = intakeTempGeneration.incrementAndGet()
        intakeTempJob?.cancel()
        val state = _uiState.value
        val calibration = session.calibration.state.value
        val source = calibration.mapSource
        if (calibration.tables.isEmpty() || source == null || !state.intakeTemp.validPeakLoad) {
            updateIntakeTemp { it.copy(result = null, failure = null, isAnalyzing = false) }
            return
        }
        val peak = state.intakeTemp.peakLoadText.parseDecimalOrNull()
        updateIntakeTemp { it.copy(isAnalyzing = true) }
        intakeTempJob = viewModelScope.launch {
            var failure: String? = null
            val result = try {
                val key = files.map { it to it.lastModified() } + state.hack5120
                val rows = intakeTempRows?.takeIf { it.first == key }?.second
                    ?: session.logs.loadIntakeTempRows(files, state.hack5120).also { intakeTempRows = key to it }
                val fueling = session.settings.primaryFuelingSettings.value
                val bin = withContext(session.dispatchers.io) { source.readBytes() }
                val snapshot = EcuCalibrationSnapshot.fromMapList(
                    mapList = calibration.tables,
                    platform = session.context.family,
                    label = calibration.binFile?.name.orEmpty(),
                    binFile = calibration.binFile,
                    displacementLiters = fueling.displacement,
                    cylinders = fueling.numCylinders,
                    hack5120 = state.hack5120,
                    selectedMaps = session.calibration.selectedMapAssignments()
                )
                val tables = IntakeTempTables.resolve(calibration.tables, session.calibration.findMap(CalibrationMapSlot.KFLDRL), bin)
                val correctFilling = tables.fwftbrta?.first?.tableName !in state.intakeTemp.leftOut
                IntakeTempCalibrator.analyze(snapshot, tables, rows, peak, correctFilling) { definition, value -> session.binWriter.storedValue(definition.zAxis, value) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: e::class.simpleName
                null
            }
            if (generation == intakeTempGeneration.get()) updateIntakeTemp { it.copy(result = result, failure = failure, isAnalyzing = false) }
        }
    }

    fun requestIntakeTempWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val tables = _uiState.value.intakeTemp.toWrite.ifEmpty { return }
        val names = tables.joinToString(" + ") { it.definition.tableName }
        _uiState.update {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.IntakeTemp(
                    title = writeTarget.writeQuestion(names),
                    message = tables.joinToString(", ", "Write ", " to the draft BIN? Axes remain untouched.") { t -> "${t.changedCells} ${t.definition.tableName} cell(s)" },
                    batch = tables.map { t -> t.definition to t.proposed }
                )
            )
        }
    }

    fun clearIntakeTempSuccessOutcome() =
        updateIntakeTemp { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }

    private fun updateIntakeTemp(mutate: (IntakeTempUiState) -> IntakeTempUiState) =
        _uiState.update { it.copy(intakeTemp = mutate(it.intakeTemp)) }

    // ── Write Dialog Confirmation & Toast Cleanup ─────────────────────────

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        return when (pending) {
            is Me7ProtectionPendingWrite.MapSensor -> {
                val outcome = session.binWriter.writeBatchToDraft(pending.batch)
                _uiState.update { it.copy(mapSensorWriteOutcome = outcome) }
                outcome
            }
            is Me7ProtectionPendingWrite.TableMap -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map)
                updateEditorGroup(pending.isFuelingGroup) { it.copy(writeOutcome = outcome) }
                outcome
            }
            is Me7ProtectionPendingWrite.IntakeTemp -> {
                val outcome = session.binWriter.writeBatchToDraft(pending.batch)
                updateIntakeTemp { it.copy(writeOutcome = outcome) }
                outcome
            }
        }
    }

    fun clearMapSensorSuccessOutcome() {
        _uiState.update {
            if (it.mapSensorWriteOutcome is BinWriteOutcome.Success) it.copy(mapSensorWriteOutcome = null) else it
        }
    }

    fun clearEditorSuccessOutcome(isFuelingGroup: Boolean) {
        updateEditorGroup(isFuelingGroup) {
            if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it
        }
    }

    override fun close() {
        intakeTempGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    // ── Internal Projection ───────────────────────────────────────────────

    private fun updateEditorGroup(
        isFuelingGroup: Boolean,
        mutate: (Me7EditorGroupState) -> Me7EditorGroupState
    ) {
        synchronized(stateLock) {
            _uiState.update { current ->
                if (isFuelingGroup) current.copy(fuelingEditor = mutate(current.fuelingEditor))
                else current.copy(protectionEditor = mutate(current.protectionEditor))
            }
        }
    }

    private data class GroupProjectionSnap(
        val resolved: Map<Me7MapSpec, Pair<TableDefinition, Map3d>?>,
        val selectedSpec: Me7MapSpec,
        val sourceChanged: Boolean,
        val activeMapCopy: Map3d?,
        val activeScalarText: String,
        val encodableRange: ClosedFloatingPointRange<Double>?
    )

    private fun computeGroupSnapLocked(
        group: Me7EditorGroupState,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean,
        isFuelingGroup: Boolean
    ): GroupProjectionSnap {
        val resolved = group.specs.associateWith { Me7ProtectionMaps.resolve(mapList, it, hack5120) }
        val wasInit = if (isFuelingGroup) fuelingInitialized else protectionInitialized
        val selectedSpec = if (!wasInit) {
            val picked = group.specs.firstOrNull { resolved[it] != null } ?: group.specs.first()
            if (resolved.values.any { it != null }) {
                if (isFuelingGroup) fuelingInitialized = true else protectionInitialized = true
            }
            picked
        } else group.selectedSpec

        val activePair = resolved[selectedSpec]
        val prevSource = if (isFuelingGroup) lastFuelingSourceMap else lastProtectionSourceMap
        val sourceChanged = activePair?.second != prevSource || (activePair != null && group.editedMap == null)
        if (isFuelingGroup) lastFuelingSourceMap = activePair?.second else lastProtectionSourceMap = activePair?.second

        return GroupProjectionSnap(
            resolved = resolved,
            selectedSpec = selectedSpec,
            sourceChanged = sourceChanged,
            activeMapCopy = activePair?.second?.let { Map3d(it) },
            activeScalarText = formatScalar(activePair?.second),
            encodableRange = activePair?.first?.zAxis?.let { session.binWriter.encodableRange(it) }
        )
    }

    private fun applyGroupSnap(group: Me7EditorGroupState, snap: GroupProjectionSnap): Me7EditorGroupState {
        val resetEditors = snap.sourceChanged || (snap.activeMapCopy != null && group.editedMap == null)
        return group.copy(
            resolvedBySpec = snap.resolved,
            selectedSpec = snap.selectedSpec,
            editedMap = if (resetEditors) snap.activeMapCopy?.let { Map3d(it) } else group.editedMap,
            scalarText = if (resetEditors) snap.activeScalarText else group.scalarText,
            encodableRange = snap.encodableRange
        )
    }

    private fun rebuildState(mutate: (Me7ProtectionUiState) -> Me7ProtectionUiState = { it }) {
        synchronized(stateLock) {
            val base = mutate(_uiState.value)
            val cal = session.calibration.state.value
            val mapList = cal.tables
            val hack5120 = base.hack5120
            val (dslgradPair, dslofsPair) = MapSensorWizard.resolveDslDefinitions(mapList)
            val binHint = Hack5120Mode.detectHintFromBin(mapList)
            val protSnap = computeGroupSnapLocked(base.protectionEditor, mapList, hack5120, isFuelingGroup = false)
            val fuelSnap = computeGroupSnapLocked(base.fuelingEditor, mapList, hack5120, isFuelingGroup = true)

            _uiState.update { prev ->
                val mutated = mutate(prev)
                val v1 = mutated.v1Text.parseDecimalOrNull()
                val p1 = mutated.p1Text.parseDecimalOrNull()
                val v2 = mutated.v2Text.parseDecimalOrNull()
                val p2 = mutated.p2Text.parseDecimalOrNull()
                val calcResult = if (v1 != null && p1 != null && v2 != null && p2 != null) {
                    runCatching { MapSensorWizard.calculate(v1, p1, v2, p2, mutated.hack5120) }.getOrNull()
                } else null
                mutated.copy(
                    binLoaded = cal.binLoaded,
                    calibrationKey = calibrationKey(cal, hack5120),
                    dslgradPair = dslgradPair,
                    dslofsPair = dslofsPair,
                    binHint = binHint,
                    calcResult = calcResult,
                    protectionEditor = applyGroupSnap(mutated.protectionEditor, protSnap),
                    fuelingEditor = applyGroupSnap(mutated.fuelingEditor, fuelSnap)
                )
            }
        }
    }

    private fun projectStateLocked(state: Me7ProtectionUiState): Me7ProtectionUiState {
        val cal = session.calibration.state.value
        val mapList = cal.tables
        val hack5120 = state.hack5120
        val (dslgradPair, dslofsPair) = MapSensorWizard.resolveDslDefinitions(mapList)
        val binHint = Hack5120Mode.detectHintFromBin(mapList)
        val v1 = state.v1Text.parseDecimalOrNull()
        val p1 = state.p1Text.parseDecimalOrNull()
        val v2 = state.v2Text.parseDecimalOrNull()
        val p2 = state.p2Text.parseDecimalOrNull()
        val calcResult = if (v1 != null && p1 != null && v2 != null && p2 != null) {
            runCatching { MapSensorWizard.calculate(v1, p1, v2, p2, hack5120) }.getOrNull()
        } else null
        val protSnap = computeGroupSnapLocked(state.protectionEditor, mapList, hack5120, isFuelingGroup = false)
        val fuelSnap = computeGroupSnapLocked(state.fuelingEditor, mapList, hack5120, isFuelingGroup = true)
        return state.copy(
            binLoaded = cal.binLoaded,
            calibrationKey = calibrationKey(cal, hack5120),
            dslgradPair = dslgradPair,
            dslofsPair = dslofsPair,
            binHint = binHint,
            calcResult = calcResult,
            protectionEditor = applyGroupSnap(state.protectionEditor, protSnap),
            fuelingEditor = applyGroupSnap(state.fuelingEditor, fuelSnap)
        )
    }

    private fun calibrationKey(cal: CalibrationState, hack5120: Boolean): List<Any?> =
        listOf(cal.mapSource, cal.readCommit, cal.tables.size, cal.mapSelectionVersion, hack5120)

    private fun formatScalar(map: Map3d?): String {
        val v = map?.zAxis?.firstOrNull()?.firstOrNull() ?: return ""
        return String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
    }
}
