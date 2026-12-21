package ui.screens.kfmiop

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.AxisRescaler
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.TorqueMonitorAudit
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** What the torque cells can hold: up to [max] percent, in [bits]-bit counts. */
data class TorqueEncoding(val max: Double, val bits: Int)

/** Prepared write dialog payload for KFMIOP (+ optional MDNORM / shared-axis siblings). */
data class KfmiopPendingWrite(
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan,
    val writtenMapSnapshot: Map3d?,
    val isScalar: Boolean
)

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
    val hasKfmizufilAudit: Boolean = false,
    val platformNoteScalar: String? = null,
    val platformNoteGrid: String? = null,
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
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val yAxisRescaleResult: AxisRescaler.RescaleResult? = null,
    val finalOutputKfmiop: Map3d? = null,
    val finalOutputBoost: Map3d? = null,
    val writableKfmiop: Map3d? = null,
    val publishedKfmiop: Map3d? = null,
    val atMaximumNotice: String? = null,
    val writeRefusal: String? = null,
    val torqueRefusal: String? = null,
    val currentPeakBoost: List<Pair<Double, Double>> = emptyList(),
    val targetPeakBoost: List<Pair<Double, Double>> = emptyList(),
    val kfmirlSyncYAxis: Array<Double>? = null,
    val kfmizufilPair: Pair<TableDefinition, Map3d>? = null,
    val kfmizufilAudit: TorqueMonitorAudit? = null,
    val canWrite: Boolean = false,
    val pendingWrite: KfmiopPendingWrite? = null,
    val writeOutcome: BinWriteOutcome? = null,
    val kfmizufilWriteOutcome: BinWriteOutcome? = null
) {
    val kfmiopMapConfigured: Boolean get() = kfmiopPair != null
    val kfmiopMapName: String? get() = kfmiopPair?.first?.tableName
    val extrapolatedCount: Int get() = yAxisRescaleResult?.extrapolatedCount ?: 0
    val totalCells: Int get() = yAxisRescaleResult?.totalCells ?: 0
}

/**
 * Pure domain-to-UI math & formatting helpers for [KfmiopViewModel].
 */
object KfmiopUiMapper {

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

