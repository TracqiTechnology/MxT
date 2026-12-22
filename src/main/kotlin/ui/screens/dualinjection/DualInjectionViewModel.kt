package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.*
import domain.port.BinWriteOutcome
import domain.port.DualInjectionSettings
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
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Presentation ViewModel for MED17 Dual Injection (PFI scaling, GDI scaling, and RPM/Load PFI
 * split calculator with log refinement & reverse auto-tune) — scoped to [CarSession].
 */
class DualInjectionViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val pfiLogGeneration = AtomicLong(0L)
    private var pfiLogJob: Job? = null
    private var loadedLogData: Map<Med17LogFileContract.Header, List<Double>>? = null
    private var lastProfileVersion: Int = session.settings.profileVersion.value

    private val _uiState: MutableStateFlow<DualInjectionUiState>
    val uiState: StateFlow<DualInjectionUiState>

    init {
        val prefs = session.settings.loadDualInjectionSettings()
        val seeded = projectCalibration(applyPrefs(DualInjectionUiState(), prefs))
        _uiState = MutableStateFlow(seeded)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                _uiState.update { current -> projectCalibration(current) }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    val reloaded = session.settings.loadDualInjectionSettings()
                    _uiState.update { current -> projectCalibration(applyPrefs(current, reloaded)) }
                }
            }
        }
    }

    // ── Seed Initial Split KRKATE (screenshot harness / deep link) ────────

    fun seedInitialSplitKrkate(initialKrktePfi: String?, initialKrkteGdi: String?) {
        if (initialKrktePfi == null && initialKrkteGdi == null) return
        _uiState.update { current ->
            val split = current.split.copy(
                portKrkte = initialKrktePfi ?: current.split.portKrkte,
                diKrkte = initialKrkteGdi ?: current.split.diKrkte
            )
            current.copy(split = split)
        }
        if (initialKrktePfi != null && initialKrkteGdi != null && _uiState.value.split.sweepRows.isEmpty()) {
            runCatching { calculateRpmSweep() }
        }
    }

    // ── Port Injector Tab Actions ─────────────────────────────────────────

    fun updatePortOldFlowRate(v: String) = updatePort { it.copy(oldFlowRate = v) }
    fun updatePortOldPressure(v: String) = updatePort { it.copy(oldPressure = v) }
    fun updatePortOldDeadTime(v: String) = updatePort { it.copy(oldDeadTime = v) }
    fun updatePortNewFlowRate(v: String) = updatePort { it.copy(newFlowRate = v) }
    fun updatePortNewPressure(v: String) = updatePort { it.copy(newPressure = v) }
    fun updatePortNewDeadTime(v: String) = updatePort { it.copy(newDeadTime = v) }
    fun updatePortNewTvubPairs(v: String) = updatePort { it.copy(newTvubPairs = v) }
    fun setPortDs1Scope(scope: Ds1KrkateSlotScope) = updatePort { it.copy(ds1Scope = scope) }

    fun applyPortPreset(flowCcMin: Double, pressureBar: Double) = updatePort {
        it.copy(oldFlowRate = flowCcMin.toString(), oldPressure = pressureBar.toString())
    }

    fun calculatePortScaling() {
        val port = _uiState.value.port
        try {
            val oldSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldFlowRate, "Stock port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldPressure, "Stock port fuel pressure"),
                deadTimeMs = DualInjectionUiMapper.parseOptionalNonNegativeDouble(port.oldDeadTime, "Old dead time")
            )
            val parsedPairs = DualInjectionUiMapper.parseTvubPairs(port.newTvubPairs)
            val newSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newFlowRate, "New port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newPressure, "New port fuel pressure"),
                deadTimeMs = DualInjectionUiMapper.parseOptionalNonNegativeDouble(port.newDeadTime, "New dead time"),
                deadTimeVoltageTable = parsedPairs
            )
            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            val tvub = if (parsedPairs.isNotEmpty() || newSpec.deadTimeMs > 0.0) {
                InjectorScalingSolver.computeTvub(newSpec)
            } else null

            saveDualPrefs {
                it.copy(
                    portInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin,
                    referencePortDifferentialPressureBar = oldSpec.fuelPressureBar,
                    portInjectorDeadTimeMs = oldSpec.deadTimeMs
                )
            }
            _uiState.update { state ->
                state.copy(
                    port = state.port.copy(scalingResult = scaling, tvubResult = tvub, errorMessage = null),
                    split = state.split.copy(referencePfiPressure = oldSpec.fuelPressureBar.toString())
                )
            }
        } catch (e: Exception) {
            updatePort { it.copy(scalingResult = null, tvubResult = null, errorMessage = e.message ?: "Calculation error") }
        }
    }

    fun requestPortKrkteWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val scaling = port.scalingResult ?: return
        val current = port.currentKrktePfi ?: return
        val def = port.pfiMap?.first ?: return
        val newValue = current * scaling.scaleFactor
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortKrkte(
                    title = writeTarget.writeQuestion("KRKATE_PFI"),
                    message = "Write %.6f to KRKATE_PFI? (was %.6f)".format(Locale.ROOT, newValue, current),
                    definition = def,
                    newValue = newValue
                )
            )
        }
    }

    fun requestPortTvubWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val tvub = port.tvubResult ?: return
        val (def, binMap) = port.tvubPfiMap ?: return
        val zOnly = InjectorScalingSolver.resampleTvubForMap(tvub, binMap)
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortTvub(
                    title = writeTarget.writeQuestion("TVUB_PFI"),
                    message = "Write resampled TVUB_PFI dead times to ${def.tableName} on its native voltage axis?",
                    definition = def,
                    resampledMap = zOnly
                )
            )
        }
    }

    fun requestPortDs1Write(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val factor = port.scalingResult?.scaleFactor ?: return
        val targetDefs = resolveDs1TargetDefs(port.ds1Scope, port.ds1Slots, port.pfiMap?.first)
        val writes = buildScaledDs1Writes(targetDefs, factor)
        if (targetDefs.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortDs1Batch(
                    title = writeTarget.writeQuestion("DS1 KRKATE_PFI (${targetDefs.size} slots)"),
                    message = "Scale ${targetDefs.size} KRKATE_PFI scalar(s) atomically by ×${"%.6f".format(Locale.ROOT, factor)} " +
                        "(each slot scaled from its own current BIN value)?",
                    writes = writes
                )
            )
        }
    }

    // ── Direct Injector Tab Actions ───────────────────────────────────────

    fun updateDirectOldFlowRate(v: String) = updateDirect { it.copy(oldFlowRate = v) }
    fun updateDirectOldPressure(v: String) = updateDirect { it.copy(oldPressure = v) }
    fun updateDirectNewFlowRate(v: String) = updateDirect { it.copy(newFlowRate = v) }
    fun updateDirectNewPressure(v: String) = updateDirect { it.copy(newPressure = v) }
    fun setDirectDs1Scope(scope: Ds1KrkateSlotScope) = updateDirect { it.copy(ds1Scope = scope) }

    fun applyDirectPreset(flowCcMin: Double, pressureBar: Double) = updateDirect {
        it.copy(oldFlowRate = flowCcMin.toString(), oldPressure = pressureBar.toString())
    }

    fun calculateDirectScaling() {
        val direct = _uiState.value.direct
        try {
            val oldSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.oldFlowRate, "Stock DI flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.oldPressure, "Stock DI fuel pressure")
            )
            val newSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.newFlowRate, "New DI flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.newPressure, "New DI fuel pressure")
            )
            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            saveDualPrefs {
                it.copy(
                    directInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin,
                    directInjectorFuelPressureBar = oldSpec.fuelPressureBar
                )
            }
            updateDirect { it.copy(scalingResult = scaling, errorMessage = null) }
        } catch (e: Exception) {
            updateDirect { it.copy(scalingResult = null, errorMessage = e.message ?: "Calculation error") }
        }
    }

    fun requestDirectKrkteWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val direct = _uiState.value.direct
        val scaling = direct.scalingResult ?: return
        val current = direct.currentKrkteGdi ?: return
        val def = direct.gdiMap?.first ?: return
        val newValue = current * scaling.scaleFactor
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.DirectKrkte(
                    title = writeTarget.writeQuestion("KRKATE_GDI"),
                    message = "Write %.6f to KRKATE_GDI? (was %.6f)".format(Locale.ROOT, newValue, current),
                    definition = def,
                    newValue = newValue
                )
            )
        }
    }

    fun requestDirectDs1Write(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val direct = _uiState.value.direct
        val factor = direct.scalingResult?.scaleFactor ?: return
        val targetDefs = resolveDs1TargetDefs(direct.ds1Scope, direct.ds1Slots, direct.gdiMap?.first)
        val writes = buildScaledDs1Writes(targetDefs, factor)
        if (targetDefs.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.DirectDs1Batch(
                    title = writeTarget.writeQuestion("DS1 KRKATE_GDI (${targetDefs.size} slots)"),
                    message = "Scale ${targetDefs.size} KRKATE_GDI scalar(s) atomically by ×${"%.6f".format(Locale.ROOT, factor)} " +
                        "(each slot scaled from its own current BIN value)?",
                    writes = writes
                )
            )
        }
    }

    // ── Split Calculator Tab Actions ──────────────────────────────────────

    fun updateSplitPortKrkte(v: String) = updateSplit { it.copy(portKrkte = v) }
    fun updateSplitDiKrkte(v: String) = updateSplit { it.copy(diKrkte = v) }
    fun updateSplitTargetLoad(v: String) = updateSplit { it.copy(targetLoad = v) }
    fun updateSplitTargetRpm(v: String) = updateSplit { it.copy(targetRpm = v) }
    fun updateSplitTargetLambda(v: String) = updateSplit { it.copy(targetLambdaText = v) }
    fun updateSplitPortDeadTime(v: String) = updateSplit { it.copy(portDeadTimeText = v) }
    fun updateSplitDiWindowCrankDeg(v: String) = updateSplit { it.copy(diWindowCrankDegText = v) }
    fun setSplitPfiShareSource(source: PfiShareSource) = updateSplit { it.copy(pfiShareSource = source) }
    fun updateSplitManualPfiShare(v: String) = updateSplit { it.copy(manualPfiShare = v) }
    fun updateSplitReferencePfiPressure(v: String) = updateSplit { it.copy(referencePfiPressure = v) }
    fun updateSplitOperatingPfiRailPressure(v: String) = updateSplit { it.copy(operatingPfiRailPressure = v) }
    fun updateSplitOperatingManifoldPressure(v: String) = updateSplit { it.copy(operatingManifoldPressure = v) }
    fun updateSplitReferenceGdiPressure(v: String) = updateSplit { it.copy(referenceGdiPressure = v) }
    fun updateSplitOperatingGdiPressure(v: String) = updateSplit { it.copy(operatingGdiPressure = v) }
    fun setSplitShow2dView(show2d: Boolean) = updateSplit { it.copy(show2dView = show2d) }
    fun updateSplitSweepLoad(v: String) = updateSplit { it.copy(sweepLoad = v) }
    fun toggleReverseCalc() = updateSplit { it.copy(showReverseCalc = !it.showReverseCalc) }
    fun updateReverseTargetDi(v: String) = updateSplit { it.copy(reverseTargetDi = v) }
    fun setReverseCalcMode(mode: ReverseCalcMode) = updateSplit { it.copy(reverseCalcMode = mode) }
    fun setUseExtendedLoadBins(extended: Boolean) = updateSplit { it.copy(useExtendedLoadBins = extended) }

    fun setPfiWriteScope(scope: PfiShareCalculator.PfiWriteScope) {
        _uiState.update { current ->
            projectCalibration(current.copy(split = current.split.copy(pfiWriteScope = scope)))
        }
    }

    fun setIncludeNativePfiWithDs1(include: Boolean) {
        _uiState.update { current ->
            projectCalibration(current.copy(split = current.split.copy(includeNativePfiWithDs1 = include)))
        }
    }

    fun loadBinKrkateIntoSplit() {
        val ctx = _uiState.value.split.binKrkateContext ?: return
        val autoPort = ctx.blendedPfiKrkate?.let { "%.6f".format(Locale.ROOT, it) }
        val autoDi = ctx.blendedGdiKrkate?.let { "%.6f".format(Locale.ROOT, it) }
        updateSplit { split ->
            split.copy(
                portKrkte = autoPort ?: split.portKrkte,
                diKrkte = autoDi ?: split.diKrkte,
                lastAutoPortKrkte = autoPort ?: split.lastAutoPortKrkte,
                lastAutoDiKrkte = autoDi ?: split.lastAutoDiKrkte,
            )
        }
    }

    fun setPressureAlreadyCompensated(compensated: Boolean) {
        saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = compensated) }
        updateSplit { it.copy(pressureAlreadyCompensated = compensated) }
    }

    fun setUseAbsolutePfiPressures(useAbs: Boolean) {
        updateSplit { split ->
            if (split.useAbsolutePfiPressures == useAbs) return@updateSplit split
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

    fun resetSplitToDefault(silent: Boolean = false) {
        pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        pfiLogJob = null
        loadedLogData = null
        _uiState.update { current ->
            projectCalibration(
                current.copy(
                    split = current.split.copy(
                        pfiResult = PfiShareCalculator.calculateRpmDependentShare(),
                        pfi2dResult = null,
                        hasLogDiTime = false,
                        railDiagnostics = null,
                        pfiShareSource = PfiShareSource.DEFAULT_CURVE,
                        show2dView = false,
                        sweepRows = emptyList(),
                        reverseResult = null,
                        logDrivenResult = null,
                        logStatus = if (silent) null else "Reset to default curve",
                        errorMessage = null,
                        showProgress = false
                    )
                )
            )
        }
    }

    fun loadPfiLog(logFile: File) {
        val runId = pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        loadedLogData = null
        _uiState.update { current ->
            projectCalibration(
                current.copy(
                    split = current.split.copy(
                        showProgress = true,
                        logStatus = "Loading...",
                        pfiResult = PfiShareCalculator.calculateRpmDependentShare(),
                        pfi2dResult = null,
                        hasLogDiTime = false,
                        railDiagnostics = null,
                        pfiShareSource = PfiShareSource.DEFAULT_CURVE,
                        show2dView = false,
                        sweepRows = emptyList(),
                        reverseResult = null,
                        logDrivenResult = null,
                        errorMessage = null
                    )
                )
            )
        }

        pfiLogJob = viewModelScope.launch {
            try {
                val logData = session.logs.parsePfiSplitFile(logFile)
                if (runId != pfiLogGeneration.get()) return@launch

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
                val hasMeasuredSurface = measuredCells > 0
                val nextSource = when {
                    hasMeasuredSurface -> PfiShareSource.LOGGED_SURFACE
                    refined.loggedRpmAxis != null -> PfiShareSource.LOGGED_CURVE
                    else -> PfiShareSource.DEFAULT_CURVE
                }
                val ethLabel = PfiShareCalculator.extractLoggedEthanolPercent(logData)?.let {
                    String.format(Locale.ROOT, " · E%.1f%%", it)
                } ?: ""
                val msLabel = PfiShareCalculator.extractLoggedMapSwitch(logData)?.let {
                    " · Map $it"
                } ?: ""
                val nextStatus = if (refined.loggedRpmAxis != null) {
                    "✓ Loaded ${refined.loggedRpmAxis!!.size} RPM points from ${logFile.name}$ethLabel$msLabel" +
                        if (hasMeasuredSurface) {
                            " ($measuredCells measured 2D cells; remaining cells are interpolated/default)"
                        } else {
                            " (RPM-only PFI split signal)"
                        }
                } else {
                    "⚠ No PFI split data found in log"
                }

                _uiState.update { current ->
                    projectCalibration(
                        current.copy(
                            split = current.split.copy(
                                pfiResult = refined,
                                pfi2dResult = refined2d,
                                hasLogDiTime = hasLogDiTime,
                                railDiagnostics = railDiag.takeIf { it.hasAnyData },
                                useExtendedLoadBins = if (usedExtendedBins) true else current.split.useExtendedLoadBins,
                                reverseCalcMode = if (hasLogDiTime) ReverseCalcMode.LOG_DRIVEN else current.split.reverseCalcMode,
                                pfiShareSource = nextSource,
                                logStatus = nextStatus,
                                showProgress = false
                            )
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (runId == pfiLogGeneration.get()) {
                    updateSplit { it.copy(logStatus = "Error: ${e.message}", showProgress = false) }
                }
            } finally {
                if (runId == pfiLogGeneration.get()) {
                    updateSplit { it.copy(showProgress = false) }
                }
            }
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

            val sharePercent = selectedPfiShare(split, load, rpm)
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
            updateSplit { it.copy(logStatus = resultText, errorMessage = null) }
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    logStatus = clearedStatus,
                    errorMessage = e.message ?: "Calculation error"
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
                pfiShareCurve = selectedSweepCurve(split, load),
                portKrkte = pKrkte,
                directKrkte = dKrkte,
                pressureContext = buildAndPersistPressureContext(split),
                targetLambda = lambda,
                portDeadTimeMs = deadTime,
                diWindowCrankDeg = diWindowDeg
            )
            updateSplit { it.copy(sweepRows = rows, errorMessage = null) }
        } catch (e: Exception) {
            updateSplit { it.copy(sweepRows = emptyList(), errorMessage = e.message ?: "Sweep calculation error") }
        }
    }

    fun calculateReversePfi() {
        val split = _uiState.value.split
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val targetDi = DualInjectionUiMapper.parseRequiredPositiveDouble(split.reverseTargetDi, "Target DI on-time")
            val loadBins = if (split.useExtendedLoadBins) {
                PfiShareCalculator.EXTENDED_2D_LOAD_BINS
            } else {
                PfiShareCalculator.DEFAULT_2D_LOAD_BINS
            }
            val pressureCtx = buildAndPersistPressureContext(split)
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }

            val logRaw = loadedLogData
            val (nextLogDriven, nextReverse) = if (split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN && logRaw != null && split.hasLogDiTime) {
                val activeMapSwitch = split.binKrkateContext?.mapSwitchIndex
                    ?: PfiShareCalculator.extractLoggedMapSwitch(logRaw)
                val tuned = PfiShareCalculator.autoTunePfiFromLog(
                    logData = logRaw,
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
                    targetMapSwitch = activeMapSwitch
                )
                tuned to tuned.reverseResult
            } else {
                null to PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    pressureContext = pressureCtx,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg
                )
            }

            _uiState.update { current ->
                projectCalibration(
                    current.copy(
                        split = current.split.copy(
                            logDrivenResult = nextLogDriven,
                            reverseResult = nextReverse,
                            errorMessage = null
                        )
                    )
                )
            }
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    reverseResult = null,
                    logDrivenResult = null,
                    errorMessage = e.message ?: "Reverse calculation error"
                )
            }
        }
    }

    fun requestSplitWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val split = _uiState.value.split
        val reverse = split.reverseResult ?: return
        val targets = split.resolvedPfiTargets
        if (targets.isEmpty()) return

        val firstDef = targets.first().first
        val firstMap = targets.first().second
        val dialogSubject = if (targets.size == 1) firstDef.tableName else "${targets.size} PFI Share maps"
        val previewNames = targets.take(5).joinToString("\n") { "• ${it.first.tableName}" } +
            if (targets.size > 5) "\n• … and ${targets.size - 5} more" else ""
        val batch = targets.map { (def, binMap) ->
            def to PfiShareCalculator.resampleForPfiSplitMap(reverse, binMap, zOnly = true)
        }
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.SplitShareBatch(
                    title = writeTarget.writeQuestion(dialogSubject),
                    message = "Resample and write Z-only PFI share values (${firstMap.yAxis.size}×${firstMap.xAxis.size}) atomically to:\n" +
                        "$previewNames\n\nShared load/RPM axes remain untouched.",
                    writes = batch
                )
            )
        }
    }

    // ── Write Confirmation & Auto-Clear ───────────────────────────────────

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        return when (pending) {
            is DualInjectionPendingWrite.PortKrkte -> {
                val map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.newValue)) }
                val out = session.binWriter.writeToDraft(pending.definition, map)
                updatePort {
                    it.copy(
                        writeOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.PortTvub -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.resampledMap)
                updatePort { it.copy(tvubWriteOutcome = out) }
                out
            }
            is DualInjectionPendingWrite.PortDs1Batch -> {
                if (pending.writes.isEmpty()) return null
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updatePort {
                    it.copy(
                        ds1WriteOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.DirectKrkte -> {
                val map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.newValue)) }
                val out = session.binWriter.writeToDraft(pending.definition, map)
                updateDirect {
                    it.copy(
                        writeOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.DirectDs1Batch -> {
                if (pending.writes.isEmpty()) return null
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updateDirect {
                    it.copy(
                        ds1WriteOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.SplitShareBatch -> {
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updateSplit { it.copy(splitWriteOutcome = out) }
                out
            }
        }
    }

    fun clearPortWriteSuccess() = updatePort { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    fun clearPortDs1WriteSuccess() = updatePort { if (it.ds1WriteOutcome is BinWriteOutcome.Success) it.copy(ds1WriteOutcome = null) else it }
    fun clearPortTvubWriteSuccess() = updatePort { if (it.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(tvubWriteOutcome = null) else it }
    fun clearDirectWriteSuccess() = updateDirect { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    fun clearDirectDs1WriteSuccess() = updateDirect { if (it.ds1WriteOutcome is BinWriteOutcome.Success) it.copy(ds1WriteOutcome = null) else it }
    fun clearSplitWriteSuccess() = updateSplit { if (it.splitWriteOutcome is BinWriteOutcome.Success) it.copy(splitWriteOutcome = null) else it }

    override fun close() {
        pfiLogGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    // ── Internal Helpers ──────────────────────────────────────────────────

    private fun updatePort(transform: (PortInjectorTabState) -> PortInjectorTabState) {
        _uiState.update { it.copy(port = transform(it.port)) }
    }

    private fun updateDirect(transform: (DirectInjectorTabState) -> DirectInjectorTabState) {
        _uiState.update { it.copy(direct = transform(it.direct)) }
    }

    private fun updateSplit(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        _uiState.update { it.copy(split = transform(it.split)) }
    }

    private fun saveDualPrefs(transform: (DualInjectionSettings) -> DualInjectionSettings) {
        val next = transform(session.settings.dualInjectionSettings.value)
        session.settings.saveDualInjectionSettings(next)
    }

    private fun applyPrefs(state: DualInjectionUiState, prefs: DualInjectionSettings): DualInjectionUiState =
        DualInjectionHelpers.applyPrefs(state, prefs)

    private fun projectCalibration(state: DualInjectionUiState): DualInjectionUiState =
        DualInjectionHelpers.projectCalibration(state, session.calibration, loadedLogData)

    private fun resolveDs1TargetDefs(
        scope: Ds1KrkateSlotScope,
        slots: KrkteCalculator.Ds1KrkteSlots,
        nativeDef: TableDefinition?
    ): List<TableDefinition> = DualInjectionHelpers.resolveDs1TargetDefs(scope, slots, nativeDef)

    private fun buildScaledDs1Writes(
        targetDefs: List<TableDefinition>,
        factor: Double
    ): List<Pair<TableDefinition, Map3d>> =
        DualInjectionHelpers.buildScaledDs1Writes(session.calibration.state.value.tables, targetDefs, factor)

    private fun buildAndPersistPressureContext(split: SplitCalculatorTabState): InjectionPressureContext {
        if (split.pressureAlreadyCompensated) {
            saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = true) }
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        val rawPfiRail = DualInjectionUiMapper.parseRequiredFiniteDouble(split.operatingPfiRailPressure, "PFI operating rail pressure")
        val rawManifold = DualInjectionUiMapper.parseRequiredFiniteDouble(split.operatingManifoldPressure, "Operating manifold pressure")
        val pfiRailGauge = if (split.useAbsolutePfiPressures) rawPfiRail - STD_BARO_BAR else rawPfiRail
        val manifoldGauge = if (split.useAbsolutePfiPressures) rawManifold - STD_BARO_BAR else rawManifold
        val context = InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.referencePfiPressure,
                "PFI reference differential pressure"
            ),
            operatingPfiRailGaugeBar = pfiRailGauge,
            operatingManifoldGaugeBar = manifoldGauge,
            referenceGdiRailBarAbsolute = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.referenceGdiPressure,
                "GDI reference rail pressure"
            ),
            operatingGdiRailBarAbsolute = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.operatingGdiPressure,
                "GDI operating rail pressure"
            )
        )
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
        updatePort {
            val oldNum = it.oldPressure.parseDecimalOrNull()
            val newNum = it.newPressure.parseDecimalOrNull()
            val matched = it.newPressure == it.oldPressure ||
                (oldNum != null && newNum != null && kotlin.math.abs(oldNum - newNum) <= 1e-9)
            val changed = oldNum == null || kotlin.math.abs(oldNum - context.referencePfiDifferentialBar) > 1e-9
            it.copy(
                oldPressure = syncedRefPressure,
                newPressure = if (matched) syncedRefPressure else it.newPressure,
                scalingResult = if (changed) null else it.scalingResult
            )
        }
        return context
    }

    private fun selectedPfiShare(split: SplitCalculatorTabState, load: Double, rpm: Double): Double =
        DualInjectionHelpers.selectedPfiShare(split, load, rpm)

    private fun selectedSweepCurve(split: SplitCalculatorTabState, load: Double): PfiShareResult =
        DualInjectionHelpers.selectedSweepCurve(split, load)
}
