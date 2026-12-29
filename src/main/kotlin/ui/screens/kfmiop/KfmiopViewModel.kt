package ui.screens.kfmiop

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.AxisRescaler
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.math.with
import domain.model.kfmirl.KfmiopFromKfmirl
import domain.model.kfmiop.Kfmiop
import domain.model.kfmiop.Me7TorqueSensorBaseline
import domain.model.me7.MapSensorWizard
import domain.model.me7.MonitorMap
import domain.model.me7.MonitorTable
import domain.model.me7.TorqueMonitor
import domain.model.me7.shownMapSensorRange
import domain.model.me7.withMapSensorRange
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.PlsolModelSettings
import domain.session.CarSession
import ecu.api.EcuPhysicsModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ui.components.parseDecimalOrNull
import ui.screens.kfzw.withStoredZ
import ui.components.MapCellCommit
import ui.components.valueAboveMaximumText
import ui.screens.kfmirl.KfmirlInputs
import ui.screens.kfmirl.KfmirlUiMapper
import ui.screens.kfmirl.KfmirlUiState
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** What the torque cells can hold: up to [max] percent, in [bits]-bit counts. */
data class TorqueEncoding(val max: Double, val bits: Int)

private const val MAX_LOAD_CEILING = "Max Load Ceiling"

/** A KFMIOP Signal Chain calculated from its logs, for this page to show and write. Load is on x, rpm on y. */
data class KfmiopHandoff(
    val map: Map3d,
    /** The file's KFMIOP it was calculated from: it stands only while the file holds this. */
    val source: Map3d,
    /** The engine speeds left as the file has them, because the load asked cannot be stored. */
    val keptRpm: List<Double>,
    /** The largest torque the map stores, where known. */
    val maximum: Double?,
    /** Signal Chain's log selection it was calculated from. */
    val logs: String,
)

/** The rows of [handoff] that keep the file's torque, and why; null where none does. */
fun keptRowsText(handoff: KfmiopHandoff, mapLabel: String): String? {
    if (handoff.keptRpm.isEmpty()) return null
    val rows = handoff.keptRpm.joinToString(", ") {
        if (it % 1.0 == 0.0) it.toLong().toString() else "%.2f".format(Locale.ROOT, it)
    }
    val above = handoff.maximum?.let { "above $mapLabel's maximum of ${"%.3f".format(Locale.ROOT, it)} %" }
        ?: "above what $mapLabel stores"
    val verb = if (handoff.keptRpm.size == 1) "keeps" else "keep"
    return "$rows rpm $verb the file's torque: the load asked is $above"
}

/**
 * Immutable UI state rendered by [KfmiopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `KfmiopPreferences`, `PlsolPreferences`,
 * `SharedAxisPreferences`, `ProfileManager`, `Med17LogParser`, or `CurrentProject`.
 */
data class KfmiopUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    val mapLabel: String = "KFMIOP",
    val hack5120: Boolean = false,
    val supportsMdnormScaling: Boolean = false,
    val usesAdaptiveVeModel: Boolean = false,
    val platformWriteBlockedReason: String? = null,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val storedRpmOnX: Boolean = false,
    val normalizedKfmiop: Map3d? = null,
    val isScalar: Boolean = false,
    val currentScalarValue: Double = 0.0,
    val editedScalarValue: String = "0.0",
    val scalarBoostPressureInput: String = "",
    val suggestedScalarLoad: Double? = null,
    val scalarOutputMap: Map3d? = null,
    val desiredMaxMapPressure: String = "2550.0",
    val desiredMaxBoostPressure: String = "2100.0",
    val mapSensorFromAirModel: Boolean = false,
    val mapSensorRangeMbar: Double? = null,
    val mapSensorPending: Boolean = false,
    val useMed17PlsolModel: Boolean = false,
    val med17Fupsrls: Double = 0.1037,
    val med17Pbrints: Double = 0.0,
    val loggedEnvelope: Kfmiop.LoggedEnvelopeSummary? = null,
    val mdnormPair: Pair<TableDefinition, Map3d>? = null,
    val currentMdnormNm: Double? = null,
    val targetMdnormText: String = "",
    val targetMdnormNm: Double? = null,
    val mdnormChanged: Boolean = false,
    val mdnormScale: Double = 1.0,
    val recommendedMdnormNm: Double = 0.0,
    val needsHigherMdnorm: Boolean = false,
    val kfmiopResult: Kfmiop? = null,
    val typedLoadAxis: Array<Double>? = null,
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val yAxisRescaleResult: AxisRescaler.RescaleResult? = null,
    val finalOutputKfmiop: Map3d? = null,
    val kfmiopCalculated: Map3d? = null,
    val kfmiopEdits: CellEdits? = null,
    val writableKfmiop: Map3d? = null,
    val publishedKfmiop: Map3d? = null,
    val atMaximumNotice: String? = null,
    val writeRefusal: String? = null,
    val torqueRefusal: String? = null,
    /** True once the user acted on KFMIOP target/MDNORM/scalar/axis in this open car. */
    val userEditedTarget: Boolean = false,
    /** True once the user acted on KFMIOP in this open car (target, MDNORM, max load, axis, or auto-fit). */
    val userActedOnKfmiop: Boolean = false,
    /** Signal Chain's staged map, used by its own write band. */
    val handoff: KfmiopHandoff? = null,
    val hasKfmirl: Boolean = true,
    val kfmirl: KfmirlUiState = KfmirlUiState(),
    /** KFMIOP as it would be written now, in the file's axis order; null when it stays as it is. */
    val kfmiopWrite: Pair<TableDefinition, Map3d>? = null,
    /** All synchronized MDNORM maps discovered in the active definition (e.g. Level-1/Level-2 on MED17). */
    val allMdnormPairs: List<Pair<TableDefinition, Map3d>> = emptyList(),
    /** Encodable maximum for target MDNORM, when known. */
    val mdnormMaxEncodableNm: Double = 2550.0,
    /** Raw torque-map cell encoding metadata for single-count tolerance / refusal checks. */
    val zEncoding: TorqueEncoding? = null,
    /** The torque monitoring maps beside what fits the KFMIOP in the file, where the family and the definition have them. */
    val monitor: List<MonitorTable> = emptyList(),
    val canWrite: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null,
    val monitorOutcomes: Map<MonitorMap, BinWriteOutcome> = emptyMap()
) {
    val actedOnKfmiop: Boolean get() = userActedOnKfmiop || mapSensorPending || kfmiopEdits != null || kfmirl.edits != null

    val kfmiopMapConfigured: Boolean get() = kfmiopPair != null
    val kfmiopMapName: String? get() = kfmiopPair?.first?.tableName
    val extrapolatedCount: Int get() = yAxisRescaleResult?.extrapolatedCount ?: 0
    /** The maps the page's one write is named after. */
    val writtenMaps: List<String>
        get() = listOfNotNull(if (isScalar) MAX_LOAD_CEILING else mapLabel, kfmirl.label.takeIf { kfmirl.isWritten || !canWrite && kfmirl.goesAlong })
    val totalCells: Int get() = yAxisRescaleResult?.totalCells ?: 0
}

