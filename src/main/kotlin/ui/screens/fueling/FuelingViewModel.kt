package ui.screens.fueling

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.injector.KrkteScalingResult
import domain.model.injector.TeminRecommendation
import domain.model.injector.TvubResult
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor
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
import ui.screens.configuration.saveHardware
import ui.screens.configuration.sizeText
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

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

/**
 * Immutable UI state rendered by [FuelingScreen] (Injector Scaling + FKKVS tabs and tab metadata).
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `BinFilePreferences`, `KrktePreferences`, `TvubPfiPreferences`,
 * `EcuPlatformPreference`, or `EcuModules`.
 */
data class FuelingUiState(
    val primaryTabLabel: String = "KRKTE",
    val krkteLabel: String = "KRKTE",
    val hasDualInjection: Boolean = false,
    val usesFgat0: Boolean = false,
    val hasFkkvsTab: Boolean = false,
    val hasTeminCard: Boolean = true,
    val fuelingCopy: EcuWorkflowDescriptor.FuelingCopy,
    val binLoaded: Boolean = false,
    // Injector Scaling inputs
    val oldFlowRate: String = "",
    val oldPressure: String = "3.0",
    val oldOperatingPressure: String = "",
    val oldDeadTime: String = "",
    val newFlowRate: String = "",
    val newPressure: String = "3.0",
    val newOperatingPressure: String = "",
    val newDeadTime: String = "",
    val newTvubData: String = "",
    val scalingResult: KrkteScalingResult? = null,
    val tvubResult: TvubResult? = null,
    val resampledTvub: Map3d? = null,
    val errorMessage: String? = null,
    // BIN tables for TVUB / TEMIN
    val tvubPair: Pair<TableDefinition, Map3d>? = null,
    val teminPair: Pair<TableDefinition, Map3d>? = null,
    val teminVaPair: Pair<TableDefinition, Map3d>? = null,
    val currentBinKrkte: Double? = null,
    /** FGAT0 as the BIN has it, where the platform scales injectors with it and the definition lists it. Read only. */
    val currentBinFgat0: Double? = null,
    val currentTeminMs: Double? = null,
    val currentTeminVaMs: Double? = null,
    val idleLoadText: String = "20.0",
    val targetTeminText: String = "",
    val alsoWriteTeminVa: Boolean = true,
    val teminRecommendation: TeminRecommendation? = null,
    val tvubWriteOutcome: BinWriteOutcome? = null,
    val teminWriteOutcome: BinWriteOutcome? = null,
    // FKKVS tab state
    val fkkvsPair: Pair<TableDefinition, Map3d>? = null,
    val fkkvsMinSamplesText: String = "5",
    val fkkvsThresholdText: String = "1.5",
    val fkkvsDampingText: String = "1.0",
    val fkkvsAnalysis: FkkvsAnalysisResult? = null,
    val editedFkkvs: Map3d? = null,
    val isAnalyzingFkkvs: Boolean = false,
    val fkkvsWriteOutcome: BinWriteOutcome? = null,
    // Pending confirmation dialog
    val pendingWrite: FuelingPendingWrite? = null
) {
    val tabTitles: List<String>
        get() = if (hasFkkvsTab) listOf(primaryTabLabel, "Injector Scaling", "FKKVS")
        else listOf(primaryTabLabel, "Injector Scaling")

    val parsedTargetTemin: Double?
        get() = targetTeminText.parseDecimalOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

    /** The table that would be written; none while the logs are being read, as their result replaces it. */
    val effectiveFkkvs: Map3d?
        get() = if (isAnalyzingFkkvs) null else editedFkkvs ?: fkkvsAnalysis?.proposedFkkvs ?: fkkvsPair?.second

    val fkkvsModifiedCount: Int
        get() {
            val base = fkkvsPair?.second?.zAxis ?: return 0
            val next = effectiveFkkvs?.zAxis ?: return 0
            var count = 0
            for (r in base.indices) {
                val baseRow = base[r]
                val nextRow = next.getOrNull(r) ?: continue
                for (c in baseRow.indices) {
                    val v = nextRow.getOrNull(c) ?: continue
                    if (kotlin.math.abs(v - baseRow[c]) > 1e-4) count++
                }
            }
            return count
        }
}

/**
 * Pure domain-to-UI parsing and BIN table lookup helpers for [FuelingViewModel].
 */
object FuelingUiMapper {

