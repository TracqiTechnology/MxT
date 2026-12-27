package ui.screens.me7maps

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.MapSensorPoints
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.MapSensorScalingResult
import domain.model.me7.MapSensorWizard
import domain.model.me7.MapSensorWizard.MapSensorPill
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.port.BinWriteOutcome
import domain.session.CarSession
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
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import ui.screens.configuration.saveHardware
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Groups exposed in `Tools -> Limit Maps`. */
enum class LimitMapsGroup(val label: String, val tagSuffix: String) {
    PROTECTION("Boost & Protection", "protection"),
    FUELING("WOT Fueling", "fueling")
}

/** Pending confirmation dialog for ME7 MAP sensor wizard or Limit Maps table/scalar writes. */
sealed interface Me7ProtectionPendingWrite {
    val target: WriteTarget
    val title: String
    val message: String

    data class MapSensor(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val batch: List<Pair<TableDefinition, Map3d>>
    ) : Me7ProtectionPendingWrite

    data class TableMap(
        override val target: WriteTarget,
        override val title: String,
        override val message: String,
        val isFuelingGroup: Boolean,
        val definition: TableDefinition,
        val map: Map3d
    ) : Me7ProtectionPendingWrite
}

/** Per-group editor state (Boost & Protection vs WOT Fueling) in `Tools -> Limit Maps`. */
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

/**
 * Immutable UI state shared by [Me7ProtectionScreen] (`Air Model -> MAP Sensor`) and
 * [LimitMapsScreen] (`Tools -> Limit Maps`).
 */
data class Me7ProtectionUiState(
    val selectedTab: Int = 0,
    val selectedLimitGroup: LimitMapsGroup = LimitMapsGroup.PROTECTION,
    val hack5120: Boolean = false,
    val binLoaded: Boolean = false,
    val currentRevLabel: String? = null,
    // MAP Sensor calculator
    val dslgradPair: Pair<TableDefinition, Map3d>? = null,
    val dslofsPair: Pair<TableDefinition, Map3d>? = null,
    val binHint: String? = null,
    val selectedPill: MapSensorPill? = MapSensorPill.STOCK,
    val v1Text: String = String.format(Locale.ROOT, "%.2f", MapSensorPill.STOCK.v1),
    val p1Text: String = String.format(Locale.ROOT, "%.2f", MapSensorPill.STOCK.p1Hpa),
    val v2Text: String = String.format(Locale.ROOT, "%.2f", MapSensorPill.STOCK.v2),
    val p2Text: String = String.format(Locale.ROOT, "%.2f", MapSensorPill.STOCK.p2Hpa),
    val calcResult: MapSensorScalingResult? = null,
    val mapSensorChanged: Boolean = false,
    val mapSensorRefusalReason: String? = null,
    val mapSensorWriteOutcome: BinWriteOutcome? = null,
    /** Set when the sensor could not be saved to the car. */
    val hardwareError: String? = null,
    // Limit Maps editor groups (12 maps; KFTARX and KFMIZUFIL live on their dedicated pages)
    val protectionEditor: Me7EditorGroupState = Me7EditorGroupState(
        specs = Me7ProtectionMaps.LIMIT_MAP_SPECS.filter { !it.isFuelingGroup }
    ),
    val fuelingEditor: Me7EditorGroupState = Me7EditorGroupState(
        specs = Me7ProtectionMaps.LIMIT_MAP_SPECS.filter { it.isFuelingGroup }
    ),
    val pendingWrite: Me7ProtectionPendingWrite? = null
) {
    val selectedPresetIdx: Int? get() = selectedPill?.ordinal
}

