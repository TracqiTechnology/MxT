package ui.screens.dualinjection

import domain.model.pfi.GridValueProvenance
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.InjectorStatus
import domain.model.pfi.PressureCompensationMode
import domain.model.presets.FuelPresets
import ui.components.parseDecimalOrNull
import kotlin.math.roundToInt
import kotlin.math.abs
import kotlin.math.sqrt
import data.contract.Med17LogFileContract
import data.project.CarHardware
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
import domain.session.changesStoredCells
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
import ui.screens.configuration.saveHardware
import java.io.Closeable
import ui.components.writeQuestion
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
    private var loadedSignature: String? = null
    private var lastInjectors: Pair<Double?, Double?> = injectorsOnCar()
    private var lastBin: File? = session.calibration.state.value.binFile?.canonicalFile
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
                val firstWrite = cal.firstDraftWrite?.moves(lastBinIdentity.first, cal.binFile) == true
                // The open BIN, which changes before its tables arrive: when revisions change quickly, the tables
                // of one in between may never get here. Unlike binChanged, a second read of the same file does not set it.
                val opened = cal.binFile?.canonicalFile
                val otherBin = opened != null && opened != lastBin && cal.firstDraftWrite?.moves(lastBin, opened) != true
                lastBin = opened ?: lastBin
                val binChanged = otherBin || (!firstWrite && identity != lastBinIdentity)
                lastBinIdentity = identity
                _uiState.update { before ->
                    val current = if (otherBin) before.copy(split = before.split.copy(averageTables = false)) else before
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
            session.settings.hardware.collect { showInjectorsOnCar() }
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

    // ── Engine & Fuel Inputs (shared across Port & Direct Injector) ───────

    fun updateAirDensity(value: String) = updateEngineFuel({ it.copy(airDensity = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(airDensity = it) } ?: p
    }

    fun updateDisplacement(value: String) = updateEngineFuel({ it.copy(displacement = value) }) { p ->
        value.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { p.copy(displacement = it) } ?: p
    }

    fun updateCylinders(value: String) = updateEngineFuel({ it.copy(cylinders = value) }) { p ->
        value.toIntOrNull()?.takeIf { it > 0 }?.let { p.copy(numCylinders = it) } ?: p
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

    /** The fuel of a file with the native KRKATE only, as [percent] ethanol between the E0 and E100 inputs. */
    fun applyFuelBlend(percent: Int) {
        val fuel = _uiState.value.engineFuel
        fun end(density: String, afr: String, preset: FuelPreset) = FuelPreset(
            preset.name,
            density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: preset.densityGPerCc,
            afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: preset.stoichAfr,
        )
        val blend = FuelPresets.blend(
            percent.toDouble(),
            end(fuel.e0Density, fuel.e0Afr, FuelPresets.E0),
            end(fuel.e100Density, fuel.e100Afr, FuelPresets.E100),
        )
        updateEngineFuel(
            {
                it.copy(
                    nativeDensity = DualInjectionHelpers.formatCompact(blend.densityGPerCc),
                    nativeAfr = DualInjectionHelpers.formatCompact(blend.stoichAfr),
                )
            },
        ) { p -> p.copy(gasolineGramsPerCubicCentimeter = blend.densityGPerCc, stoichiometricAfr = blend.stoichAfr) }
    }

    fun setInjectorOffset(percent: Float) {
        val offset = percent.coerceIn(-25f, 25f).roundToInt().toFloat()
        _uiState.update {
            DualInjectionHelpers.recomputeInjectorCalculations(
                it.copy(engineFuel = it.engineFuel.copy(offsetPercent = offset)),
            )
        }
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
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(flowRate = v))) }
        savePortInjectorSize()
    }

    fun updatePortRatedPressure(v: String) {
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(port = it.port.copy(ratedPressure = v))) }
        savePortInjectorSize()
    }

    fun applyPortInjectorPreset(flowCcMin: Double, ratedPressureBar: Double) {
        _uiState.update {
            DualInjectionHelpers.recomputeInjectorCalculations(
                it.copy(
                    port = it.port.copy(
                        flowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(ratedPressureBar),
                    ),
                ),
            )
        }
        savePortInjectorSize()
    }

    fun selectPortMapSwitch(index: Int) {
        _uiState.update { projectCalibration(it.copy(port = it.port.copy(selectedSwitch = index, userPickedSwitch = true))) }
    }

    /** A tick counts as a pick: a log read later does not move the switch under it. */
    fun setAllPortMapSwitches(all: Boolean) {
        _uiState.update { it.copy(port = it.port.copy(allSwitches = all, userPickedSwitch = true)) }
    }

    /** Use the proposed batch's stored values so a successful readback clears an unchanged action. */
    fun portInjectorHasChanges(state: DualInjectionUiState): Boolean {
        val port = state.port
        val result = port.result ?: return false
        return changesStoredTables(DualInjectionHelpers.resolveInjectorWriteBatch(
            port.catalog, port.pfiMap, port.selectedSwitch, port.allSwitches, result,
        ))
    }

    fun directInjectorHasChanges(state: DualInjectionUiState): Boolean {
        val direct = state.direct
        val result = direct.result ?: return false
        return changesStoredTables(DualInjectionHelpers.resolveInjectorWriteBatch(
            direct.catalog, direct.gdiMap, direct.selectedSwitch, direct.allSwitches, result,
        ))
    }

    fun pfiShareHasChanges(state: DualInjectionUiState): Boolean =
        changesStoredTables(DualInjectionHelpers.resolvePfiShareWriteBatch(state.split))

    private fun changesStoredTables(writes: List<Pair<TableDefinition, Map3d>>): Boolean {
        val current = session.calibration.state.value.tables.toMap()
        return writes.any { (def, proposed) ->
            current[def]?.let { changesStoredCells(session.binWriter, def, it, proposed) } == true
        }
    }

    fun writePortInjector(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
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
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordPortWrite(it) }
        DualInjectionHelpers.sharedBytesRefusal(batch)?.let { return recordPortWrite(BinWriteOutcome.Error(it)) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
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
        v.parseDecimalOrNull()?.takeIf { it >= 0.0 }?.let { dt ->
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

    fun writePortTvub(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val port = _uiState.value.port
        val (def, _) = port.tvubPfiMap ?: return recordTvubWrite(BinWriteOutcome.Error("TVUB_PFI is not in this definition"))
        val calc = port.tvubCalculatedMap ?: return recordTvubWrite(BinWriteOutcome.Error("No TVUB_PFI values to write"))
        // Z-only write: preserve native voltage axis bytes.
        val batch = listOf(def to Map3d(emptyArray(), emptyArray(), calc.zAxis))
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordTvubWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        return recordTvubWrite(outcome)
    }

    // ── Direct Injector Actions ───────────────────────────────────────────

    fun updateDirectFlowRate(v: String) {
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(flowRate = v))) }
        saveDirectInjectorSize()
    }

    fun updateDirectRatedPressure(v: String) {
        _uiState.update { DualInjectionHelpers.recomputeInjectorCalculations(it.copy(direct = it.direct.copy(ratedPressure = v))) }
        saveDirectInjectorSize()
    }

    /** A preset's flow is its flow at the pressure the ECU's KRKATE_GDI is calibrated at. */
    fun applyDirectInjectorPreset(flowCcMin: Double) {
        _uiState.update {
            DualInjectionHelpers.recomputeInjectorCalculations(
                it.copy(
                    direct = it.direct.copy(
                        flowRate = DualInjectionHelpers.formatCompact(flowCcMin),
                        ratedPressure = DualInjectionHelpers.formatCompact(Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR),
                    ),
                ),
            )
        }
        saveDirectInjectorSize()
    }

    fun selectDirectMapSwitch(index: Int) {
        _uiState.update { projectCalibration(it.copy(direct = it.direct.copy(selectedSwitch = index, userPickedSwitch = true))) }
    }

    fun setAllDirectMapSwitches(all: Boolean) {
        _uiState.update { it.copy(direct = it.direct.copy(allSwitches = all, userPickedSwitch = true)) }
    }

    fun writeDirectInjector(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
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
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordDirectWrite(it) }
        DualInjectionHelpers.sharedBytesRefusal(batch)?.let { return recordDirectWrite(BinWriteOutcome.Error(it)) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
        return recordDirectWrite(outcome)
    }

    // ── PFI Share Actions ─────────────────────────────────────────────────

    fun selectPfiShareView(view: Med17PfiShareView) {
        _uiState.update { it.copy(split = it.split.copy(selectedView = view)) }
    }

    fun updateTargetDiOnTime(value: String) = editPfiInput {
        it.copy(targetDiOnTimeMs = value, targetDiUserEdited = true)
    }

    // ── "On-time..." inputs that change the suggested table ───────────────

    fun updateSplitPortKrkte(v: String) = editPfiInput { it.copy(portKrkte = v) }
    fun updateSplitDiKrkte(v: String) = editPfiInput { it.copy(diKrkte = v) }
    fun updateSplitReferencePfiPressure(v: String) = editPfiInput { it.copy(referencePfiPressure = v) }
    fun updateSplitOperatingPfiRailPressure(v: String) = editPfiInput { it.copy(operatingPfiRailPressure = v) }
    fun updateSplitOperatingManifoldPressure(v: String) = editPfiInput { it.copy(operatingManifoldPressure = v) }
    fun updateSplitReferenceGdiPressure(v: String) = editPfiInput { it.copy(referenceGdiPressure = v) }
    fun updateSplitOperatingGdiPressure(v: String) = editPfiInput { it.copy(operatingGdiPressure = v) }
    fun updateSplitTargetLambda(v: String) = editPfiInput { it.copy(targetLambdaText = v) }
    fun updateSplitPortDeadTime(v: String) = editPfiInput { it.copy(portDeadTimeText = v) }
    fun updateSplitDiWindowCrankDeg(v: String) = editPfiInput { it.copy(diWindowCrankDegText = v) }
    fun setUseExtendedLoadBins(extended: Boolean) = editPfiInput { it.copy(useExtendedLoadBins = extended) }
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
        _uiState.update { it.copy(split = it.split.copy(allSwitches = all, averageTables = all && it.split.averageTables)) }
    }

    fun setPfiAverageTables(ticked: Boolean) {
        _uiState.update { it.copy(split = it.split.copy(averageTables = ticked)) }
    }

    fun editPfiSuggestedMap(edited: Map3d) {
        _uiState.update { current ->
            val curMap = current.split.currentTableMap
            val typedZ = Array(edited.zAxis.size) { r -> edited.zAxis[r].copyOf() }
            val nextSuggested = Map3d(edited.xAxis.copyOf(), edited.yAxis.copyOf(), typedZ)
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
        loadedSignature = null
        pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        pfiLogJob = null
        loadedLogData = null
        _uiState.update { current ->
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
        suggestedEdited = false,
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
        _uiState.update { current ->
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

                val logData = mergePfiLogs(parsedList)
                val loadBins = PfiShareCalculator.selectLoadBinsForLog(logData)
                val refined = PfiShareCalculator.refineFromLog(logData)
                val refined2d = PfiShareCalculator.refineFromLog2d(logData, loadBins = loadBins)
                val railDiag = FuelRailDiagnostics.analyze(logData)
                val usedExtendedBins = loadBins.contentEquals(PfiShareCalculator.EXTENDED_2D_LOAD_BINS)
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

                _uiState.update { current ->
                    projectCalibration(
                        current.copy(
                            split = current.split.copy(
                                pfiResult = refined,
                                pfi2dResult = refined2d,
                                hasLogDiTime = hasLogDiTime,
                                loggedFileCount = files.size,
                                railDiagnostics = railDiag.takeIf { it.hasAnyData },
                                useExtendedLoadBins = usedExtendedBins || current.split.useExtendedLoadBins,
                                reverseCalcMode = if (hasLogDiTime) ReverseCalcMode.LOG_DRIVEN else current.split.reverseCalcMode,
                                pfiShareSource = nextSource,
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

    fun writePfiShare(asked: WriteTarget = session.binWriter.resolveWriteTarget()): BinWriteOutcome {
        val split = _uiState.value.split
        val typed = split.suggestedTableMap?.takeIf { split.suggestedEdited }
        if (typed != null && typed.zAxis.any { row -> row.any { it !in 0.0..100.0 } }) {
            val refused = BinWriteOutcome.Error("PFI share must be between 0 and 100 %")
            _uiState.update { it.copy(split = it.split.copy(splitWriteOutcome = refused)) }
            return refused
        }
        val batch = DualInjectionHelpers.resolvePfiShareWriteBatch(split)
        if (batch.isEmpty()) {
            return recordSplitWrite(BinWriteOutcome.Error("PFI share is not in this definition"))
        }
        verifyLiveWriteDefinitions(batch, asked)?.let { return recordSplitWrite(it) }
        val outcome = session.binWriter.writeBatchToDraft(batch, asked = asked)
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
        _uiState.update {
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
        _uiState.update { it.copy(pendingWrite = null) }
        return when (pending) {
            is DualInjectionPendingWrite.PortDs1Batch -> {
                val asked = portDs1WriteTarget ?: return null
                portDs1WriteTarget = null
                val live = session.binWriter.resolveWriteTarget()
                if (live == asked) {
                    verifyLiveWriteDefinitions(pending.writes, asked)?.let { return recordPortWrite(it) }
                }
                val out = session.binWriter.writeBatchToDraft(pending.writes, asked = asked)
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
        try {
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
        _uiState.update {
            DualInjectionHelpers.recomputePfiShare(it.copy(split = it.split.copy(calculatorError = null)), loadedLogData)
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
        _uiState.update { current ->
            DualInjectionHelpers.recomputeInjectorCalculations(
                current.copy(engineFuel = uiTransform(current.engineFuel)),
            )
        }
    }

    private fun updateSplit(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        _uiState.update { it.copy(split = transform(it.split)) }
    }

    /** An input of the suggestion changed: it is worked out again, without the hand edits of the old one. */
    private fun editPfiInput(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        _uiState.update {
            DualInjectionHelpers.recomputePfiShare(
                it.copy(split = transform(it.split).copy(suggestedEdited = false, calculatorError = null)),
                loadedLogData,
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
        _uiState.update { it.copy(hardwareError = error) }
    }

    private fun injectorsOnCar(): Pair<Double?, Double?> =
        session.settings.hardware.value.let { it.portCcMinAt3Bar to it.directCcMinAt100Bar }

    /** Shows the car's injectors where they changed. A size typed here keeps the rated pressure it was typed at. */
    private fun showInjectorsOnCar() {
        val next = injectorsOnCar()
        val previous = lastInjectors
        if (next == previous) return
        lastInjectors = next
        val saved = session.settings.loadDualInjectionSettings()
        val (port, direct) = next
        _uiState.update { state ->
            var shown = state
            if (next.first != previous.first && !sameSize(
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
            if (next.second != previous.second && !sameSize(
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
        _uiState.update { current ->
            val it = current.port
            val oldNum = it.oldPressure.parseDecimalOrNull()
            val newNum = it.newPressure.parseDecimalOrNull()
            val matched = it.newPressure == it.oldPressure ||
                (oldNum != null && newNum != null && kotlin.math.abs(oldNum - newNum) <= 1e-9)
            val changed = oldNum == null || kotlin.math.abs(oldNum - context.referencePfiDifferentialBar) > 1e-9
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