    fun findTableInBin(
        mapList: List<Pair<TableDefinition, Map3d>>,
        vararg exactTitles: String
    ): Pair<TableDefinition, Map3d>? {
        for (title in exactTitles) {
            mapList.firstOrNull { (def, map) ->
                def.tableName.equals(title, ignoreCase = true) && map.zAxis.isNotEmpty()
            }?.let { return it }
        }
        for (title in exactTitles) {
            mapList.firstOrNull { (def, map) ->
                (def.tableName.contains(title, ignoreCase = true) ||
                    def.tableDescription.contains(title, ignoreCase = true)) && map.zAxis.isNotEmpty()
            }?.let { return it }
        }
        return null
    }

    fun parsePositiveDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required." }
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite positive number.")
        require(parsed.isFinite() && parsed > 0.0) { "$label must be a finite positive number." }
        return parsed
    }

    fun parseOptionalPositiveDouble(raw: String, default: Double, label: String): Double {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return default
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite positive number.")
        require(parsed.isFinite() && parsed > 0.0) { "$label must be a finite positive number." }
        return parsed
    }

    fun parseOptionalNonNegativeDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0.0
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite non-negative number.")
        require(parsed.isFinite() && parsed >= 0.0) { "$label must be a finite non-negative number." }
        return parsed
    }

    /**
     * Parse `"key:value, key:value"` (or semicolon/newline separated) into a Map of positive
     * voltages to non-negative dead times, preserving European decimal commas inside pairs.
     */
    fun parsePairData(input: String): Map<Double, Double> {
        if (input.isBlank()) return emptyMap()
        val result = linkedMapOf<Double, Double>()
        for (rawPair in splitPairEntries(input)) {
            val pair = rawPair.trim()
            if (pair.isEmpty()) continue
            val parts = pair.split(":")
            require(parts.size == 2) {
                "Invalid TVUB pair '$pair'. Expected voltage:deadtime (e.g., 14.0:0.65)."
            }
            val voltage = parts[0].parseDecimalOrNull()
                ?: throw IllegalArgumentException("TVUB voltage must be a finite positive number.")
            val deadTime = parts[1].parseDecimalOrNull()
                ?: throw IllegalArgumentException("TVUB dead time must be a finite non-negative number.")
            require(voltage > 0.0) { "TVUB voltage must be a finite positive number." }
            require(deadTime >= 0.0) { "TVUB dead time must be a finite non-negative number." }
            result[voltage] = deadTime
        }
        return result
    }

    private fun splitPairEntries(input: String): List<String> {
        if (';' in input || '\n' in input) return input.split(';', '\n')
        if (input.count { it == ':' } <= 1) return listOf(input)
        val nextPairPattern = Regex("""^\s*[+-]?\d+(?:[.,]\d+)?\s*:""")
        val out = mutableListOf<String>()
        var start = 0
        var seenColon = false
        for (i in input.indices) {
            when (input[i]) {
                ':' -> seenColon = true
                ',' -> if (seenColon && nextPairPattern.containsMatchIn(input.substring(i + 1))) {
                    out += input.substring(start, i)
                    start = i + 1
                    seenColon = false
                }
            }
        }
        out += input.substring(start)
        return out
    }
}

/**
 * Presentation ViewModel for [FuelingScreen] (Injector Scaling, TVUB/TEMIN writes, and ME7/MED9
 * FKKVS 16×16 fuel-system linearization) — scoped to [CarSession].
 */
class FuelingViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val workflow = session.ecuModule.workflow
    private val caps = workflow.capabilities

    private val fkkvsGeneration = AtomicLong(0L)
    private var fkkvsJob: Job? = null
    private var lastFkkvsFiles: List<File> = emptyList()
    private var lastFkkvsInput: FkkvsInput? = null
    private var lastInjectorCcMin: Double? = session.settings.hardware.value.injectorCcMin

    /** The new injectors start from the ones the car has. */
    private fun carInjectorText(): String = lastInjectorCcMin?.let(::sizeText).orEmpty()

    /** What an FKKVS result is worked out from; files by path, size and time of last change. */
    private data class FkkvsInput(
        val files: List<Triple<String, Long, Long>>,
        val base: Map3d?,
        /** Min samples, threshold and damping; null without logs, where they work out nothing. */
        val settings: Triple<Int, Double, Double>?,
    )

    private val _uiState: MutableStateFlow<FuelingUiState>
    val uiState: StateFlow<FuelingUiState>

    init {
        val initial = projectCalibration(
            FuelingUiState(
                primaryTabLabel = workflow.nomenclature.fuelingPrimaryTabLabel,
                krkteLabel = workflow.nomenclature.krkteLabel,
                newFlowRate = carInjectorText(),
                hasDualInjection = caps.hasDualInjection,
                usesFgat0 = caps.usesFgat0InsteadOfKrkte,
                hasFkkvsTab = caps.hasFkkvsTab,
                hasTeminCard = caps.hasTeminCard,
                fuelingCopy = workflow.fuelingCopy
            ),
            forceTeminTextSync = true
        )
        _uiState = MutableStateFlow(initial)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                val prevBase = _uiState.value.fkkvsPair?.second
                _uiState.update { current -> projectCalibration(current, forceTeminTextSync = false) }
                val nextBase = _uiState.value.fkkvsPair?.second
                if (prevBase != nextBase && lastFkkvsFiles.isNotEmpty()) {
                    refreshFkkvsAnalysis(lastFkkvsFiles)
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hardware.collect { hardware ->
                if (hardware.injectorCcMin == lastInjectorCcMin) return@collect
                lastInjectorCcMin = hardware.injectorCcMin
                // What was worked out for the old injectors goes with them.
                _uiState.update {
                    projectCalibration(
                        it.copy(newFlowRate = carInjectorText(), scalingResult = null, tvubResult = null, errorMessage = null),
                        forceTeminTextSync = false,
                    )
                }
            }
        }
    }

    // ── Injector Scaling Inputs ───────────────────────────────────────────

    fun updateOldFlowRate(v: String) = _uiState.update { it.copy(oldFlowRate = v) }
    fun updateOldPressure(v: String) = _uiState.update { it.copy(oldPressure = v) }
    fun updateOldOperatingPressure(v: String) = _uiState.update { it.copy(oldOperatingPressure = v) }
    fun updateOldDeadTime(v: String) = _uiState.update { it.copy(oldDeadTime = v) }
    /** A New flow that is a size is the car's injector size; the stock flow is this page's own. */
    fun updateNewFlowRate(v: String) {
        _uiState.update { it.copy(newFlowRate = v) }
        if (caps.hasDualInjection) return
        val size = v.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return
        if (size == lastInjectorCcMin) return
        // Said before the save, so the car's own change does not rewrite what is being typed.
        val previous = lastInjectorCcMin
        lastInjectorCcMin = size
        val error = session.settings.saveHardware { it.copy(injectorCcMin = size, legacyInjectorConflict = null) }
        if (error != null) lastInjectorCcMin = previous
        _uiState.update { projectCalibration(it.copy(errorMessage = error), forceTeminTextSync = false) }
    }
    fun updateNewPressure(v: String) = _uiState.update { it.copy(newPressure = v) }
    fun updateNewOperatingPressure(v: String) = _uiState.update { it.copy(newOperatingPressure = v) }
    fun updateNewDeadTime(v: String) = _uiState.update { it.copy(newDeadTime = v) }
    fun updateNewTvubData(v: String) = _uiState.update { it.copy(newTvubData = v) }

    fun updateIdleLoadText(v: String) {
        _uiState.update { projectCalibration(it.copy(idleLoadText = v), forceTeminTextSync = false) }
    }

    fun updateTargetTeminText(v: String) {
        _uiState.update { it.copy(targetTeminText = v) }
    }

    fun setAlsoWriteTeminVa(enabled: Boolean) {
        _uiState.update { it.copy(alsoWriteTeminVa = enabled) }
    }

    fun applySuggestedTemin() {
        val rec = _uiState.value.teminRecommendation ?: return
        _uiState.update { it.copy(targetTeminText = String.format(Locale.ROOT, "%.3f", rec.recommendedTeminMs)) }
    }

    fun calculateScaling() {
        val state = _uiState.value
        try {
            val oldFlow = FuelingUiMapper.parsePositiveDouble(state.oldFlowRate, "Stock flow rate")
            val newFlow = FuelingUiMapper.parsePositiveDouble(state.newFlowRate, "New flow rate")
            val oldPress = FuelingUiMapper.parseOptionalPositiveDouble(state.oldPressure, 3.0, "Stock rated pressure")
            val newPress = FuelingUiMapper.parseOptionalPositiveDouble(state.newPressure, 3.0, "New rated pressure")
            val oldOpPress = if (state.oldOperatingPressure.isBlank()) null
            else FuelingUiMapper.parsePositiveDouble(state.oldOperatingPressure, "Stock operating pressure")
            val newOpPress = if (state.newOperatingPressure.isBlank()) null
            else FuelingUiMapper.parsePositiveDouble(state.newOperatingPressure, "New operating pressure")
            val oldDt = FuelingUiMapper.parseOptionalNonNegativeDouble(state.oldDeadTime, "Stock dead time")
            val newDt = FuelingUiMapper.parseOptionalNonNegativeDouble(state.newDeadTime, "New dead time")

            val oldSpec = InjectorSpec(
                flowRateCcPerMin = oldFlow,
                fuelPressureBar = oldPress,
                deadTimeMs = oldDt,
                operatingPressureBar = oldOpPress
            )
            val tvubMap = FuelingUiMapper.parsePairData(state.newTvubData)
            val newSpec = InjectorSpec(
                flowRateCcPerMin = newFlow,
                fuelPressureBar = newPress,
                deadTimeMs = newDt,
                deadTimeVoltageTable = tvubMap,
                operatingPressureBar = newOpPress
            )

            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            val tvub = if (tvubMap.isNotEmpty() || newDt > 0.0) {
                InjectorScalingSolver.computeTvub(newSpec)
            } else null

            _uiState.update {
                projectCalibration(
                    it.copy(
                        scalingResult = scaling,
                        tvubResult = tvub,
                        errorMessage = null
                    ),
                    forceTeminTextSync = false
                )
            }
        } catch (e: IllegalArgumentException) {
            _uiState.update {
                projectCalibration(
                    it.copy(
                        scalingResult = null,
                        tvubResult = null,
                        errorMessage = e.message ?: "Invalid injector input."
                    ),
                    forceTeminTextSync = false
                )
            }
        }
    }

    fun resetScaling() {
        _uiState.update {
            projectCalibration(
                it.copy(
                    oldFlowRate = "",
                    oldPressure = "3.0",
                    oldOperatingPressure = "",
                    oldDeadTime = "",
                    newFlowRate = carInjectorText(),
                    newPressure = "3.0",
                    newOperatingPressure = "",
                    newDeadTime = "",
                    newTvubData = "",
                    scalingResult = null,
                    tvubResult = null,
                    errorMessage = null
                ),
                forceTeminTextSync = false
            )
        }
    }

    // ── FKKVS Analysis ────────────────────────────────────────────────────

    fun updateFkkvsMinSamples(v: String) {
        _uiState.update { it.copy(fkkvsMinSamplesText = v) }
        refreshFkkvsAnalysis(lastFkkvsFiles)
    }

    fun updateFkkvsThreshold(v: String) {
        _uiState.update { it.copy(fkkvsThresholdText = v) }
        refreshFkkvsAnalysis(lastFkkvsFiles)
    }

    fun updateFkkvsDamping(v: String) {
        _uiState.update { it.copy(fkkvsDampingText = v) }
        refreshFkkvsAnalysis(lastFkkvsFiles)
    }

    fun refreshFkkvsAnalysis(files: List<File>) {
        lastFkkvsFiles = files
        val state = _uiState.value
        val baseMap = state.fkkvsPair?.second
        val minSamples = state.fkkvsMinSamplesText.trim().toIntOrNull()?.coerceAtLeast(1) ?: 5
        val threshold = state.fkkvsThresholdText.parseDecimalOrNull()?.coerceAtLeast(0.0) ?: 1.5
        val damping = state.fkkvsDampingText.parseDecimalOrNull()?.coerceIn(0.1, 1.0) ?: 1.0
        val input = FkkvsInput(
            files = files.map { Triple(it.path, it.length(), it.lastModified()) },
            base = baseMap,
            settings = Triple(minSamples, threshold, damping).takeIf { files.isNotEmpty() },
        )
        // The view asks each time it is opened. The same input gives the same result, so it stays, edits and all.
        if (input == lastFkkvsInput && (files.isEmpty() || state.isAnalyzingFkkvs || state.fkkvsAnalysis != null)) return
        lastFkkvsInput = input

        val gen = fkkvsGeneration.incrementAndGet()
        fkkvsJob?.cancel()
        val analyse = baseMap != null && files.isNotEmpty()
        // What came from the earlier input goes at once, with a confirmation still open for it.
        _uiState.update {
            it.copy(
                fkkvsAnalysis = null,
                editedFkkvs = null,
                isAnalyzingFkkvs = analyse,
                pendingWrite = it.pendingWrite.takeUnless { write -> write is FuelingPendingWrite.Fkkvs },
            )
        }
        if (baseMap == null || !analyse) return

        fkkvsJob = viewModelScope.launch {
            try {
                val rawResult = session.logs.analyzeFkkvsFiles(
                    files = files,
                    baseFkkvs = baseMap,
                    minSamplesPerCell = minSamples,
                    trimThresholdPercent = threshold,
                    dampingFactor = damping
                )
                val skipped = withContext(session.dispatchers.io) { FkkvsAnalyzer.findSkippedFileWarnings(files) }
                val result = rawResult.copy(warnings = rawResult.warnings + skipped)
                if (gen == fkkvsGeneration.get()) {
                    _uiState.update { it.copy(fkkvsAnalysis = result, isAnalyzingFkkvs = false) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (gen == fkkvsGeneration.get()) {
                    _uiState.update { it.copy(fkkvsAnalysis = null, isAnalyzingFkkvs = false) }
                }
            }
        }
    }

    fun editFkkvs(updated: Map3d) {
        if (_uiState.value.isAnalyzingFkkvs) return
        val base = _uiState.value.fkkvsPair?.second ?: return
        if (updated.zAxis.size != base.zAxis.size ||
            (updated.zAxis.firstOrNull()?.size ?: 0) != (base.zAxis.firstOrNull()?.size ?: 0)
        ) return
        _uiState.update { it.copy(editedFkkvs = updated) }
    }

    fun pasteFkkvs(pasted: Map3d): String? {
        if (_uiState.value.isAnalyzingFkkvs) return "The logs are still being read."
        val base = _uiState.value.fkkvsPair?.second ?: return "FKKVS is not in this definition."
        val expectedRows = base.zAxis.size
        val expectedCols = base.zAxis.firstOrNull()?.size ?: 0
        val actualRows = pasted.zAxis.size
        val actualCols = pasted.zAxis.firstOrNull()?.size ?: 0
        if (actualRows != expectedRows || actualCols != expectedCols) {
            return "Pasted table size ($actualRows×$actualCols) does not match FKKVS ($expectedRows×$expectedCols)."
        }
        val clamped = Array(expectedRows) { r ->
            Array(expectedCols) { c -> pasted.zAxis[r][c] }
        }
        _uiState.update { it.copy(editedFkkvs = Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), clamped)) }
        return null
    }

    fun resetEditedFkkvs() {
        _uiState.update { it.copy(editedFkkvs = null) }
    }

    // ── Writes ────────────────────────────────────────────────────────────

    fun requestTvubWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val def = state.tvubPair?.first ?: return
        val resampled = state.resampledTvub ?: return
        _uiState.update {
            it.copy(
                pendingWrite = FuelingPendingWrite.Tvub(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(def.tableName),
                    message = "Write resampled ${def.tableName} dead-time values onto the BIN's native voltage axis?",
                    definition = def,
                    resampledMap = resampled
                )
            )
        }
    }

    fun requestTeminWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val temin = state.teminPair ?: return
        val targetVal = state.parsedTargetTemin ?: return
        val writeVa = state.alsoWriteTeminVa && state.teminVaPair != null
        val labelStr = if (writeVa) "TEMIN and TEMINVA" else "TEMIN"
        val scalarMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(targetVal)))
        val batch = buildList {
            add(temin.first to scalarMap)
            if (writeVa) add(state.teminVaPair!!.first to scalarMap)
        }
        _uiState.update {
            it.copy(
                pendingWrite = FuelingPendingWrite.Temin(
                    target = writeTarget,
                    title = writeTarget.writeQuestion(labelStr),
                    message = "Write ${String.format(Locale.ROOT, "%.3f", targetVal)} ms to $labelStr?",
                    batch = batch
                )
            )
        }
    }

    fun requestFkkvsWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val def = state.fkkvsPair?.first ?: return
        val effective = state.effectiveFkkvs ?: return
        val modifiedCount = state.fkkvsModifiedCount
        if (modifiedCount <= 0) return
        _uiState.update {
            it.copy(
                pendingWrite = FuelingPendingWrite.Fkkvs(
                    target = writeTarget,
                    title = writeTarget.writeQuestion("FKKVS"),
                    message = "Write $modifiedCount updated FKKVS cell(s) to the draft BIN? (Axes remain untouched.)",
                    definition = def,
                    zOnlyMap = Map3d(emptyArray(), emptyArray(), effective.zAxis)
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        return when (pending) {
            is FuelingPendingWrite.Tvub -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.resampledMap, asked = pending.target)
                _uiState.update { it.copy(tvubWriteOutcome = out) }
                out
            }
            is FuelingPendingWrite.Temin -> {
                val out = session.binWriter.writeBatchToDraft(pending.batch, asked = pending.target)
                _uiState.update { it.copy(teminWriteOutcome = out) }
                out
            }
            is FuelingPendingWrite.Fkkvs -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.zOnlyMap, asked = pending.target)
                _uiState.update { it.copy(fkkvsWriteOutcome = out) }
                out
            }
        }
    }

    fun clearTvubSuccessOutcome() {
        _uiState.update { if (it.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(tvubWriteOutcome = null) else it }
    }

    fun clearTeminSuccessOutcome() {
        _uiState.update { if (it.teminWriteOutcome is BinWriteOutcome.Success) it.copy(teminWriteOutcome = null) else it }
    }

    fun clearFkkvsSuccessOutcome() {
        _uiState.update { if (it.fkkvsWriteOutcome is BinWriteOutcome.Success) it.copy(fkkvsWriteOutcome = null) else it }
    }

    override fun close() {
        fkkvsGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    private fun projectCalibration(state: FuelingUiState, forceTeminTextSync: Boolean): FuelingUiState {
        val cal = session.calibration.state.value
        val tables = cal.tables

        val tvubPair = if (caps.hasDualInjection) {
            session.calibration.findMap(CalibrationMapSlot.TVUB_PFI)
                ?: FuelingUiMapper.findTableInBin(tables, "TVUB_PFI", "TVUBAT", "TVUB")
        } else {
            FuelingUiMapper.findTableInBin(tables, "TVUB", "TVUBAT")
        }
        val teminPair = FuelingUiMapper.findTableInBin(tables, "TEMIN")
        val teminVaPair = FuelingUiMapper.findTableInBin(tables, "TEMINVA")
        val fkkvsPair = FuelingUiMapper.findTableInBin(tables, "FKKVS")?.let { (def, map) -> def to FkkvsAnalyzer.onEcuTimes(def, map) }

        val currentBinKrkte = session.calibration.findMap(CalibrationMapSlot.KRKTE)
            ?.second?.zAxis?.firstOrNull()?.firstOrNull()
            ?: FuelingUiMapper.findTableInBin(tables, "KRKTE", "KRKATE")
                ?.second?.zAxis?.firstOrNull()?.firstOrNull()

        val currentBinFgat0 = if (!state.usesFgat0) null else
            (session.calibration.findMap(CalibrationMapSlot.KRKTE) ?: FuelingUiMapper.findTableInBin(tables, "FGAT0"))
                ?.takeIf { it.first.tableName == "FGAT0" }
                ?.second?.zAxis?.firstOrNull()?.firstOrNull()

        val currentTeminMs = teminPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        val currentTeminVaMs = teminVaPair?.second?.zAxis?.firstOrNull()?.firstOrNull()

        val teminChanged = currentTeminMs != state.currentTeminMs
        val targetTeminText = if (forceTeminTextSync || teminChanged) {
            currentTeminMs?.let { String.format(Locale.ROOT, "%.3f", it) } ?: ""
        } else state.targetTeminText

        val resampledTvub = if (state.tvubResult != null && tvubPair != null) {
            runCatching { InjectorScalingSolver.resampleTvubForMap(state.tvubResult, tvubPair.second) }.getOrNull()
        } else null

        val effectiveKrkte = when {
            currentBinKrkte != null && state.scalingResult != null -> currentBinKrkte * state.scalingResult.scaleFactor
            currentBinKrkte != null -> currentBinKrkte
            else -> null
        }
        val idleLoadVal = state.idleLoadText.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 20.0
        val teminRec = effectiveKrkte?.takeIf { it > 0.0 }?.let {
            InjectorScalingSolver.computeTemin(idleLoadVal, it, currentTeminMs)
        }

        return state.copy(
            binLoaded = cal.binLoaded,
            tvubPair = tvubPair,
            teminPair = teminPair,
            teminVaPair = teminVaPair,
            fkkvsPair = fkkvsPair,
            currentBinKrkte = currentBinKrkte,
            currentBinFgat0 = currentBinFgat0,
            currentTeminMs = currentTeminMs,
            currentTeminVaMs = currentTeminVaMs,
            targetTeminText = targetTeminText,
            resampledTvub = resampledTvub,
            teminRecommendation = teminRec
        )
    }
}
