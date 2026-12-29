package ui.screens.me7maps

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.CarHardware
import data.project.MapSensorConstants
import data.project.MapSensorPoints
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.LOWEST_MAP_SENSOR_RANGE_MBAR
import domain.model.me7.MapSensorScalingResult
import domain.model.me7.MapSensorWizard
import domain.model.me7.carMapSensorConstants
import domain.model.me7.knownMapSensorRange
import domain.model.me7.mapSensorPointsForRange
import domain.model.me7.sensorUnitsPerEcuUnit
import domain.model.me7.shownMapSensorRange
import domain.model.me7.withMapSensorPoints
import domain.model.me7.withMapSensorRange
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

/** A field of the MAP Sensor page. */
enum class MapSensorField { RANGE, V1, P1, V2, P2, DSLGRAD, DSLOFS }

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
    // MAP Sensor: the car's range and points, and the two constants, each as its field shows it
    val dslgradPair: Pair<TableDefinition, Map3d>? = null,
    val dslofsPair: Pair<TableDefinition, Map3d>? = null,
    val binHint: String? = null,
    /** Why DSLGRAD or DSLOFS cannot be edited. */
    val missingConstants: List<String> = emptyList(),
    val rangeText: String = "",
    val v1Text: String = "",
    val p1Text: String = "",
    val v2Text: String = "",
    val p2Text: String = "",
    val dslgradText: String = "",
    val dslofsText: String = "",
    /** The fields that hold something typed over what the level above gives. */
    val typedFields: Set<MapSensorField> = emptySet(),
    /** What a write would put in the file, each null when nothing says it. */
    val constants: MapSensorConstants = MapSensorConstants(),
    /** [constants] as the file would then hold them: the writer's own encoding of each, in the ECU's units. */
    val storedConstants: MapSensorConstants = MapSensorConstants(),
    val calcResult: MapSensorScalingResult? = null,
    val pointsLine: List<Pair<Double, Double>> = emptyList(),
    /** The constants a write would change, by name. */
    val changedConstants: List<String> = emptyList(),
    val mapSensorRefusalReason: String? = null,
    val mapSensorWriteOutcome: BinWriteOutcome? = null,
    /** Write was pressed with no value changed. */
    val nothingToWrite: Boolean = false,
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
    val mapSensorChanged: Boolean get() = changedConstants.isNotEmpty()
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
    /** The file's own line as two points, and the 5120 setting it was read under. */
    private var filePoints: MapSensorPoints? = null
    private var pointsHack5120 = false
    /** The car's sensor as the fields were last shown, and what is being typed over it. */
    private var sensorOnCar: CarSensor = carSensor()
    private val drafts = mutableMapOf<MapSensorField, String>()

    private data class CarSensor(val range: Double?, val points: MapSensorPoints?, val constants: MapSensorConstants?)

    private fun carSensor(): CarSensor = session.settings.hardware.value.let {
        CarSensor(it.mapSensorRangeMbar, it.mapSensor, it.mapSensorConstants)
    }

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
                if (carSensor() != sensorOnCar) rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { enabled ->
                // What was typed into a constant was typed for the other scale.
                synchronized(stateLock) {
                    if (_uiState.value.hack5120 != enabled) {
                        drafts.remove(MapSensorField.DSLGRAD)
                        drafts.remove(MapSensorField.DSLOFS)
                    }
                }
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

    // ── MAP Sensor ────────────────────────────────────────────────────────

    /** A range typed: the known sensor's points come with it, and typed points and constants go. */
    fun updateRange(value: String) {
        typed(MapSensorField.RANGE, value)
        val range = value.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return
        save(drop = MapSensorField.entries - MapSensorField.RANGE) { it.withMapSensorRange(range) }
    }

    fun updateV1(value: String) = updatePoint(MapSensorField.V1, value)
    fun updateP1(value: String) = updatePoint(MapSensorField.P1, value)
    fun updateV2(value: String) = updatePoint(MapSensorField.V2, value)
    fun updateP2(value: String) = updatePoint(MapSensorField.P2, value)

    private fun updatePoint(field: MapSensorField, value: String) {
        drafts.remove(MapSensorField.DSLGRAD)
        drafts.remove(MapSensorField.DSLOFS)
        drafts.remove(MapSensorField.RANGE)
        typed(field, value)
        // Points that make a line are the car's sensor; anything else is still being typed.
        val points = typedPoints(_uiState.value)?.takeIf { it.makesALine } ?: return
        val fileRange = filePoints?.let(::knownMapSensorRange)
        save(drop = listOf(MapSensorField.DSLGRAD, MapSensorField.DSLOFS)) { it.withMapSensorPoints(points, fileRange) }
    }

    fun updateDslgrad(value: String) = updateConstant(MapSensorField.DSLGRAD, value)
    fun updateDslofs(value: String) = updateConstant(MapSensorField.DSLOFS, value)

    private fun updateConstant(field: MapSensorField, value: String) {
        typed(field, value)
        val gradient = field == MapSensorField.DSLGRAD
        val number = value.parseDecimalOrNull()?.takeIf { it.isFinite() && (!gradient || it > 0.0) }
        // Still being typed. A cleared field leaves nothing typed on the car.
        if (number == null && value.isNotBlank()) return
        val hack = session.settings.hack5120.value
        // What the level above gives, typed back, is nothing typed.
        val state = _uiState.value
        val points = carMapSensorConstants(session.settings.hardware.value.copy(mapSensorConstants = null), hack)
        val file = fileConstants(state.dslgradPair, state.dslofsPair, hack)
        val given = if (gradient) points.dslgradHpaPerV ?: file.dslgradHpaPerV else points.dslofsHpa ?: file.dslofsHpa
        val stored = number?.takeUnless { given != null && format(it) == format(given) }
            ?.times(sensorUnitsPerEcuUnit(hack))
        save(drop = emptyList()) { hardware ->
            val old = hardware.mapSensorConstants ?: MapSensorConstants()
            val new = if (gradient) old.copy(dslgradHpaPerV = stored) else old.copy(dslofsHpa = stored)
            hardware.copy(mapSensorConstants = new.takeUnless { it == MapSensorConstants() })
        }
    }

    /** The file's own constants. A file line shown while 5120 is being turned on is halved with it. */
    private fun fileConstants(
        gradient: Pair<TableDefinition, Map3d>?,
        offset: Pair<TableDefinition, Map3d>?,
        hack5120: Boolean,
    ): MapSensorConstants {
        val points = filePoints?.takeIf { gradient != null && offset != null && pointsHack5120 != hack5120 }
        if (points != null) {
            val result = MapSensorWizard.calculate(points.v1, points.p1Hpa, points.v2, points.p2Hpa, hack5120)
            return MapSensorConstants(result.ecuDslgradHpaPerV, result.ecuDslofsHpa)
        }
        return MapSensorConstants(gradient?.let(MapSensorWizard::ecuDslgrad), offset?.let(MapSensorWizard::ecuDslofs))
    }

    /** Takes DSLGRAD and DSLOFS back to what the points give. */
    fun resetConstants() {
        drafts.remove(MapSensorField.DSLGRAD)
        drafts.remove(MapSensorField.DSLOFS)
        save(drop = emptyList()) { it.copy(mapSensorConstants = null) }
    }

    private fun typed(field: MapSensorField, value: String) {
        synchronized(stateLock) { drafts[field] = value }
        rebuildState { it.copy(mapSensorWriteOutcome = null, nothingToWrite = false) }
    }

    private fun save(drop: List<MapSensorField>, change: (CarHardware) -> CarHardware) {
        synchronized(stateLock) {
            drop.forEach(drafts::remove)
            // Ours: the fields being typed stay as they are when the collector sees it.
            sensorOnCar = change(session.settings.hardware.value).let {
                CarSensor(it.mapSensorRangeMbar, it.mapSensor, it.mapSensorConstants)
            }
        }
        val error = session.settings.saveHardware(change)
        rebuildState { it.copy(hardwareError = error) }
    }

    private val MapSensorPoints.makesALine get() = v2 > v1 && p1Hpa >= 0.0 && p2Hpa > p1Hpa

    private fun typedPoints(state: Me7ProtectionUiState): MapSensorPoints? {
        val v1 = state.v1Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val p1 = state.p1Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val v2 = state.v2Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        val p2 = state.p2Text.parseDecimalOrNull()?.takeIf { it.isFinite() } ?: return null
        return MapSensorPoints(v1, p1, v2, p2)
    }

    private fun format(value: Double): String = String.format(Locale.ROOT, "%.2f", value)

    /** Up to two decimals, unless the value has more. */
    private fun formatPoint(value: Double): String {
        val short = String.format(Locale.ROOT, "%.2f", value)
        return if (short.toDouble() == value) short.removeSuffix("0").removeSuffix("0").removeSuffix(".") else value.toString()
    }

    private fun formatVolts(volts: Double): String =
        String.format(Locale.ROOT, "%.2f", volts).takeIf { it.toDouble() == volts } ?: volts.toString()

    fun requestMapSensorWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val s = _uiState.value
        if (s.mapSensorRefusalReason != null) return
        val changes = sensorWrites(s).filter { it.changes }
        val batch = changes.map { it.batchEntry(it.written) }
        if (batch.isEmpty()) {
            // With nothing changed a write changes nothing: no draft is opened for it.
            updateState { it.copy(nothingToWrite = true, mapSensorWriteOutcome = null) }
            return
        }
        val hack = s.hack5120
        val gradDef = s.dslgradPair?.first
        val ofsDef = s.dslofsPair?.first
        val xdfIs5120Scaled = gradDef?.let(MapSensorWizard::is5120ScaledDslgrad) == true ||
            ofsDef?.let(MapSensorWizard::is5120ScaledDslofs) == true
        val scaleNote = when {
            hack && xdfIs5120Scaled -> "5120-hack (2x-scaled XDF — writing physical values to avoid double-halving)"
            xdfIs5120Scaled -> "stock scaling, but the XDF shows this sensor doubled: the ECU reads " + listOfNotNull(
                s.storedConstants.dslgradHpaPerV?.let { "DSLGRAD = %.3f".format(Locale.ROOT, it) },
                s.storedConstants.dslofsHpa?.let { "DSLOFS = %.3f".format(Locale.ROOT, it) },
            ).joinToString(", ")
            hack -> "5120-hack halved"
            else -> "native scaling"
        }
        val values = changes.joinToString(" and ") {
            val unit = if (it.definition == gradDef) "hPa/V" else "hPa"
            String.format(Locale.ROOT, "%s = %.3f %s", it.definition.tableName, it.stored, unit)
        }
        updateState {
            it.copy(
                pendingWrite = Me7ProtectionPendingWrite.MapSensor(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(it.changedConstants.joinToString(" + ")),
                    message = "Write $values ($scaleNote) to the draft BIN?",
                    batch = batch
                )
            )
        }
    }

    /** One constant as the shown line writes it, and as the file then holds it, both in the definition's units. */
    private class SensorWrite(
        val definition: TableDefinition,
        val file: Map3d,
        val written: Double,
        val stored: Double,
    ) {
        val changes: Boolean get() = stored != file.zAxis[0][0]
        fun batchEntry(value: Double) = definition to Map3d(file.xAxis.copyOf(), file.yAxis.copyOf(), arrayOf(arrayOf(value)))
    }

    private fun sensorWrites(state: Me7ProtectionUiState): List<SensorWrite> {
        val (slope, intercept) = state.constants
        // Each write reads its own constant of the two, so an unused zero stands in for one nothing says.
        val calc = MapSensorWizard.ofEcuConstants(slope ?: 0.0, intercept ?: 0.0, state.hack5120)
        fun entry(pair: Pair<TableDefinition, Map3d>?, value: (TableDefinition) -> Double) =
            pair?.let { (definition, map) ->
                val written = value(definition)
                SensorWrite(definition, map, written, session.binWriter.storedValue(definition.zAxis, written))
            }
        return listOfNotNull(
            entry(state.dslgradPair.takeIf { slope != null }) { MapSensorWizard.writeDslgrad(calc, it) },
            entry(state.dslofsPair.takeIf { intercept != null }) { MapSensorWizard.writeDslofs(calc, it) },
        )
    }

    /** Only the constants the shown line changes in the file. */
    private fun sensorBatch(state: Me7ProtectionUiState): List<Pair<TableDefinition, Map3d>> =
        sensorWrites(state).filter { it.changes }.map { it.batchEntry(it.written) }

    private fun storedConstants(state: Me7ProtectionUiState): MapSensorConstants {
        val writes = sensorWrites(state).associateBy { it.definition }
        val gradient = state.dslgradPair?.first
        val offset = state.dslofsPair?.first
        return MapSensorConstants(
            writes[gradient]?.let { it.stored / if (MapSensorWizard.is5120ScaledDslgrad(it.definition)) 2.0 else 1.0 },
            writes[offset]?.let { it.stored / if (MapSensorWizard.is5120ScaledDslofs(it.definition)) 2.0 else 1.0 },
        )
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
        val working = state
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

        // A change from elsewhere, Setup or another page, takes the place of what was being typed.
        val onCar = carSensor()
        if (onCar != sensorOnCar) {
            sensorOnCar = onCar
            drafts.clear()
        }
        // The same file with other values, or another file: nothing typed belongs to it.
        if (lastMapSensorSource != null && dslRawKey != lastMapSensorSource) drafts.clear()

        val pair = dslgradPair?.let { gradient -> dslofsPair?.let { offset -> gradient to offset } }
        if (pair != null) {
            val (gradient, offset) = pair
            // Only where the new setting makes the file a known sensor that it was not: the file is 5120 already. On
            // a stock file, turning it on starts the conversion, so the sensor shown stays and the ECU's values halve.
            val rereadFor5120 = pointsHack5120 != hack5120 &&
                MapSensorWizard.matchingPoints(gradient, offset, hack5120) != null &&
                MapSensorWizard.matchingPoints(gradient, offset, pointsHack5120) == null
            if (dslRawKey != lastMapSensorSource || rereadFor5120) {
                lastMapSensorSource = dslRawKey
                pointsHack5120 = hack5120
                filePoints = MapSensorWizard.matchingPoints(gradient, offset, hack5120) ?: run {
                    val (slope, intercept) = MapSensorWizard.physicalCurveFromBin(gradient, offset, hack5120)
                    val p1 = (slope * 0.40 + intercept).coerceAtLeast(0.0)
                    val p2 = slope * 4.65 + intercept
                    MapSensorPoints(0.40, p1, 4.65, p2).takeIf { p2 > p1 }
                }
            }
        } else {
            lastMapSensorSource = null
            filePoints = null
        }

        val hardware = session.settings.hardware.value
        val points = hardware.mapSensor ?: filePoints
        val range = shownMapSensorRange(hardware) ?: filePoints?.let(::knownMapSensorRange)
        val car = carMapSensorConstants(hardware, hack5120)
        val file = fileConstants(dslgradPair, dslofsPair, hack5120)
        val constants = MapSensorConstants(
            car.dslgradHpaPerV ?: file.dslgradHpaPerV,
            car.dslofsHpa ?: file.dslofsHpa,
        )
        // The line needs both; a write does not.
        val calcResult = constants.dslgradHpaPerV?.let { slope ->
            constants.dslofsHpa?.let { MapSensorWizard.ofEcuConstants(slope, it, hack5120) }
        }
        fun shown(field: MapSensorField, value: String?) = drafts[field] ?: value.orEmpty()
        val typedFields = typedFields(hardware, range)
        val projected = working.copy(
            binLoaded = cal.binLoaded,
            currentRevLabel = currentRevLabel,
            dslgradPair = dslgradPair,
            dslofsPair = dslofsPair,
            binHint = binHint,
            missingConstants = if (!cal.binLoaded) emptyList() else listOfNotNull(
                "DSLGRAD".takeIf { dslgradPair == null }, "DSLOFS".takeIf { dslofsPair == null },
            ).map { symbol ->
                cal.withheldDefinitions.firstOrNull { it.name.equals(symbol, ignoreCase = true) }
                    ?.let { "$symbol: ${it.reason}" } ?: "$symbol is not in this definition"
            },
            rangeText = shown(MapSensorField.RANGE, range?.let(::formatPoint)),
            v1Text = shown(MapSensorField.V1, points?.v1?.let(::formatVolts)),
            p1Text = shown(MapSensorField.P1, points?.p1Hpa?.let(::formatPoint)),
            v2Text = shown(MapSensorField.V2, points?.v2?.let(::formatVolts)),
            p2Text = shown(MapSensorField.P2, points?.p2Hpa?.let(::formatPoint)),
            dslgradText = shown(MapSensorField.DSLGRAD, constants.dslgradHpaPerV?.let(::format)),
            dslofsText = shown(MapSensorField.DSLOFS, constants.dslofsHpa?.let(::format)),
            typedFields = typedFields,
            constants = constants,
            calcResult = calcResult,
        )

        val refusal = refusal(projected)
        val pointsLine = typedPoints(projected)?.let { listOf(it.v1 to it.p1Hpa, it.v2 to it.p2Hpa) }.orEmpty()
        val changed = if (refusal != null) emptyList() else sensorBatch(projected).map { it.first.tableName }

        val protSnap = computeGroupSnapLocked(working.protectionEditor, mapList, hack5120, isFuelingGroup = false)
        val fuelSnap = computeGroupSnapLocked(working.fuelingEditor, mapList, hack5120, isFuelingGroup = true)

        return projected.copy(
            storedConstants = storedConstants(projected),
            pointsLine = pointsLine,
            changedConstants = changed,
            mapSensorRefusalReason = refusal,
            protectionEditor = applyGroupSnap(working.protectionEditor, protSnap),
            fuelingEditor = applyGroupSnap(working.fuelingEditor, fuelSnap)
        )
    }

    /** The fields that differ from what the level above gives: the file, then the range, then the points. */
    private fun typedFields(hardware: CarHardware, range: Double?): Set<MapSensorField> = buildSet {
        if (hardware.mapSensorRangeMbar != null &&
            hardware.mapSensorRangeMbar != filePoints?.let(::knownMapSensorRange)
        ) add(MapSensorField.RANGE)
        val own = hardware.mapSensor
        val given = range?.let(::mapSensorPointsForRange)
        if (own != null && own != given && own != filePoints) {
            if (own.v1 != given?.v1) add(MapSensorField.V1)
            if (own.p1Hpa != given?.p1Hpa) add(MapSensorField.P1)
            if (own.v2 != given?.v2) add(MapSensorField.V2)
            if (own.p2Hpa != given?.p2Hpa) add(MapSensorField.P2)
        }
        if (hardware.mapSensorConstants?.dslgradHpaPerV != null) add(MapSensorField.DSLGRAD)
        if (hardware.mapSensorConstants?.dslofsHpa != null) add(MapSensorField.DSLOFS)
        // What is typed and is no value yet.
        drafts.filterValues { it.parseDecimalOrNull() == null }.keys.forEach(::add)
    }

    /** Why the shown sensor cannot be written, or null. A missing constant is said on the page and written around. */
    private fun refusal(state: Me7ProtectionUiState): String? {
        if (!state.binLoaded) return "No BIN loaded"
        if (state.dslgradPair == null && state.dslofsPair == null) return "DSLGRAD and DSLOFS are not in this definition"
        val rangeText = drafts[MapSensorField.RANGE]
        if (rangeText != null && rangeText.parseDecimalOrNull()?.let { it >= LOWEST_MAP_SENSOR_RANGE_MBAR } != true) {
            return "Range in mbar, from 1000"
        }
        val points = typedPoints(state)
        if (MapSensorField.entries.any { it in drafts && it.ordinal in 1..4 } && (points == null || !points.makesALine)) {
            return "V2 above V1 · P2 above P1"
        }
        val gradientText = drafts[MapSensorField.DSLGRAD]
        if (gradientText != null && gradientText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 } == null) {
            return "DSLGRAD above 0"
        }
        val offsetText = drafts[MapSensorField.DSLOFS]
        if (offsetText != null && offsetText.parseDecimalOrNull()?.isFinite() != true) return "DSLOFS is not a number"
        if (state.constants.dslgradHpaPerV?.let { it <= 0.0 } == true) return "DSLGRAD above 0"
        for (write in sensorWrites(state).filter { it.changes }) {
            // A gradient of zero counts would read one pressure at every voltage.
            val zeroGradient = write.definition == state.dslgradPair?.first && write.stored <= 0.0
            val range = session.binWriter.encodableRange(write.definition.zAxis)
            if (zeroGradient || range != null && write.written !in range) {
                return "${write.definition.tableName} cannot be stored"
            }
        }
        return null
    }

    private fun formatScalar(map: Map3d?): String {
        val v = map?.zAxis?.firstOrNull()?.firstOrNull() ?: return ""
        return String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
    }
}
