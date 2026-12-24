package ui.screens.wdkugdn

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnSetup
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.ParsedWdkugdnLogs
import domain.port.WdkugdnLogHeaders
import domain.session.CarSession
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
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Pending confirmation dialog payloads for WDKUGDN, Alpha-N KFURL, and Alpha-N KFPBRK writes. */
sealed interface WdkugdnPendingWrite {
    val title: String
    val message: String

    data class WdkugdnTable(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val map: Map3d
    ) : WdkugdnPendingWrite

    data class KfurlTable(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val map: Map3d
    ) : WdkugdnPendingWrite

    data class KfpbrkTable(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val map: Map3d
    ) : WdkugdnPendingWrite
}

/**
 * Immutable UI state rendered by [WdkugdnScreen] (both WDKUGDN and Alpha-N Diagnostic tabs).
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches `BinParser`,
 * `BinWriter`, `BinFilePreferences`, `WdkugdnPreferences`, `KfwdkmsnPreferences`,
 * `KfurlPreferences`, `KfprgPreferences`, `KfpbrkPreferences`, `PlsolPreferences`,
 * `WdkugdnLogParser`, `AlphaNLogParser`, `ProfileManager`, or `CurrentProject`.
 */
data class WdkugdnUiState(
    val selectedTab: Int = 0,
    val binLoaded: Boolean = false,
    val binFileName: String = "Not loaded",
    val hack5120: Boolean = false,
    // WDKUGDN tab state
    val wdkugdnPair: Pair<TableDefinition, Map3d>? = null,
    val kfwdkmsnPair: Pair<TableDefinition, Map3d>? = null,
    val setup: WdkugdnSetup = WdkugdnSetup.resolve(emptyList(), null, null),
    val breakpoints: List<Double> = emptyList(),
    val camColumn: String = "wnwsrm_w",
    val cam: WdkugdnCam.Result = WdkugdnCam.binDomain(emptyList(), emptyList(), "wnwsrm_w"),
    val noLogs: Boolean = true,
    val logsLoading: Boolean = false,
    val excludedLogsNote: String? = null,
    val calculation: Wdkugdn.Calculation? = null,
    val outputMap: Map3d? = null,
    val refusal: String? = null,
    val canWriteWdkugdn: Boolean = false,
    val wdkugdnWriteOutcome: BinWriteOutcome? = null,
    // Alpha-N Diagnostic tab state
    val alphaNLoadedLabel: String? = null,
    val alphaNLoading: Boolean = false,
    val alphaNResult: AlphaNDiagnostic.AlphaNResult? = null,
    val kfurlTableDef: TableDefinition? = null,
    val kfpbrkTableDef: TableDefinition? = null,
    val kfurlWriteOutcome: BinWriteOutcome? = null,
    val kfpbrkWriteOutcome: BinWriteOutcome? = null,
    // Pending dialog
    val pendingWrite: WdkugdnPendingWrite? = null
) {
    val wdkugdnConfigured: Boolean get() = wdkugdnPair != null
    val kfwdkmsnConfigured: Boolean get() = kfwdkmsnPair != null
    val definitionTitle: String? get() = wdkugdnPair?.first?.tableName
    val camUsed: List<Double>? get() = (calculation as? Wdkugdn.Calculation.Done)?.cam
}

/**
 * Presentation ViewModel for WDKUGDN throttle choke calculation and Alpha-N VE diagnostics —
 * scoped to [CarSession].
 */
class WdkugdnViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val stateLock = Any()

    // Tool-log inputs mirrored from rememberToolLogs(LogTool.WDKUGDN)
    private var activeLogSignature: String? = null
    private var activeLogFiles: List<File> = emptyList()
    private var activeLogLabel: String? = null
    private var activeHasLogs: Boolean = false

    // WDKUGDN cam-angle log loading state
    private var lastWdkugdnLogsKey: String? = null
    private var parsedWdkugdnKey: String? = null
    private var parsedWdkugdnLogs: ParsedWdkugdnLogs? = null
    private var wdkugdnLogJob: Job? = null
    private val wdkugdnLogGen = AtomicLong(0L)

    // Alpha-N analysis state
    private var lastAlphaNKey: String? = null
    private var alphaNJob: Job? = null
    private val alphaNGen = AtomicLong(0L)

    private val _uiState: MutableStateFlow<WdkugdnUiState>
    val uiState: StateFlow<WdkugdnUiState>

    init {
        _uiState = MutableStateFlow(projectStateLocked(WdkugdnUiState(hack5120 = session.settings.hack5120.value)))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildAndRefresh()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect {
                rebuildAndRefresh()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.wdkugdnLogHeaders.collect {
                rebuildAndRefresh()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.plsolSettings.collect {
                rebuildAndRefresh()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect {
                rebuildAndRefresh()
            }
        }
    }

    fun selectTab(tab: Int) {
        _uiState.update { it.copy(selectedTab = tab.coerceIn(0, 1)) }
    }

    fun selectKfurl(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFURL, definition)
        rebuildAndRefresh()
    }

    fun selectKfprg(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFPRG, definition)
        rebuildAndRefresh()
    }

    fun onToolLogsChanged(
        signature: String?,
        files: List<File>,
        label: String?,
        hasLogs: Boolean
    ) {
        synchronized(stateLock) {
            activeLogSignature = signature
            activeLogFiles = files
            activeLogLabel = label
            activeHasLogs = hasLogs && files.isNotEmpty()
        }
        rebuildAndRefresh()
    }

    // ── Write Actions ─────────────────────────────────────────────────────

    fun requestWdkugdnWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val def = state.wdkugdnPair?.first ?: return
        val map = state.outputMap ?: return
        if (!state.canWriteWdkugdn) return
        _uiState.update {
            it.copy(
                pendingWrite = WdkugdnPendingWrite.WdkugdnTable(
                    title = writeTarget.writeQuestion("WDKUGDN"),
                    message = "Are you sure you want to write WDKUGDN to the binary?",
                    definition = def,
                    map = map
                )
            )
        }
    }

    fun requestKfurlWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val def = state.kfurlTableDef ?: return
        val map = state.alphaNResult?.suggestedKfurlMap ?: return
        _uiState.update {
            it.copy(
                pendingWrite = WdkugdnPendingWrite.KfurlTable(
                    title = writeTarget.writeQuestion("KFURL"),
                    message = "Are you sure you want to write the suggested KFURL to the binary?",
                    definition = def,
                    map = map
                )
            )
        }
    }

    fun requestKfpbrkWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val def = state.kfpbrkTableDef ?: return
        val map = state.alphaNResult?.suggestedKfpbrkMap ?: return
        _uiState.update {
            it.copy(
                pendingWrite = WdkugdnPendingWrite.KfpbrkTable(
                    title = writeTarget.writeQuestion("KFPBRK"),
                    message = "Are you sure you want to write the suggested KFPBRK to the binary?",
                    definition = def,
                    map = map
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
            is WdkugdnPendingWrite.WdkugdnTable -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map)
                _uiState.update { it.copy(wdkugdnWriteOutcome = outcome) }
                outcome
            }
            is WdkugdnPendingWrite.KfurlTable -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map)
                _uiState.update { it.copy(kfurlWriteOutcome = outcome) }
                outcome
            }
            is WdkugdnPendingWrite.KfpbrkTable -> {
                val outcome = session.binWriter.writeToDraft(pending.definition, pending.map)
                _uiState.update { it.copy(kfpbrkWriteOutcome = outcome) }
                outcome
            }
        }
    }

    fun clearWdkugdnSuccessOutcome() {
        _uiState.update {
            if (it.wdkugdnWriteOutcome is BinWriteOutcome.Success) it.copy(wdkugdnWriteOutcome = null) else it
        }
    }

    fun clearKfurlSuccessOutcome() {
        _uiState.update {
            if (it.kfurlWriteOutcome is BinWriteOutcome.Success) it.copy(kfurlWriteOutcome = null) else it
        }
    }

    fun clearKfpbrkSuccessOutcome() {
        _uiState.update {
            if (it.kfpbrkWriteOutcome is BinWriteOutcome.Success) it.copy(kfpbrkWriteOutcome = null) else it
        }
    }

    override fun close() {
        wdkugdnLogGen.incrementAndGet()
        alphaNGen.incrementAndGet()
        wdkugdnLogJob?.cancel()
        alphaNJob?.cancel()
        viewModelScope.cancel()
    }

    // ── Internal Projection & Async Log Analysis ──────────────────────────

    private fun rebuildAndRefresh() {
        var launchWdkugdn: Triple<String, List<File>, String>? = null
        var launchAlphaN: AlphaNTrigger? = null

        synchronized(stateLock) {
            val headers = session.settings.wdkugdnLogHeaders.value
            val profileVer = session.settings.profileVersion.value
            val wdkKey = computeWdkugdnLogsKey(headers, profileVer)
            if (wdkKey != lastWdkugdnLogsKey) {
                lastWdkugdnLogsKey = wdkKey
                wdkugdnLogJob?.cancel()
                if (!activeHasLogs || wdkKey == null) {
                    wdkugdnLogGen.incrementAndGet()
                    parsedWdkugdnLogs = null
                    parsedWdkugdnKey = wdkKey
                } else {
                    launchWdkugdn = Triple(wdkKey, activeLogFiles.toList(), headers.intakeCamAngle)
                }
            }

            val cal = session.calibration.state.value
            val plsol = session.settings.plsolSettings.value
            val hack5120 = session.settings.hack5120.value
            val kfurlPair = resolveAlphaNKfurl(cal.tables)
            val kfpbrkPair = session.calibration.findMap(CalibrationMapSlot.KFPBRK)
            val alphaKey = if (!activeHasLogs || activeLogSignature == null) {
                null
            } else {
                "$activeLogSignature|${cal.readCommit}|${cal.mapSelectionVersion}|$profileVer|$hack5120|" +
                    "${plsol.kfurl}|${plsol.displacement}|${kfurlPair?.first?.tableName}|${kfpbrkPair?.first?.tableName}"
            }
            if (alphaKey != lastAlphaNKey) {
                lastAlphaNKey = alphaKey
                alphaNJob?.cancel()
                if (alphaKey == null) {
                    alphaNGen.incrementAndGet()
                    _uiState.update { it.copy(alphaNResult = null, alphaNLoadedLabel = null, alphaNLoading = false) }
                } else {
                    val norm = session.ecuModule.mapCatalog.normalizeOptimizerMaps(
                        mapList = cal.tables, kfldimxPair = null, kfurlPair = kfurlPair, hack5120 = hack5120, preferExplicitPairs = true
                    )
                    launchAlphaN = AlphaNTrigger(
                        files = activeLogFiles.toList(),
                        label = activeLogLabel,
                        currentKfurl = norm.normalizeKfurlScalar(plsol.kfurl, kfurlPair?.second?.zAxis?.firstOrNull()?.firstOrNull()),
                        kfurlScale = norm.kfurlZScale,
                        displacement = plsol.displacement,
                        kfpbrkMap = kfpbrkPair?.second,
                        currentKfurlMap = kfurlPair?.second
                    )
                }
            }

            _uiState.update { prev -> projectStateLocked(prev) }
        }

        launchWdkugdn?.let { (key, files, camColumn) -> startWdkugdnLogLoad(key, files, camColumn) }
        launchAlphaN?.let { trigger -> startAlphaNAnalysis(trigger) }
    }

    private data class AlphaNTrigger(
        val files: List<File>,
        val label: String?,
        val currentKfurl: Double,
        val kfurlScale: Double,
        val displacement: Double,
        val kfpbrkMap: Map3d?,
        val currentKfurlMap: Map3d?
    )

    private fun startWdkugdnLogLoad(key: String, files: List<File>, camColumn: String) {
        val gen = wdkugdnLogGen.incrementAndGet()
        wdkugdnLogJob = viewModelScope.launch {
            try {
                val parsed = session.logs.parseWdkugdnLogs(files, camColumn)
                ensureActive()
                synchronized(stateLock) {
                    if (gen != wdkugdnLogGen.get()) return@synchronized
                    parsedWdkugdnLogs = parsed
                    parsedWdkugdnKey = key
                    _uiState.update { prev -> projectStateLocked(prev) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(stateLock) {
                    if (gen != wdkugdnLogGen.get()) return@synchronized
                    parsedWdkugdnLogs = ParsedWdkugdnLogs(
                        refusal = e.message ?: e.javaClass.simpleName
                    )
                    parsedWdkugdnKey = key
                    _uiState.update { prev -> projectStateLocked(prev) }
                }
            }
        }
    }

    private fun startAlphaNAnalysis(trigger: AlphaNTrigger) {
        val gen = alphaNGen.incrementAndGet()
        _uiState.update { it.copy(alphaNLoading = true, alphaNLoadedLabel = trigger.label) }
        alphaNJob = viewModelScope.launch {
            val computed = try {
                val logData = session.logs.parseAlphaNLogs(trigger.files)
                ensureActive()
                withContext(session.dispatchers.default) {
                    AlphaNDiagnostic.analyze(
                        logData = logData,
                        currentKfurl = trigger.currentKfurl,
                        displacement = trigger.displacement,
                        kfpbrkMap = trigger.kfpbrkMap,
                        currentKfurlMap = trigger.currentKfurlMap,
                        kfurlScale = trigger.kfurlScale
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (gen != alphaNGen.get()) return@launch
            _uiState.update { it.copy(alphaNResult = computed, alphaNLoading = false) }
        }
    }

    private fun computeWdkugdnLogsKey(headers: WdkugdnLogHeaders, profileVer: Int): String? =
        activeLogSignature?.let { sig ->
            "$sig|$profileVer|${headers.intakeCamAngle}|${headers.rpm}|${headers.throttleAngle}"
        }

    private fun resolveAlphaNKfurl(tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        session.calibration.findMap(CalibrationMapSlot.KFURL) ?: tables.find {
            it.first.tableName.equals("KFURL", ignoreCase = true) ||
                it.first.tableName.contains("KFURL", ignoreCase = true)
        }

    private fun projectStateLocked(prev: WdkugdnUiState): WdkugdnUiState {
        val cal = session.calibration.state.value
        val hack5120 = session.settings.hack5120.value
        val headers = session.settings.wdkugdnLogHeaders.value
        val profileVer = session.settings.profileVersion.value
        val camColumn = headers.intakeCamAngle

        val wdkugdnPair = session.calibration.findMap(CalibrationMapSlot.WDKUGDN)
        val kfwdkmsnPair = session.calibration.findMap(CalibrationMapSlot.KFWDKMSN)
        val setup = WdkugdnSetup.resolve(
            cal.tables,
            session.calibration.findMap(CalibrationMapSlot.KFURL),
            session.calibration.findMap(CalibrationMapSlot.KFPRG)
        )
        val breakpoints = wdkugdnPair?.second?.xAxis?.toList().orEmpty()

        val logsKey = computeWdkugdnLogsKey(headers, profileVer)
        val logsLoading = activeHasLogs && parsedWdkugdnKey != logsKey
        val logRefusal = if (logsLoading) null else parsedWdkugdnLogs?.refusal
        val excludedLogsNote = if (logsLoading) null else parsedWdkugdnLogs?.excludedNote
        val cam = WdkugdnCam.binDomain(breakpoints, parsedWdkugdnLogs?.logs.orEmpty(), camColumn)
        val noLogs = !activeHasLogs || (!logsLoading && parsedWdkugdnLogs?.logs.isNullOrEmpty())

        val calculation: Wdkugdn.Calculation? = run {
            val inputs = if (wdkugdnPair != null && kfwdkmsnPair != null && logRefusal == null) {
                setup.inputs(wdkugdnPair.second, kfwdkmsnPair.second, hack5120 = hack5120)
            } else null
            inputs?.let { Wdkugdn.calculate(it, cam.angles) }
        }
        val outputMap = (calculation as? Wdkugdn.Calculation.Done)?.map
        val refusal = (setup.refusals + listOfNotNull(logRefusal, (calculation as? Wdkugdn.Calculation.Refused)?.reason))
            .takeIf { it.isNotEmpty() && wdkugdnPair != null && kfwdkmsnPair != null }
            ?.joinToString(" ")

        val canWriteWdkugdn = outputMap != null && !logsLoading
        val kfurlPair = resolveAlphaNKfurl(cal.tables)
        val kfpbrkPair = session.calibration.findMap(CalibrationMapSlot.KFPBRK)

        return prev.copy(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name ?: "Not loaded" else "Not loaded",
            hack5120 = hack5120,
            wdkugdnPair = wdkugdnPair,
            kfwdkmsnPair = kfwdkmsnPair,
            setup = setup,
            breakpoints = breakpoints,
            camColumn = camColumn,
            cam = cam,
            noLogs = noLogs,
            logsLoading = logsLoading,
            excludedLogsNote = excludedLogsNote,
            calculation = calculation,
            outputMap = outputMap,
            refusal = refusal,
            canWriteWdkugdn = canWriteWdkugdn,
            kfurlTableDef = kfurlPair?.first,
            kfpbrkTableDef = kfpbrkPair?.first
        )
    }
}