    fun extractPeakBoostSeries(
        kfmiopResult: Kfmiop?,
        finalOutputBoost: Map3d?
    ): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val result = kfmiopResult ?: return emptyList<Pair<Double, Double>>() to emptyList()
        val inputBoost = result.inputBoost
        val outputBoost = finalOutputBoost ?: result.outputBoost
        val currentPeaks = inputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < inputBoost.zAxis.size) rpm to (inputBoost.zAxis[i].maxOrNull() ?: 0.0) else null
        }
        val targetPeaks = outputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < outputBoost.zAxis.size) rpm to (outputBoost.zAxis[i].maxOrNull() ?: 0.0) else null
        }
        return currentPeaks to targetPeaks
    }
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

    private val initialKfmiopSettings = session.settings.loadKfmiopSettings()
    private val initialPlsolSettings = session.settings.loadPlsolModelSettings()

    private val _uiState = MutableStateFlow(
        KfmiopUiState(
            platform = platform,
            mapLabel = CalibrationTab.KFMIOP.labelFor(platform),
            hack5120 = session.context.hack5120,
            supportsMdnormScaling = physics.supportsMdnormScaling,
            usesAdaptiveVeModel = physics.usesAdaptiveVeModel,
            hasKfmizufilAudit = caps.hasKfmizufilAudit,
            platformNoteScalar = workflow.kfmiopPlatformNote(isScalar = true),
            platformNoteGrid = workflow.kfmiopPlatformNote(isScalar = false),
            desiredMaxMapPressure = initialKfmiopSettings.maxMapPressure.toString(),
            desiredMaxBoostPressure = initialKfmiopSettings.maxBoostPressure.toString(),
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
    private var lastWrittenPinKey: List<Any?>? = null
    private var writtenCalculatedMap: Map3d? = null
    private var kfmirlSyncYAxis: Array<Double>? = null

    private var lastPublishedCalcMap: Map3d? = null
    private var hasPublishedCalcMap: Boolean = false
    private var lastPublishedXAxis: Array<Double>? = null
    private var lastPublishedYAxis: Array<Double>? = null
    private var yAxisUserEdited: Boolean = false

    private var lastEnvelopeKey: Pair<String?, Map3d?>? = null
    private var envelopeFiles: List<File> = emptyList()
    private var envelopeSignature: String? = null

    private var envelopeJob: Job? = null

    private val stateLock = Any()

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { version ->
                if (version != lastProfileVersion) {
                    lastProfileVersion = version
                    val kfmiopSettings = session.settings.loadKfmiopSettings()
                    val plsolSettings = session.settings.loadPlsolModelSettings()
                    writtenCalculatedMap = null
                    rebuildState {
                        it.copy(
                            desiredMaxMapPressure = kfmiopSettings.maxMapPressure.toString(),
                            desiredMaxBoostPressure = kfmiopSettings.maxBoostPressure.toString(),
                            useMed17PlsolModel = false,
                            med17Fupsrls = plsolSettings.kfurl,
                            med17Pbrints = plsolSettings.pbrints
                        )
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmirlEditedYAxis.collect { axis ->
                kfmirlSyncYAxis = axis
                rebuildState()
            }
        }
    }

    fun selectKfmiopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFMIOP, definition)
    }

    fun updateEditedScalarValue(value: String) {
        rebuildState { it.copy(editedScalarValue = value, writeOutcome = null) }
    }

    fun updateScalarBoostPressureInput(value: String) {
        rebuildState { it.copy(scalarBoostPressureInput = value) }
    }

    fun applySuggestedScalarLoad() {
        val suggested = _uiState.value.suggestedScalarLoad ?: return
        rebuildState { it.copy(editedScalarValue = String.format(Locale.ROOT, "%.2f", suggested), writeOutcome = null) }
    }

    fun updateDesiredMaxMapPressure(value: String) {
        writtenCalculatedMap = null
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { parsed ->
            val current = session.settings.loadKfmiopSettings()
            session.settings.saveKfmiopSettings(current.copy(maxMapPressure = parsed))
        }
        rebuildState { it.copy(desiredMaxMapPressure = value, writeOutcome = null) }
    }

    fun updateDesiredMaxBoostPressure(value: String) {
        writtenCalculatedMap = null
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { parsed ->
            val current = session.settings.loadKfmiopSettings()
            session.settings.saveKfmiopSettings(current.copy(maxBoostPressure = parsed))
        }
        rebuildState { it.copy(desiredMaxBoostPressure = value, writeOutcome = null) }
    }

    fun updateEditedYAxis(axis: Array<Array<Double>>) {
        writtenCalculatedMap = null
        yAxisUserEdited = true
        rebuildState { it.copy(editedYAxis = axis, writeOutcome = null) }
    }

    fun applySyncYAxis(axis: Array<Double>) {
        writtenCalculatedMap = null
        yAxisUserEdited = true
        rebuildState { it.copy(editedYAxis = arrayOf(axis.copyOf()), writeOutcome = null) }
    }

    fun updateTargetMdnormText(value: String) {
        writtenCalculatedMap = null
        rebuildState { it.copy(targetMdnormText = value, writeOutcome = null) }
    }

    fun autoFitMdnorm() {
        val rec = _uiState.value.recommendedMdnormNm
        val cur = _uiState.value.currentMdnormNm ?: return
        if (rec > cur + 0.5) {
            writtenCalculatedMap = null
            rebuildState { it.copy(targetMdnormText = rec.toLong().toString(), writeOutcome = null) }
        }
    }

    fun setUseMed17PlsolModel(enabled: Boolean) {
        writtenCalculatedMap = null
        rebuildState { it.copy(useMed17PlsolModel = enabled, writeOutcome = null) }
    }

    fun applyLogPlsolModel() {
        val env = _uiState.value.loggedEnvelope ?: return
        val logFupsrls = env.meanFupsrls ?: return
        val nextPbrints = env.meanPbrintsMbar ?: _uiState.value.med17Pbrints
        writtenCalculatedMap = null
        session.settings.savePlsolModelSettings(PlsolModelSettings(kfurl = logFupsrls, pbrints = nextPbrints))
        rebuildState {
            it.copy(
                med17Fupsrls = logFupsrls,
                med17Pbrints = nextPbrints,
                useMed17PlsolModel = true,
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
                _uiState.update { it.copy(loggedEnvelope = summary) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(loggedEnvelope = null) }
            }
        }
    }

    /** Prepare shared-axis confirmation dialog payload for writing KFMIOP (+ optional MDNORM). */
    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        if (state.writeRefusal != null) return
        val tableDef = state.kfmiopPair?.first ?: return
        val outputMap = if (state.isScalar) state.scalarOutputMap else state.writableKfmiop
        if (outputMap == null) return

        val writeMap = if (!state.isScalar) {
            KfmiopAxisConvention.denormalize(outputMap, state.storedRpmOnX)
        } else outputMap

        val cal = session.calibration.state.value
        val extraWrites = if (state.mdnormChanged && state.mdnormPair != null && state.targetMdnormNm != null) {
            val allMdnorm = Kfmiop.findAllMdnormMaps(cal.tables).ifEmpty { listOf(state.mdnormPair) }
            allMdnorm.map { (mDef, _) -> mDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(state.targetMdnormNm))) }
        } else emptyList()

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to writeMap,
            currentPrimary = state.kfmiopPair.second,
            extraWrites = extraWrites,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )

        val title = writeTarget.writeQuestion(
            when {
                state.isScalar -> "Max Load Ceiling"
                state.mdnormChanged -> "${state.mapLabel} + MDNORM"
                else -> state.mapLabel
            }
        )
        val baseText = when {
            state.isScalar -> "Are you sure you want to write the max load ceiling to the binary?"
            state.mdnormChanged ->
                "Are you sure you want to write ${state.mapLabel} and update MDNORM from " +
                    "${"%.0f".format(Locale.ROOT, state.currentMdnormNm)} Nm to " +
                    "${"%.0f".format(Locale.ROOT, state.targetMdnormNm)} Nm atomically to the binary?"
            else -> "Are you sure you want to write ${state.mapLabel} to the binary?"
        }

        _uiState.update {
            it.copy(
                pendingWrite = KfmiopPendingWrite(
                    title = title,
                    baseText = baseText,
                    plan = plan,
                    writtenMapSnapshot = state.writableKfmiop?.let { m -> Map3d(m) },
                    isScalar = state.isScalar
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

    fun clearSuccessKfmizufilWriteOutcome() {
        _uiState.update {
            if (it.kfmizufilWriteOutcome is BinWriteOutcome.Success) it.copy(kfmizufilWriteOutcome = null) else it
        }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val state = _uiState.value
        val pending = state.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        if (state.writeRefusal != null) return null

        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        if (outcome is BinWriteOutcome.Success && !pending.isScalar) {
            writtenCalculatedMap = pending.writtenMapSnapshot
        }
        rebuildState { it.copy(writeOutcome = outcome) }
        return outcome
    }

    fun writeKfmizufil(): BinWriteOutcome? {
        val state = _uiState.value
        val zuDef = state.kfmizufilPair?.first ?: return null
        val audit = state.kfmizufilAudit ?: return null
        val outcome = session.binWriter.writeToDraft(zuDef, audit.proposedKfmizufil)
        _uiState.update { it.copy(kfmizufilWriteOutcome = outcome) }
        return outcome
    }

    private fun rebuildState(mutate: (KfmiopUiState) -> KfmiopUiState = { it }) {
        var publishCalcMap = false
        var calcMapToPublish: Map3d? = null
        var xAxisToPublish: Array<Double>? = null
        var yAxisToPublish: Array<Double>? = null

        synchronized(stateLock) {
            rebuildStateLocked(mutate).let { pending ->
                publishCalcMap = pending.publishCalcMap
                calcMapToPublish = pending.calcMapToPublish
                xAxisToPublish = pending.xAxisToPublish
                yAxisToPublish = pending.yAxisToPublish
            }
        }

        // Emit cross-screen shared workspace updates OUTSIDE stateLock so ViewModels cannot deadlock.
        if (publishCalcMap) session.sharedAxes.setKfmiopCalculatedMap(calcMapToPublish)
        xAxisToPublish?.let { session.sharedAxes.setKfmiopEditedXAxis(it) }
        yAxisToPublish?.let { session.sharedAxes.setKfmiopEditedYAxis(it) }

        refreshLoggedEnvelopeIfNeeded()
    }

    private class PendingWorkspaceEmit(
        val publishCalcMap: Boolean,
        val calcMapToPublish: Map3d?,
        val xAxisToPublish: Array<Double>?,
        val yAxisToPublish: Array<Double>?
    )

    private fun rebuildStateLocked(mutate: (KfmiopUiState) -> KfmiopUiState): PendingWorkspaceEmit {
        val cal: CalibrationState = session.calibration.state.value
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfmiop = kfmiopPair?.second
        val storedRpmOnX = KfmiopAxisConvention.storedRpmOnX(kfmiopPair?.first, platform)
        val normalizedKfmiop = inputKfmiop?.let { KfmiopAxisConvention.normalize(it, storedRpmOnX) }
        val isScalar = normalizedKfmiop != null && normalizedKfmiop.xAxis.isEmpty() && normalizedKfmiop.yAxis.isEmpty()
        val currentScalarValue = if (isScalar) {
            normalizedKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
        } else 0.0

        val allMdnormPairs = if (physics.supportsMdnormScaling && !isScalar) {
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
        val pinChanged = pinKey != lastWrittenPinKey
        if (pinChanged) {
            lastWrittenPinKey = pinKey
            writtenCalculatedMap = null
            yAxisUserEdited = false
        }

        val normalizedChanged = normalizedKfmiop != lastNormalizedKfmiop || isScalar != lastIsScalar
        val scalarValueChanged = currentScalarValue != lastScalarValue
        val mdnormValueChanged = currentMdnormNm != lastCurrentMdnorm
        lastNormalizedKfmiop = normalizedKfmiop
        lastIsScalar = isScalar
        lastScalarValue = currentScalarValue
        lastCurrentMdnorm = currentMdnormNm

        val plsolDefaults = session.settings.loadPlsolModelSettings()
        val kfmizufilPair = if (caps.hasKfmizufilAudit && !isScalar) {
            Me7ProtectionMaps.resolve(cal.tables, Me7ProtectionMaps.Me7MapSpec.KFMIZUFIL, session.context.hack5120)
        } else null

        var publishedForWorkspace: Map3d? = null
        var editedYForWorkspace: Array<Double>? = null

        _uiState.update { prev ->
            val state = mutate(prev)

            val editedScalarValue = if (scalarValueChanged) currentScalarValue.toString() else state.editedScalarValue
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

            val targetMdnormText = if (mdnormValueChanged) {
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

            val targetPressuresRefusal: String? = if (isScalar) null else {
                val mapVal = state.desiredMaxMapPressure.parseDecimalOrNull()
                val boostVal = state.desiredMaxBoostPressure.parseDecimalOrNull()
                val mapLoad = if (mapVal != null && mapVal.isFinite() && mapVal > 0.0) pressureToLoadFn(mapVal) else Double.NaN
                val boostLoad = if (boostVal != null && boostVal.isFinite() && boostVal > 0.0) pressureToLoadFn(boostVal) else Double.NaN
                val axisStart = normalizedKfmiop?.xAxis?.takeIf { it.size >= 2 && it.last() > it.first() }?.firstOrNull()
                when {
                    mapVal == null || !mapVal.isFinite() || mapVal <= 0.0 ->
                        "Target MAP Sensor Max must be a positive pressure (mbar)."
                    boostVal == null || !boostVal.isFinite() || boostVal <= 0.0 ->
                        "Target Boost Pressure Max must be a positive pressure (mbar)."
                    !mapLoad.isFinite() || mapLoad <= 0.0 ->
                        "Target MAP Sensor Max ($mapVal mbar) is too low to produce positive engine load."
                    !boostLoad.isFinite() || boostLoad <= 0.0 ->
                        "Target Boost Pressure Max ($boostVal mbar) is too low to produce positive engine load."
                    axisStart != null && boostLoad <= axisStart ->
                        "Target Boost Pressure Max ($boostVal mbar) corresponds to ${String.format(Locale.ROOT, "%.1f", boostLoad)}% load, which must exceed the first load breakpoint (${String.format(Locale.ROOT, "%.1f", axisStart)}%)."
                    else -> null
                }
            }

            val kfmiopResult = if (!isScalar && normalizedKfmiop != null && targetPressuresRefusal == null) {
                val maxMapPressureVal = state.desiredMaxMapPressure.parseDecimalOrNull()!!
                val maxBoostPressureVal = state.desiredMaxBoostPressure.parseDecimalOrNull()!!
                Kfmiop.calculateKfmiop(
                    baseKfmiop = normalizedKfmiop,
                    maxMapSensorLoad = pressureToLoadFn(maxMapPressureVal),
                    maxBoostPressureLoad = pressureToLoadFn(maxBoostPressureVal),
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

            val editedYAxis = if (normalizedChanged) {
                if (!isScalar && normalizedKfmiop != null && normalizedKfmiop.yAxis.isNotEmpty()) {
                    arrayOf(normalizedKfmiop.yAxis.copyOf())
                } else arrayOf(emptyArray())
            } else state.editedYAxis

            val yAxisRescaleResult = if (!isScalar && kfmiopResult != null && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                runCatching { AxisRescaler.rescaleMap(kfmiopResult.outputKfmiop, newYAxis = editedYAxis[0]) }.getOrNull()
            } else null

            val finalOutputKfmiop = yAxisRescaleResult?.rescaledMap ?: kfmiopResult?.outputKfmiop
            val finalOutputBoost = if (isScalar) null else {
                val boost = kfmiopResult?.outputBoost
                if (boost != null && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                    runCatching { AxisRescaler.rescaleMap(boost, newYAxis = editedYAxis[0]).rescaledMap }.getOrDefault(boost)
                } else boost
            }

            val torqueRefusal = if (isScalar || finalOutputKfmiop == null || zEncoding == null) null
            else KfmiopUiMapper.torqueAboveMaximumRefusal(finalOutputKfmiop, zEncoding, state.mapLabel)
            val writableKfmiop = if (isScalar || finalOutputKfmiop == null || zEncoding == null || torqueRefusal != null) {
                finalOutputKfmiop
            } else KfmiopUiMapper.atEncodableMaximum(finalOutputKfmiop, zEncoding.max)
            val atMaximumNotice = if (isScalar || finalOutputKfmiop == null || zEncoding == null || torqueRefusal != null) {
                null
            } else KfmiopUiMapper.writtenAtMaximumNotice(finalOutputKfmiop, zEncoding)

            val publishedKfmiop = writtenCalculatedMap ?: writableKfmiop
            val kfmizufilAudit = if (publishedKfmiop != null && kfmizufilPair != null) {
                val maxEnc = session.binWriter.encodableRange(kfmizufilPair.first.zAxis)?.endInclusive ?: 99.6
                Me7ProtectionMaps.checkKfmizufil(publishedKfmiop, kfmizufilPair.second, encodableMaxPct = maxEnc)
            } else null

            val (currentPeakBoost, targetPeakBoost) = KfmiopUiMapper.extractPeakBoostSeries(kfmiopResult, finalOutputBoost)

            val platformWriteBlockedReason = workflow.kfmiopWriteBlockedReason(kfmiopPair?.first)
            val writeRefusal = platformWriteBlockedReason ?: scalarTargetRefusal ?: targetPressuresRefusal ?: mdnormTargetRefusal ?: torqueRefusal
            val canWrite = cal.binLoaded && kfmiopPair != null && writeRefusal == null &&
                (if (isScalar) scalarOutputMap != null else finalOutputKfmiop != null)

            publishedForWorkspace = publishedKfmiop
            editedYForWorkspace = if (!isScalar && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) editedYAxis[0] else null

            state.copy(
                platformWriteBlockedReason = platformWriteBlockedReason,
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
                mdnormPair = mdnormPair,
                currentMdnormNm = currentMdnormNm,
                targetMdnormText = targetMdnormText,
                targetMdnormNm = targetMdnormNm,
                mdnormChanged = mdnormChanged,
                mdnormScale = mdnormScale,
                recommendedMdnormNm = recommendedMdnormNm,
                needsHigherMdnorm = needsHigherMdnorm,
                kfmiopResult = kfmiopResult,
                editedYAxis = editedYAxis,
                yAxisRescaleResult = yAxisRescaleResult,
                finalOutputKfmiop = finalOutputKfmiop,
                finalOutputBoost = finalOutputBoost,
                writableKfmiop = writableKfmiop,
                publishedKfmiop = publishedKfmiop,
                atMaximumNotice = atMaximumNotice,
                writeRefusal = writeRefusal,
                writeOutcome = if (pinChanged) null else state.writeOutcome,
                torqueRefusal = torqueRefusal,
                currentPeakBoost = currentPeakBoost,
                targetPeakBoost = targetPeakBoost,
                kfmirlSyncYAxis = kfmirlSyncYAxis,
                kfmizufilPair = kfmizufilPair,
                kfmizufilAudit = kfmizufilAudit,
                canWrite = canWrite
            )
        }

        // Prepare cross-screen shared workspace updates (emitted outside stateLock)
        var publishCalcMap = false
        var calcMapToPublish: Map3d? = null
        var xAxisToPublish: Array<Double>? = null
        var yAxisToPublish: Array<Double>? = null
        if (!hasPublishedCalcMap || publishedForWorkspace != lastPublishedCalcMap) {
            hasPublishedCalcMap = true
            lastPublishedCalcMap = publishedForWorkspace
            publishCalcMap = true
            calcMapToPublish = publishedForWorkspace
            val xAxis = if (!isScalar) publishedForWorkspace?.xAxis else null
            if (xAxis != null && xAxis.isNotEmpty() && !xAxis.contentEquals(lastPublishedXAxis)) {
                lastPublishedXAxis = xAxis.copyOf()
                xAxisToPublish = xAxis.copyOf()
            }
        }
        if (editedYForWorkspace != null &&
            (yAxisUserEdited || (normalizedKfmiop != null && !editedYForWorkspace.contentEquals(normalizedKfmiop.yAxis))) &&
            !editedYForWorkspace.contentEquals(lastPublishedYAxis)
        ) {
            lastPublishedYAxis = editedYForWorkspace.copyOf()
            yAxisToPublish = editedYForWorkspace.copyOf()
        }

        return PendingWorkspaceEmit(publishCalcMap, calcMapToPublish, xAxisToPublish, yAxisToPublish)
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
