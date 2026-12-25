package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.presets.EnginePreset
import domain.model.presets.FuelPreset
import domain.port.BinWriteOutcome
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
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
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Presentation ViewModel for MED17 Injectors (`Port Injector`, `Direct Injector`, `Dead Time`)
 * and MED17 PFI Share — scoped to [CarSession].
 *
 * Writes go directly from `WriteBand` as a single atomic `BinWriteGateway.writeBatchToDraft` call
 * guarded synchronously against BIN/definition switches and in-flight re-reads (#288).
 */
class DualInjectionViewModel(
    private val session: CarSession,
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default,
    )

    private val pfiLogGeneration = AtomicLong(0L)
    private var pfiLogJob: Job? = null
    private var loadedLogData: Map<Med17LogFileContract.Header, List<Double>>? = null
    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private var lastBinIdentity: Pair<File?, Int> =
        session.calibration.state.value.mapSource?.canonicalFile to session.calibration.state.value.tables.size

    private val _uiState: MutableStateFlow<DualInjectionUiState>
    val uiState: StateFlow<DualInjectionUiState>

    init {
        val primary = session.settings.loadPrimaryFuelingSettings()
        val dual = session.settings.loadDualInjectionSettings()
        val seeded = projectCalibration(DualInjectionHelpers.applySettings(DualInjectionUiState(), primary, dual))
        _uiState = MutableStateFlow(seeded)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { cal ->
                val identity = cal.mapSource?.canonicalFile to cal.tables.size
                val binChanged = identity != lastBinIdentity
                lastBinIdentity = identity
                _uiState.update { current ->
                    val cleaned = if (binChanged) {
                        current.copy(
                            port = current.port.copy(
                                writeOutcome = null,
                                tvubWriteOutcome = null,
                                tvubEdited = false,
                            ),
                            direct = current.direct.copy(writeOutcome = null),
                            split = current.split.copy(
                                splitWriteOutcome = null,
                                suggestedEdited = false,
                                targetDiUserEdited = false,
                            ),
                        )
                    } else {
                        current
                    }
                    projectCalibration(cleaned)
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    val p = session.settings.loadPrimaryFuelingSettings()
                    val d = session.settings.loadDualInjectionSettings()
                    _uiState.update { current ->
                        projectCalibration(DualInjectionHelpers.applySettings(current, p, d))
                    }
                }
            }
        }
    }

    // ── Seed Initial Split KRKATE (screenshot harness / deep link) ────────

    fun seedInitialSplitKrkate(initialKrktePfi: String?, initialKrkteGdi: String?) {
        if (initialKrktePfi == null && initialKrkteGdi == null) return
        _uiState.update { current ->
            val updated = current.copy(
                split = current.split.copy(
                    portKrkte = initialKrktePfi ?: current.split.portKrkte,
                    diKrkte = initialKrkteGdi ?: current.split.diKrkte,
                ),
            )
            DualInjectionHelpers.recomputePfiShare(updated, loadedLogData)
        }
    }

    // ── Engine & Fuel Inputs (shared across Port & Direct Injector) ───────

    fun updateAirDensity(value: String) = updateEngineFuel({ it.copy(airDensity = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(airDensity = it) } ?: p
    }

    fun updateDisplacement(value: String) = updateEngineFuel({ it.copy(displacement = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(displacement = it) } ?: p
    }

    fun updateCylinders(value: String) = updateEngineFuel({ it.copy(cylinders = value) }) { p ->
        value.toIntOrNull()?.takeIf { it > 0 }?.let { p.copy(numCylinders = it) } ?: p
    }

    fun updateE0Density(value: String) = updateEngineFuel({ it.copy(e0Density = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e0Density = it) } ?: p
    }

    fun updateE0Afr(value: String) = updateEngineFuel({ it.copy(e0Afr = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e0Afr = it) } ?: p
    }

    fun updateE100Density(value: String) = updateEngineFuel({ it.copy(e100Density = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e100Density = it) } ?: p
    }

    fun updateE100Afr(value: String) = updateEngineFuel({ it.copy(e100Afr = value) }) { p ->
        value.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e100Afr = it) } ?: p
    }

    fun applyEnginePreset(preset: EnginePreset) {
        val dispL = preset.displacementCc / 1000.0
        updateEngineFuel(
            { it.copy(displacement = DualInjectionHelpers.formatCompact(dispL), cylinders = preset.cylinderCount.toString()) },
        ) { p -> p.copy(displacement = dispL, numCylinders = preset.cylinderCount) }
    }

    fun applyE0FuelPreset(preset: FuelPreset) {
        updateEngineFuel(
            { it.copy(e0Density = DualInjectionHelpers.formatCompact(preset.densityGPerCc), e0Afr = DualInjectionHelpers.formatCompact(preset.stoichAfr)) },
        ) { p -> p.copy(e0Density = preset.densityGPerCc, e0Afr = preset.stoichAfr) }
    }

    fun applyE100FuelPreset(preset: FuelPreset) {
        updateEngineFuel(
            { it.copy(e100Density = DualInjectionHelpers.formatCompact(preset.densityGPerCc), e100Afr = DualInjectionHelpers.formatCompact(preset.stoichAfr)) },
        ) { p -> p.copy(e100Density = preset.densityGPerCc, e100Afr = preset.stoichAfr) }
    }

    // ── Port Injector & Dead Time Actions ─────────────────────────────────

    fun updatePortFlowRate(v: String) {
        v.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { flow ->
            saveDualPrefs { it.copy(portInjectorFlowRateCcMin = flow) }
        }
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(flowRate = v))) }
    }

    fun updatePortRatedPressure(v: String) {
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(ratedPressure = v))) }
    }

    fun updatePortEcuReferencePressure(v: String) {
        v.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { ref ->
            saveDualPrefs { it.copy(referencePortDifferentialPressureBar = ref) }
        }
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(ecuReferencePressure = v))) }
    }

    fun applyPortInjectorPreset(flowCcMin: Double, ratedPressureBar: Double) {
        saveDualPrefs {
            it.copy(
                portInjectorFlowRateCcMin = flowCcMin,
                referencePortDifferentialPressureBar = ratedPressureBar,
            )
        }
        _uiState.update {
            DualInjectionHelpers.recomputeInjectorCalculations(
                it.copy(
                    port = it.port.copy(
                        flowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(ratedPressureBar),
                        ecuReferencePressure = DualInjectionHelpers.formatCompact(Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR),
                    ),
                ),
            )
        }
    }

    fun selectPortMapSwitch(index: Int) {
        _uiState.update { projectCalibration(it.copy(port = it.port.copy(selectedSwitch = index))) }
    }

    fun setAllPortMapSwitches(all: Boolean) {
        _uiState.update { it.copy(port = it.port.copy(allSwitches = all)) }
    }

    fun writePortInjector(): BinWriteOutcome {
        val port = _uiState.value.port
        val result = port.result ?: return recordPortWrite(BinWriteOutcome.Error("Enter valid injector inputs first."))
        val batch = DualInjectionHelpers.resolveInjectorWriteBatch(
            catalog = port.catalog,
            nativeMap = port.pfiMap,
            selectedSwitch = port.selectedSwitch,
            allSwitches = port.allSwitches,
            result = result,
        )
        if (batch.isEmpty()) {
            return recordPortWrite(BinWriteOutcome.Error("KRKATE_PFI is not in this definition"))
        }
        verifyLiveWriteDefinitions(batch)?.let { return recordPortWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch)
        return recordPortWrite(outcome)
    }

    fun updatePortTvubPairs(v: String) {
        _uiState.update {
            DualInjectionHelpers.recomputeTvub(
                it.copy(port = it.port.copy(tvubPairs = v, tvubEdited = false)),
                forceRecalc = true,
            )
        }
    }

    fun updatePortTvub14v(v: String) {
        v.toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { dt ->
            saveDualPrefs { it.copy(portInjectorDeadTimeMs = dt) }
        }
        _uiState.update {
            DualInjectionHelpers.recomputeTvub(
                it.copy(port = it.port.copy(tvubDeadTime14v = v, tvubEdited = false)),
                forceRecalc = true,
            )
        }
    }

    fun editTvubMap(edited: Map3d) {
        _uiState.update { it.copy(port = it.port.copy(tvubCalculatedMap = edited, tvubEdited = true, tvubError = null)) }
    }

    fun pasteTvubMap(pasted: Map3d): String? {
        val target = _uiState.value.port.tvubPfiMap?.second ?: return "TVUB_PFI is not in this definition"
        if (pasted.zAxis.size != target.zAxis.size || pasted.zAxis[0].size != target.zAxis[0].size) {
            return "Pasted shape does not match TVUB_PFI (${target.zAxis.size}×${target.zAxis[0].size})"
        }
        if (pasted.zAxis.any { row -> row.any { !it.isFinite() || it < 0.0 } }) {
            return "TVUB_PFI values must be finite and non-negative"
        }
        val preserved = Map3d(target.xAxis.copyOf(), target.yAxis.copyOf(), pasted.zAxis)
        editTvubMap(preserved)
        return null
    }

    fun resetTvubMap() {
        _uiState.update {
            DualInjectionHelpers.recomputeTvub(it.copy(port = it.port.copy(tvubEdited = false)), forceRecalc = true)
        }
    }

    fun writePortTvub(): BinWriteOutcome {
        val port = _uiState.value.port
        val (def, _) = port.tvubPfiMap ?: return recordTvubWrite(BinWriteOutcome.Error("TVUB_PFI is not in this definition"))
        val calc = port.tvubCalculatedMap ?: return recordTvubWrite(BinWriteOutcome.Error("No TVUB_PFI values to write"))
        // Z-only write: preserve native voltage axis bytes.
        val batch = listOf(def to Map3d(emptyArray(), emptyArray(), calc.zAxis))
        verifyLiveWriteDefinitions(batch)?.let { return recordTvubWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch)
        return recordTvubWrite(outcome)
    }

    // ── Direct Injector Actions ───────────────────────────────────────────

    fun updateDirectFlowRate(v: String) {
        v.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { flow ->
            saveDualPrefs { it.copy(directInjectorFlowRateCcMin = flow) }
        }
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(flowRate = v))) }
    }

    fun updateDirectRatedPressure(v: String) {
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(ratedPressure = v))) }
    }

    fun updateDirectEcuReferencePressure(v: String) {
        v.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { ref ->
            saveDualPrefs { it.copy(referenceDirectPressureBarAbsolute = ref) }
        }
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(ecuReferencePressure = v))) }
    }

    fun applyDirectInjectorPreset(flowCcMin: Double, ratedPressureBar: Double) {
        saveDualPrefs {
            it.copy(
                directInjectorFlowRateCcMin = flowCcMin,
                directInjectorFuelPressureBar = ratedPressureBar,
                referenceDirectPressureBarAbsolute = ratedPressureBar,
            )
        }
        _uiState.update {
            DualInjectionHelpers.recomputeInjectorCalculations(
                it.copy(
                    direct = it.direct.copy(
                        flowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(ratedPressureBar),
                        ecuReferencePressure = DualInjectionHelpers.formatCompact(ratedPressureBar),
                    ),
                ),
            )
        }
    }

    fun selectDirectMapSwitch(index: Int) {
        _uiState.update { projectCalibration(it.copy(direct = it.direct.copy(selectedSwitch = index))) }
    }

    fun setAllDirectMapSwitches(all: Boolean) {
        _uiState.update { it.copy(direct = it.direct.copy(allSwitches = all)) }
    }

    fun writeDirectInjector(): BinWriteOutcome {
        val direct = _uiState.value.direct
        val result = direct.result ?: return recordDirectWrite(BinWriteOutcome.Error("Enter valid injector inputs first."))
        val batch = DualInjectionHelpers.resolveInjectorWriteBatch(
            catalog = direct.catalog,
            nativeMap = direct.gdiMap,
            selectedSwitch = direct.selectedSwitch,
            allSwitches = direct.allSwitches,
            result = result,
        )
        if (batch.isEmpty()) {
            return recordDirectWrite(BinWriteOutcome.Error("KRKATE_GDI is not in this definition"))
        }
        verifyLiveWriteDefinitions(batch)?.let { return recordDirectWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch)
        return recordDirectWrite(outcome)
    }

    // ── PFI Share Actions ─────────────────────────────────────────────────

    fun selectPfiShareView(view: Med17PfiShareView) {
        _uiState.update { it.copy(split = it.split.copy(selectedView = view)) }
    }

    fun updateTargetDiOnTime(value: String) {
        _uiState.update { current ->
            val updated = current.copy(
                split = current.split.copy(
                    targetDiOnTimeMs = value,
                    targetDiUserEdited = true,
                    suggestedEdited = false,
                ),
            )
            DualInjectionHelpers.recomputePfiShare(updated, loadedLogData, preserveEditedGrid = false)
        }
    }

    fun selectPfiMapSwitch(index: Int) {
        _uiState.update { current ->
            val updated = current.copy(
                split = current.split.copy(
                    selectedSwitch = index,
                    userOverrodeSwitch = true,
                    suggestedEdited = false,
                ),
            )
            DualInjectionHelpers.recomputePfiShare(projectCalibration(updated), loadedLogData, preserveEditedGrid = false)
        }
    }

    fun setAllPfiMapSwitches(all: Boolean) {
        _uiState.update { it.copy(split = it.split.copy(allSwitches = all)) }
    }

    fun editPfiSuggestedMap(edited: Map3d) {
        _uiState.update { current ->
            val curMap = current.split.currentTableMap
            val clampedZ = Array(edited.zAxis.size) { r ->
                Array(edited.zAxis[r].size) { c ->
                    edited.zAxis[r][c].coerceIn(0.0, 100.0)
                }
            }
            val nextSuggested = Map3d(edited.xAxis.copyOf(), edited.yAxis.copyOf(), clampedZ)
            val nextChange = curMap?.let { DualInjectionHelpers.computeDeltaMap(nextSuggested, it) }
            current.copy(
                split = current.split.copy(
                    suggestedTableMap = nextSuggested,
                    changeTableMap = nextChange,
                    suggestedEdited = true,
                    errorMessage = null,
                ),
            )
        }
    }

    fun pastePfiSuggestedMap(pasted: Map3d): String? {
        val current = _uiState.value.split.currentTableMap ?: return "PFI share is not in this definition"
        if (pasted.zAxis.size != current.zAxis.size || pasted.zAxis[0].size != current.zAxis[0].size) {
            return "Pasted shape does not match PFI share (${current.zAxis.size}×${current.zAxis[0].size})"
        }
        if (pasted.zAxis.any { row -> row.any { !it.isFinite() || it < 0.0 || it > 100.0 } }) {
            return "PFI share values must be between 0 and 100 %"
        }
        editPfiSuggestedMap(Map3d(current.xAxis.copyOf(), current.yAxis.copyOf(), pasted.zAxis))
        return null
    }

    fun resetPfiSuggestedMap() {
        _uiState.update { current ->
            DualInjectionHelpers.recomputePfiShare(
                current.copy(split = current.split.copy(suggestedEdited = false)),
                loadedLogData,
                preserveEditedGrid = false,
            )
        }
    }

    fun resetSplitToDefault(silent: Boolean = false) {
        pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        pfiLogJob = null
        loadedLogData = null
        _uiState.update { current ->
            projectCalibration(
                current.copy(
                    split = current.split.copy(
                        hasLogDiTime = false,
                        loggedFileCount = 0,
                        railDiagnostics = null,
                        loggedSwitch = null,
                        suggestedEdited = false,
                        logStatus = if (silent) null else "Reset to default",
                        errorMessage = null,
                        showProgress = false,
                    ),
                ),
            )
        }
    }

    fun loadPfiLog(logFile: File) = loadPfiLogs(listOf(logFile))

    fun loadPfiLogs(files: List<File>) {
        if (files.isEmpty()) {
            resetSplitToDefault(silent = true)
            return
        }
        val runId = pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        loadedLogData = null
        _uiState.update { current ->
            current.copy(
                split = current.split.copy(
                    showProgress = true,
                    logStatus = "Loading...",
                    errorMessage = null,
                ),
            )
        }

        pfiLogJob = viewModelScope.launch {
            try {
                val parsedList = files.map { file -> session.logs.parsePfiSplitFile(file) }
                if (runId != pfiLogGeneration.get()) return@launch

                val merged = mergePfiLogs(parsedList)
                val railDiag = FuelRailDiagnostics.analyze(merged)
                if (runId != pfiLogGeneration.get()) return@launch
                loadedLogData = merged

                val ethLabel = PfiShareCalculator.extractLoggedEthanolPercent(merged)?.let {
                    String.format(Locale.ROOT, " · E%.1f%%", it)
                } ?: ""
                val msLabel = PfiShareCalculator.extractLoggedMapSwitch(merged)?.let {
                    " · Map switch $it"
                } ?: ""
                val status = "Loaded ${files.size} log${if (files.size == 1) "" else "s"}$ethLabel$msLabel"

                _uiState.update { current ->
                    projectCalibration(
                        current.copy(
                            split = current.split.copy(
                                loggedFileCount = files.size,
                                railDiagnostics = railDiag.takeIf { it.hasAnyData },
                                suggestedEdited = false,
                                logStatus = status,
                                showProgress = false,
                            ),
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (runId == pfiLogGeneration.get()) {
                    _uiState.update { current ->
                        current.copy(
                            split = current.split.copy(
                                loggedFileCount = 0,
                                railDiagnostics = null,
                                logStatus = "Could not read log: ${e.message ?: e::class.simpleName}",
                                showProgress = false,
                            ),
                        )
                    }
                }
            } finally {
                if (runId == pfiLogGeneration.get()) {
                    _uiState.update { it.copy(split = it.split.copy(showProgress = false)) }
                }
            }
        }
    }

    fun writePfiShare(): BinWriteOutcome {
        val split = _uiState.value.split
        val batch = DualInjectionHelpers.resolvePfiShareWriteBatch(split)
        if (batch.isEmpty()) {
            return recordSplitWrite(BinWriteOutcome.Error("PFI share is not in this definition"))
        }
        verifyLiveWriteDefinitions(batch)?.let { return recordSplitWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch)
        return recordSplitWrite(outcome)
    }

    fun clearPortWriteSuccess() = _uiState.update {
        if (it.port.writeOutcome is BinWriteOutcome.Success) it.copy(port = it.port.copy(writeOutcome = null)) else it
    }

    fun clearPortTvubWriteSuccess() = _uiState.update {
        if (it.port.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(port = it.port.copy(tvubWriteOutcome = null)) else it
    }

    fun clearDirectWriteSuccess() = _uiState.update {
        if (it.direct.writeOutcome is BinWriteOutcome.Success) it.copy(direct = it.direct.copy(writeOutcome = null)) else it
    }

    fun clearSplitWriteSuccess() = _uiState.update {
        if (it.split.splitWriteOutcome is BinWriteOutcome.Success) it.copy(split = it.split.copy(splitWriteOutcome = null)) else it
    }

    // ── Legacy ViewModel Compatibility (for out-of-scope domain tests) ────

    fun applyPortPreset(flowCcMin: Double, pressureBar: Double) {
        _uiState.update {
            it.copy(
                port = it.port.copy(
                    oldFlowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                    oldPressure = DualInjectionHelpers.formatCompact(pressureBar),
                ),
            )
        }
    }

    fun updatePortNewFlowRate(v: String) = _uiState.update { it.copy(port = it.port.copy(newFlowRate = v)) }
    fun updatePortOldPressure(v: String) = _uiState.update { it.copy(port = it.port.copy(oldPressure = v)) }
    fun updatePortNewPressure(v: String) = _uiState.update { it.copy(port = it.port.copy(newPressure = v)) }
    fun setPortDs1Scope(scope: Ds1KrkateSlotScope) = _uiState.update { it.copy(port = it.port.copy(ds1Scope = scope)) }

    fun calculatePortScaling() {
        val port = _uiState.value.port
        try {
            val oldSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldFlowRate, "Stock port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldPressure, "Stock port fuel pressure"),
            )
            val newSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newFlowRate, "New port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newPressure, "New port fuel pressure"),
            )
            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            saveDualPrefs {
                it.copy(
                    portInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin,
                    referencePortDifferentialPressureBar = oldSpec.fuelPressureBar,
                )
            }
            _uiState.update { state ->
                state.copy(
                    port = state.port.copy(scalingResult = scaling, errorMessage = null),
                    split = state.split.copy(referencePfiPressure = DualInjectionHelpers.formatCompact(oldSpec.fuelPressureBar)),
                )
            }
        } catch (e: Exception) {
            _uiState.update { it.copy(port = it.port.copy(scalingResult = null, errorMessage = e.message)) }
        }
    }

    fun requestPortDs1Write(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val factor = port.scalingResult?.scaleFactor ?: return
        val defs = buildList {
            when (port.ds1Scope) {
                Ds1KrkateSlotScope.ALL_GASOLINE -> addAll(port.ds1Slots.gasolineSlots)
                Ds1KrkateSlotScope.ALL_ETHANOL -> addAll(port.ds1Slots.ethanolSlots)
                Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> {
                    addAll(port.ds1Slots.gasolineSlots)
                    addAll(port.ds1Slots.ethanolSlots)
                    port.pfiMap?.first?.let { native ->
                        if (none { it.zAxis.address == native.zAxis.address }) add(native)
                    }
                }
            }
        }
        val byAddr = session.calibration.state.value.tables.associateBy { it.first.zAxis.address }
        val writes = defs.mapNotNull { def ->
            val cur = byAddr[def.zAxis.address]?.second?.zAxis?.firstOrNull()?.firstOrNull() ?: return@mapNotNull null
            if (!cur.isFinite() || cur <= 0.0) return@mapNotNull null
            def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(cur * factor)))
        }
        if (writes.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortDs1Batch(
                    title = "Write DS1 KRKATE_PFI (${writes.size} slots)",
                    message = "Scale ${writes.size} KRKATE_PFI scalar(s) atomically",
                    writes = writes,
                ),
            )
        }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }
        return when (pending) {
            is DualInjectionPendingWrite.PortDs1Batch -> {
                verifyLiveWriteDefinitions(pending.writes)?.let { return recordPortWrite(it) }
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                _uiState.update {
                    it.copy(
                        port = it.port.copy(
                            writeOutcome = out,
                            scalingResult = if (out is BinWriteOutcome.Success) null else it.port.scalingResult,
                        ),
                    )
                }
                out
            }
        }
    }

    fun loadBinKrkateIntoSplit() {
        val ctx = _uiState.value.split.binKrkateContext ?: return
        val autoPort = ctx.blendedPfiKrkate?.let(DualInjectionHelpers::format6)
        val autoDi = ctx.blendedGdiKrkate?.let(DualInjectionHelpers::format6)
        _uiState.update { current ->
            current.copy(
                split = current.split.copy(
                    portKrkte = autoPort ?: current.split.portKrkte,
                    diKrkte = autoDi ?: current.split.diKrkte,
                    lastAutoPortKrkte = autoPort ?: current.split.lastAutoPortKrkte,
                    lastAutoDiKrkte = autoDi ?: current.split.lastAutoDiKrkte,
                ),
            )
        }
    }

    fun updateSplitPortKrkte(v: String) = _uiState.update { it.copy(split = it.split.copy(portKrkte = v)) }
    fun updateSplitDiKrkte(v: String) = _uiState.update { it.copy(split = it.split.copy(diKrkte = v)) }
    fun updateSplitReferencePfiPressure(v: String) = _uiState.update { it.copy(split = it.split.copy(referencePfiPressure = v)) }
    fun updateSplitOperatingPfiRailPressure(v: String) = _uiState.update { it.copy(split = it.split.copy(operatingPfiRailPressure = v)) }
    fun setReverseCalcMode(mode: ReverseCalcMode) = _uiState.update { it.copy(split = it.split.copy(reverseCalcMode = mode)) }

    fun calculateAtRpm() {
        val split = _uiState.value.split
        val refPfi = split.referencePfiPressure.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return
        val opPfi = split.operatingPfiRailPressure.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return
        saveDualPrefs {
            it.copy(
                referencePortDifferentialPressureBar = refPfi,
                portInjectorFuelPressureBar = opPfi,
            )
        }
        val syncedRef = DualInjectionHelpers.formatCompact(refPfi)
        _uiState.update { current ->
            val oldNum = current.port.oldPressure.toDoubleOrNull()
            val newNum = current.port.newPressure.toDoubleOrNull()
            val matched = oldNum != null && newNum != null && kotlin.math.abs(oldNum - newNum) <= 1e-9
            current.copy(
                port = current.port.copy(
                    oldPressure = syncedRef,
                    newPressure = if (matched) syncedRef else current.port.newPressure,
                    ratedPressure = syncedRef,
                    ecuReferencePressure = syncedRef,
                ),
            )
        }
    }

    fun calculateReversePfi() {
        _uiState.update { current ->
            DualInjectionHelpers.recomputePfiShare(current, loadedLogData, preserveEditedGrid = false)
        }
    }

    override fun close() {
        pfiLogGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    // ── Internal Helpers ──────────────────────────────────────────────────

    /** Synchronous live-BIN & TableDefinition identity guard (#288). */
    private fun verifyLiveWriteDefinitions(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome.Error? {
        val cal = session.calibration.state.value
        val target = session.binWriter.resolveWriteTarget()
        if (target !is WriteTarget.ToDraft) {
            return BinWriteOutcome.Error((target as WriteTarget.Refused).reason)
        }
        if (cal.isReading || cal.isRereadPending) {
            return BinWriteOutcome.Error("Waiting for the BIN to re-read")
        }
        val liveSource = cal.mapSource?.canonicalFile
        val draftFile = target.draft.binFile.canonicalFile
        if (liveSource == null || liveSource != draftFile) {
            return BinWriteOutcome.Error("The open BIN changed before this write ran; re-check values.")
        }
        val liveDefs = cal.tables.mapTo(HashSet()) { it.first }
        if (writes.any { it.first !in liveDefs }) {
            return BinWriteOutcome.Error("Table definitions changed after switching BIN or XDF.")
        }
        return null
    }

    private fun updateEngineFuel(
        uiTransform: (Med17EngineFuelInputs) -> Med17EngineFuelInputs,
        prefTransform: (PrimaryFuelingSettings) -> PrimaryFuelingSettings,
    ) {
        val nextPrefs = prefTransform(session.settings.primaryFuelingSettings.value)
        session.settings.savePrimaryFuelingSettings(nextPrefs)
        _uiState.update { current ->
            DualInjectionHelpers.recomputeInjectorCalculations(
                current.copy(engineFuel = uiTransform(current.engineFuel)),
            )
        }
    }

    private fun saveDualPrefs(transform: (DualInjectionSettings) -> DualInjectionSettings) {
        val next = transform(session.settings.dualInjectionSettings.value)
        session.settings.saveDualInjectionSettings(next)
    }

    private fun projectCalibration(state: DualInjectionUiState): DualInjectionUiState =
        DualInjectionHelpers.projectCalibration(
            state = state,
            calibration = session.calibration,
            policy = session.ecuModule.writeTargetPolicy,
            loadedLogData = loadedLogData,
            directInjectorFlowCcMin = session.settings.dualInjectionSettings.value.directInjectorFlowRateCcMin,
        )

    private fun recordPortWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        _uiState.update { it.copy(port = it.port.copy(writeOutcome = outcome)) }
        return outcome
    }

    private fun recordTvubWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        _uiState.update { it.copy(port = it.port.copy(tvubWriteOutcome = outcome)) }
        return outcome
    }

    private fun recordDirectWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        _uiState.update { it.copy(direct = it.direct.copy(writeOutcome = outcome)) }
        return outcome
    }

    private fun recordSplitWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        _uiState.update { it.copy(split = it.split.copy(splitWriteOutcome = outcome)) }
        return outcome
    }

    private fun mergePfiLogs(
        logs: List<Map<Med17LogFileContract.Header, List<Double>>>,
    ): Map<Med17LogFileContract.Header, List<Double>> {
        if (logs.size == 1) return logs.single()
        val allHeaders = logs.flatMapTo(linkedSetOf()) { it.keys }
        val merged = linkedMapOf<Med17LogFileContract.Header, MutableList<Double>>()
        allHeaders.forEach { merged[it] = mutableListOf() }
        for (log in logs) {
            val rowCount = log.values.maxOfOrNull { it.size } ?: 0
            if (rowCount == 0) continue
            for (header in allHeaders) {
                val col = log[header]
                val target = merged.getValue(header)
                if (col != null) {
                    target.addAll(col)
                    if (col.size < rowCount) repeat(rowCount - col.size) { target.add(Double.NaN) }
                } else {
                    repeat(rowCount) { target.add(Double.NaN) }
                }
            }
        }
        return merged
    }
}
