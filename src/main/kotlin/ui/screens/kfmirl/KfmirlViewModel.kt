package ui.screens.kfmirl

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.AxisRescaler
import domain.math.RescaleMap
import domain.math.map.Map3d
import domain.model.kfmirl.KfmirlInverse
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.SharedWorkspaceValue
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import ui.components.valueAboveMaximumText
import ui.components.writeQuestion
import ui.navigation.CalibrationTab
import ui.screens.kfmiop.KfmiopAxisConvention
import java.io.Closeable
import java.util.Locale

/** Prepared write dialog payload for KFMIRL / KFLMIRL (+ any shared-axis siblings). */
data class KfmirlPendingWrite(
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan
)

/**
 * Immutable UI state rendered by [KfmirlScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `KfmiopPreferences`, `KfmirlPreferences`,
 * `SharedAxisPreferences`, `BinFilePreferences`, or `EcuPlatformPreference`.
 */
data class KfmirlUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    val kfmiopLabel: String = "KFMIOP",
    val kfmirlLabel: String = "KFMIRL",
    val platformNote: String? = null,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmirlPair: Pair<TableDefinition, Map3d>? = null,
    val rawKfmirlPair: Pair<TableDefinition, Map3d>? = null,
    val kfmirlStoredRpmOnX: Boolean = false,
    val inputKfmiop: Map3d? = null,
    val kfmiopIsScalar: Boolean = false,
    val kfmiopScalarValue: Double = 0.0,
    val targetMaxLoad: String = "0.0",
    val scaleLoadZValues: Boolean = false,
    val editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedInputMap: Map3d? = null,
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val yAxisRescaleResult: AxisRescaler.RescaleResult? = null,
    val finalOutputKfmirl: Map3d? = null,
    val kfmiopSyncYAxis: Array<Double>? = null,
    val calculatedKfmiopResult: SharedWorkspaceValue<Map3d> = SharedWorkspaceValue.Empty,
    val workspaceStatus: String? = null,
    val writeRefusal: String? = null,
    val canWrite: Boolean = false,
    val pendingWrite: KfmirlPendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null
) {
    val kfmiopMapConfigured: Boolean get() = kfmiopPair != null
    val kfmirlMapConfigured: Boolean get() = kfmirlPair != null
    val kfmiopMapName: String? get() = kfmiopPair?.first?.tableName
    val kfmirlMapName: String? get() = kfmirlPair?.first?.tableName
    val originalKfmirl: Map3d? get() = kfmirlPair?.second
    val extrapolatedCount: Int get() = yAxisRescaleResult?.extrapolatedCount ?: 0
    val totalCells: Int get() = yAxisRescaleResult?.totalCells ?: 0
}

/**
 * Pure domain-to-UI calculation & validation helpers for [KfmirlViewModel].
 */
object KfmirlUiMapper {

    fun calculateOutput(
        kfmirlBase: Map3d?,
        kfmiopIsScalar: Boolean,
        targetMaxLoad: String,
        scalarTargetRefusal: String?,
        scaleLoadZValues: Boolean,
        editedInputMap: Map3d?,
        editedXAxis: Array<Array<Double>>,
        editedYAxis: Array<Array<Double>>
    ): Pair<Map3d?, AxisRescaler.RescaleResult?> {
        if (kfmirlBase == null) return null to null
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()

        return if (kfmiopIsScalar) {
            if (scalarTargetRefusal != null) return null to null
            val newMax = targetMaxLoad.parseDecimalOrNull() ?: return null to null
            val baseScaled = if (scaleLoadZValues) {
                val currentMaxZ = kfmirlBase.zAxis.maxOfOrNull { row -> row.maxOfOrNull { it } ?: 0.0 } ?: 0.0
                if (currentMaxZ <= 0.0) return null to null
                val ratio = newMax / currentMaxZ
                val scaledZ = Array(kfmirlBase.zAxis.size) { r ->
                    Array(kfmirlBase.zAxis[r].size) { c ->
                        (kfmirlBase.zAxis[r][c] * ratio).coerceAtLeast(0.0)
                    }
                }
                Map3d(kfmirlBase.xAxis.copyOf(), kfmirlBase.yAxis.copyOf(), scaledZ)
            } else {
                RescaleMap.rescaleMapXAxis(kfmirlBase, newMax) ?: return null to null
            }
            val yRes = if (hasYAxisEdit) {
                runCatching { AxisRescaler.rescaleMap(baseScaled, newYAxis = editedYAxis[0]) }.getOrNull()
            } else null
            (yRes?.rescaledMap ?: baseScaled) to yRes
        } else {
            if (editedInputMap != null && editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                val kfmiopWithNewXAxis = Map3d(editedXAxis[0], editedInputMap.yAxis, editedInputMap.zAxis)
                val yRes = if (hasYAxisEdit) {
                    runCatching { AxisRescaler.rescaleMap(kfmirlBase, newYAxis = editedYAxis[0]) }.getOrNull()
                } else null
                val targetBase = yRes?.rescaledMap ?: kfmirlBase
                KfmirlInverse.calculate(kfmiopWithNewXAxis, targetBase) to yRes
            } else null to null
        }
    }