/**
 * Pure domain-to-UI math & formatting helpers for [KfmiopViewModel].
 */
object KfmiopUiMapper {

    /**
     * The load a typed [pressure] stands for: [inFile], the one the file holds, where the page shows the two as the same
     * pressure. Working it out from the pressure would rescale the map by the rounding of the last write.
     */
    fun targetLoad(pressure: Double, inFile: Double, pressureToLoad: (Double) -> Double, loadToPressure: (Double) -> Double): Double =
        if (abs(loadToPressure(inFile) - pressure) <= 0.5) inFile else pressureToLoad(pressure)

    /** [map], on the axes of [definition], as the file reads back once it is written. */
    fun asStored(map: Map3d, definition: TableDefinition, storedValue: (AxisDefinition, Double) -> Double): Map3d =
        Kfmiop.asStored(map, definition, storedValue)

    fun atEncodableMaximum(map: Map3d, max: Double): Map3d =
        Kfmiop.capSingleCountAtMaximum(map, max).writableMap

    fun writtenAtMaximumNotice(map: Map3d, encoding: TorqueEncoding): String? {
        val above = map.zAxis.flatMap { row -> row.filter { it > encoding.max + 1e-9 } }
        if (above.isEmpty()) return null
        val shown = above.map { valueAboveMaximumText(it, encoding.max) }
        val value = if (shown.distinct().size == 1) "${shown.first()} %"
        else "up to ${valueAboveMaximumText(above.max(), encoding.max)} %"
        val cells = if (above.size == 1) "cell" else "cells"
        return "${above.size} $cells at $value written as ${"%.3f".format(Locale.ROOT, encoding.max)} %, " +
            "the ${encoding.bits}-bit maximum"
    }

    fun torqueAboveMaximumRefusal(map: Map3d, encoding: TorqueEncoding, mapLabel: String): String? {
        val max = encoding.max
        if (map.zAxis.none { row -> row.any { it > max + Kfmiop.TORQUE_SINGLE_COUNT_TOLERANCE } }) return null
        val cells = map.zAxis.indices.flatMap { r ->
            map.zAxis[r].indices.filter { map.zAxis[r][it] > max + 1e-9 }.map { c ->
                val rpm = map.yAxis[r]
                val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(Locale.ROOT, rpm)
                "($rpmText rpm, ${"%.1f".format(Locale.ROOT, map.xAxis[c])} % load) = " +
                    "${valueAboveMaximumText(map.zAxis[r][c], max)} %"
            }
        }
        return "Calculated $mapLabel torque exceeds the maximum encodable ${"%.3f".format(Locale.ROOT, max)} % " +
            "in ${cells.size} cell(s). $mapLabel torque is normalised to MDNORM, which sets the " +
            "torque scale: check MDNORM or reduce the target boost. Cells: ${cells.joinToString("; ")}"
    }

    fun analyzedPressureText(mbar: Double?): String =
        mbar?.takeIf { it.isFinite() }?.roundToInt()?.toString() ?: ""

    fun formatMdnorm(nm: Double): String =
        if (nm % 1.0 == 0.0) nm.toLong().toString() else "%.1f".format(Locale.ROOT, nm)

}

/**
 * Presentation ViewModel for KFMIOP / KFLMIOP torque-model rescaling, MDNORM scaling,
 * MED17 WOT log envelope summary, and ME7 KFMIZUFIL companion audit — scoped to [CarSession].
 */
class KfmiopViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val platform = session.context.family
    private val ecuModule = session.ecuModule
    private val physics = ecuModule.physics
    private val workflow = ecuModule.workflow
    private val caps = workflow.capabilities
    private val mapSensorFromAirModel = Me7TorqueSensorBaseline.appliesTo(workflow)

    private val initialPlsolSettings = session.settings.loadPlsolModelSettings()

    private val _uiState = MutableStateFlow(
        KfmiopUiState(
            platform = platform,
            mapLabel = workflow.nomenclature.kfmiopLabel,
            hack5120 = session.context.hack5120,
            supportsMdnormScaling = physics.supportsMdnormScaling,
            hasKfmirl = caps.hasKfmirl,
            mapSensorFromAirModel = mapSensorFromAirModel,
            usesAdaptiveVeModel = physics.usesAdaptiveVeModel,
            userEditedTarget = false,
            userActedOnKfmiop = false,
            med17Fupsrls = initialPlsolSettings.kfurl,
            med17Pbrints = initialPlsolSettings.pbrints
        )
    )
    val uiState: StateFlow<KfmiopUiState> = _uiState.asStateFlow()

    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private var lastNormalizedKfmiop: Map3d? = null
    private var lastIsScalar: Boolean? = null
    private var lastScalarValue: Double? = null
    private var lastCurrentMdnorm: Double? = null
    private var previousSensorRange: Double? = null
    private var sensorReferenceKey: List<Any?>? = null
    private var sensorReference: Me7TorqueSensorBaseline.RevisionZero? = null
    private var lastWrittenPinKey: List<Any?>? = null
    private var writtenCalculatedMap: Map3d? = null
    private var writtenKfmirl: Map3d? = null
    /** What KFMIRL was last worked out from, for [kfmirlBeside]. Declared above the init block that first sets it. */
    @Volatile
    private var kfmirlInputs: KfmirlInputs? = null

    private var lastPublishedXAxis: Array<Double>? = null
    private var lastPublishedYAxis: Array<Double>? = null
    private var didPublishYAxis: Boolean = false
    private var yAxisUserEdited: Boolean = false

    private var lastEnvelopeKey: Pair<String?, Map3d?>? = null
    private var envelopeFiles: List<File> = emptyList()
    private var envelopeSignature: String? = null
    private val envelopeGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    private var envelopeJob: Job? = null

    private val stateLock = Any()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        if (mapSensorFromAirModel) {
            viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                session.settings.hardware.collect { rebuildState() }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { version ->
                if (version != lastProfileVersion) {
                    lastProfileVersion = version
                    val plsolSettings = session.settings.loadPlsolModelSettings()
                    clearWrittenTorqueMaps()
                    rebuildState {
                        it.copy(
                            userEditedTarget = false,
                            userActedOnKfmiop = false,
                            useMed17PlsolModel = false,
                            med17Fupsrls = plsolSettings.kfurl,
                            med17Pbrints = plsolSettings.pbrints
                        )
                    }
                }
            }
        }
    }

    fun selectKfmiopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIOP, definition)
    }

    fun selectKfmirlMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIRL, definition)
    }

    private fun updateKfmirl(change: (KfmirlUiState) -> KfmirlUiState) =
        rebuildState { it.copy(kfmirl = change(it.kfmirl), writeOutcome = null) }

    fun updateKfmirlRpmAxis(axis: Array<Array<Double>>) = rebuildState {
        writtenKfmirl = null
        it.withoutCellEdits().copy(kfmirl = it.kfmirl.copy(rpmAxis = axis, edits = null), writeOutcome = null)
    }

    /** [map] is the shown KFMIRL with the load requests the user changed. */
    fun updateKfmirlLoads(map: Map3d) = updateKfmirl { k ->
        val shown = k.output ?: return@updateKfmirl k
        val changed = map.zAxis.flatMapIndexed { row, values ->
            values.mapIndexedNotNull { column, value ->
                MapCellCommit(row, column, value).takeIf { shown.zAxis.getOrNull(row)?.getOrNull(column) != value }
            }
        }
        k.copy(edits = commitCells(k.calculated, k.edits, changed))
    }

    fun commitKfmirlCells(cells: List<MapCellCommit>) = updateKfmirl { k ->
        k.copy(edits = commitCells(k.calculated, k.edits, cells))
    }

    fun commitKfmiopCells(cells: List<MapCellCommit>) = rebuildState {
        it.copy(kfmiopEdits = commitCells(it.kfmiopCalculated, it.kfmiopEdits, cells), writeOutcome = null)
    }

    fun resetKfmiopCells() = rebuildState { it.copy(kfmiopEdits = null, writeOutcome = null) }

    private fun commitCells(calculated: Map3d?, edits: CellEdits?, cells: List<MapCellCommit>): CellEdits? {
        val base = calculated ?: return null
        val typed = Map3d(base.with(edits))
        for ((row, column, value) in cells) {
            val values = typed.zAxis.getOrNull(row) ?: continue
            if (column in values.indices) values[column] = value
        }
        return CellEdits.between(base, typed)
    }

    fun resetKfmirlLoads() = updateKfmirl {
        writtenKfmirl = null
        it.copy(edits = null)
    }

    // A load request belongs to the scale it was set on.
    fun updateKfmirlTargetMaxLoad(value: String) = rebuildState {
        it.withoutCellEdits().copy(kfmirl = it.kfmirl.copy(targetMaxLoad = value, targetTyped = true, edits = null), writeOutcome = null)
    }

    fun setKfmirlScaleLoadZValues(scale: Boolean) = updateKfmirl { it.copy(scaleLoadZValues = scale, edits = null) }

    private fun KfmiopUiState.withoutCellEdits() = copy(kfmiopEdits = null, kfmirl = kfmirl.copy(edits = null))

    private fun clearWrittenTorqueMaps() {
        writtenCalculatedMap = null
        writtenKfmirl = null
    }

    /** Clears all user target/axis/MDNORM/scalar actions on KFMIOP back to the file's analyzed values. */
    fun resetTargetToCurrent() {
        clearWrittenTorqueMaps()
        yAxisUserEdited = false
        val currentMdnorm = _uiState.value.currentMdnormNm
        val currentScalar = _uiState.value.currentScalarValue
        val baseY = _uiState.value.normalizedKfmiop?.yAxis
        rebuildState {
            it.withoutCellEdits().copy(
                userEditedTarget = false,
                userActedOnKfmiop = false,
                typedLoadAxis = null,
                editedScalarValue = currentScalar.toString(),
                targetMdnormText = currentMdnorm?.let(KfmiopUiMapper::formatMdnorm) ?: "",
                editedYAxis = if (baseY != null && baseY.isNotEmpty()) arrayOf(baseY.copyOf()) else arrayOf(emptyArray()),
                writeOutcome = null,
            )
        }
    }

    fun updateEditedScalarValue(value: String) {
        rebuildState { it.withoutCellEdits().copy(editedScalarValue = value, userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun updateScalarBoostPressureInput(value: String) {
        rebuildState { it.copy(scalarBoostPressureInput = value) }
    }

    fun applySuggestedScalarLoad() {
        val suggested = _uiState.value.suggestedScalarLoad ?: return
        rebuildState {
            it.withoutCellEdits().copy(
                editedScalarValue = String.format(Locale.ROOT, "%.2f", suggested),
                userActedOnKfmiop = true,
                writeOutcome = null
            )
        }
    }

    fun updateDesiredMaxMapPressure(value: String) {
        if (mapSensorFromAirModel) {
            value.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { range ->
                session.settings.updateHardware { it.withMapSensorRange(range) }
            }
            return
        }
        writtenCalculatedMap = null
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { parsed ->
            val current = session.settings.loadKfmiopSettings()
            session.settings.saveKfmiopSettings(current.copy(maxMapPressure = parsed))
        }
        rebuildState { it.withoutCellEdits().copy(desiredMaxMapPressure = value, typedLoadAxis = null, userEditedTarget = true, userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun updateDesiredMaxBoostPressure(value: String) {
        writtenCalculatedMap = null
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { parsed ->
            val current = session.settings.loadKfmiopSettings()
            session.settings.saveKfmiopSettings(current.copy(maxBoostPressure = parsed))
        }
        rebuildState { it.withoutCellEdits().copy(desiredMaxBoostPressure = value, typedLoadAxis = null, userEditedTarget = true, userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun updateEditedXAxis(axis: Array<Double>) {
        clearWrittenTorqueMaps()
        rebuildState { it.withoutCellEdits().copy(typedLoadAxis = axis.copyOf(), userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun updateEditedYAxis(axis: Array<Array<Double>>) {
        clearWrittenTorqueMaps()
        yAxisUserEdited = true
        rebuildState { it.withoutCellEdits().copy(editedYAxis = axis, userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun applySyncYAxis(axis: Array<Double>) {
        clearWrittenTorqueMaps()
        yAxisUserEdited = true
        rebuildState { it.withoutCellEdits().copy(editedYAxis = arrayOf(axis.copyOf()), userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun updateTargetMdnormText(value: String) {
        clearWrittenTorqueMaps()
        rebuildState { it.withoutCellEdits().copy(targetMdnormText = value, userActedOnKfmiop = true, writeOutcome = null) }
    }

    fun autoFitMdnorm() {
        val rec = _uiState.value.recommendedMdnormNm
        val cur = _uiState.value.currentMdnormNm ?: return
        if (rec > cur + 0.5) {
            clearWrittenTorqueMaps()
            rebuildState { it.withoutCellEdits().copy(targetMdnormText = rec.toLong().toString(), userActedOnKfmiop = true, writeOutcome = null) }
        }
    }

    fun setUseMed17PlsolModel(enabled: Boolean) {
        clearWrittenTorqueMaps()
        rebuildState { it.withoutCellEdits().copy(useMed17PlsolModel = enabled, writeOutcome = null) }
    }

    fun applyLogPlsolModel() {
        val env = _uiState.value.loggedEnvelope ?: return
        val logFupsrls = env.meanFupsrls ?: return
        val nextPbrints = env.meanPbrintsMbar ?: _uiState.value.med17Pbrints
        clearWrittenTorqueMaps()
        session.settings.savePlsolModelSettings(PlsolModelSettings(kfurl = logFupsrls, pbrints = nextPbrints))
        rebuildState {
            it.withoutCellEdits().copy(
                med17Fupsrls = logFupsrls,
                med17Pbrints = nextPbrints,
                useMed17PlsolModel = true,
                userEditedTarget = true,
                userActedOnKfmiop = true,
                writeOutcome = null
            )
        }
    }

    fun fitBoostFromLog() {
        val env = _uiState.value.loggedEnvelope ?: return
        if (!env.exceedsCurrentLoadCeiling || env.peakBoostMbarAbs <= 1500.0) return
        val suggestedBoostMbar = (ceil((env.peakBoostMbarAbs * 1.05) / 100.0) * 100.0).toInt()
        updateDesiredMaxBoostPressure(suggestedBoostMbar.toString())
    }

    fun syncMed17Logs(signature: String?, files: List<File>) {
        envelopeSignature = signature
        envelopeFiles = files
        refreshLoggedEnvelopeIfNeeded()
    }

    private fun refreshLoggedEnvelopeIfNeeded() {
        if (!physics.usesAdaptiveVeModel) {
            envelopeJob?.cancel()
            if (_uiState.value.loggedEnvelope != null) {
                _uiState.update { it.copy(loggedEnvelope = null) }
            }
            return
        }
        val normalized = _uiState.value.normalizedKfmiop
        val key = envelopeSignature to normalized
        if (key == lastEnvelopeKey) return
        lastEnvelopeKey = key

        val gen = envelopeGeneration.incrementAndGet()
        envelopeJob?.cancel()
        val files = envelopeFiles
        if (files.isEmpty()) {
            _uiState.update { it.copy(loggedEnvelope = null) }
            return
        }
        envelopeJob = viewModelScope.launch {
            try {
                val summary = session.logs.summarizeKfmiopEnvelope(ecuModule, files, normalized)
                ensureActive()
                if (gen == envelopeGeneration.get()) {
                    _uiState.update { it.copy(loggedEnvelope = summary) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (gen == envelopeGeneration.get()) {
                    _uiState.update { it.copy(loggedEnvelope = null) }
                }
            }
        }
    }

    /** KFMIRL as this page would have it beside [handoff]'s KFMIOP, without taking the map over. */
    fun kfmirlBeside(handoff: KfmiopHandoff): KfmirlUiState {
        val state = _uiState.value
        val inputs = kfmirlInputs ?: return state.kfmirl
        val definition = state.kfmiopPair?.first ?: return state.kfmirl
        val writable = handoff.maximum?.let { KfmiopUiMapper.atEncodableMaximum(handoff.map, it) } ?: handoff.map
        val stored = asStored(KfmiopAxisConvention.denormalize(writable, state.storedRpmOnX), definition, state.storedRpmOnX)
        return KfmirlUiMapper.next(state.kfmirl, inputs.copy(kfmiop = stored, written = null))
    }

    /** Stage [handoff] for Signal Chain's own write. */
    fun takeHandoff(handoff: KfmiopHandoff) = rebuildState { it.copy(handoff = handoff, writeOutcome = null) }

    /** Take back a staged Signal Chain write. */
    fun dropHandoff() = rebuildState { it.copy(handoff = null, writeOutcome = null) }

    internal fun forSignalChain(state: KfmiopUiState): KfmiopUiState {
        val handoff = state.handoff?.takeUnless { state.actedOnKfmiop } ?: return state
        val definition = state.kfmiopPair?.first ?: return state
        val refusal = state.zEncoding?.let { KfmiopUiMapper.torqueAboveMaximumRefusal(handoff.map, it, state.mapLabel) }
            ?: state.platformWriteBlockedReason
        val writable = state.zEncoding?.let { KfmiopUiMapper.atEncodableMaximum(handoff.map, it.max) } ?: handoff.map
        return state.copy(
            userActedOnKfmiop = true,
            kfmiopWrite = (definition to KfmiopAxisConvention.denormalize(writable, state.storedRpmOnX)).takeIf { refusal == null },
            writableKfmiop = writable,
            kfmiopResult = null,
            kfmirl = kfmirlBeside(handoff),
            writeRefusal = refusal,
        )
    }

    internal fun recordWriteOutcome(
        outcome: BinWriteOutcome?,
        writtenMapSnapshot: Map3d? = null,
        writtenKfmirl: Map3d? = null,
        isScalar: Boolean = false
    ) {
        if (outcome is BinWriteOutcome.Success) {
            if (writtenKfmirl != null || writtenMapSnapshot != null) this.writtenKfmirl = writtenKfmirl
            if (!isScalar && writtenMapSnapshot != null) {
                writtenCalculatedMap = writtenMapSnapshot
                yAxisUserEdited = false
            }
        }
        rebuildState { prev ->
            if (outcome is BinWriteOutcome.Success) {
                // The file rounds: from here on the typed rpm axis is the one it holds.
                val storedRpm = writtenMapSnapshot?.takeUnless { isScalar }?.let { written ->
                    prev.kfmiopPair?.first?.let { asStored(KfmiopAxisConvention.denormalize(written, prev.storedRpmOnX), it, prev.storedRpmOnX).yAxis }
                }
                prev.copy(
                    writeOutcome = outcome,
                    editedYAxis = storedRpm?.let { arrayOf(it) } ?: prev.editedYAxis,
                    userActedOnKfmiop = false,
                    kfmiopEdits = prev.kfmiopEdits.takeIf { writtenMapSnapshot == null },
                    kfmirl = if (!isScalar && writtenKfmirl != null) prev.kfmirl.copy(edits = null) else prev.kfmirl,
                    userEditedTarget = prev.userEditedTarget && (!mapSensorFromAirModel || writtenMapSnapshot == null),
                    typedLoadAxis = prev.typedLoadAxis.takeIf { writtenMapSnapshot == null },
                    handoff = null,
                )
            } else {
                prev.copy(writeOutcome = outcome)
            }
        }
    }

    internal fun recordMonitorOutcome(map: MonitorMap, outcome: BinWriteOutcome) {
        _uiState.update { it.copy(monitorOutcomes = it.monitorOutcomes + (map to outcome)) }
    }

    /** [map], laid out as the file does, with the values the file will hold, on (x, rpm). */
    internal fun asStored(map: Map3d, definition: TableDefinition, storedRpmOnX: Boolean): Map3d =
        KfmiopAxisConvention.normalize(KfmiopUiMapper.asStored(map, definition, session.binWriter::storedValue), storedRpmOnX)

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun clearSuccessMonitorOutcome(map: MonitorMap) {
        _uiState.update { if (it.monitorOutcomes[map] is BinWriteOutcome.Success) it.copy(monitorOutcomes = it.monitorOutcomes - map) else it }
    }

    private fun rebuildState(mutate: (KfmiopUiState) -> KfmiopUiState = { it }) {
        val pending = synchronized(stateLock) { rebuildStateLocked(mutate) }

        // Emit cross-screen shared workspace updates OUTSIDE stateLock so ViewModels cannot deadlock.
        pending.xAxisToPublish?.let { session.sharedAxes.setKfmiopEditedXAxis(it) }
        if (pending.clearYAxis) {
            session.sharedAxes.setKfmiopEditedYAxis(null)
        } else {
            pending.yAxisToPublish?.let { session.sharedAxes.setKfmiopEditedYAxis(it) }
        }

        refreshLoggedEnvelopeIfNeeded()
    }

    private class PendingWorkspaceEmit(
        val xAxisToPublish: Array<Double>?,
        val yAxisToPublish: Array<Double>?,
        val clearYAxis: Boolean,
    )

    private fun rebuildStateLocked(mutate: (KfmiopUiState) -> KfmiopUiState): PendingWorkspaceEmit {
        val cal: CalibrationState = session.calibration.state.value
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfmiop = kfmiopPair?.second
        val storedRpmOnX = KfmiopAxisConvention.storedRpmOnX(kfmiopPair?.first, platform)
        val normalizedKfmiop = inputKfmiop?.let { KfmiopAxisConvention.normalize(it, storedRpmOnX) }
        val kfmirlPair = if (caps.hasKfmirl) session.calibration.findMap(CalibrationMapSlot.KFMIRL) else null
        val kfmirlStoredRpmOnX = kfmirlPair?.first?.let { physics.isKfmirlStoredRpmOnX(it) } ?: false
        val kfmirlTorqueMaximum = kfmirlPair?.first?.let { if (kfmirlStoredRpmOnX) it.yAxis else it.xAxis }
            ?.let { session.binWriter.encodableRange(it)?.endInclusive }
        val isScalar = normalizedKfmiop != null && normalizedKfmiop.xAxis.isEmpty() && normalizedKfmiop.yAxis.isEmpty()
        val currentScalarValue = if (isScalar) {
            normalizedKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
        } else 0.0

        val allMdnormPairs = if (physics.supportsMdnormScaling) {
            Kfmiop.findAllMdnormMaps(cal.tables)
        } else emptyList()
        val mdnormPair = allMdnormPairs.firstOrNull()
        val currentMdnormNm = mdnormPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        val mdnormEncodableRange = allMdnormPairs
            .mapNotNull { session.binWriter.encodableRange(it.first.zAxis) }
            .minByOrNull { it.endInclusive }

        val zEncoding = kfmiopPair?.first?.zAxis?.let { z ->
            session.binWriter.encodableRange(z)?.let { range -> TorqueEncoding(range.endInclusive, z.sizeBits) }
        }

        val pinKey = listOf<Any?>(cal.binFile?.absolutePath ?: "", kfmiopPair?.first, mdnormPair?.first, lastProfileVersion)
        val previousPinKey = lastWrittenPinKey
        val pinChanged = pinKey != previousPinKey
        val dropEdits = pinChanged && run {
            val previousBin = (previousPinKey?.firstOrNull() as? String)?.takeIf { it.isNotEmpty() }?.let(::File)
            previousPinKey?.drop(1) != pinKey.drop(1) || cal.firstDraftWrite?.moves(previousBin, cal.binFile) != true
        }
        if (pinChanged) {
            lastWrittenPinKey = pinKey
            if (dropEdits) {
                clearWrittenTorqueMaps()
                yAxisUserEdited = false
            }
        }

        val normalizedChanged = normalizedKfmiop != lastNormalizedKfmiop || isScalar != lastIsScalar
        val scalarValueChanged = currentScalarValue != lastScalarValue
        val mdnormValueChanged = currentMdnormNm != lastCurrentMdnorm
        fun asStored(map: Map3d): Map3d? = kfmiopPair?.first?.let { asStored(KfmiopAxisConvention.denormalize(map, storedRpmOnX), it, storedRpmOnX) }
        // The file holds another KFMIOP than the one written here: a write of KFZW or another program changed it.
        if (normalizedChanged && writtenCalculatedMap?.let(::asStored) != normalizedKfmiop) clearWrittenTorqueMaps()
        if (writtenKfmirl != null) {
            val previousIrl = _uiState.value.kfmirl.pair
            val currentIrl = kfmirlPair?.let { (def, map) -> def to KfmiopAxisConvention.normalize(map, kfmirlStoredRpmOnX) }
            if (previousIrl != currentIrl && (previousIrl?.first != currentIrl?.first || currentIrl?.second != writtenKfmirl)) {
                writtenKfmirl = null
            }
        }
        lastNormalizedKfmiop = normalizedKfmiop
        lastIsScalar = isScalar
        lastScalarValue = currentScalarValue
        lastCurrentMdnorm = currentMdnormNm

        val plsolDefaults = session.settings.loadPlsolModelSettings()
        val monitor = when {
            !caps.hasTorqueMonitor -> emptyList()
            !isScalar && normalizedKfmiop != null -> TorqueMonitor.check(normalizedKfmiop, cal.tables) {
                session.binWriter.encodableRange(it.zAxis)?.endInclusive
            }
            else -> listOfNotNull(TorqueMonitor.checkOffset(cal.tables))
        }
        val hardware = session.settings.hardware.value
        val sensorRange = shownMapSensorRange(hardware).takeIf { mapSensorFromAirModel }
        val sensorChanged = sensorRange != previousSensorRange
        previousSensorRange = sensorRange
        if (sensorChanged) clearWrittenTorqueMaps()
        val sensorTarget = if (mapSensorFromAirModel && !isScalar && normalizedKfmiop != null && kfmiopPair != null) {
            val workspace = session.workspace.state.value
            val revision = workspace.revisions.firstOrNull { it.number == 0 }
            val definition = kfmiopPair.first
            val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(cal.tables)
            val referenceKey = listOf(revision, definition, gradient?.first, offset?.first, storedRpmOnX)
            if (referenceKey != sensorReferenceKey) {
                sensorReference = revision?.let {
                    Me7TorqueSensorBaseline.readRevisionZero(it, definition, cal.tables, session.calibration, storedRpmOnX)
                }
                sensorReferenceKey = referenceKey
            }
            Me7TorqueSensorBaseline.target(
                hardware, definition, normalizedKfmiop, Me7TorqueSensorBaseline.sensor(cal.tables, workspace.openCarHack5120),
                sensorReference, physics, session.binWriter, storedRpmOnX,
            )
        } else null

        var publishedForWorkspace: Map3d? = null
        var editedYForWorkspace: Array<Double>? = null
        var canPublishWorkspace = false

        _uiState.update { prev ->
            val state = mutate(prev).let {
                when {
                    dropEdits -> it.withoutCellEdits().copy(userEditedTarget = false, userActedOnKfmiop = false, typedLoadAxis = null)
                    sensorChanged -> it.withoutCellEdits().copy(typedLoadAxis = null, writeOutcome = null)
                    else -> it
                }
            }

            val editedScalarValue = if (scalarValueChanged || (!state.userActedOnKfmiop && isScalar)) currentScalarValue.toString() else state.editedScalarValue
            val scalarTargetRefusal: String? = if (!isScalar) null else {
                val v = editedScalarValue.parseDecimalOrNull()
                if (v == null || !v.isFinite() || v <= 0.0) {
                    "Target max load ceiling must be a finite positive percentage."
                } else null
            }
            val scalarOutputMap = if (isScalar && scalarTargetRefusal == null) {
                Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(editedScalarValue.parseDecimalOrNull()!!)))
            } else null

            val suggestedScalarLoad = state.scalarBoostPressureInput.parseDecimalOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { pressure ->
                    val params = EcuPhysicsModel.LoadPressureParams(
                        baroMbar = 1013.0,
                        intakeTempC = 20.0,
                        coolantTempC = 90.0,
                        kfurl = 0.106,
                        fupsrls = plsolDefaults.kfurl.takeIf { it > 0.0 } ?: 0.106,
                        pbrintsMbar = plsolDefaults.pbrints,
                        useNativeMed17Model = physics.usesAdaptiveVeModel
                    )
                    physics.pressureToLoad(pressure, params).takeIf { it.isFinite() && it > 0.0 }
                }

            val targetMdnormText = if (mdnormValueChanged || (!state.userActedOnKfmiop && mdnormPair != null)) {
                currentMdnormNm?.let { KfmiopUiMapper.formatMdnorm(it) } ?: ""
            } else state.targetMdnormText

            val mdnormTargetRefusal: String? = if (mdnormPair == null || currentMdnormNm == null || targetMdnormText.isBlank()) {
                null
            } else {
                val v = targetMdnormText.parseDecimalOrNull()
                val maxNm = mdnormEncodableRange?.endInclusive ?: 2550.0
                when {
                    v == null || !v.isFinite() || v <= 0.0 -> "Target MDNORM must be a finite positive torque (Nm)."
                    v > maxNm + 1e-6 -> "Target MDNORM (${"%.0f".format(Locale.ROOT, v)} Nm) exceeds maximum encodable ${"%.0f".format(Locale.ROOT, maxNm)} Nm."
                    else -> null
                }
            }
            val targetMdnormNm: Double? = if (mdnormPair == null || currentMdnormNm == null || mdnormTargetRefusal != null) {
                null
            } else targetMdnormText.parseDecimalOrNull() ?: currentMdnormNm
            val mdnormChanged = currentMdnormNm != null && targetMdnormNm != null && abs(targetMdnormNm - currentMdnormNm) > 0.5
            val mdnormScale = if (mdnormChanged && targetMdnormNm > 0.0) currentMdnormNm / targetMdnormNm else 1.0

            val loadParams = EcuPhysicsModel.LoadPressureParams(
                baroMbar = Kfmiop.AMBIENT_PRESSURE_MBAR,
                intakeTempC = 0.0,
                coolantTempC = 96.0,
                kfurl = 0.106,
                fupsrls = state.med17Fupsrls,
                pbrintsMbar = state.med17Pbrints,
                useNativeMed17Model = physics.usesAdaptiveVeModel && state.useMed17PlsolModel
            )
            val pressureToLoadFn: (Double) -> Double = { p -> physics.pressureToLoad(p, loadParams) }
            val loadToPressureFn: (Double) -> Double = { l -> physics.loadToPressure(l, loadParams) }

            val analyzedBaseline = if (!isScalar && normalizedKfmiop != null && !state.userEditedTarget) {
                val mapLoad = Kfmiop.fullTorqueLoad(normalizedKfmiop)
                val boostLoad = normalizedKfmiop.xAxis.lastOrNull() ?: mapLoad
                Kfmiop.calculateKfmiop(
                    baseKfmiop = normalizedKfmiop,
                    maxMapSensorLoad = mapLoad,
                    maxBoostPressureLoad = boostLoad,
                    loadToPressureFn = loadToPressureFn
                )
            } else null
            val blankFileTargets = !isScalar && normalizedKfmiop != null && !state.userEditedTarget && analyzedBaseline == null
            val desiredMapText = when {
                mapSensorFromAirModel -> (sensorTarget?.rangeMbar ?: sensorRange)?.toString()?.removeSuffix(".0").orEmpty()
                blankFileTargets -> ""
                else -> analyzedBaseline?.maxMapSensorPressure
                    ?.let { KfmiopUiMapper.analyzedPressureText(it).takeIf(String::isNotEmpty) } ?: state.desiredMaxMapPressure
            }
            val desiredBoostText = analyzedBaseline?.maxBoostPressure
                ?.let { KfmiopUiMapper.analyzedPressureText(it).takeIf { t -> t.isNotEmpty() } }
                ?: state.desiredMaxBoostPressure.takeUnless { blankFileTargets }.orEmpty()

            val targetPressuresRefusal: String? = if (isScalar) null else {
                val mapVal = desiredMapText.parseDecimalOrNull()
                val boostVal = desiredBoostText.parseDecimalOrNull()
                val mapLoad = sensorTarget?.sensorLoad ?: if (mapVal != null && mapVal.isFinite() && mapVal > 0.0) pressureToLoadFn(mapVal) else Double.NaN
                val boostLoad = if (boostVal != null && boostVal.isFinite() && boostVal > 0.0) pressureToLoadFn(boostVal) else Double.NaN
                val effectiveBoostLoad = sensorTarget?.boostLoad(boostLoad) ?: boostLoad
                val axisStart = normalizedKfmiop?.xAxis?.takeIf { it.size >= 2 && it.last() > it.first() }?.firstOrNull()
                when {
                    !mapSensorFromAirModel && (mapVal == null || !mapVal.isFinite() || mapVal <= 0.0) ->
                        "Target MAP Sensor Max must be a positive pressure (mbar)."
                    boostVal == null || !boostVal.isFinite() || boostVal <= 0.0 ->
                        "Target Boost Pressure Max must be a positive pressure (mbar)."
                    normalizedKfmiop != null && (!mapLoad.isFinite() || mapLoad <= 0.0) ->
                        "Target MAP Sensor Max ($mapVal mbar) is too low to produce positive engine load."
                    !boostLoad.isFinite() || boostLoad <= 0.0 ->
                        "Target Boost Pressure Max ($boostVal mbar) is too low to produce positive engine load."
                    axisStart != null && boostLoad <= axisStart ->
                        "Target Boost Pressure Max ($boostVal mbar) corresponds to ${String.format(Locale.ROOT, "%.1f", boostLoad)}% load, which must exceed the first load breakpoint (${String.format(Locale.ROOT, "%.1f", axisStart)}%)."
                    axisStart != null && effectiveBoostLoad <= axisStart ->
                        "MAP Sensor Max ($mapVal mbar) must allow more than the first load breakpoint (${String.format(Locale.ROOT, "%.1f", axisStart)}%)."
                    else -> null
                }
            }

            val kfmiopResult = if (!isScalar && normalizedKfmiop != null && targetPressuresRefusal == null) {
                val fileSensorLoad = Kfmiop.fullTorqueLoad(normalizedKfmiop)
                val fileBoostLoad = normalizedKfmiop.xAxis.lastOrNull() ?: Double.NaN
                val maxSensorLoad = sensorTarget?.sensorLoad ?: if (!state.userEditedTarget) fileSensorLoad
                    else KfmiopUiMapper.targetLoad(desiredMapText.parseDecimalOrNull()!!, fileSensorLoad, pressureToLoadFn, loadToPressureFn)
                val maxBoostPressureVal = desiredBoostText.parseDecimalOrNull()!!
                val requestedBoostLoad = if (!state.userEditedTarget) fileBoostLoad
                    else KfmiopUiMapper.targetLoad(maxBoostPressureVal, fileBoostLoad, pressureToLoadFn, loadToPressureFn)
                Kfmiop.calculateKfmiop(
                    baseKfmiop = normalizedKfmiop,
                    maxMapSensorLoad = maxSensorLoad,
                    maxBoostPressureLoad = sensorTarget?.boostLoad(requestedBoostLoad) ?: requestedBoostLoad,
                    mdnormScale = mdnormScale,
                    loadToPressureFn = loadToPressureFn
                )
            } else null

            val rawPeakTorquePct = kfmiopResult?.outputKfmiop?.zAxis?.let { z ->
                val scaledPeak = z.maxOfOrNull { row -> row.filter { it.isFinite() }.maxOrNull() ?: 0.0 } ?: 0.0
                if (mdnormScale > 0.0) scaledPeak / mdnormScale else scaledPeak
            } ?: 0.0

            val maxMdnormNm = mdnormEncodableRange?.endInclusive ?: 2550.0
            val recommendedMdnormNm = if (currentMdnormNm != null) {
                Kfmiop.recommendMdnorm(
                    currentMdnormNm = currentMdnormNm,
                    rawPeakTorquePct = rawPeakTorquePct,
                    maxEncodableNm = maxMdnormNm
                )
            } else 0.0
            val needsHigherMdnorm = zEncoding != null && rawPeakTorquePct > zEncoding.max + Kfmiop.TORQUE_SINGLE_COUNT_TOLERANCE

            val editedYAxis = if (dropEdits || (normalizedChanged && !yAxisUserEdited)) {
                if (!isScalar && normalizedKfmiop != null && normalizedKfmiop.yAxis.isNotEmpty()) {
                    arrayOf(normalizedKfmiop.yAxis.copyOf())
                } else arrayOf(emptyArray())
            } else state.editedYAxis

            val base = kfmiopResult?.outputKfmiop
            val targetX = state.typedLoadAxis?.takeUnless { it.contentEquals(base?.xAxis) }
            val targetY = editedYAxis.firstOrNull()?.takeIf { it.isNotEmpty() && !it.contentEquals(base?.yAxis) }
            val movedAxis = targetX != null || targetY != null
            val resampled = base?.takeIf { movedAxis }?.let {
                runCatching { AxisRescaler.rescaleMap(it, newXAxis = targetX, newYAxis = targetY) }.getOrNull()
            }
            val handoff = state.handoff?.takeUnless { pinChanged || isScalar || it.source != normalizedKfmiop }
            val writtenLayout = writtenCalculatedMap?.let { written ->
                normalizedKfmiop?.takeIf { it == asStored(written) } ?: written
            }
            val unrounded = writtenLayout ?: resampled?.rescaledMap ?: base
            val stored = unrounded?.let { asStored(it) ?: it }
            // The shared-axis planner uses the requested breakpoints when a sibling reads the same storage.
            // Keep those for the write and snap the torque cells independently.
            val storedBase = unrounded?.let { map -> Map3d(map.xAxis, map.yAxis, stored?.zAxis ?: map.zAxis) }
            val iopEdits = state.kfmiopEdits
            val typedIop = storedBase?.let { KfmiopFromKfmirl.retainTyped(it, it.with(iopEdits), iopEdits) }

            val inverseInputs = KfmirlInputs(
                kfmiop = stored, // KFMIRL follows the torque surface the ECU reads.
                kfmiopRpm = editedYAxis.firstOrNull()?.takeIf { it.isNotEmpty() && !isScalar && !it.contentEquals(normalizedKfmiop?.yAxis) },
                maxLoad = currentScalarValue.takeIf { isScalar },
                typedMaxLoad = editedScalarValue,
                kfmirl = kfmirlPair,
                // A target typed back to the file's torque surface keeps its previously written inverse.
                written = writtenKfmirl.takeIf { isScalar || writtenLayout != null || stored == normalizedKfmiop },
                storedRpmOnX = kfmirlStoredRpmOnX,
                torqueMaximum = kfmirlTorqueMaximum,
                guessed = listOfNotNull(
                    state.mapLabel.takeIf { !isScalar && kfmiopPair?.first?.kpAddressNote == true },
                    workflow.nomenclature.kfmirlLabel.takeIf { kfmirlPair?.first?.kpAddressNote == true }
                ),
                storeCells = { def, map -> map.withStoredZ(def.zAxis, session.binWriter::storedValue) },
            )
            kfmirlInputs = inverseInputs
            val inverse = KfmirlUiMapper.next(
                // What the user set on KFMIRL belongs to the file and the definitions it was set on.
                (if (dropEdits) KfmirlUiState() else state.kfmirl).copy(label = workflow.nomenclature.kfmirlLabel),
                inverseInputs
            )
            val irlFile = inverse.rpmRescale?.rescaledMap ?: inverse.original
            val kfmirl = if (iopEdits != null && typedIop != null && inverse.calculated != null && irlFile != null && inverse.output != null && inverse.pair != null) {
                val followed = KfmiopFromKfmirl.kfmirlFollowing(asStored(typedIop) ?: typedIop, iopEdits, irlFile, inverse.calculated)
                val stored = inverseInputs.storeCells(inverse.pair.first, followed)
                inverse.copy(output = KfmiopFromKfmirl.retainTyped(stored, inverse.output, inverse.edits))
            } else inverse
            val followedIop = if (storedBase != null && kfmirl.goesAlong && kfmirl.edits != null && kfmirl.output != null && kfmirl.pair != null) {
                val storedIrl = inverseInputs.storeCells(kfmirl.pair.first, kfmirl.output)
                val followed = KfmiopFromKfmirl.kfmiopFollowing(storedBase, iopEdits, storedIrl, kfmirl.edits)
                val stored = followed.withStoredZ(kfmiopPair!!.first.zAxis, session.binWriter::storedValue)
                KfmiopFromKfmirl.retainTyped(stored, followed, iopEdits)
            } else typedIop
            // Storage previews fall back to the raw value on overflow. The same refusal applies to
            // a calculation or a typed cell, except for the existing single-count torque tolerance.
            val finalOutputKfmiop = followedIop ?: unrounded
            val torqueRefusal = if (finalOutputKfmiop == null || zEncoding == null) null
                else KfmiopUiMapper.torqueAboveMaximumRefusal(finalOutputKfmiop, zEncoding, state.mapLabel)
            val writableKfmiop = if (finalOutputKfmiop == null || zEncoding == null || torqueRefusal != null) finalOutputKfmiop
                else KfmiopUiMapper.atEncodableMaximum(finalOutputKfmiop, zEncoding.max)
            val atMaximumNotice = if (finalOutputKfmiop == null || zEncoding == null || torqueRefusal != null) null
                else KfmiopUiMapper.writtenAtMaximumNotice(finalOutputKfmiop, zEncoding)

            val platformWriteBlockedReason = workflow.kfmiopWriteBlockedReason(kfmiopPair?.first)
            val axisRefusal = "Enter increasing load and RPM breakpoints.".takeIf { base != null && movedAxis && resampled == null }
            val kfmiopRefusal = platformWriteBlockedReason ?: scalarTargetRefusal ?: targetPressuresRefusal ?: mdnormTargetRefusal ?: axisRefusal ?: torqueRefusal
            val writeRefusal = kfmiopRefusal ?: kfmirl.refusal
            val acted = state.userActedOnKfmiop || sensorTarget?.pending == true || iopEdits != null || kfmirl.edits != null && !isScalar
            val kfmiopWrite = kfmiopPair?.first?.takeUnless { kfmiopRefusal != null || !acted }?.let { definition ->
                if (isScalar) scalarOutputMap?.let { definition to it }
                else writableKfmiop?.let { definition to KfmiopAxisConvention.denormalize(it, storedRpmOnX) }
            }
            val canWrite = cal.binLoaded && kfmiopPair != null && writeRefusal == null && (kfmiopWrite != null || kfmirl.isWritten)

            // KFZW and KFZWOP take the breakpoints that the write can hold.
            canPublishWorkspace = acted && kfmiopRefusal == null && !isScalar
            publishedForWorkspace = writableKfmiop?.let(::asStored)
            // Offered as the file will hold it, so that the write which puts it in the file does not look like a take-back.
            editedYForWorkspace = if (!isScalar && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty())
                publishedForWorkspace?.yAxis?.takeIf { canPublishWorkspace && it.size == editedYAxis[0].size } ?: editedYAxis[0]
            else null

            state.copy(
                platformWriteBlockedReason = platformWriteBlockedReason,
                handoff = handoff,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfmiopPair = kfmiopPair,
                storedRpmOnX = storedRpmOnX,
                normalizedKfmiop = normalizedKfmiop,
                isScalar = isScalar,
                currentScalarValue = currentScalarValue,
                editedScalarValue = editedScalarValue,
                suggestedScalarLoad = suggestedScalarLoad,
                scalarOutputMap = scalarOutputMap,
                desiredMaxMapPressure = desiredMapText,
                desiredMaxBoostPressure = desiredBoostText,
                mapSensorRangeMbar = sensorTarget?.rangeMbar ?: sensorRange,
                mapSensorPending = sensorTarget?.pending == true,
                mdnormPair = mdnormPair,
                allMdnormPairs = allMdnormPairs,
                mdnormMaxEncodableNm = maxMdnormNm,
                zEncoding = zEncoding,
                currentMdnormNm = currentMdnormNm,
                targetMdnormText = targetMdnormText,
                targetMdnormNm = targetMdnormNm,
                mdnormChanged = mdnormChanged,
                mdnormScale = mdnormScale,
                recommendedMdnormNm = recommendedMdnormNm,
                needsHigherMdnorm = needsHigherMdnorm,
                kfmiopResult = kfmiopResult,
                editedYAxis = editedYAxis,
                yAxisRescaleResult = resampled,
                finalOutputKfmiop = finalOutputKfmiop,
                kfmiopCalculated = storedBase,
                kfmiopEdits = iopEdits,
                writableKfmiop = writableKfmiop,
                publishedKfmiop = publishedForWorkspace,
                atMaximumNotice = atMaximumNotice,
                writeRefusal = writeRefusal,
                writeOutcome = if (pinChanged) null else state.writeOutcome,
                torqueRefusal = torqueRefusal,
                kfmirl = kfmirl,
                kfmiopWrite = kfmiopWrite,
                monitor = monitor,
                monitorOutcomes = if (pinChanged) emptyMap() else state.monitorOutcomes,
                canWrite = canWrite
            )
        }

        // Prepare cross-screen shared workspace updates (emitted outside stateLock).
        // The load axis on offer to the timing pills is the file's, until KFMIOP with a changed axis is part of the
        // write: a changed axis the write will not hold is never offered. The rpm axis is offered only once changed, and
        // stays on offer once a write has put it in the file.
        var xAxisToPublish: Array<Double>? = null
        var yAxisToPublish: Array<Double>? = null
        var clearYAxis = false
        val xAxis = if (isScalar) null else if (canPublishWorkspace) publishedForWorkspace?.xAxis else normalizedKfmiop?.xAxis
        if (xAxis != null && xAxis.isNotEmpty() && !xAxis.contentEquals(lastPublishedXAxis)) {
            lastPublishedXAxis = xAxis.copyOf()
            xAxisToPublish = xAxis.copyOf()
        }
        val yDiffersFromFile = editedYForWorkspace != null && normalizedKfmiop != null &&
            !editedYForWorkspace.contentEquals(normalizedKfmiop.yAxis)
        if (canPublishWorkspace && editedYForWorkspace != null && yAxisUserEdited && yDiffersFromFile) {
            if (!editedYForWorkspace.contentEquals(lastPublishedYAxis)) {
                lastPublishedYAxis = editedYForWorkspace.copyOf()
                yAxisToPublish = editedYForWorkspace.copyOf()
            }
            didPublishYAxis = true
        } else if (didPublishYAxis && lastPublishedYAxis?.contentEquals(normalizedKfmiop?.yAxis) != true) {
            lastPublishedYAxis = null
            didPublishYAxis = false
            clearYAxis = true
        }

        return PendingWorkspaceEmit(xAxisToPublish, yAxisToPublish, clearYAxis)
    }

    override fun close() {
        envelopeGeneration.incrementAndGet()
        viewModelScope.cancel()
    }
}
