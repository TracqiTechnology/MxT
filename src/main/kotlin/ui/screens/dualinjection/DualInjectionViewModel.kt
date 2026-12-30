package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.CarHardware
import data.project.draft.WriteTarget
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.med17.switches.Med17FuelBank
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.med17.switches.Med17FuelTrimFactors
import domain.model.med17.switches.saveFuelSwitchSelection
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.GridValueProvenance
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.InjectorStatus
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.port.BinWriteOutcome
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import domain.session.CarSession
import domain.session.changesStoredCells
import domain.session.mergeMed17PfiLogs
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
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import ui.screens.configuration.saveHardware
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Presentation ViewModel for MED17 Injectors (`Direct Injector`, `Port Injector`, `Dead Time`)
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

    private val stateLock = Any()
    private val pfiLogGeneration = AtomicLong(0L)
    private var pfiLogJob: Job? = null
    private var loadedLogData: Map<Med17LogFileContract.Header, List<Double>>? = null
    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private var loadedSignature: String? = null
    private var lastHardware: CarHardware = session.settings.hardware.value
    private var lastBin: File? = session.calibration.state.value.binFile?.canonicalFile
    private var lastBinIdentity: Pair<File?, Int> =
        session.calibration.state.value.mapSource?.canonicalFile to session.calibration.state.value.tables.size

    private val _uiState: MutableStateFlow<DualInjectionUiState>
    val uiState: StateFlow<DualInjectionUiState>

    init {
        val primary = session.settings.loadPrimaryFuelingSettings()
        val dual = session.settings.loadDualInjectionSettings()
        val hw = session.settings.hardware.value
        val seeded = projectCalibration(DualInjectionHelpers.applySettings(DualInjectionUiState(), primary, dual, hw))
        _uiState = MutableStateFlow(seeded)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { cal ->
                mutateState { before ->
                    val identity = cal.mapSource?.canonicalFile to cal.tables.size
                    val firstWrite = cal.firstDraftWrite?.moves(lastBinIdentity.first, cal.binFile) == true
                    val opened = cal.binFile?.canonicalFile
                    val otherBin = opened != null && opened != lastBin && cal.firstDraftWrite?.moves(lastBin, opened) != true
                    lastBin = opened ?: lastBin
                    val binChanged = otherBin || (!firstWrite && identity != lastBinIdentity)
                    lastBinIdentity = identity
                    val cleaned = if (binChanged) {
                        before.copy(
                            port = before.port.copy(
                                writeOutcome = null,
                                tvubWriteOutcome = null,
                                tvubEdited = false,
                            ),
                            direct = before.direct.copy(writeOutcome = null),
                            split = before.split.copy(
                                splitWriteOutcome = null,
                                suggestedEdits = null,
                            ),
                        )
                    } else {
                        before
                    }
                    projectCalibration(cleaned)
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hardware.collect { onHardwareChanged(it) }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    val p = session.settings.loadPrimaryFuelingSettings()
                    val d = session.settings.loadDualInjectionSettings()
                    val hw = session.settings.hardware.value
                    mutateState { current ->
                        projectCalibration(DualInjectionHelpers.applySettings(current, p, d, hw))
                    }
                }
            }
        }
    }

    private inline fun mutateState(transform: (DualInjectionUiState) -> DualInjectionUiState) {
        synchronized(stateLock) {
            _uiState.value = transform(_uiState.value)
        }
    }

    // ── Seed Initial Split KRKATE (screenshot harness / deep link) ────────

    fun seedInitialSplitKrkate(initialKrktePfi: String?, initialKrkteGdi: String?) {
        if (initialKrktePfi == null && initialKrkteGdi == null) return
        editPfiInput {
            it.copy(
                portKrkte = initialKrktePfi ?: it.portKrkte,
                diKrkte = initialKrkteGdi ?: it.diKrkte,
            )
        }
        if (initialKrktePfi != null && initialKrkteGdi != null && _uiState.value.split.sweepRows.isEmpty()) {
            calculateRpmSweep()
        }
    }

    // ── Engine & Fuel Inputs (shared across Direct & Port Injector) ───────

    fun updateAirDensity(value: String) = updateEngineFuel({ it.copy(airDensity = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(airDensity = it) } ?: p
    }

    fun updateDisplacement(value: String) {
        val parsed = value.parseDecimalOrNull()?.takeIf { it > 0.0 }
        if (parsed != null && session.settings.hardware.value.displacementUnset) {
            session.settings.saveHardware { it.copy(displacementUnset = false) }
        }
        updateEngineFuel({ it.copy(displacement = value) }) { p ->
            parsed?.let { p.copy(displacement = it) } ?: p
        }
    }

    fun updateCylinders(value: String) {
        val parsed = value.toIntOrNull()?.takeIf { it > 0 }
        if (parsed != null && session.settings.hardware.value.cylindersUnset) {
            session.settings.saveHardware { it.copy(cylindersUnset = false) }
        }
        updateEngineFuel({ it.copy(cylinders = value) }) { p ->
            parsed?.let { p.copy(numCylinders = it) } ?: p
        }
    }

    fun updateE0Density(value: String) = updateEngineFuel({ it.copy(e0Density = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e0Density = it) } ?: p
    }

    fun updateE0Afr(value: String) = updateEngineFuel({ it.copy(e0Afr = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e0Afr = it) } ?: p
    }

    fun updateE100Density(value: String) = updateEngineFuel({ it.copy(e100Density = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e100Density = it) } ?: p
    }

    fun updateE100Afr(value: String) = updateEngineFuel({ it.copy(e100Afr = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(e100Afr = it) } ?: p
    }

    fun updateNativeDensity(value: String) = updateEngineFuel({ it.copy(nativeDensity = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(gasolineGramsPerCubicCentimeter = it) } ?: p
    }

    fun updateNativeAfr(value: String) = updateEngineFuel({ it.copy(nativeAfr = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(stoichiometricAfr = it) } ?: p
    }

    // ── Port Injector & Dead Time Actions ─────────────────────────────────

    fun updatePortFlowRate(v: String) {
        mutateState { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(flowRate = v))) }
        savePortInjectorSize()
    }

    fun updatePortRatedPressure(v: String) {
        mutateState { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(ratedPressure = v))) }
        savePortInjectorSize()
    }

    fun portInjectorChangedCount(state: DualInjectionUiState): Int {
        val port = state.port
        val result = port.result ?: return 0
        val batch = DualInjectionHelpers.resolveInjectorWriteBatch(port.catalog, port.pfiMap, result)
        return filterChangedTables(batch).size
    }

    fun directInjectorChangedCount(state: DualInjectionUiState): Int {
        val direct = state.direct
        val result = direct.result ?: return 0
        val batch = DualInjectionHelpers.resolveInjectorWriteBatch(direct.catalog, direct.gdiMap, result)
        return filterChangedTables(batch).size
    }

    fun pfiShareChangedCount(state: DualInjectionUiState): Int =
        filterChangedTables(resolveCurrentPfiShareBatch(state)).size

    /** Use the proposed batch's stored values so a successful readback clears an unchanged action. */
    fun portInjectorHasChanges(state: DualInjectionUiState): Boolean = portInjectorChangedCount(state) > 0

    fun directInjectorHasChanges(state: DualInjectionUiState): Boolean = directInjectorChangedCount(state) > 0

    fun pfiShareHasChanges(state: DualInjectionUiState): Boolean = pfiShareChangedCount(state) > 0

    private fun filterChangedTables(writes: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> {
        val current = session.calibration.state.value.tables.toMap()
        return writes.filter { (def, proposed) ->
            current[def]?.let { changesStoredCells(session.binWriter, def, it, proposed) } == true
        }
    }

    fun writePortInjector(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val port = _uiState.value.port
        val result = port.result ?: return recordPortWrite(BinWriteOutcome.Error("Enter valid injector inputs first."))
        val fullBatch = DualInjectionHelpers.resolveInjectorWriteBatch(
            catalog = port.catalog,
            nativeMap = port.pfiMap,
            result = result,
        )
        if (fullBatch.isEmpty()) {
            return recordPortWrite(BinWriteOutcome.Error(port.missingMapReason ?: "KRKATE_PFI is not in this definition"))
        }
        val batch = filterChangedTables(fullBatch)
        if (batch.isEmpty()) {
            return recordPortWrite(BinWriteOutcome.Success)
        }
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordPortWrite(it) }
        DualInjectionHelpers.sharedBytesRefusal(batch)?.let { return recordPortWrite(BinWriteOutcome.Error(it)) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        if (outcome is BinWriteOutcome.Success && !port.isNativeOnly) {
            refreshTrimFactorSnapshots(port.catalog, result)
        }
        return recordPortWrite(outcome)
    }

    fun updatePortTvubPairs(v: String) {
        mutateState {
            DualInjectionHelpers.recomputeTvub(
                it.copy(port = it.port.copy(tvubPairs = v, tvubEdited = false)),
                forceRecalc = true,
            )
        }
    }

    fun updatePortTvub14v(v: String) {
        v.parseDecimalOrNull()?.takeIf { it >= 0.0 }?.let { dt ->
            saveDualPrefs { it.copy(portInjectorDeadTimeMs = dt) }
        }
        mutateState {
            DualInjectionHelpers.recomputeTvub(
                it.copy(port = it.port.copy(tvubDeadTime14v = v, tvubEdited = false)),
                forceRecalc = true,
            )
        }
    }

    fun editTvubMap(edited: Map3d) {
        mutateState { it.copy(port = it.port.copy(tvubCalculatedMap = edited, tvubEdited = true, tvubError = null)) }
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
        mutateState {
            DualInjectionHelpers.recomputeTvub(it.copy(port = it.port.copy(tvubEdited = false)), forceRecalc = true)
        }
    }

    fun writePortTvub(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val port = _uiState.value.port
        val (def, _) = port.tvubPfiMap
            ?: return recordTvubWrite(BinWriteOutcome.Error(port.tvubMissingReason ?: "TVUB_PFI is not in this definition"))
        val calc = port.tvubCalculatedMap ?: return recordTvubWrite(BinWriteOutcome.Error("No TVUB_PFI values to write"))
        // Z-only write: preserve native voltage axis bytes.
        val fullBatch = listOf(def to Map3d(emptyArray(), emptyArray(), calc.zAxis))
        val batch = filterChangedTables(fullBatch)
        if (batch.isEmpty()) {
            return recordTvubWrite(BinWriteOutcome.Success)
        }
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordTvubWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        return recordTvubWrite(outcome)
    }

    // ── Direct Injector Actions ───────────────────────────────────────────

    fun updateDirectFlowRate(v: String) {
        mutateState { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(flowRate = v))) }
        saveDirectInjectorSize()
    }

    fun updateDirectRatedPressure(v: String) {
        mutateState { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(ratedPressure = v))) }
        saveDirectInjectorSize()
    }

    fun writeDirectInjector(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val direct = _uiState.value.direct
        val result = direct.result ?: return recordDirectWrite(BinWriteOutcome.Error("Enter valid injector inputs first."))
        val fullBatch = DualInjectionHelpers.resolveInjectorWriteBatch(
            catalog = direct.catalog,
            nativeMap = direct.gdiMap,
            result = result,
        )
        if (fullBatch.isEmpty()) {
            return recordDirectWrite(BinWriteOutcome.Error(direct.missingMapReason ?: "KRKATE is not in this definition"))
        }
        val batch = filterChangedTables(fullBatch)
        if (batch.isEmpty()) {
            return recordDirectWrite(BinWriteOutcome.Success)
        }
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordDirectWrite(it) }
        DualInjectionHelpers.sharedBytesRefusal(batch)?.let { return recordDirectWrite(BinWriteOutcome.Error(it)) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        if (outcome is BinWriteOutcome.Success && !direct.isNativeOnly) {
            refreshTrimFactorSnapshots(direct.catalog, result)
        }
        return recordDirectWrite(outcome)
    }

    private fun refreshTrimFactorSnapshots(
        catalog: ecu.api.MapWriteTargetPolicy.SwitchCatalog,
        result: domain.model.pfi.Med17InjectorResult,
    ) {
        val tables = session.calibration.state.value.tables
        val gasScalars = catalog.gasolineSlots.map { it.definition to result.krkteE0MsPerPct }
        val ethScalars = catalog.ethanolSlots.map { it.definition to result.krkteE100MsPerPct }
        Med17FuelTrimFactors.refreshWrittenSlots(
            settings = session.settings,
            binWriter = session.binWriter,
            tables = tables,
            bank = Med17FuelBank.GASOLINE,
            writtenScalars = gasScalars,
        )
        Med17FuelTrimFactors.refreshWrittenSlots(
            settings = session.settings,
            binWriter = session.binWriter,
            tables = tables,
            bank = Med17FuelBank.ETHANOL,
            writtenScalars = ethScalars,
        )
    }

    // ── PFI Share Actions ─────────────────────────────────────────────────

    fun selectPfiShareView(view: Med17PfiShareView) {
        mutateState { it.copy(split = it.split.copy(selectedView = view)) }
    }

    fun updateTargetDiOnTime(value: String) = editPfiInput {
        it.copy(targetDiOnTimeMs = value, targetDiUserEdited = true)
    }

    // ── "On-time..." inputs that change the suggested table ───────────────

    fun updateSplitPortKrkte(v: String) {
        if (DualInjectionHelpers.filePortKrkte(_uiState.value) != null) {
            updateSplit { it.copy(portKrkte = v, calculatorError = null) }
        } else {
            editPfiInput { it.copy(portKrkte = v) }
        }
    }

    fun updateSplitDiKrkte(v: String) {
        if (DualInjectionHelpers.fileDirectKrkte(_uiState.value) != null) {
            updateSplit { it.copy(diKrkte = v, calculatorError = null) }
        } else {
            editPfiInput { it.copy(diKrkte = v) }
        }
    }
    fun updateSplitReferencePfiPressure(v: String) = editPfiInput { it.copy(referencePfiPressure = v) }
    fun updateSplitOperatingPfiRailPressure(v: String) = editPfiInput { it.copy(operatingPfiRailPressure = v) }
    fun updateSplitOperatingManifoldPressure(v: String) = editPfiInput { it.copy(operatingManifoldPressure = v) }
    fun updateSplitReferenceGdiPressure(v: String) = editPfiInput { it.copy(referenceGdiPressure = v) }
    fun updateSplitOperatingGdiPressure(v: String) = editPfiInput { it.copy(operatingGdiPressure = v) }
    fun updateSplitTargetLambda(v: String) = editPfiInput { it.copy(targetLambdaText = v) }
    fun updateSplitPortDeadTime(v: String) = editPfiInput { it.copy(portDeadTimeText = v) }
    fun updateSplitDiWindowCrankDeg(v: String) = editPfiInput { it.copy(diWindowCrankDegText = v) }
    fun setUseExtendedLoadBins(extended: Boolean) = editPfiInput {
        it.copy(useExtendedLoadBins = extended, useExtendedLoadBinsUserEdited = true)
    }
    fun setReverseCalcMode(mode: ReverseCalcMode) = editPfiInput { it.copy(reverseCalcMode = mode) }

    fun setPressureAlreadyCompensated(compensated: Boolean) {
        saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = compensated) }
        editPfiInput { it.copy(pressureAlreadyCompensated = compensated) }
    }

    fun setUseAbsolutePfiPressures(useAbs: Boolean) {
        editPfiInput { split ->
            if (split.useAbsolutePfiPressures == useAbs) return@editPfiInput split
            val delta = if (useAbs) STD_BARO_BAR else -STD_BARO_BAR
            val nextRail = split.operatingPfiRailPressure.parseDecimalOrNull()
                ?.let { "%.2f".format(Locale.ROOT, it + delta) }
                ?: split.operatingPfiRailPressure
            val nextManifold = split.operatingManifoldPressure.parseDecimalOrNull()
                ?.let { "%.2f".format(Locale.ROOT, it + delta) }
                ?: split.operatingManifoldPressure
            split.copy(
                operatingPfiRailPressure = nextRail,
                operatingManifoldPressure = nextManifold,
                useAbsolutePfiPressures = useAbs
            )
        }
    }

    // ── "On-time..." inputs of the calculators only ───────────────────────

    fun updateSplitTargetLoad(v: String) = updateSplit { it.copy(targetLoad = v) }
    fun updateSplitTargetRpm(v: String) = updateSplit { it.copy(targetRpm = v) }
    fun setSplitPfiShareSource(source: PfiShareSource) = updateSplit { it.copy(pfiShareSource = source) }
    fun updateSplitManualPfiShare(v: String) = updateSplit { it.copy(manualPfiShare = v) }
    fun updateSplitSweepLoad(v: String) = updateSplit { it.copy(sweepLoad = v) }
    fun toggleReverseCalc() = updateSplit { it.copy(showReverseCalc = !it.showReverseCalc) }

    fun selectPfiMapSwitch(index: Int) = selectPfiMapSwitches(setOf(index))

    fun selectPfiMapSwitches(selected: Set<Int>) {
        if (selected.isEmpty()) return
        val selection = Med17FuelSwitchSelection(all = false, selected = selected)
        session.settings.saveFuelSwitchSelection(selection)
        mutateState { current ->
            val updated = current.copy(
                split = current.split.copy(
                    allSwitches = false,
                    selectedSwitches = selected,
                    selectedSwitch = selected.min(),
                    suggestedEdits = null,
                ),
            )
            DualInjectionHelpers.recomputePfiShare(
                projectCalibration(updated),
                loadedLogData,
                session.calibration.state.value.tables,
                session.ecuModule.writeTargetPolicy,
                preserveEditedGrid = false,
            )
        }
    }

    fun setAllPfiMapSwitches(all: Boolean) {
        val current = _uiState.value.split
        val selection = Med17FuelSwitchSelection(
            all = all,
            selected = if (all) current.selectedSwitches else current.selectedSwitches.ifEmpty {
                setOfNotNull(current.loggedSwitch ?: current.switches.firstOrNull())
            },
        )
        session.settings.saveFuelSwitchSelection(selection)
        mutateState { state ->
            projectCalibration(
                state.copy(
                    split = state.split.copy(
                        allSwitches = selection.all,
                        selectedSwitches = selection.pickerSwitches(state.split.switches, setOfNotNull(state.split.loggedSwitch)),
                    ),
                ),
            )
        }
    }

    fun editPfiSuggestedMap(edited: Map3d) {
        mutateState { current ->
            val curMap = current.split.currentTableMap
            val calculated = current.split.calculatedSuggestedMap ?: curMap ?: edited
            val typedZ = Array(edited.zAxis.size) { r -> edited.zAxis[r].copyOf() }
            val nextSuggested = Map3d(edited.xAxis.copyOf(), edited.yAxis.copyOf(), typedZ)
            val edits = CellEdits.between(calculated, nextSuggested)
            val nextChange = curMap?.let { DualInjectionHelpers.computeDeltaMap(nextSuggested, it) }
            current.copy(
                split = current.split.copy(
                    suggestedTableMap = nextSuggested,
                    changeTableMap = nextChange,
                    suggestedEdits = edits,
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
        mutateState { current ->
            DualInjectionHelpers.recomputePfiShare(
                current.copy(split = current.split.copy(suggestedEdits = null)),
                loadedLogData,
                session.calibration.state.value.tables,
                session.ecuModule.writeTargetPolicy,
                preserveEditedGrid = false,
            )
        }
    }

    fun resetSplitToDefault(silent: Boolean = false) {
        loadedSignature = null
        pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        pfiLogJob = null
        loadedLogData = null
        mutateState { current ->
            projectCalibration(
                current.copy(
                    split = withoutLog(current.split).copy(
                        logStatus = if (silent) null else "Reset to default curve",
                        showProgress = false,
                    ),
                ),
            )
        }
    }

    private fun withoutLog(split: SplitCalculatorTabState): SplitCalculatorTabState = split.copy(
        pfiResult = PfiShareCalculator.calculateRpmDependentShare(),
        pfi2dResult = null,
        pfiShareSource = PfiShareSource.DEFAULT_CURVE,
        sweepRows = emptyList(),
        reverseResult = null,
        logDrivenResult = null,
        hasLogDiTime = false,
        loggedFileCount = 0,
        railDiagnostics = null,
        loggedSwitch = null,
        logError = null,
        suggestedEdits = null,
        errorMessage = null,
        calculatorError = null,
    )

    fun loadPfiLog(logFile: File) = loadPfiLogs(listOf(logFile))

    /** For a page without a logs bar: reads the logs picked for PFI Share, so its pickers start on their map switch. */
    fun readLogsForMapSwitch(signature: String, files: List<File>) {
        if (signature != loadedSignature) loadPfiLogs(files, signature)
    }

    /** [signature] names this set of logs ([ui.screens.logs.ToolLogs.signature]). */
    fun loadPfiLogs(files: List<File>, signature: String? = null) {
        if (files.isEmpty()) {
            resetSplitToDefault(silent = true)
            loadedSignature = signature
            return
        }
        loadedSignature = signature
        val runId = pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        loadedLogData = null
        mutateState { current ->
            projectCalibration(
                current.copy(
                    split = withoutLog(current.split).copy(
                        loggedFileCount = current.split.loggedFileCount,
                        showProgress = true,
                        logStatus = "Loading...",
                    ),
                ),
            )
        }

        pfiLogJob = viewModelScope.launch {
            try {
                val parsedList = files.map { file -> session.logs.parsePfiSplitFile(file) }
                if (runId != pfiLogGeneration.get()) return@launch

                val logData = mergeMed17PfiLogs(parsedList)
                val currentSplit = _uiState.value.split
                val rowSwitches = DualInjectionHelpers.targetSplitSwitches(currentSplit)
                    .toSet()
                    .takeIf { currentSplit.switches.isNotEmpty() && it.isNotEmpty() }
                val loadBins = PfiShareCalculator.selectLoadBinsForLog(logData, rowSwitches = rowSwitches)
                val refined = PfiShareCalculator.refineFromLog(logData)
                val refined2d = PfiShareCalculator.refineFromLog2d(logData, loadBins = loadBins)
                val railDiag = FuelRailDiagnostics.analyze(logData)
                if (runId != pfiLogGeneration.get()) return@launch
                loadedLogData = logData

                val hasLogDiTime = logData[Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]
                    ?.any { it.isFinite() && it > 0.05 } == true
                val measuredCells = refined2d.provenance.sumOf { row ->
                    row.count { it == GridValueProvenance.MEASURED }
                }
                val nextSource = when {
                    measuredCells > 0 -> PfiShareSource.LOGGED_SURFACE
                    refined.loggedRpmAxis != null -> PfiShareSource.LOGGED_CURVE
                    else -> PfiShareSource.DEFAULT_CURVE
                }
                val ethLabel = PfiShareCalculator.extractLoggedEthanolPercent(logData)?.let {
                    String.format(Locale.ROOT, " · E%.1f%%", it)
                } ?: ""
                val msLabel = PfiShareCalculator.extractLoggedMapSwitch(logData)?.let { " · Map $it" } ?: ""
                val from = files.singleOrNull()?.name ?: "${files.size} logs"
                val status = refined.loggedRpmAxis?.let { rpmAxis ->
                    "✓ Loaded ${rpmAxis.size} RPM points from $from$ethLabel$msLabel" +
                        if (measuredCells > 0) {
                            " ($measuredCells measured 2D cells; remaining cells are interpolated/default)"
                        } else {
                            " (RPM-only PFI split signal)"
                        }
                } ?: "⚠ No PFI split data found in log"

                mutateState { current ->
                    projectCalibration(
                        current.copy(
                            split = current.split.copy(
                                pfiResult = refined,
                                pfi2dResult = refined2d,
                                hasLogDiTime = hasLogDiTime,
                                loggedFileCount = files.size,
                                railDiagnostics = railDiag.takeIf { it.hasAnyData },
                                reverseCalcMode = if (hasLogDiTime) ReverseCalcMode.LOG_DRIVEN else current.split.reverseCalcMode,
                                pfiShareSource = nextSource,
                                suggestedEdits = null,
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
                    val error = "Could not read log: ${e.message ?: e::class.simpleName}"
                    updateSplit { it.copy(logStatus = error, logError = error, showProgress = false) }
                }
            } finally {
                if (runId == pfiLogGeneration.get()) {
                    updateSplit { it.copy(showProgress = false) }
                }
            }
        }
    }

    private fun resolveCurrentPfiShareBatch(state: DualInjectionUiState): List<Pair<TableDefinition, Map3d>> =
        DualInjectionHelpers.resolvePfiShareWriteBatch(
            state = state,
            tables = session.calibration.state.value.tables,
            policy = session.ecuModule.writeTargetPolicy,
            loadedLogData = loadedLogData,
        )

    fun writePfiShare(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val state = _uiState.value
        val split = state.split
        val typed = split.suggestedTableMap?.takeIf { split.suggestedEdited }
        if (typed != null && typed.zAxis.any { row -> row.any { it !in 0.0..100.0 } }) {
            val refused = BinWriteOutcome.Error("PFI share must be between 0 and 100 %")
            mutateState { it.copy(split = it.split.copy(splitWriteOutcome = refused)) }
            return refused
        }
        val fullBatch = try {
            DualInjectionHelpers.resolvePfiShareWriteBatchOrThrow(
                state = state,
                tables = session.calibration.state.value.tables,
                policy = session.ecuModule.writeTargetPolicy,
                loadedLogData = loadedLogData,
            )
        } catch (e: IllegalArgumentException) {
            return recordSplitWrite(BinWriteOutcome.Error(e.message ?: "Invalid PFI share input"))
        }
        if (fullBatch.isEmpty()) {
            return recordSplitWrite(BinWriteOutcome.Error(split.missingMapReason ?: "PFI share is not in this definition"))
        }
        val batch = filterChangedTables(fullBatch)
        if (batch.isEmpty()) {
            return recordSplitWrite(BinWriteOutcome.Success)
        }
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordSplitWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        return recordSplitWrite(outcome)
    }

    fun clearPortWriteSuccess() = mutateState {
        if (it.port.writeOutcome is BinWriteOutcome.Success) it.copy(port = it.port.copy(writeOutcome = null)) else it
    }

    fun clearPortTvubWriteSuccess() = mutateState {
        if (it.port.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(port = it.port.copy(tvubWriteOutcome = null)) else it
    }

    fun clearDirectWriteSuccess() = mutateState {
        if (it.direct.writeOutcome is BinWriteOutcome.Success) it.copy(direct = it.direct.copy(writeOutcome = null)) else it
    }

    fun clearSplitWriteSuccess() = mutateState {
        if (it.split.splitWriteOutcome is BinWriteOutcome.Success) it.copy(split = it.split.copy(splitWriteOutcome = null)) else it
    }

    // ── Legacy ViewModel Compatibility (for out-of-scope domain tests) ────

    fun applyPortPreset(flowCcMin: Double, pressureBar: Double) {
        mutateState {
            it.copy(
                port = it.port.copy(
                    oldFlowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                    oldPressure = DualInjectionHelpers.formatCompact(pressureBar),
                ),
            )
        }
    }

    fun updatePortNewFlowRate(v: String) = mutateState { it.copy(port = it.port.copy(newFlowRate = v)) }
    fun updatePortOldPressure(v: String) = mutateState { it.copy(port = it.port.copy(oldPressure = v)) }
    fun updatePortNewPressure(v: String) = mutateState { it.copy(port = it.port.copy(newPressure = v)) }
    fun setPortDs1Scope(scope: Ds1KrkateSlotScope) = mutateState { it.copy(port = it.port.copy(ds1Scope = scope)) }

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
            mutateState { state ->
                state.copy(
                    port = state.port.copy(scalingResult = scaling, errorMessage = null),
                    split = state.split.copy(referencePfiPressure = DualInjectionHelpers.formatCompact(oldSpec.fuelPressureBar)),
                )
            }
        } catch (e: Exception) {
            mutateState { it.copy(port = it.port.copy(scalingResult = null, errorMessage = e.message)) }
        }
    }

    private var portDs1WriteTarget: WriteTarget? = null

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
        portDs1WriteTarget = writeTarget
        mutateState {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortDs1Batch(
                    title = writeTarget.writeQuestion("DS1 KRKATE_PFI (${writes.size} slots)"),
                    message = "Scale ${writes.size} KRKATE_PFI scalar(s) atomically",
                    writes = writes,
                ),
            )
        }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        mutateState { it.copy(pendingWrite = null) }
        return when (pending) {
            is DualInjectionPendingWrite.PortDs1Batch -> {
                val asked = portDs1WriteTarget ?: return null
                portDs1WriteTarget = null
                val live = session.binWriter.resolveWriteTarget()
                if (live == asked) {
                    verifyLiveWriteDefinitions(pending.writes, asked)?.let { return recordPortWrite(it) }
                }
                val out = session.binWriter.writeBatchToDraft(pending.writes, asked = asked)
                mutateState {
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
        editPfiInput {
            it.copy(
                portKrkte = autoPort ?: it.portKrkte,
                diKrkte = autoDi ?: it.diKrkte,
                lastAutoPortKrkte = autoPort ?: it.lastAutoPortKrkte,
                lastAutoDiKrkte = autoDi ?: it.lastAutoDiKrkte,
            )
        }
    }

    fun calculateAtRpm() {
        val split = _uiState.value.split
        val clearedStatus = if (split.logStatus?.contains("on-time:") == true) null else split.logStatus
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val load = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLoad, "Target load")
            val rpm = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetRpm, "RPM")

            val sharePercent = DualInjectionHelpers.selectedPfiShare(split, load, rpm)
            val context = buildAndPersistPressureContext(split)
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }
            val diLimitMs = DualInjectionUiMapper.effectiveDiLimitMs(rpm, diWindowDeg)

            val calculation = PfiShareCalculator.calculateInjectionOnTime(
                rpm = rpm,
                loadPercent = load,
                pfiSharePercent = sharePercent,
                portKrkte = pKrkte,
                directKrkte = dKrkte,
                pressureContext = context,
                targetLambda = lambda,
                portDeadTimeMs = deadTime,
                diWindowCrankDeg = diWindowDeg
            )
            val pfiDutyPct = if (calculation.availableWindowMs > 0.0) {
                (calculation.portOnTimeMs / calculation.availableWindowMs) * 100.0
            } else 0.0
            val diUsagePct = if (diLimitMs > 0.0) {
                (calculation.directOnTimeMs / diLimitMs) * 100.0
            } else 0.0

            val resultText = buildString {
                appendLine(
                    "RPM: %.0f  |  PFI Share: %.1f%% (%s)  |  Available window: %.2f ms"
                        .format(Locale.ROOT, rpm, calculation.pfiSharePercent, split.pfiShareSource.name, calculation.availableWindowMs)
                )
                appendLine(
                    "Effective KRKATE: PFI %.5f, GDI %.5f"
                        .format(Locale.ROOT, calculation.effectivePortKrkte, calculation.effectiveDirectKrkte)
                )
                appendLine("Port (PFI) on-time:   %.4f ms".format(Locale.ROOT, calculation.portOnTimeMs))
                appendLine("Direct (GDI) on-time: %.4f ms".format(Locale.ROOT, calculation.directOnTimeMs))
                appendLine(
                    "Total on-time:        %.4f ms"
                        .format(Locale.ROOT, calculation.portOnTimeMs + calculation.directOnTimeMs)
                )
                appendLine(
                    "PFI duty:             %.1f%% of %.2f ms cycle window  |  GDI limit usage: %.1f%% of %.2f ms"
                        .format(Locale.ROOT, pfiDutyPct, calculation.availableWindowMs, diUsagePct, diLimitMs)
                )
                if (calculation.portOnTimeMs > calculation.availableWindowMs * 0.85) {
                    appendLine("⚠ PFI on-time exceeds 85% of available window — consider reducing PFI share at this RPM")
                }
                if (calculation.status == InjectorStatus.DI_OVER_LIMIT ||
                    calculation.status == InjectorStatus.DI_NEAR_LIMIT
                ) {
                    appendLine("⚠ GDI on-time is near/over the configured DI limit")
                }
            }
            saveDualPrefs { it.copy(portSharePercentDefault = sharePercent) }
            updateSplit { it.copy(logStatus = resultText, calculatorError = null) }
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    logStatus = clearedStatus,
                    calculatorError = e.message ?: "Calculation error"
                )
            }
        }
    }

    fun calculateRpmSweep() {
        val split = _uiState.value.split
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val load = DualInjectionUiMapper.parseRequiredPositiveDouble(split.sweepLoad, "Sweep load")
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }

            val rows = PfiShareCalculator.calculateRpmSweep(
                loadPercent = load,
                pfiShareCurve = DualInjectionHelpers.selectedSweepCurve(split, load),
                portKrkte = pKrkte,
                directKrkte = dKrkte,
                pressureContext = buildAndPersistPressureContext(split),
                targetLambda = lambda,
                portDeadTimeMs = deadTime,
                diWindowCrankDeg = diWindowDeg
            )
            updateSplit { it.copy(sweepRows = rows, calculatorError = null) }
        } catch (e: Exception) {
            updateSplit { it.copy(sweepRows = emptyList(), calculatorError = e.message ?: "Sweep calculation error") }
        }
    }

    /** Saves the typed pressures and works the suggestion out again. */
    fun calculateReversePfi() {
        val pressureCtx = try {
            buildAndPersistPressureContext(_uiState.value.split)
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    reverseResult = null,
                    logDrivenResult = null,
                    calculatorError = e.message ?: "Reverse calculation error",
                )
            }
            return
        }
        mutateState { current ->
            val recomputed = DualInjectionHelpers.recomputePfiShare(
                current.copy(split = current.split.copy(calculatorError = null)),
                loadedLogData,
                session.calibration.state.value.tables,
                session.ecuModule.writeTargetPolicy,
            )
            val split = recomputed.split
            val useLoggedDi = loadedLogData != null && split.hasLogDiTime && split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN
            if (useLoggedDi) return@mutateState recomputed
            val targetDi = split.targetDiOnTimeMs.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return@mutateState recomputed
            val pKrkte = split.portKrkte.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return@mutateState recomputed
            val dKrkte = split.diKrkte.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return@mutateState recomputed
            val lambda = split.targetLambdaText.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
            val deadTime = split.portDeadTimeText.toDoubleOrNull()?.takeIf { it >= 0.0 } ?: 0.0
            val diWindowDeg = split.activeDiWindowCrankDeg
            val loadBins = if (split.useExtendedLoadBins) {
                PfiShareCalculator.EXTENDED_2D_LOAD_BINS
            } else {
                PfiShareCalculator.DEFAULT_2D_LOAD_BINS
            }
            val dialogReverse = runCatching {
                PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    diMaxOnTimeMs = targetDi,
                    pressureContext = pressureCtx,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg,
                )
            }.getOrNull() ?: return@mutateState recomputed
            recomputed.copy(split = split.copy(reverseResult = dialogReverse))
        }
    }

    override fun close() {
        pfiLogGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    // ── Internal Helpers ──────────────────────────────────────────────────

    /** Synchronous live-BIN & TableDefinition identity guard (#288). */
    private fun verifyLiveWriteDefinitions(
        writes: List<Pair<TableDefinition, Map3d>>,
        target: WriteTarget,
    ): BinWriteOutcome.Error? {
        val cal = session.calibration.state.value
        val draftFile = when (target) {
            is WriteTarget.ToDraft -> target.draft.binFile.canonicalFile
            is WriteTarget.ToNewDraft -> cal.binFile?.canonicalFile
            is WriteTarget.Refused -> return BinWriteOutcome.Error(target.reason)
        }
        if (cal.isReading || cal.isRereadPending) {
            return BinWriteOutcome.Error("Waiting for the BIN to re-read")
        }
        val liveSource = cal.mapSource?.canonicalFile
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
        mutateState { current ->
            DualInjectionHelpers.recomputeInjectorCalculations(
                current.copy(engineFuel = uiTransform(current.engineFuel)),
            )
        }
    }

    private fun updateSplit(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        mutateState { it.copy(split = transform(it.split)) }
    }

    /** An input of the suggestion changed: it is worked out again, without the hand edits of the old one. */
    private fun editPfiInput(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        mutateState {
            DualInjectionHelpers.recomputePfiShare(
                it.copy(split = transform(it.split).copy(suggestedEdits = null, calculatorError = null)),
                loadedLogData,
                session.calibration.state.value.tables,
                session.ecuModule.writeTargetPolicy,
                preserveEditedGrid = false,
            )
        }
    }

    private fun savePortInjectorSize() {
        val port = _uiState.value.port
        val size = sizeAtReference(port.flowRate, port.ratedPressure, Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR)
        if (size != null) saveInjectorsOnCar { it.copy(portCcMinAt3Bar = size) }
    }

    private fun saveDirectInjectorSize() {
        val direct = _uiState.value.direct
        val size = sizeAtReference(direct.flowRate, direct.ratedPressure, Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR)
        if (size != null) saveInjectorsOnCar { it.copy(directCcMinAt100Bar = size) }
    }

    private fun saveInjectorsOnCar(change: (CarHardware) -> CarHardware) {
        val error = session.settings.saveHardware(change)
        mutateState { it.copy(hardwareError = error) }
    }

    /** Reacts to per-car hardware changes: injector sizes, shared switch selection, and DNWA trim factors. */
    private fun onHardwareChanged(next: CarHardware) {
        val previous = lastHardware
        if (next == previous) return
        lastHardware = next
        val saved = session.settings.loadDualInjectionSettings()
        val port = next.portCcMinAt3Bar
        val direct = next.directCcMinAt100Bar
        mutateState { state ->
            var shown = state
            if (port != previous.portCcMinAt3Bar && !sameSize(
                    sizeAtReference(shown.port.flowRate, shown.port.ratedPressure, Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR),
                    port,
                )
            ) {
                shown = shown.copy(
                    port = shown.port.copy(
                        flowRate = DualInjectionHelpers.formatCompact(port ?: saved.portInjectorFlowRateCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR),
                    ),
                )
            }
            if (direct != previous.directCcMinAt100Bar && !sameSize(
                    sizeAtReference(shown.direct.flowRate, shown.direct.ratedPressure, Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR),
                    direct,
                )
            ) {
                shown = shown.copy(
                    direct = shown.direct.copy(
                        flowRate = DualInjectionHelpers.formatCompact(direct ?: saved.directInjectorFlowRateCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR),
                    ),
                )
            }
            projectCalibration(DualInjectionHelpers.recomputeInjectorCalculations(shown))
        }
    }

    private fun sameSize(typed: Double?, saved: Double?): Boolean =
        typed != null && saved != null && abs(typed - saved) <= 1e-9 * saved

    /**
     * The flow the injector has at the pressure KRKATE is calibrated at. It is what is saved, so that the page,
     * which opens with that pressure, offers the same KRKATE again.
     */
    private fun sizeAtReference(flow: String, ratedPressure: String, referenceBar: Double): Double? {
        val ccPerMin = flow.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return null
        val bar = ratedPressure.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return null
        return ccPerMin * sqrt(referenceBar / bar)
    }

    private fun buildAndPersistPressureContext(split: SplitCalculatorTabState): InjectionPressureContext {
        if (split.pressureAlreadyCompensated) {
            saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = true) }
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        val context = DualInjectionHelpers.pressureContextOf(split)
        context.validate()
        saveDualPrefs {
            it.copy(
                krkateAlreadyPressureCompensated = false,
                referencePortDifferentialPressureBar = context.referencePfiDifferentialBar,
                portInjectorFuelPressureBar = context.operatingPfiRailGaugeBar,
                operatingManifoldPressureBarGauge = context.operatingManifoldGaugeBar,
                referenceDirectPressureBarAbsolute = context.referenceGdiRailBarAbsolute,
                directInjectorFuelPressureBar = context.operatingGdiRailBarAbsolute
            )
        }
        val syncedRefPressure = context.referencePfiDifferentialBar.toString()
        mutateState { current ->
            val it = current.port
            val oldNum = it.oldPressure.parseDecimalOrNull()
            val newNum = it.newPressure.parseDecimalOrNull()
            val matched = it.newPressure == it.oldPressure ||
                (oldNum != null && newNum != null && abs(oldNum - newNum) <= 1e-9)
            val changed = oldNum == null || abs(oldNum - context.referencePfiDifferentialBar) > 1e-9
            current.copy(
                port = it.copy(
                    oldPressure = syncedRefPressure,
                    newPressure = if (matched) syncedRefPressure else it.newPressure,
                    scalingResult = if (changed) null else it.scalingResult,
                ),
            )
        }
        return context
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
            hardware = session.settings.hardware.value,
        )

    private fun recordPortWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        mutateState { it.copy(port = it.port.copy(writeOutcome = outcome)) }
        return outcome
    }

    private fun recordTvubWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        mutateState { it.copy(port = it.port.copy(tvubWriteOutcome = outcome)) }
        return outcome
    }

    private fun recordDirectWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        mutateState { it.copy(direct = it.direct.copy(writeOutcome = outcome)) }
        return outcome
    }

    private fun recordSplitWrite(outcome: BinWriteOutcome): BinWriteOutcome {
        mutateState { it.copy(split = it.split.copy(splitWriteOutcome = outcome)) }
        return outcome
    }
}