    fun torqueAxisRefusal(
        output: Map3d?,
        encodableMax: Double?,
        kfmirlLabel: String
    ): String? {
        val max = encodableMax ?: return null
        val above = output?.xAxis?.filter { it > max + 1e-9 }.orEmpty()
        return if (above.isEmpty()) null
        else "$kfmirlLabel torque axis exceeds the maximum encodable ${"%.3f".format(Locale.ROOT, max)} %: " +
            "breakpoint(s) ${above.joinToString(", ") { "${valueAboveMaximumText(it, max)} %" }}. " +
            "The torque axis is normalised to MDNORM, which sets the torque scale: " +
            "check MDNORM or reduce the target max load."
    }

    fun unreliableKpAxesRefusal(
        kfmiopPair: Pair<TableDefinition, Map3d>?,
        kfmirlPair: Pair<TableDefinition, Map3d>?,
        kfmiopIsScalar: Boolean,
        kfmiopLabel: String,
        kfmirlLabel: String
    ): String? {
        if (kfmirlPair == null || !(kfmiopIsScalar || kfmiopPair != null)) return null
        val misread = buildList {
            if (!kfmiopIsScalar && kfmiopPair?.first?.kpAddressNote == true) add(kfmiopLabel)
            if (kfmirlPair.first.kpAddressNote) add(kfmirlLabel)
        }
        return when (misread.size) {
            0 -> null
            1 -> "MxT reads this KP's ${misread.single()} only by guessing its layout (the KP " +
                "stores no counted record for it), so its axes can't be trusted, and the $kfmirlLabel it would write " +
                "is calculated from them"
            else -> "MxT reads this KP's ${misread.joinToString(" and ")} only by guessing their layout (the KP stores no " +
                "counted record for them), so their axes can't be trusted, and the $kfmirlLabel it would write is " +
                "calculated from them"
        }
    }
}

/**
 * Presentation ViewModel for KFMIRL / KFLMIRL inverse torque-to-load calculation and
 * DS1 scalar load-axis rescaling — scoped to a single [CarSession].
 */
class KfmirlViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val platform = session.context.family
    private val workflow = session.ecuModule.workflow
    private val kfmiopLabel = CalibrationTab.KFMIOP.labelFor(platform)
    private val kfmirlLabel = CalibrationTab.KFMIRL.labelFor(platform)

    private val _uiState = MutableStateFlow(
        KfmirlUiState(
            platform = platform,
            kfmiopLabel = kfmiopLabel,
            kfmirlLabel = kfmirlLabel
        )
    )
    val uiState: StateFlow<KfmirlUiState> = _uiState.asStateFlow()

    private var lastInputKfmiop: Map3d? = null
    private var lastKfmiopIsScalar: Boolean? = null
    private var lastKfmirlPair: Pair<TableDefinition, Map3d>? = null
    private var lastScalarValue: Double? = null
    private var lastWorkspaceResetKey: Triple<Map3d?, SharedWorkspaceValue<Map3d>, String>? = null
    private var lastPublishedYAxis: Array<Double>? = null

    private var kfmiopSyncYAxis: Array<Double>? = null
    private var calculatedKfmiopResult: SharedWorkspaceValue<Map3d> = SharedWorkspaceValue.Empty

    private val stateLock = Any()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedYAxis.collect { axis ->
                kfmiopSyncYAxis = axis
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopCalculatedMap.collect { result ->
                calculatedKfmiopResult = result
                rebuildState()
            }
        }
    }

    fun selectKfmiopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIOP, definition)
    }

    fun selectKfmirlMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIRL, definition)
    }

    fun updateTargetMaxLoad(value: String) {
        rebuildState { it.copy(targetMaxLoad = value) }
    }

    fun setScaleLoadZValues(scaleZ: Boolean) {
        rebuildState { it.copy(scaleLoadZValues = scaleZ) }
    }

    fun updateXAxis(newData: Array<Array<Double>>) {
        rebuildState { state ->
            val updatedMap = state.editedInputMap?.let { currentMap ->
                if (newData.isNotEmpty()) Map3d(newData[0], currentMap.yAxis, currentMap.zAxis) else currentMap
            }
            state.copy(editedXAxis = newData, editedInputMap = updatedMap)
        }
    }

    fun updateYAxis(newData: Array<Array<Double>>) {
        rebuildState { it.copy(editedYAxis = newData) }
    }

    fun applySyncYAxis(axis: Array<Double>) {
        rebuildState { it.copy(editedYAxis = arrayOf(axis.copyOf())) }
    }

    fun updateInputMap(newMap: Map3d) {
        rebuildState { it.copy(editedInputMap = newMap) }
    }

    /**
     * Adopt the calculated KFMIOP output from the KFMIOP tab into KFMIRL.
     *
     * Syncs KFMIRL's RPM Y-axis only when KFMIOP's RPM axis was explicitly edited, preserving
     * stock KFMIRL RPMs when only boost/load changed while syncing 9000 RPM edits cleanly.
     */
    fun useCalculatedKfmiop() {
        val available = calculatedKfmiopResult as? SharedWorkspaceValue.Available ?: return
        val calculated = available.value
        rebuildState { state ->
            val inputKfmiop = state.inputKfmiop
            val kfmiopYEdited = (inputKfmiop != null && !calculated.yAxis.contentEquals(inputKfmiop.yAxis)) ||
                (kfmiopSyncYAxis != null && calculated.yAxis.contentEquals(kfmiopSyncYAxis))
            val nextYAxis = if (
                calculated.yAxis.isNotEmpty() &&
                state.editedYAxis.isNotEmpty() &&
                calculated.yAxis.size == state.editedYAxis[0].size &&
                kfmiopYEdited &&
                !calculated.yAxis.contentEquals(state.editedYAxis[0])
            ) {
                arrayOf(calculated.yAxis.copyOf())
            } else {
                state.editedYAxis
            }
            state.copy(
                editedInputMap = Map3d(calculated),
                editedXAxis = arrayOf(calculated.xAxis.copyOf()),
                editedYAxis = nextYAxis,
                workspaceStatus = "Using calculated $kfmiopLabel output"
            )
        }
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val tableDef = state.kfmirlPair?.first ?: return
        val output = state.finalOutputKfmirl ?: return
        val writableOutput = KfmiopAxisConvention.denormalize(output, state.kfmirlStoredRpmOnX)
        val currentRawPrimary = state.rawKfmirlPair?.second ?: state.kfmirlPair.second

        val cal = session.calibration.state.value
        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to writableOutput,
            currentPrimary = currentRawPrimary,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )
        _uiState.update {
            it.copy(
                pendingWrite = KfmirlPendingWrite(
                    title = writeTarget.writeQuestion(kfmirlLabel),
                    baseText = "Are you sure you want to write $kfmirlLabel to the binary?",
                    plan = plan
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    private fun rebuildState(mutate: (KfmirlUiState) -> KfmirlUiState = { it }) {
        val yAxisEmit: Array<Double>? = synchronized(stateLock) {
            rebuildStateLocked(mutate)
        }
        yAxisEmit?.let { session.sharedAxes.setKfmirlEditedYAxis(it) }
    }

    private fun rebuildStateLocked(mutate: (KfmirlUiState) -> KfmirlUiState): Array<Double>? {
        val cal: CalibrationState = session.calibration.state.value
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val rawKfmirlPair = session.calibration.findMap(CalibrationMapSlot.KFMIRL)
        val kfmirlStoredRpmOnX = rawKfmirlPair?.first?.let { session.ecuModule.physics.isKfmirlStoredRpmOnX(it) } ?: false
        val kfmirlPair = rawKfmirlPair?.let { (def, map) ->
            def to KfmiopAxisConvention.normalize(map, kfmirlStoredRpmOnX)
        }

        val storedRpmOnX = kfmiopPair?.first?.let { KfmiopAxisConvention.storedRpmOnX(it, platform) } ?: false
        val inputKfmiop = kfmiopPair?.second?.let { KfmiopAxisConvention.normalize(it, storedRpmOnX) }
        val kfmiopIsScalar = inputKfmiop != null && inputKfmiop.xAxis.isEmpty() && inputKfmiop.yAxis.isEmpty()
        val kfmiopScalarValue = if (kfmiopIsScalar) {
            inputKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 400.0
        } else 0.0

        val kfmiopInputChanged = inputKfmiop != lastInputKfmiop || kfmiopIsScalar != lastKfmiopIsScalar
        val kfmirlPairChanged = kfmirlPair != lastKfmirlPair || kfmiopIsScalar != lastKfmiopIsScalar
        val scalarValueChanged = kfmiopScalarValue != lastScalarValue
        val workspaceKey = Triple(inputKfmiop, calculatedKfmiopResult, cal.binFile?.absolutePath ?: "")
        val workspaceKeyChanged = workspaceKey != lastWorkspaceResetKey

        lastInputKfmiop = inputKfmiop
        lastKfmiopIsScalar = kfmiopIsScalar
        lastKfmirlPair = kfmirlPair
        lastScalarValue = kfmiopScalarValue
        lastWorkspaceResetKey = workspaceKey

        val kfmirlTorqueAxisDef = rawKfmirlPair?.first?.let { if (kfmirlStoredRpmOnX) it.yAxis else it.xAxis }
        val kfmirlXEncodableMax = kfmirlTorqueAxisDef?.let { session.binWriter.encodableRange(it)?.endInclusive }
        val platformNote = workflow.kfmirlPlatformNote(kfmiopIsScalar)

        var yAxisToPublish: Array<Double>? = null

        _uiState.update { prev ->
            val state = mutate(prev)

            val targetMaxLoad = if (scalarValueChanged) kfmiopScalarValue.toString() else state.targetMaxLoad
            val editedXAxis = if (kfmiopInputChanged) {
                if (!kfmiopIsScalar && inputKfmiop != null) arrayOf(inputKfmiop.xAxis.copyOf())
                else arrayOf(emptyArray())
            } else state.editedXAxis
            val editedInputMap = if (kfmiopInputChanged) {
                if (!kfmiopIsScalar) inputKfmiop?.let { Map3d(it) } else null
            } else state.editedInputMap
            val editedYAxis = if (kfmirlPairChanged) {
                val kfmirlY = kfmirlPair?.second?.yAxis
                if (kfmirlY != null && kfmirlY.isNotEmpty()) arrayOf(kfmirlY.copyOf()) else arrayOf(emptyArray())
            } else state.editedYAxis

            val scalarTargetRefusal: String? = if (!kfmiopIsScalar) null else {
                val newMax = targetMaxLoad.parseDecimalOrNull()
                val axisStart = kfmirlPair?.second?.xAxis?.firstOrNull() ?: 0.0
                if (newMax == null || !newMax.isFinite() || newMax <= axisStart) {
                    "Target max load must be a finite number greater than ${String.format(Locale.ROOT, "%.2f", axisStart)}%."
                } else null
            }

            val (finalOutputKfmirl, yAxisRescaleResult) = KfmirlUiMapper.calculateOutput(
                kfmirlBase = kfmirlPair?.second,
                kfmiopIsScalar = kfmiopIsScalar,
                targetMaxLoad = targetMaxLoad,
                scalarTargetRefusal = scalarTargetRefusal,
                scaleLoadZValues = state.scaleLoadZValues,
                editedInputMap = editedInputMap,
                editedXAxis = editedXAxis,
                editedYAxis = editedYAxis
            )

            val torqueAxisRefusal = KfmirlUiMapper.torqueAxisRefusal(
                output = finalOutputKfmirl,
                encodableMax = kfmirlXEncodableMax,
                kfmirlLabel = kfmirlLabel
            )
            val unreliableKpRefusal = KfmirlUiMapper.unreliableKpAxesRefusal(
                kfmiopPair = kfmiopPair,
                kfmirlPair = kfmirlPair,
                kfmiopIsScalar = kfmiopIsScalar,
                kfmiopLabel = kfmiopLabel,
                kfmirlLabel = kfmirlLabel
            )
            val writeRefusal = scalarTargetRefusal ?: torqueAxisRefusal ?: unreliableKpRefusal
            val canWrite = cal.binLoaded && kfmirlPair != null && finalOutputKfmirl != null &&
                (kfmiopIsScalar || kfmiopPair != null) && writeRefusal == null

            val workspaceStatus = if (workspaceKeyChanged) null else state.workspaceStatus
            yAxisToPublish = if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) editedYAxis[0] else null

            state.copy(
                platformNote = platformNote,
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfmiopPair = kfmiopPair,
                kfmirlPair = kfmirlPair,
                rawKfmirlPair = rawKfmirlPair,
                kfmirlStoredRpmOnX = kfmirlStoredRpmOnX,
                inputKfmiop = inputKfmiop,
                kfmiopIsScalar = kfmiopIsScalar,
                kfmiopScalarValue = kfmiopScalarValue,
                targetMaxLoad = targetMaxLoad,
                editedXAxis = editedXAxis,
                editedInputMap = editedInputMap,
                editedYAxis = editedYAxis,
                yAxisRescaleResult = yAxisRescaleResult,
                finalOutputKfmirl = finalOutputKfmirl,
                kfmiopSyncYAxis = kfmiopSyncYAxis,
                calculatedKfmiopResult = calculatedKfmiopResult,
                workspaceStatus = workspaceStatus,
                writeRefusal = writeRefusal,
                canWrite = canWrite
            )
        }

        val yAxis = yAxisToPublish
        return if (yAxis != null && !yAxis.contentEquals(lastPublishedYAxis)) {
            lastPublishedYAxis = yAxis.copyOf()
            yAxis.copyOf()
        } else null
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