/**
 * Presentation ViewModel for ME7 MAP Sensor Linearization (`DSLGRAD`/`DSLOFS`) and
 * `Tools -> Limit Maps` — scoped to [CarSession].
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
    private var lastMapSensorSource: Pair<File?, Pair<Double, Double>?>? = null
    /** The four points are still the file's own sensor, not typed or picked. */
    private var pointsFromFile = false
    private var pointsHack5120 = false
    /** The car's sensor the four points were last set from. */
    private var sensorOnCar: MapSensorPoints? = null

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
            session.settings.hardware.collect {
                if (it.mapSensor != sensorOnCar) rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { enabled ->
                rebuildState { it.copy(hack5120 = enabled) }
            }
        }
    }

    fun setInitialTab(tab: Int) {
        val clamped = tab.coerceIn(0, 2)
        updateState {
            it.copy(
                selectedTab = clamped,
                selectedLimitGroup = if (clamped == 2) LimitMapsGroup.FUELING else LimitMapsGroup.PROTECTION
            )
        }
    }

    fun selectTab(tab: Int) = setInitialTab(tab)

    fun selectLimitGroup(group: LimitMapsGroup) {
        updateState {
            it.copy(
                selectedLimitGroup = group,
                selectedTab = if (group == LimitMapsGroup.FUELING) 2 else 1
            )
        }
    }

    fun setHack5120(enabled: Boolean) {
        session.settings.setHack5120(enabled)
        rebuildState { it.copy(hack5120 = enabled) }
    }

    // ── MAP Sensor Calculator ─────────────────────────────────────────────

    fun selectMapPill(pill: MapSensorPill) {
        pointsFromFile = false
        saveSensor(pill.points())
        rebuildState { it.showing(pill.points()) }
    }

    fun selectMapPreset(index: Int) {
        val pill = MapSensorPill.entries.getOrNull(index) ?: return
        selectMapPill(pill)
    }

    fun updateV1(value: String) = typedPoint { it.copy(v1Text = value, selectedPill = null) }
    fun updateP1(value: String) = typedPoint { it.copy(p1Text = value, selectedPill = null) }
    fun updateV2(value: String) = typedPoint { it.copy(v2Text = value, selectedPill = null) }
    fun updateP2(value: String) = typedPoint { it.copy(p2Text = value, selectedPill = null) }

    private fun typedPoint(change: (Me7ProtectionUiState) -> Me7ProtectionUiState) {
        pointsFromFile = false
        rebuildState(change)
        // Points that make a line are the car's sensor; anything else is still being typed.
        typedSensor(_uiState.value)?.takeIf { it.v2 > it.v1 && it.p1Hpa >= 0.0 && it.p2Hpa > it.p1Hpa }?.let(::saveSensor)
    }

    private fun saveSensor(sensor: MapSensorPoints) {
        val error = session.settings.saveHardware { it.copy(mapSensor = sensor) }
        updateState { it.copy(hardwareError = error) }
    }

    private fun typedSensor(state: Me7ProtectionUiState): MapSensorPoints? {
        val v1 = state.v1Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val p1 = state.p1Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val v2 = state.v2Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val p2 = state.p2Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        return MapSensorPoints(v1, p1, v2, p2)
    }

    private fun Me7ProtectionUiState.showing(sensor: MapSensorPoints) = copy(
        selectedPill = sensor.pill(),
        v1Text = formatVolts(sensor.v1),
        p1Text = formatPressure(sensor.p1Hpa),
        v2Text = formatVolts(sensor.v2),
        p2Text = formatPressure(sensor.p2Hpa)
    )

    /** Two decimals, unless the car's value has more. */
    private fun formatVolts(volts: Double): String =
        String.format(Locale.ROOT, "%.2f", volts).takeIf { it.toDouble() == volts } ?: volts.toString()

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
        updateState {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.MapSensor(
                    target = writeTarget,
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

    // ── Limit Maps Editors ────────────────────────────────────────────────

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
        updateState {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.TableMap(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(def.tableName),
                    message = "Write updated ${def.tableName} values to the draft BIN? Axes remain untouched.",
                    isFuelingGroup = isFuelingGroup,
                    definition = def,
                    map = mapToWrite
                )
            )
        }
    }

    // ── Write Dialog Confirmation & Toast Cleanup ─────────────────────────

    fun dismissWrite() {
        updateState { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        updateState { it.copy(pendingWrite = null) }
        return when (pending) {
            is Me7ProtectionPendingWrite.MapSensor -> {
                val outcome = session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
                updateState { it.copy(mapSensorWriteOutcome = outcome) }
                outcome
            }
            is Me7ProtectionPendingWrite.TableMap -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map, asked = pending.target)
                updateEditorGroup(pending.isFuelingGroup) { it.copy(writeOutcome = outcome) }
                outcome
            }
        }
    }

    fun clearMapSensorSuccessOutcome() {
        updateState {
            if (it.mapSensorWriteOutcome is BinWriteOutcome.Success) it.copy(mapSensorWriteOutcome = null) else it
        }
    }

    fun clearEditorSuccessOutcome(isFuelingGroup: Boolean) {
        updateEditorGroup(isFuelingGroup) {
            if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it
        }
    }

    override fun close() {
        viewModelScope.cancel()
    }

    // ── Internal Projection ───────────────────────────────────────────────

    /** Waits for a rebuild under way: it would store the state it read before this change, and lose the change. */
    private fun updateState(change: (Me7ProtectionUiState) -> Me7ProtectionUiState) {
        synchronized(stateLock) { _uiState.update(change) }
    }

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
            val next = projectStateLocked(mutate(_uiState.value))
            _uiState.value = next
        }
    }

    private fun projectStateLocked(state: Me7ProtectionUiState): Me7ProtectionUiState {
        val cal = session.calibration.state.value
        val mapList = cal.tables
        val hack5120 = state.hack5120
        val (dslgradPair, dslofsPair) = MapSensorWizard.resolveDslDefinitions(mapList)
        val binHint = Hack5120Mode.detectHintFromBin(mapList)
        val currentRevLabel = session.workspace.openBinRevision()?.let(::revLabel)

        val dslRawKey: Pair<File?, Pair<Double, Double>?> =
            cal.mapSource to (if (dslgradPair != null && dslofsPair != null) {
                MapSensorWizard.ecuDslgrad(dslgradPair) to MapSensorWizard.ecuDslofs(dslofsPair)
            } else null)

        var working = state
        val sensor = session.settings.hardware.value.mapSensor
        if (sensor != sensorOnCar) {
            sensorOnCar = sensor
            if (sensor == null) {
                // Back to what the file holds, read again below.
                lastMapSensorSource = null
                working = working.showing(MapSensorPill.STOCK.points())
            } else if (typedSensor(working) != sensor) {
                working = working.showing(sensor)
            }
        }
        if (sensor != null) pointsFromFile = false
        // Only where the new setting makes the file a known sensor that it was not: the file is 5120 already. On
        // a stock file, turning it on starts the conversion, so the sensor shown stays and the ECU's values halve.
        val rereadFor5120 = pointsFromFile && pointsHack5120 != hack5120 &&
            dslgradPair != null && dslofsPair != null &&
            MapSensorWizard.matchingPill(dslgradPair, dslofsPair, hack5120) != null &&
            MapSensorWizard.matchingPill(dslgradPair, dslofsPair, pointsHack5120) == null
        if (sensor == null && dslgradPair != null && dslofsPair != null && (dslRawKey != lastMapSensorSource || rereadFor5120)) {
            lastMapSensorSource = dslRawKey
            pointsFromFile = true
            pointsHack5120 = hack5120
            val matched = MapSensorWizard.matchingPill(dslgradPair, dslofsPair, hack5120)
            working = if (matched != null) {
                working.copy(
                    selectedPill = matched,
                    v1Text = String.format(Locale.ROOT, "%.2f", matched.v1),
                    p1Text = formatPressure(matched.p1Hpa),
                    v2Text = String.format(Locale.ROOT, "%.2f", matched.v2),
                    p2Text = formatPressure(matched.p2Hpa)
                )
            } else {
                val (physSlope, physOfs) = MapSensorWizard.physicalCurveFromBin(dslgradPair, dslofsPair, hack5120)
                val v1 = 0.40
                val v2 = 4.65
                val p1 = (physSlope * v1 + physOfs).coerceAtLeast(0.0)
                val p2 = physSlope * v2 + physOfs
                if (p2 > p1) {
                    working.copy(
                        selectedPill = null,
                        v1Text = String.format(Locale.ROOT, "%.2f", v1),
                        p1Text = formatPressure(p1),
                        v2Text = String.format(Locale.ROOT, "%.2f", v2),
                        p2Text = formatPressure(p2)
                    )
                } else {
                    working
                }
            }
        } else if (dslgradPair == null || dslofsPair == null) {
            lastMapSensorSource = null
        }

        val v1 = working.v1Text.parseDecimalOrNull()
        val p1 = working.p1Text.parseDecimalOrNull()
        val v2 = working.v2Text.parseDecimalOrNull()
        val p2 = working.p2Text.parseDecimalOrNull()
        val calcResult = if (v1 != null && p1 != null && v2 != null && p2 != null) {
            runCatching { MapSensorWizard.calculate(v1, p1, v2, p2, hack5120) }.getOrNull()
        } else null

        val mapSensorChanged = if (cal.binLoaded && dslgradPair != null && dslofsPair != null && calcResult != null) {
            val (gradWriteVal, ofsWriteVal) = MapSensorWizard.writeValuesForDefinitions(calcResult, dslgradPair.first, dslofsPair.first)
            val gradTol = (MapSensorWizard.linearZSlope(dslgradPair.first) ?: 0.015625) * 0.5
            val ofsTol = (MapSensorWizard.linearZSlope(dslofsPair.first) ?: 0.0390625) * 0.5
            val gradDiff = abs(gradWriteVal - dslgradPair.second.zAxis[0][0])
            val ofsDiff = abs(ofsWriteVal - dslofsPair.second.zAxis[0][0])
            gradDiff > gradTol || ofsDiff > ofsTol
        } else false

        val mapSensorRefusalReason = when {
            !cal.binLoaded -> "No BIN loaded"
            dslgradPair == null -> "DSLGRAD is not in this definition"
            dslofsPair == null -> "DSLOFS is not in this definition"
            calcResult == null -> "V2 must exceed V1 and P2 must exceed P1"
            else -> null
        }

        val protSnap = computeGroupSnapLocked(working.protectionEditor, mapList, hack5120, isFuelingGroup = false)
        val fuelSnap = computeGroupSnapLocked(working.fuelingEditor, mapList, hack5120, isFuelingGroup = true)

        return working.copy(
            binLoaded = cal.binLoaded,
            currentRevLabel = currentRevLabel,
            dslgradPair = dslgradPair,
            dslofsPair = dslofsPair,
            binHint = binHint,
            calcResult = calcResult,
            mapSensorChanged = mapSensorChanged,
            mapSensorRefusalReason = mapSensorRefusalReason,
            protectionEditor = applyGroupSnap(working.protectionEditor, protSnap),
            fuelingEditor = applyGroupSnap(working.fuelingEditor, fuelSnap)
        )
    }

    private fun formatScalar(map: Map3d?): String {
        val v = map?.zAxis?.firstOrNull()?.firstOrNull() ?: return ""
        return String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
    }

    private fun formatPressure(hpa: Double): String {
        val rounded2 = String.format(Locale.ROOT, "%.2f", hpa)
        return if (rounded2.endsWith("0") && !rounded2.endsWith(".00")) {
            rounded2.dropLast(1)
        } else if (rounded2.endsWith(".00")) {
            String.format(Locale.ROOT, "%.1f", hpa)
        } else {
            rounded2
        }
    }
}
